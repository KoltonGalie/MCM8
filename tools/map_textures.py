"""Bake a web-map atlas from local Minecraft client assets. Requires Pillow."""
import argparse
import hashlib
import io
import json
import math
import os
import re
import tempfile
from contextlib import ExitStack
from functools import lru_cache
from pathlib import Path
from zipfile import ZipFile

from PIL import Image, ImageFilter

SIZE, COLUMNS, MAX_SPRITES = 16, 64, 16384
DIRECTIONS = {"up": (0,1,0), "down": (0,-1,0), "east": (1,0,0), "west": (-1,0,0),
              "south": (0,0,1), "north": (0,0,-1)}
U_AXIS = {"up": (1,0,0), "down": (1,0,0), "east": (0,0,-1), "west": (0,0,1),
          "south": (1,0,0), "north": (-1,0,0)}
V_AXIS = {d: (0,-1,0) for d in DIRECTIONS}
V_AXIS.update(up=(0,0,1), down=(0,0,-1))


def rotate(vector, x, y):
    a,b,c = vector
    for _ in range(x // 90 % 4):
        b,c = c,-b
    for _ in range(y // 90 % 4):
        a,c = -c,a
    return a,b,c


def model_point(point, rotation, x, y):
    """Rotate an element around its model origin, then apply the blockstate rotation."""
    if rotation:
        axis = {"x": 0, "y": 1, "z": 2}[rotation["axis"]]
        a, b = (axis + 1) % 3, (axis + 2) % 3
        angle = math.radians(rotation["angle"])
        cosine, sine = math.cos(angle), math.sin(angle)
        origin = rotation["origin"]
        u, v = point[a] - origin[a], point[b] - origin[b]
        scale = 1 / cosine if rotation.get("rescale") else 1
        point[a] = origin[a] + (cosine*u - sine*v)*scale
        point[b] = origin[b] + (sine*u + cosine*v)*scale
    rotated = rotate([n-8 for n in point], x, y)
    return tuple(round(n+8, 3) for n in rotated)


def plane_face(element, direction, x, y):
    """Return the upper-left, upper-right and lower-left texture corners in model units."""
    low, high = element["from"], element["to"]
    u, v, normal = U_AXIS[direction], V_AXIS[direction], DIRECTIONS[direction]
    start = [high[i] if normal[i] > 0 or u[i] < 0 or v[i] < 0 else low[i] for i in range(3)]
    def corner(along, down):
        p = [n + (high[i]-low[i])*(along*u[i]+down*v[i]) for i,n in enumerate(start)]
        return model_point(p, element.get("rotation"), x, y)
    def interval(axis):
        i = next(i for i,n in enumerate(axis) if n)
        return (low[i], high[i]) if axis[i]>0 else (16-high[i],16-low[i])
    u0,u1 = interval(u)
    v0,v1 = interval(v)
    return (*corner(0,0), *corner(1,0), *corner(0,1)), (u0,v0,u1,v1)


def location(identifier, kind, suffix):
    namespace, sep, path = identifier.partition(":")
    if not sep:
        namespace, path = "minecraft", identifier
    return f"assets/{namespace}/{kind}/{path}.{suffix}"


def build(archives):
    """Visit loader-declared JarJar dependencies before the containing mod and later pack overrides."""
    with ExitStack() as stack:
        ordered = []
        seen = set()
        budget = 512 * 1024 * 1024

        def visit(archive, depth):
            nonlocal budget
            metadata = "META-INF/jarjar/metadata.json"
            if depth < 4 and metadata in archive.namelist() and archive.getinfo(metadata).file_size <= 1_000_000:
                for item in json.loads(archive.read(metadata)).get("jars", []):
                    path = item.get("path", "")
                    if not path.startswith("META-INF/jarjar/") or not path.endswith(".jar"):
                        continue
                    info = archive.getinfo(path)
                    fingerprint = (info.CRC, info.file_size, path)
                    if fingerprint in seen:
                        continue
                    if info.file_size > min(128 * 1024 * 1024, budget):
                        raise ValueError("Nested mod assets exceed the atlas input limit")
                    seen.add(fingerprint)
                    budget -= info.file_size
                    nested = stack.enter_context(ZipFile(io.BytesIO(archive.read(info))))
                    visit(nested, depth + 1)
            ordered.append(archive)

        for archive in archives:
            visit(archive, 0)
        return bake_assets(ordered)


def bake_assets(archives):
    files = {}
    for archive in archives:
        for name in archive.namelist():
            if name.startswith("assets/") and name.endswith((".json",".png",".png.mcmeta")):
                files[name] = archive

    @lru_cache(maxsize=8192)
    def document(name):
        archive = files.get(name)
        if not archive or archive.getinfo(name).file_size > 2_000_000:
            return {}
        try:
            parsed = json.loads(archive.read(name))
            return parsed if isinstance(parsed,dict) else {}
        except (ValueError, UnicodeError):
            return {}

    @lru_cache(maxsize=8192)
    def model(identifier):
        chain, seen = [], set()
        while identifier and identifier not in seen and len(chain) < 32:
            seen.add(identifier)
            obj = document(location(identifier, "models", "json"))
            chain.append(obj)
            identifier = obj.get("parent")
        textures, elements, hands = {}, [], {}
        for obj in reversed(chain):
            textures.update(obj.get("textures", {}))
            elements = obj.get("elements", elements)
            display = obj.get("display", {})
            if isinstance(display,dict):
                right = display.get("thirdperson_righthand")
                for hand, value in (("right",right), ("left",display.get("thirdperson_lefthand",right))):
                    if isinstance(value,dict):
                        hands[hand] = value
        return textures, elements, hands

    sprites, pixels = [], {}
    @lru_cache(maxsize=16384)
    def sprite(texture, uv, turns):
        name = location(texture,"textures","png")
        if name not in files or files[name].getinfo(name).file_size > 8_000_000:
            return 0
        try:
            opened = Image.open(io.BytesIO(files[name].read(name)))
        except (OSError, Image.DecompressionBombError):
            return 0
        with opened as img:
            if max(img.size) > 8192 or img.width * img.height > 8_388_608:
                return 0
            animation = document(name + ".mcmeta").get("animation")
            if isinstance(animation,dict):
                w = animation.get("width", img.width)
                h = animation.get("height", w)
                frames = animation.get("frames") or [0]
                frame = frames[0].get("index",0) if isinstance(frames[0],dict) else frames[0]
                if not (0 < w <= img.width and 0 < h <= img.height): return 0
                across = img.width//w
                left, top = frame%across*w, frame//across*h
                if top+h > img.height: return 0
                img = img.crop((left,top,left+w,top+h))
            image = img.convert("RGBA")
        u,v,u2,v2 = uv
        if not (0 <= min(uv) and max(uv) <= 16 and u != u2 and v != v2): return 0
        w,h=image.size
        rect=(round(min(u,u2)*w/16),round(min(v,v2)*h/16),round(max(u,u2)*w/16),round(max(v,v2)*h/16))
        if rect[0]>=rect[2] or rect[1]>=rect[3]: return 0
        image=image.crop(rect).resize((SIZE,SIZE),Image.Resampling.NEAREST)
        if u>u2: image=image.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
        if v>v2: image=image.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
        image=image.rotate(-90*(turns%4))
        raw=image.tobytes()
        if raw not in pixels:
            if len(sprites)>=MAX_SPRITES: raise ValueError(f"Atlas exceeds {MAX_SPRITES} sprites")
            sprites.append(image)
            pixels[raw]=len(sprites)
        return pixels[raw]  # Signed, one-based slot; negative means biome tint.

    def resolve(value, textures):
        seen=set()
        while isinstance(value,str) and value.startswith("#") and value not in seen:
            seen.add(value)
            value=textures.get(value[1:])
        return value if isinstance(value,str) and not value.startswith("#") else None

    layouts, recipes, planes, heights = [], {}, {}, {}
    def layout(variant, block):
        textures,elements,_=model(variant.get("model",""))
        x,y=variant.get("x",0),variant.get("y",0)
        faces={d:[] for d in ("up","east","south","west","north")}
        quads = []
        if 0 < len(elements) <= 32 and all(
                len(e.get("from", [])) == len(e.get("to", [])) == 3
                and sum(a == b for a,b in zip(e["from"],e["to"])) == 1 for e in elements):
            for element in elements:
                for direction,face in element.get("faces", {}).items():
                    if direction not in DIRECTIONS: continue
                    tex = resolve(face.get("texture"),textures)
                    if not tex: continue
                    corners, uv = plane_face(element, direction, x, y)
                    slot = sprite(tex,tuple(face.get("uv",uv)),face.get("rotation",0)//90)
                    if slot: quads.append(((-slot if face.get("tintindex",-1)>=0 else slot), *corners))
        span = None
        for element in elements:
            low,high=element.get("from"),element.get("to")
            if element.get("rotation") or not low or not high: continue
            if low!=[0,0,0] or high!=[16,16,16]:
                if (len(elements)!=1 or x!=0 or low[::2]!=[0,0] or high[::2]!=[16,16]
                        or not 0 <= low[1] < high[1] <= 16):
                    continue
                span = (low[1],high[1])
            for before,face in element.get("faces",{}).items():
                if before not in DIRECTIONS: continue
                normal=rotate(DIRECTIONS[before],x,y)
                after=next((d for d in faces if DIRECTIONS[d]==normal),None)
                if not after: continue
                tex=resolve(face.get("texture"),textures)
                if not tex: continue
                rotated=rotate(U_AXIS[before],x,y)
                u,v=U_AXIS[after],V_AXIS[after]
                basis=(u,v,tuple(-n for n in u),tuple(-n for n in v))
                turns=0 if variant.get("uvlock") else basis.index(rotated)
                slot=sprite(tex,tuple(face.get("uv",[0,0,16,16])),turns+face.get("rotation",0)//90)
                if slot: faces[after].append(-slot if face.get("tintindex",-1)>=0 else slot)
        if not any(faces.values()):
            # Fluids use a built-in model. For partial models use their own representative texture.
            tex=resolve(textures.get("particle"),textures)
            slot=sprite(tex,(0,0,16,16),0) if tex else 0
            if not slot and quads: slot=quads[0][0]
            if not slot:return None
            if block in ("minecraft:water","minecraft:bubble_column"):slot=-abs(slot)
            faces={d:[slot] for d in faces}
        recipe=tuple(tuple(layers) for layers in faces.values())
        key = (recipe,tuple(quads),span)
        if key not in recipes:
            index = recipes[key] = len(layouts)
            layouts.append(recipe)
            if quads: planes[index] = quads
            if span: heights[index] = span
        return recipes[key]

    multipart = {}
    blocks={}
    for name in sorted(files):
        match=re.fullmatch(r"assets/([a-z0-9_.-]+)/blockstates/([a-z0-9_./-]+)\.json",name)
        if not match:continue
        block=":".join(match.groups())
        state = document(name)
        parts = []
        for part in state.get("multipart", []):
            apply = part.get("apply", {})
            if isinstance(apply, list):
                apply = next(iter(apply), {})
            if isinstance(apply, dict):
                result = layout(apply, block)
                if result is not None:
                    parts.append([part.get("when", {}), result])
        if parts:
            multipart[block] = parts
        variants=state.get("variants",{})
        selected={}
        for key,entry in variants.items():
            if isinstance(entry,list):entry=entry[0] if entry else {}
            if not isinstance(entry,dict):continue
            result=layout(entry,block)
            if result is not None:selected[key]=result
        if selected and len(selected) == len(variants):
            # Modded blockstates often enumerate connection flags that select identical artwork.
            keys = [dict(p.split("=", 1) for p in key.split(",") if "=" in p) for key in selected]
            fields = set(keys[0])
            if all(set(props) == fields for props in keys):
                active = set(fields)
                for field in sorted(fields):
                    candidate = sorted(active - {field})
                    reduced = {}
                    for props, recipe in zip(keys, selected.values()):
                        condition = ",".join(k+"="+props[k] for k in candidate)
                        if reduced.setdefault(condition, recipe) != recipe:
                            break
                    else:
                        active.remove(field)
                order = sorted(active)
                selected = {",".join(k+"="+props[k] for k in order): recipe
                            for props, recipe in zip(keys,selected.values())}
        if selected:blocks[block]=selected
    # Xaero sprite definitions are data. Client model/rendering instructions have no server analogue.
    icons = {}
    # Standard Minecraft head UVs. Explicit Xaero sprites below take priority.
    heads = {
        "zombie":("zombie/zombie",8,8,8,8), "husk":("zombie/husk",8,8,8,8),
        "creeper":("creeper/creeper",8,8,8,8), "skeleton":("skeleton/skeleton",8,8,8,8),
        "wither_skeleton":("skeleton/wither_skeleton",8,8,8,8),
        "pig":("pig/pig",8,8,8,8), "cow":("cow/cow",6,6,8,8), "sheep":("sheep/sheep",8,8,6,6),
    }
    for entity,(texture,x,y,w,h) in heads.items():
        name = "assets/minecraft/textures/entity/"+texture+".png"
        if name not in files: continue
        with Image.open(io.BytesIO(files[name].read(name))) as img:
            scale = img.width / 64
            rect = tuple(round(i*scale) for i in (x,y,x+w,y+h))
            icon = img.convert("RGBA").crop(rect).resize((SIZE,SIZE),Image.Resampling.NEAREST)
            raw = icon.tobytes()
            if raw not in pixels:
                if len(sprites)>=MAX_SPRITES: raise ValueError(f"Atlas exceeds {MAX_SPRITES} sprites")
                sprites.append(icon)
                pixels[raw]=len(sprites)
            icons["minecraft:"+entity]=pixels[raw]
    for name in sorted(files):
        match = re.fullmatch(r"assets/xaerominimap/entity/icon/definition/([a-z0-9_.-]+)/([a-z0-9_./-]+)\.json", name)
        if not match: continue
        variants = document(name).get("variants")
        variant = variants.get("default") if isinstance(variants, dict) else None
        if not isinstance(variant, str): continue
        kind, sep, path = variant.partition(":")
        if kind not in ("normal_sprite", "outlined_sprite") or not sep or ".." in path.split("/"): continue
        image_name = "assets/xaerominimap/entity/icon/sprite/" + path
        if image_name not in files or files[image_name].getinfo(image_name).file_size > 2_000_000: continue
        try:
            with Image.open(io.BytesIO(files[image_name].read(image_name))) as source:
                if max(source.size) > 2048: continue
                icon = source.convert("RGBA")
        except (OSError, Image.DecompressionBombError):
            continue
        if icon.width and icon.height:
            width = SIZE - 2 if kind == "outlined_sprite" else SIZE
            icon.thumbnail((width,width),Image.Resampling.NEAREST)
            square = Image.new("RGBA",(SIZE,SIZE))
            square.paste(icon,((SIZE-icon.width)//2,(SIZE-icon.height)//2))
            if kind == "outlined_sprite":
                outline = Image.new("RGBA", square.size)
                outline.putalpha(square.getchannel("A").filter(ImageFilter.MaxFilter(3)))
                square = Image.alpha_composite(outline, square)
            raw = square.tobytes()
            if raw not in pixels:
                if len(sprites)>=MAX_SPRITES: raise ValueError(f"Atlas exceeds {MAX_SPRITES} sprites")
                sprites.append(square)
                pixels[raw]=len(sprites)
            icons[":".join(match.groups())]=pixels[raw]
    if not sprites:raise ValueError("No usable block models and textures in the selected archives")
    # Preserve the worn armor UV layout as eight 16px tiles per 64x32 sheet.
    armor, items, hand_poses = {}, {}, {}
    poses = {}
    for name in sorted(files):
        sheet = re.fullmatch(r"assets/([\w.-]+)/textures/(models/armor/[\w./-]+)\.png", name)
        if sheet:
            key = sheet[1]+":textures/"+sheet[2]+".png"
            texture = sheet[1]+":"+sheet[2]
            parts = [sprite(texture,(x,y,x+4,y+8),0)
                     for y in (0,8) for x in (0,4,8,12)]
            if all(parts):
                armor[key] = parts
            continue
        item = re.fullmatch(r"assets/([\w.-]+)/models/item/([\w./-]+)\.json", name)
        if item:
            key = item[1]+":"+item[2]
            textures, _, hands = model(item[1]+":item/"+item[2])
            if hands:
                pair = []
                for hand in ("right","left"):
                    transform = hands.get(hand,{})
                    components = []
                    for field, default, limit in (("rotation",0,None), ("translation",0,80),
                                                  ("scale",1,4), ("right_rotation",0,None)):
                        vector = transform.get(field,[default]*3)
                        if not (isinstance(vector,list) and len(vector)==3 and
                                all(type(v) in (int,float) and math.isfinite(v) for v in vector)):
                            vector = [default]*3
                        components.extend(max(-limit,min(limit,v)) if limit else v for v in vector)
                    pose = tuple(components)
                    pair.append(poses.setdefault(pose,len(poses)))
                hand_poses[key] = pair
            layers = []
            for i in range(5):
                texture = textures.get("layer"+str(i))
                seen_refs = set()
                while isinstance(texture,str) and texture.startswith("#") and texture not in seen_refs:
                    seen_refs.add(texture)
                    texture = textures.get(texture[1:])
                if not isinstance(texture,str) or texture.startswith("#"):
                    break
                slot = sprite(texture,(0,0,16,16),0)
                if slot:
                    layers.append(slot)
            if layers:
                items[key] = layers

    atlas=Image.new("RGBA",(COLUMNS*SIZE,math.ceil(len(sprites)/COLUMNS)*SIZE))
    for i,image in enumerate(sprites):atlas.paste(image,(i%COLUMNS*SIZE,i//COLUMNS*SIZE))
    output=io.BytesIO();atlas.save(output,format="PNG")
    png=output.getvalue()
    file="texture-atlas-"+hashlib.sha256(png).hexdigest()+".png"
    return {"version":1,"atlas":file,"blocks":blocks,"multipart":multipart,"layouts":layouts,"planes":planes,"heights":heights,"icons":icons,"armor":armor,"items":items,"handPoses":hand_poses,"poses":[list(p) for p in poses]},png


def publish(path, contents):
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as f:
        f.write(contents)
        f.flush()
        os.fsync(f.fileno())
    try:os.replace(f.name,path)
    finally:Path(f.name).unlink(missing_ok=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives",type=Path,nargs="+",help="Client JAR first, followed by optional mod JARs or resource-pack ZIPs in override order")
    parser.add_argument("--mods-dir",type=Path,help="Include enabled mod JARs after the client and before pack overrides")
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    with ExitStack() as stack:
        mods = sorted(args.mods_dir.glob("*.jar")) if args.mods_dir else []
        archives = [args.archives[0], *mods, *args.archives[1:]]
        index,png=build([stack.enter_context(ZipFile(path)) for path in archives])
    args.output.mkdir(parents=True,exist_ok=True)
    publish(args.output/index["atlas"],png)
    publish(args.output/"texture-index.json",json.dumps(index,separators=(",",":")).encode())
    print(f"{len(index['blocks'].keys() | index['multipart'].keys())} block IDs, {len(index['layouts'])} layouts, {len(png)} atlas bytes")


if __name__=="__main__":main()
