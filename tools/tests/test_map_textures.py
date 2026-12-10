import io
import json
import sys
import unittest
from pathlib import Path
from zipfile import ZipFile

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from map_textures import build


def png(color):
    out = io.BytesIO()
    Image.new("RGBA", (16, 16), color).save(out, "PNG")
    return out.getvalue()


class MapTextureTest(unittest.TestCase):
    def test_cutout_geometry_inherits_model_planes_and_keeps_texture_alpha(self):
        with ZipFile(io.BytesIO(), "w") as pack:
            def doc(path, obj):
                pack.writestr("assets/farm/"+path+".json", json.dumps(obj))
            pixels = Image.new("RGBA",(16,16))
            pixels.putpixel((8,8),(81,127,31,255))
            image = io.BytesIO()
            pixels.save(image,"PNG")
            pack.writestr("assets/farm/textures/block/sprout.png",image.getvalue())
            face={"texture":"#stem","tintindex":0}
            doc("models/block/stem",{"elements":[{
                "from":[0,0,8],"to":[16,16,8],
                "rotation":{"origin":[8,8,8],"axis":"y","angle":45,"rescale":True},
                "faces":{"south":face,"north":face}}]})
            doc("models/block/sprout",{"parent":"farm:block/stem","textures":{"stem":"farm:block/sprout"}})
            doc("blockstates/sprout",{"variants":{"":{"model":"farm:block/sprout"}}})
            index, image = build([pack])
        layout = index["blocks"]["farm:sprout"][""]
        quads = index["planes"][layout]
        self.assertEqual(2,len(quads))
        slot, *corners = quads[0]
        self.assertLess(slot,0)
        self.assertEqual([0,16,16, 16,16,0, 0,0,16],corners)
        slot = abs(slot)-1
        atlas = Image.open(io.BytesIO(image))
        self.assertEqual(0, atlas.getpixel((slot%64*16,slot//64*16))[3])
        self.assertEqual(255, atlas.getpixel((slot%64*16+8,slot//64*16+8))[3])

    def test_nested_mod_multipart_and_xaero_sprite_with_pack_override(self):
        content = io.BytesIO()
        with ZipFile(content, "w") as child:
            child.writestr("assets/ship/blockstates/balloon.json", json.dumps({"multipart": [
                {"when": {"OR": [{"side": "up"}, {"side": "down"}]}, "apply": {"model": "ship:block/envelope"}}
            ]}))
            child.writestr("assets/ship/models/block/envelope.json", '{"textures":{"particle":"ship:block/fabric"}}')
            child.writestr("assets/ship/textures/block/fabric.png", png("red"))
            child.writestr("assets/xaerominimap/entity/icon/definition/ship/pilot.json",
                           '{"variants":{"default":"outlined_sprite:pilot.png"}}')
            child.writestr("assets/xaerominimap/entity/icon/sprite/pilot.png", png("blue"))
        with ZipFile(io.BytesIO(), "w") as mod, ZipFile(io.BytesIO(), "w") as pack:
            path = "META-INF/jarjar/ship.jar"
            mod.writestr("META-INF/jarjar/metadata.json", json.dumps({"jars":[{"path":path}]}))
            mod.writestr(path, content.getvalue())
            pack.writestr("assets/ship/textures/block/fabric.png", png("green"))
            pack.writestr("assets/xaerominimap/entity/icon/definition/ship/broken.json",
                          '{"variants":{"default":"normal_sprite:bad.png"}}')
            pack.writestr("assets/xaerominimap/entity/icon/sprite/bad.png", b"broken")
            index, image = build([mod, pack])
        pixels = Image.open(io.BytesIO(image))
        def pixel(slot, offset):
            i = slot - 1
            return pixels.getpixel(((i % 64)*16+offset, (i // 64)*16+offset))
        rule, layout = index["multipart"]["ship:balloon"][0]
        self.assertEqual([{"side":"up"}, {"side":"down"}], rule["OR"])
        self.assertEqual((0,128,0,255), pixel(index["layouts"][layout][0][0], 8))
        self.assertEqual((0,0,255,255), pixel(index["icons"]["ship:pilot"], 8))
        self.assertEqual((0,0,0,255), pixel(index["icons"]["ship:pilot"], 0))
        self.assertNotIn("ship:broken", index["icons"])

    def test_equipment_keeps_mod_namespace_sheet_uv_and_item_alpha(self):
        with ZipFile(io.BytesIO(), "w") as mod, ZipFile(io.BytesIO(), "w") as override:
            root = "assets/toolbox/"
            mod.writestr(root+"blockstates/base.json", '{"variants":{"":{"model":"toolbox:block/base"}}}')
            mod.writestr(root+"models/block/base.json", '{"textures":{"particle":"toolbox:block/base"}}')
            mod.writestr(root+"textures/block/base.png", png("gray"))
            mod.writestr(root+"models/item/template.json", json.dumps({
                "textures":{"layer0":"#blade"}, "display":{
                    "thirdperson_righthand":{"rotation":[7,21,35]},
                    "thirdperson_lefthand":{"rotation":[7,-12,-22]}}}))
            mod.writestr(root+"models/item/short_cutter.json", json.dumps({
                "parent":"toolbox:item/template",
                "display":{"thirdperson_righthand":{"translation":[0,1,2]}}}))
            mod.writestr(root+"models/item/cutter.json",
                         '{"parent":"toolbox:item/template","textures":{"blade":"toolbox:item/metal"}}')
            mod.writestr(root+"textures/item/metal.png", png("red"))
            override.writestr(root+"textures/item/metal.png", png((17, 23, 42, 128)))
            sheet = Image.new("RGBA", (64, 32))
            for y in range(32):
                for x in range(64):
                    sheet.putpixel((x,y), (x,y,200,255))
            buf = io.BytesIO()
            sheet.save(buf, "PNG")
            mod.writestr(root+"textures/models/armor/custom_layer_2.png", buf.getvalue())
            index, image = build([mod,override])
        atlas = Image.open(io.BytesIO(image))
        def pixel(slot,x,y):
            return atlas.getpixel(((slot-1)%64*16+x, (slot-1)//64*16+y))
        slots = index["armor"]["toolbox:textures/models/armor/custom_layer_2.png"]
        self.assertEqual(len(slots),8)
        for i,slot in enumerate(slots):
            self.assertEqual(pixel(slot,5,7), (16*(i%4)+5,16*(i//4)+7,200,255))
        poses = [index["poses"][i] for i in index["handPoses"]["toolbox:cutter"]]
        self.assertEqual([p[:3] for p in poses], [[7,21,35],[7,-12,-22]])
        right,left = index["handPoses"]["toolbox:short_cutter"]
        self.assertEqual(right,left)
        self.assertEqual(index["poses"][right][3:6],[0,1,2])
        item, = index["items"]["toolbox:cutter"]
        self.assertEqual(pixel(item,7,9), (17,23,42,128))

    def test_inheritance_orientation_tint_and_override(self):
        with ZipFile(io.BytesIO(), "w") as base, ZipFile(io.BytesIO(), "w") as pack:
            def put(path, obj):
                base.writestr("assets/test/" + path + ".json", json.dumps(obj))
            normals = ("up", "down", "east", "west", "north", "south")
            faces = {d: {"texture": "#end"} if d in ("up","down")
                     else {"texture":"#bark", "tintindex":0} for d in normals}
            put("models/block/column", {"elements":[{"from":[0,0,0],"to":[16,16,16],"faces":faces}]})
            put("models/block/log", {"parent":"test:block/column",
                 "textures":{"bark":"test:block/bark","end":"test:block/end"}})
            put("blockstates/log", {"variants":{
                "axis=y":{"model":"test:block/log"},"axis=x":{"model":"test:block/log","x":90,"y":90}}})
            base.writestr("assets/test/textures/block/end.png",png("red"))
            base.writestr("assets/test/textures/block/bark.png",png("blue"))
            pack.writestr("assets/test/textures/block/bark.png",png("green"))
            index, atlas = build([base,pack])
            picture = Image.open(io.BytesIO(atlas))
            slots = index["blocks"]["test:log"]
            for axis, expected in (("axis=y", [("red",False),("green",True),("green",True)]),
                                   ("axis=x", [("green",True),("red",False),("green",True)])):
                for layers,(color,tint) in zip(index["layouts"][slots[axis]][:3],expected,strict=True):
                    slot, = layers
                    self.assertEqual(slot < 0,tint)
                    pos = abs(slot)-1
                    self.assertEqual(picture.getpixel((pos%64*16,pos//64*16)),
                                     Image.new("RGBA",(1,1),color).getpixel((0,0)))


if __name__ == "__main__":
    unittest.main()
