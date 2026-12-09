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
                for layers,(color,tint) in zip(index["layouts"][slots[axis]],expected,strict=True):
                    slot, = layers
                    self.assertEqual(slot < 0,tint)
                    pos = abs(slot)-1
                    self.assertEqual(picture.getpixel((pos%64*16,pos//64*16)),
                                     Image.new("RGBA",(1,1),color).getpixel((0,0)))


if __name__ == "__main__":
    unittest.main()
