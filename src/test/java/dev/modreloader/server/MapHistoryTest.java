package dev.modreloader.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MapHistoryTest {
    private static final String WORLD = "minecraft:overworld";
    private static final WorldTiles.Key HOME = new WorldTiles.Key(WORLD, -1, 0);
    private static final WorldTiles.Key NEXT = new WorldTiles.Key(WORLD, 0, 0);
    private static final MapHistory.Bounds VIEW = new MapHistory.Bounds(WORLD, -2, -1, 2, 1);
    private static final byte[] STONE = {1, 2, 3}, GOLD = {1, 2, 4};

    @Test
    void persistsDistinctTerrainAndLandmarkEvents(@TempDir Path path) throws Exception {
        final long initial = 60000;
        var clock = new MutableClock(initial);
        var archive = new MapHistory(path.resolve("history"), 50000, 100000, 1000, clock);
        archive.record(HOME, clock.millis(), STONE);
        archive.scanned(clock.millis());
        clock.advance(2000);
        archive.record(HOME, clock.millis(), STONE);
        archive.record(HOME, clock.millis(), GOLD);
        archive.record(NEXT, clock.millis(), STONE);
        var landmarks = new MapLandmarks(path.resolve("pins.json"), archive);
        landmarks.add(new MapLandmarks.Pin("home", WORLD, -5, 1, "base", "Home", ""));
        landmarks.edit("home", pin -> new MapLandmarks.Pin(pin.id(),pin.dimension(),pin.x(),pin.z(),
                pin.icon(),"Workshop",""));
        clock.advance(1000);
        var reopened = new MapHistory(path.resolve("history"), 50000, 100000, 1000, clock);
        var timeline = reopened.timeline(VIEW);
        assertEquals(initial, timeline.started());
        assertTrue(timeline.baselineComplete());
        assertEquals(2, timeline.changes().size());
        assertEquals(1, timeline.changes().getFirst().baseline());
        assertEquals(1, timeline.changes().getLast().explored());
        assertEquals(1, timeline.changes().getLast().changed());
        assertEquals("Home", timeline.landmarks().getLast().event().before().name());
        assertEquals("Workshop", timeline.landmarks().getLast().event().after().name());
        assertArrayEquals(STONE, reopened.at(HOME, initial));
        assertArrayEquals(GOLD, reopened.at(HOME, clock.millis()));
        assertNull(reopened.at(NEXT, initial));
        assertTrue(reopened.timeline(new MapHistory.Bounds("minecraft:the_end", -1,-1,1,1)).changes().isEmpty());
    }

    @Test
    void expiresHistoryAndNeverReturnsAnOldSnapshotAsCurrent(@TempDir Path path) throws Exception {
        var clock = new MutableClock(25000);
        var history = new MapHistory(path, 2000, 30, 1000, clock);
        history.record(HOME, clock.millis(), STONE);
        history.scanned(clock.millis());
        long baseline = clock.millis();
        clock.advance(1000);
        history.record(HOME, clock.millis(), GOLD);
        assertNull(history.at(HOME, baseline));
        assertArrayEquals(GOLD, history.at(HOME, clock.millis()));
        clock.advance(3000);
        history.prune();
        var restarted = new MapHistory(path, 2000, 30, 1000, clock);
        assertTrue(restarted.timeline(VIEW).changes().isEmpty());
        assertNull(restarted.at(HOME, baseline));
        assertArrayEquals(GOLD, restarted.at(HOME, clock.millis()));
        assertEquals(baseline, restarted.timeline(VIEW).started());
    }

    @Test
    void hidesDuringOptOutAndPersistsConsentAcrossRestarts(@TempDir Path path) throws Exception {
        var file = path.resolve("pins.json");
        var landmarks = new MapLandmarks(file, null);
        UUID player = UUID.randomUUID();
        assertFalse(landmarks.visible(player));
        landmarks.visibility(player,true,landmarks.pendingVisibility(player));
        assertTrue(new MapLandmarks(file,null).visible(player));
        Object early = landmarks.pendingVisibility(player);
        Object latest = landmarks.pendingVisibility(player);
        assertFalse(landmarks.visible(player));
        landmarks.visibility(player,true,early);
        assertFalse(landmarks.visible(player));
        landmarks.visibility(player,false,latest);
        assertFalse(new MapLandmarks(file,null).visible(player));
    }

    private static final class MutableClock extends Clock {
        private long milliseconds;
        MutableClock(long milliseconds) { this.milliseconds = milliseconds; }
        void advance(long amount) { milliseconds += amount; }
        @Override public long millis() { return milliseconds; }
        @Override public Instant instant() { return Instant.ofEpochMilli(milliseconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(),zone); }
    }
}
