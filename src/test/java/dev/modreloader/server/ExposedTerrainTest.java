package dev.modreloader.server;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;
import java.util.function.IntUnaryOperator;
import static org.junit.jupiter.api.Assertions.*;

class ExposedTerrainTest {
    private static final String[] NAMES = {"air","stone","oak_log","oak_leaves","oak_planks","sugar_cane","snow:1","snow:4","snow_block"};
    private static ExposedTerrain.Decoded chunk(IntUnaryOperator block) {
        var nbt = new CompoundTag();
        var maps = new CompoundTag();
        var sections = new ListTag();
        var section = new CompoundTag();
        var states = new CompoundTag();
        var palette = new ListTag();
        for (String name : NAMES) {
            var tag = new CompoundTag();
            String[] state = name.split(":");
            tag.putString("Name", "minecraft:" + state[0]);
            if (state.length == 2) {
                var properties = new CompoundTag();
                properties.putString("layers", state[1]);
                tag.put("Properties", properties);
            }
            if (name.equals("oak_log")) {
                var properties = new CompoundTag(); properties.putString("axis","x");
                tag.put("Properties",properties);
            }
            palette.add(tag);
        }
        long[] data = new long[256], heights = new long[22];
        for (int i = 0; i < 4096; i++) {
            int state = block.applyAsInt(i);
            data[i / 16] |= (long)state << (4 * (i % 16));
        }
        for (int p = 0; p < 256; p++) {
            int top = 15;
            while (top >= 0 && block.applyAsInt(top * 256 + p) == 0) top--;
            heights[p / 12] |= (long)(top+1) << (p % 12 * 5);
        }
        maps.putLongArray("WORLD_SURFACE",heights); nbt.put("Heightmaps",maps);
        states.put("palette",palette); states.putLongArray("data",data); section.put("block_states",states);
        section.putByte("Y",(byte)0); sections.add(section); nbt.put("sections",sections);
        return ExposedTerrain.decode(nbt,0,16,"minecraft:air"::equals,"minecraft:sugar_cane"::equals);
    }

    private static int flags(int[] faces,int x,int y,int z) {
        for (int i = 0; i < faces.length; i += 4)
            if (faces[i] == 16*z+x && faces[i+1] == y) return faces[i+2];
        return 0;
    }

    @Test void bridgeTreeAndClosedVoid() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4] = chunk(i -> {
            int x=i&15, z=(i>>4)&15, y=i>>8;
            if (y==0) return 1;
            if (z==8 && x>=4 && x<=12 && (y==6 || (y<6 && x==4))) return 4;
            if (x==3 && z==3 && y<5) return 2;
            if (y==5 && Math.abs(x-3)<=1 && Math.abs(z-3)<=1) return 3;
            if (x>=10 && x<=14 && z>=10 && z<=14 && y<=4)
                return x==12 && z==12 && y==2 ? 0 : 1;
            return 0;
        });
        int[] faces=ExposedTerrain.build(chunks,0,(name,biome,i)->0x123456).faces();
        assertEquals('l',flags(faces,3,5,3)>>3);
        assertEquals('b',flags(faces,3,2,3)>>3);
        assertEquals(0,flags(faces,2,3,3));
        assertEquals(1,flags(faces,8,0,8)&1);
        assertEquals('b',flags(faces,8,6,8)>>3);
        for (int y=1;y<6;y++) assertEquals(0,flags(faces,8,y,8));
        assertEquals(0,flags(faces,12,1,12)); // floor inside the sealed void
    }

    @Test void stackedPlantsExposeSoilAndAdjacentSolidsWithoutOpeningSealedVoids() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4] = chunk(i -> {
            int x=i&15, z=(i>>4)&15, y=i>>8;
            if (x >= 8 && x <= 12 && z >= 8 && z <= 12 && y < 6)
                return x==10 && z==10 && y==3 ? 5 : 1;
            if (y == 0 || (x==3 && z==4 && y==1)) return 1;
            return x==4 && z==4 && y<=3 ? 5 : 0;
        });
        var tile = ExposedTerrain.build(chunks,0,(name,biome,index)->0x456789);
        assertEquals(1, flags(tile.faces(),4,0,4)&1);
        assertEquals(2, flags(tile.faces(),3,1,4)&2);
        for(int y=1;y<=3;y++) assertTrue(flags(tile.faces(),4,y,4)!=0);
        assertEquals(0,flags(tile.faces(),10,3,10));
        assertEquals(0,flags(tile.faces(),10,2,10));
    }

    @Test void seesNorthAndWestFacesHiddenFromTheOriginalView() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4] = chunk(i -> {
            int x=i&15,z=(i>>4)&15,y=i>>8;
            return y==0 || (x>=5 && z>=5 && y<=2) ? 1 : 0;
        });
        var tile=ExposedTerrain.build(chunks,0,(name,biome,index)->0x123456);
        for (int i=0;i<tile.backFaces().length;i++) {
            if (tile.faces()[4*i]==5+5*16 && tile.faces()[4*i+1]==1) {
                assertEquals(0,tile.faces()[4*i+2]&7);
                assertEquals(3,tile.backFaces()[i]);
                return;
            }
        }
        fail("Reverse faces must survive even when all three original faces are hidden");
    }

    @Test void keepsTextureStatesAlignedWithSavedFaces() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4] = chunk(i -> (i >> 8) == 0 ? 1 : (i == 256 ? 2 : 0));
        var tile = ExposedTerrain.build(chunks,0,(name,biome,index)->0x123456);
        assertEquals(tile.faces().length / 4,tile.faceStates().length);
        assertEquals(2,tile.palette().length);
        assertEquals(tile.faceStates().length,tile.backFaces().length);
        for (int i=0; i<tile.faceStates().length; i++) {
            String expected = tile.faces()[4*i+1] == 1 ? "minecraft:oak_log[axis=x]" : "minecraft:stone";
            assertEquals(expected,tile.palette()[tile.faceStates()[i]]);
        }
    }

    @Test void snowLayersExposeTheDifferenceAcrossSavedChunkBorders() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4] = chunk(i -> {
            if ((i >> 8) == 0) return 1;
            return switch (i) {
                case 256 + 3*16 + 14, 256 + 3*16 + 15 -> 7;
                case 256 + 4*16 + 15 -> 8;
                case 256 + 5*16 + 15 -> 6;
                default -> 0;
            };
        });
        chunks[5] = chunk(i -> (i >> 8) == 0 ? 1 : i == 256 + 3*16 || i == 256 + 4*16 ? 6 : i == 256 + 5*16 ? 8 : 0);
        var tile = ExposedTerrain.build(chunks, 0, (name, biome, i) -> 0xffffff);
        assertEquals(0, flags(tile.faces(), 14, 1, 3) & ExposedTerrain.EAST);
        assertEquals(ExposedTerrain.EAST, flags(tile.faces(), 15, 1, 3) & ExposedTerrain.EAST);
        assertEquals(ExposedTerrain.EAST, flags(tile.faces(), 15, 1, 4) & ExposedTerrain.EAST);
        assertEquals(0, flags(tile.faces(), 15, 1, 5) & ExposedTerrain.EAST);
        assertTrue(java.util.List.of(tile.palette()).contains("minecraft:snow[layers=1]"));
        assertTrue(java.util.List.of(tile.palette()).contains("minecraft:snow[layers=4]"));
    }

    @Test void seamUsesSavedNeighborAndUnknownEdgesStayClosed() {
        var chunks = new ExposedTerrain.Decoded[9];
        chunks[4]=chunk(i -> (i>>8)==0 || ((i&15)==15 && ((i>>4)&15)==4 && (i>>8)==3) ? 1 : 0);
        var color=(ExposedTerrain.Color)(name,biome,i)->0x123456;
        assertEquals(0, flags(ExposedTerrain.build(chunks,0,color).faces(),15,3,4)&2);
        chunks[5]=chunk(i -> (i>>8)==0 ? 1 : 0);
        assertEquals(2, flags(ExposedTerrain.build(chunks,0,color).faces(),15,3,4)&2);
        chunks[5]=chunk(i -> (i>>8)==0 || ((i&15)==0 && ((i>>4)&15)==4 && (i>>8)==3) ? 1 : 0);
        assertEquals(0, flags(ExposedTerrain.build(chunks,0,color).faces(),15,3,4)&2);
    }
}
