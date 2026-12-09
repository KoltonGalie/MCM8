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

SIZE, COLUMNS = 16, 64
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
        textures, elements = {}, []
        for obj in reversed(chain):
            textures.update(obj.get("textures", {}))
            elements = obj.get("elements", elements)
        return textures, elements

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
            if len(sprites)>=8192: raise ValueError("Atlas exceeds 8192 sprites")
            sprites.append(image)
            pixels[raw]=len(sprites)
        return pixels[raw]  # Signed, one-based slot; negative means biome tint.

    def resolve(value, textures):
        seen=set()
        while isinstance(value,str) and value.startswith("#") and value not in seen:
            seen.add(value)
            value=textures.get(value[1:])
        return value if isinstance(value,str) and not value.startswith("#") else None

    layouts, recipes = [], {}
    def layout(variant, block):
        textures,elements=model(variant.get("model",""))
        x,y=variant.get("x",0),variant.get("y",0)
        faces={d:[] for d in ("up","east","south")}
        for element in elements:
            if element.get("from")!=[0,0,0] or element.get("to")!=[16,16,16] or element.get("rotation"):
                continue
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
            if not tex:return None
            slot=sprite(tex,(0,0,16,16),0)
            if not slot:return None
            if block in ("minecraft:water","minecraft:bubble_column"):slot=-slot
            faces={d:[slot] for d in faces}
        recipe=tuple(tuple(faces[d]) for d in ("up","east","south"))
        if recipe not in recipes:
            recipes[recipe]=len(layouts)
            layouts.append(recipe)
        return recipes[recipe]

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
                if len(sprites)>=8192: raise ValueError("Atlas exceeds 8192 sprites")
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
                if len(sprites)>=8192: raise ValueError("Atlas exceeds 8192 sprites")
                sprites.append(square)
                pixels[raw]=len(sprites)
            icons[":".join(match.groups())]=pixels[raw]
    if not sprites:raise ValueError("No usable block models and textures in the selected archives")
    atlas=Image.new("RGBA",(COLUMNS*SIZE,math.ceil(len(sprites)/COLUMNS)*SIZE))
    for i,image in enumerate(sprites):atlas.paste(image,(i%COLUMNS*SIZE,i//COLUMNS*SIZE))
    output=io.BytesIO();atlas.save(output,format="PNG")
    png=output.getvalue()
    file="texture-atlas-"+hashlib.sha256(png).hexdigest()+".png"
    return {"version":1,"atlas":file,"blocks":blocks,"multipart":multipart,"layouts":layouts,"icons":icons},png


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
