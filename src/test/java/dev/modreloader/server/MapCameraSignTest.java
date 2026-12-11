package dev.modreloader.server;

import org.junit.jupiter.api.Test;
import net.minecraft.nbt.*;
import static org.junit.jupiter.api.Assertions.*;

class MapCameraSignTest {
    @Test void onlyEightCamerasCanRemainActiveAndHiddenTabsExpire() {
        var cameras=new MapCameras();
        for(int i=0;i<12;i++) cameras.heartbeat(new java.util.UUID(0,i)+",minecraft:overworld,-405,-3824,44,39",1);
        assertEquals(8,cameras.current(2).size());
        assertEquals(8,cameras.current(7_000_000_001L).size());
        assertTrue(cameras.current(91_000_000_001L).isEmpty());
        cameras.heartbeat(new java.util.UUID(0,1)+",minecraft:overworld,-2147483648,0,0,20",92_000_000_000L);
        assertTrue(cameras.current(8_000_000_001L).isEmpty());
    }
    @Test void filteredSignTextIsPlainAndBlankLinesKeepTheirPositions() {
        var side=new CompoundTag();
        var raw=new ListTag();
        raw.add(StringTag.valueOf("\"original\""));side.put("messages",raw);
        var filtered=new ListTag();
        filtered.add(StringTag.valueOf("\"\""));
        filtered.add(StringTag.valueOf("{\"text\":\"Goofy\",\"extra\":[{\"text\":\" Sux\"}],\"clickEvent\":{\"value\":\"secret\"}}"));
        side.put("filtered_messages",filtered);
        assertEquals(java.util.List.of("","Goofy Sux"),MapSign.lines(side));
    }
}
