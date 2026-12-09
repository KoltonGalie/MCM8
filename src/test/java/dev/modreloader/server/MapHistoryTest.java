package dev.modreloader.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.List;
import java.util.Random;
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
        var archive = archive(path.resolve("history"), clock, 100000);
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
        var reopened = archive(path.resolve("history"), clock, 100000);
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
        var history = archive(path, clock, 30);
        history.record(HOME, clock.millis(), STONE);
        history.scanned(clock.millis());
        long baseline = clock.millis();
        clock.advance(1000);
        history.record(HOME, clock.millis(), GOLD);
        assertNull(history.at(HOME, baseline));
        assertArrayEquals(GOLD, history.at(HOME, clock.millis()));
        clock.advance(3000);
        history.prune();
        var restarted = archive(path, clock, 30);
        assertEquals(1, restarted.timeline(VIEW).changes().size());
        assertNull(restarted.at(HOME, baseline));
        assertArrayEquals(GOLD, restarted.at(HOME, clock.millis()));
        assertEquals(baseline, restarted.timeline(VIEW).started());
    }

    @Test
    void compactsAtUtcMidnightAndIncludesDaysWithoutChanges(@TempDir Path path) throws Exception {
        var clock = new MutableClock(time("2026-09-01T08:00:00Z"));
        var history = archive(path, clock, 100000);
        history.record(HOME, clock.millis(), STONE);
        history.record(NEXT, clock.millis(), GOLD);
        history.scanned(clock.millis());
        long firstEnd = time("2026-09-01T23:59:59.999Z");
        clock.set(firstEnd);
        history.record(HOME, clock.millis(), GOLD);
        history.record(NEXT, clock.millis(), STONE);
        clock.set(firstEnd + 1);
        byte[] diamond = {3, 2, 7};
        history.record(HOME, clock.millis(), diamond);
        clock.set(time("2026-09-04T10:00:00Z"));
        history.record(HOME, clock.millis(), STONE);
        long morning = clock.millis();
        clock.advance(3600000);
        history.record(HOME, clock.millis(), GOLD);
        clock.set(time("2026-10-04T17:00:00Z"));
        var restarted = archive(path, clock, 100000);
        var timeline = restarted.timeline(VIEW);
        assertEquals(List.of("2026-09-01", "2026-09-02", "2026-09-03"),
                timeline.daily().stream().map(MapHistory.Daily::date).toList());
        assertEquals(List.of(2, 1, 0), timeline.daily().stream().map(MapHistory.Daily::changed).toList());
        assertEquals(firstEnd, timeline.availableFrom());
        assertEquals(2, timeline.changes().size());
        assertArrayEquals(GOLD, restarted.at(HOME, firstEnd));
        assertArrayEquals(GOLD, restarted.at(HOME, firstEnd + 1));
        assertArrayEquals(diamond, restarted.at(HOME, timeline.daily().get(1).at()));
        assertArrayEquals(diamond, restarted.at(HOME, timeline.daily().get(2).at()));
        assertArrayEquals(STONE, restarted.at(NEXT, firstEnd));
        assertArrayEquals(STONE, restarted.at(NEXT, timeline.daily().get(2).at()));
        assertArrayEquals(STONE, restarted.at(HOME, morning));
        assertArrayEquals(GOLD, restarted.at(HOME, morning + 3600000));
        assertEquals(5, terrainFiles(path).size()); // No terrain payload duplicated for the unchanged day.
    }

    @Test
    void retainsTheNinetiethUtcDayAndCarriesEarlierCheckpoints(@TempDir Path path) throws Exception {
        var clock = new MutableClock(time("2026-01-01T08:00:00Z"));
        var history = archive(path, clock, 100000);
        history.record(NEXT, clock.millis(), STONE);
        history.scanned(clock.millis());
        clock.set(time("2026-04-07T12:00:00Z"));
        history.prune();
        var timeline = history.timeline(VIEW);
        assertEquals(60, timeline.daily().size());
        assertEquals("2026-01-07", timeline.daily().getFirst().date());
        assertEquals("2026-03-07", timeline.daily().getLast().date());
        assertNull(history.at(NEXT, timeline.daily().getFirst().at() - 1));
        assertArrayEquals(STONE, history.at(NEXT, timeline.daily().getFirst().at()));
        assertArrayEquals(STONE, history.at(NEXT, clock.millis()));
        clock.advance(86400000L);
        history.prune();
        assertNull(history.at(NEXT, timeline.daily().getFirst().at()));
        assertEquals("2026-01-08", history.timeline(VIEW).daily().getFirst().date());
        assertEquals(1, terrainFiles(path).size());
    }

    @Test
    void recoversBeforePublicationAndAfterPublicationBeforePruning(@TempDir Path path) throws Exception {
        var clock = new MutableClock(time("2026-09-01T08:00:00Z"));
        var history = archive(path, clock, 100000);
        history.record(HOME, clock.millis(), STONE);
        var obsolete = terrainFiles(path).getFirst();
        byte[] obsoleteBytes = Files.readAllBytes(obsolete);
        clock.advance(60000);
        history.record(HOME, clock.millis(), GOLD);
        Path current = terrainFiles(path).stream().filter(p -> !p.equals(obsolete)).findFirst().orElseThrow();
        byte[] currentBytes = Files.readAllBytes(current);
        Files.write(current, new byte[]{1, 2});
        clock.set(time("2026-10-02T18:00:00Z"));
        assertThrows(java.io.IOException.class, history::prune);
        assertTrue(Files.exists(obsolete));
        assertTrue(history.timeline(VIEW).daily().isEmpty());
        Files.write(current, currentBytes);
        Path interruptedWrite = Files.writeString(path.resolve(".history-interrupted.tmp"), "partial content");
        var restarted = archive(path, clock, 100000);
        assertFalse(Files.exists(interruptedWrite));
        assertFalse(Files.exists(obsolete));
        long snapshot = restarted.timeline(VIEW).daily().getFirst().at();
        assertArrayEquals(GOLD, restarted.at(HOME, snapshot));

        // Re-create the disk state of a process stopped just after the atomic manifest publication.
        Files.write(obsolete, obsoleteBytes);
        var recovered = archive(path, clock, 100000);
        assertFalse(Files.exists(obsolete));
        assertEquals(restarted.timeline(VIEW).daily(), recovered.timeline(VIEW).daily());
        assertArrayEquals(GOLD, recovered.at(HOME, snapshot));
    }

    @Test
    void sizeCapDropsOldestSnapshotsAndKeepsUnchangedTileAnchors(@TempDir Path path) throws Exception {
        var clock = new MutableClock(time("2026-09-01T08:00:00Z"));
        var history = archive(path, clock, 100000);
        byte[] old = new byte[512], unchanged = new byte[512], latest = new byte[1024];
        var random = new Random(0);
        random.nextBytes(old);
        random.nextBytes(unchanged);
        random.nextBytes(latest);
        long first = clock.millis();
        history.record(HOME, first, old);
        Path oldFile = terrainFiles(path).getFirst();
        history.record(NEXT, first, unchanged);
        clock.set(time("2026-09-02T08:00:00Z"));
        history.record(HOME, clock.millis(), latest);
        clock.set(time("2026-10-04T08:00:00Z"));
        history.prune();
        var before = history.timeline(VIEW).daily();
        Path oldestManifest = path.resolve((before.getFirst().at() - 86399999) + ".daily.gz");
        byte[] removedIndex = Files.readAllBytes(oldestManifest), removedTile = Files.readAllBytes(oldFile);
        long cap = archiveSize(path) - removedIndex.length - removedTile.length;
        var reduced = archive(path, clock, cap);
        assertEquals(before.subList(1, before.size()), reduced.timeline(VIEW).daily());
        assertTrue(archiveSize(path) <= cap);
        assertNull(reduced.at(HOME, before.getFirst().at()));
        assertNull(reduced.at(NEXT, before.getFirst().at()));
        // Recovery also honors the persisted visibility floor if its file deletions did not finish.
        Files.write(oldestManifest, removedIndex);
        Files.write(oldFile, removedTile);
        var reopened = archive(path, clock, cap);
        assertTrue(archiveSize(path) <= cap);
        assertEquals(reduced.timeline(VIEW).daily(), reopened.timeline(VIEW).daily());
        for (var day : reopened.timeline(VIEW).daily()) {
            assertArrayEquals(unchanged, reopened.at(NEXT, day.at()));
            assertArrayEquals(latest, reopened.at(HOME, day.at()));
        }
        assertArrayEquals(unchanged, reopened.at(NEXT, clock.millis()));
    }

    @Test
    void pausesIfTheArchiveCannotFitACompleteCheckpoint(@TempDir Path path) throws Exception {
        var clock = new MutableClock(time("2026-09-01T08:00:00Z"));
        var history = archive(path, clock, 30);
        history.record(HOME, clock.millis(), STONE);
        history.record(NEXT, clock.millis(), GOLD);
        assertTrue(history.timeline(VIEW).storagePaused());
        assertTrue(history.timeline(VIEW).changes().isEmpty());
        assertNull(history.at(HOME, clock.millis()));
        assertEquals(0, archiveSize(path));
        assertTrue(archive(path, clock, 30).paused());
        var resumed = archive(path, clock, 200);
        resumed.record(NEXT, clock.millis(), STONE);
        assertFalse(resumed.paused());
        assertArrayEquals(STONE, resumed.at(NEXT, clock.millis()));
    }

    @Test
    void hidesDuringOptOutAndPersistsConsentAcrossRestarts(@TempDir Path path) throws Exception {
        var file = path.resolve("pins.json");
        var landmarks = new MapLandmarks(file, null);
        UUID player = UUID.randomUUID();
        assertTrue(landmarks.visible(player));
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

    @Test
    void migratesLegacyVisibilityOnceAndKeepsNewPlayersVisible(@TempDir Path world) throws Exception {
        Path data = java.nio.file.Files.createDirectory(world.resolve("playerdata"));
        Path file = java.nio.file.Files.createDirectory(world.resolve("mcm8-map")).resolve("landmarks.json");
        UUID shown = UUID.randomUUID(), ambiguous = UUID.randomUUID(), newcomer = UUID.randomUUID();
        java.nio.file.Files.createFile(data.resolve(shown + ".dat"));
        java.nio.file.Files.createFile(data.resolve(ambiguous + ".dat_old"));
        java.nio.file.Files.writeString(file, "{\"pins\":[],\"visible\":[\"" + shown + "\"]}");
        var map = new MapLandmarks(file, null);
        assertTrue(map.visible(shown));
        assertFalse(map.visible(ambiguous));
        assertTrue(map.visible(newcomer));
        java.nio.file.Files.createFile(data.resolve(newcomer + ".dat"));
        assertTrue(new MapLandmarks(file, null).visible(newcomer));
        map.visibility(ambiguous, true, map.pendingVisibility(ambiguous));
        map.visibility(shown, false, map.pendingVisibility(shown));
        var reopened = new MapLandmarks(file, null);
        assertTrue(reopened.visible(ambiguous));
        assertFalse(reopened.visible(shown));
    }

    @Test void surfaceMaterialsDistinguishLeafBlocksFromGrass() {
        assertEquals('l',WorldTiles.material("minecraft:oak_leaves"));
        assertEquals('l',WorldTiles.material("example:cedar_leaves"));
        assertEquals('g',WorldTiles.material("minecraft:grass_block"));
        assertEquals('w',WorldTiles.material("minecraft:water"));
        assertEquals('.',WorldTiles.material("minecraft:green_concrete"));
    }

    private static MapHistory archive(Path path, MutableClock clock, long cap) throws Exception {
        return new MapHistory(path, 30, 90, cap, 1000, clock);
    }

    private static List<Path> terrainFiles(Path path) throws Exception {
        try (var files = Files.list(path)) {
            return files.filter(file -> file.getFileName().toString().matches("[0-9]+_(baseline|changed|explored)_.*\\.gz")).toList();
        }
    }

    private static long archiveSize(Path path) throws Exception {
        long total = 0;
        try (var files = Files.newDirectoryStream(path, "*.gz")) {
            for (Path file : files) total += Files.size(file);
        }
        return total;
    }

    private static long time(String timestamp) { return Instant.parse(timestamp).toEpochMilli(); }

    private static final class MutableClock extends Clock {
        private long milliseconds;
        MutableClock(long milliseconds) { this.milliseconds = milliseconds; }
        void advance(long amount) { milliseconds += amount; }
        void set(long value) { milliseconds = value; }
        @Override public long millis() { return milliseconds; }
        @Override public Instant instant() { return Instant.ofEpochMilli(milliseconds); }
        @Override public ZoneId getZone() { return ZoneId.of("America/Los_Angeles"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(),zone); }
    }
}
