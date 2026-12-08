package dev.modreloader.server;

import com.google.gson.Gson;
import dev.modreloader.ModReloader;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

final class MapHistory {
    record Bounds(String dimension, int minX, int minZ, int maxX, int maxZ) {
        boolean contains(WorldTiles.Key key) {
            return dimension.equals(key.dimension()) && key.x() >= minX && key.x() <= maxX
                    && key.z() >= minZ && key.z() <= maxZ;
        }
    }

    record LandmarkEvent(String action, MapLandmarks.Pin before, MapLandmarks.Pin after) {}
    record LandmarkChange(long at, LandmarkEvent event) {}
    record Window(long from, long at, int baseline, int explored, int changed) {}
    record Daily(long at, String date, int changed) {}
    record Timeline(long started, long availableFrom, long latest, List<Window> changes, List<Daily> daily,
                    List<LandmarkChange> landmarks, boolean baselineComplete, boolean storagePaused) {}
    private record Stamp(long at, long sequence) implements Comparable<Stamp> {
        @Override public int compareTo(Stamp other) {
            int time = Long.compare(at, other.at);
            return time != 0 ? time : Long.compare(sequence, other.sequence);
        }
        String suffix() { return sequence == 0 ? "" : "_" + sequence; }
    }
    private record Revision(Stamp stamp, WorldTiles.Key key, String kind, long size, Path file, LandmarkEvent event) {
        long at() { return stamp.at(); }
    }
    private record TileRef(String name, String sha256) {}
    private record Rollup(long day, List<TileRef> tiles) {}
    private record CommittedDay(Path file, long size, Set<WorldTiles.Key> changed) {}
    private record RetentionFloor(long at, long pausedAtLimit) {}

    private static final long DAY = 86400000L;
    private static final Gson JSON = new Gson();
    private static final HexFormat HEX = HexFormat.of();
    private final Path directory;
    private final long detailDays, archiveDays, storageLimit, window;
    private final Clock clock;
    private final long started;
    private final NavigableMap<Stamp, Revision> revisions = new TreeMap<>();
    private final Map<WorldTiles.Key, NavigableMap<Stamp, Revision>> tiles = new HashMap<>();
    private final NavigableMap<Long, CommittedDay> days = new TreeMap<>();
    private final Map<Long, Map<WorldTiles.Key, Revision>> pendingCleanup = new HashMap<>();
    private final Map<WorldTiles.Key, byte[]> digests = new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<WorldTiles.Key, byte[]> eldest) {
            return size() > 131072;
        }
    };
    private long bytes;
    private Stamp last = new Stamp(0, 0);
    private volatile RetentionFloor retained = new RetentionFloor(0, 0);
    private volatile long waterline;

    MapHistory(Path directory, int detailDays, int archiveDays, long storageLimit, long window, Clock clock) throws IOException {
        this.directory = directory;
        this.detailDays = detailDays;
        this.archiveDays = Math.max(detailDays, archiveDays);
        this.storageLimit = storageLimit;
        this.window = window;
        this.clock = clock;
        Files.createDirectories(directory);
        Path startFile = directory.resolve("started");
        if (!Files.exists(startFile)) HistoryFiles.commit(startFile, file -> Files.writeString(file, Long.toString(clock.millis())), file -> {});
        started = Long.parseLong(Files.readString(startFile));
        Path scannedFile = directory.resolve("scanned");
        waterline = Files.exists(scannedFile) ? Long.parseLong(Files.readString(scannedFile)) : 0;
        Path floorFile = directory.resolve("retention-floor.json");
        if (Files.isRegularFile(floorFile)) retained = JSON.fromJson(Files.readString(floorFile), RetentionFloor.class);
        try (var temporary = Files.newDirectoryStream(directory, ".history-*.tmp")) {
            for (Path file : temporary) Files.deleteIfExists(file);
        }
        try (var paths = Files.newDirectoryStream(directory, "*.gz")) {
            for (var path : paths) {
                try {
                    String file = path.getFileName().toString();
                    if (file.endsWith(".daily.gz")) continue;
                    String[] segments = file.substring(0, file.length() - 3).split("_");
                    if ((segments.length == 2 || segments.length == 3) && segments[1].equals("landmark")) {
                        var event = JSON.fromJson(new String(HistoryFiles.readTile(path), StandardCharsets.UTF_8), LandmarkEvent.class);
                        add(new Revision(stamp(segments, 2), null, "landmark", Files.size(path), path, event));
                    } else if ((segments.length == 5 || segments.length == 6)
                            && Set.of("baseline", "explored", "changed").contains(segments[1])) {
                        var key = new WorldTiles.Key(new String(HEX.parseHex(segments[2]), StandardCharsets.UTF_8),
                                Integer.parseInt(segments[3]), Integer.parseInt(segments[4]));
                        add(new Revision(stamp(segments, 5), key, segments[1], Files.size(path), path, null));
                    }
                } catch (IOException | RuntimeException invalid) {
                    ModReloader.LOGGER.warn("[MCM8] Skipping unreadable history file {}", path.getFileName());
                }
            }
        }
        if (retained.pausedAtLimit() != 0) {
            discardArchive();
            if (storageLimit > retained.pausedAtLimit()) {
                scanned(0);
                setFloor(new RetentionFloor(clock.millis(), 0));
            }
        }
        if (!paused()) rememberFloor();
        try (var paths = Files.newDirectoryStream(directory, "*.daily.gz")) {
            for (Path path : paths) {
                long day = Long.parseLong(path.getFileName().toString().replace(".daily.gz", ""));
                if (day + DAY - 1 < floor()) {
                    Files.deleteIfExists(path);
                    continue;
                }
                var rollup = readRollup(path);
                if (rollup.day() != day || day != midnight(day)) throw new IOException("Invalid terrain rollup date: " + path);
                var selected = verify(rollup);
                registerDay(day, path, selected.keySet());
                // A previous process may have stopped after publishing the manifest and before removing its old revisions.
                removeSuperseded(day, selected);
            }
        }
        prune();
    }

    long waterline() { return waterline; }
    boolean paused() { return retained.pausedAtLimit() != 0; }

    void scanned(long until) throws IOException {
        Path file = directory.resolve("scanned");
        HistoryFiles.commit(file, tmp -> Files.writeString(tmp, Long.toString(until)), tmp -> {});
        waterline = until;
    }

    synchronized void record(WorldTiles.Key key, long savedAt, byte[] tile) throws IOException {
        if (retained.pausedAtLimit() != 0) return;
        byte[] digest = digest(tile);
        byte[] previous = digests.get(key);
        var history = tiles.get(key);
        if (previous == null && history != null) previous = digest(HistoryFiles.readTile(history.lastEntry().getValue().file()));
        if (Arrays.equals(previous, digest)) {
            digests.put(key, digest);
            return;
        }
        if (previous == null && savedAt != 0 && savedAt <= waterline) return;
        String kind = waterline == 0 ? "baseline" : previous == null ? "explored" : "changed";
        Stamp stamp = timestamp();
        String name = stamp.at() + "_" + kind + "_" + HEX.formatHex(key.dimension().getBytes(StandardCharsets.UTF_8))
                + "_" + key.x() + "_" + key.z() + stamp.suffix();
        Path file = write(name, tile);
        add(new Revision(stamp, key, kind, Files.size(file), file, null));
        digests.put(key, digest);
        if (bytes > storageLimit) prune();
    }

    synchronized void landmark(LandmarkEvent event) throws IOException {
        if (retained.pausedAtLimit() != 0) return;
        Stamp stamp = timestamp();
        Path file = write(stamp.at() + "_landmark" + stamp.suffix(), JSON.toJson(event).getBytes(StandardCharsets.UTF_8));
        add(new Revision(stamp, null, "landmark", Files.size(file), file, event));
        if (bytes > storageLimit) prune();
    }

    synchronized byte[] at(WorldTiles.Key key, long at) throws IOException {
        if (retained.pausedAtLimit() != 0 || at < floor()) return null;
        if (at < detailFrom() || days.containsKey(midnight(at))) {
            var day = days.floorEntry(midnight(at - (DAY - 1)));
            if (day == null || day.getKey() + DAY - 1 < floor()) return null;
            at = day.getKey() + DAY - 1;
        }
        var list = tiles.get(key);
        var revision = list == null ? null : list.floorEntry(end(at));
        return revision == null ? null : HistoryFiles.readTile(revision.getValue().file());
    }

    synchronized Timeline timeline(Bounds area) {
        var grouped = new TreeMap<Long, Window>();
        var landmarks = new ArrayList<LandmarkChange>();
        long cutoff = Math.max(floor(), detailFrom());
        long latest = Math.max(clock.millis(), last.at());
        for (var revision : revisions.tailMap(start(cutoff), true).values()) {
            if (revision.event() != null) {
                var before = revision.event().before();
                var after = revision.event().after();
                if (inside(area, before) || inside(area, after)) {
                    landmarks.add(new LandmarkChange(revision.at(), revision.event()));
                    if (landmarks.size() > 200) landmarks.removeFirst();
                }
                continue;
            }
            if (days.containsKey(midnight(revision.at()))) continue;
            if (!area.contains(revision.key())) continue;
            long bucket = revision.at() / window;
            var counts = grouped.getOrDefault(bucket, new Window(revision.at(), 0, 0, 0, 0));
            grouped.put(bucket, new Window(counts.from(), revision.at(), counts.baseline() + ("baseline".equals(revision.kind()) ? 1 : 0),
                    counts.explored() + ("explored".equals(revision.kind()) ? 1 : 0),
                    counts.changed() + ("changed".equals(revision.kind()) ? 1 : 0)));
            if (grouped.size() > 400) grouped.pollFirstEntry();
        }
        List<Daily> daily = new ArrayList<>();
        for (var entry : days.tailMap(midnight(floor()), true).entrySet()) {
            long day = entry.getKey();
            if (day + DAY - 1 < floor()) continue;
            String date = Instant.ofEpochMilli(day).atOffset(ZoneOffset.UTC).toLocalDate().toString();
            daily.add(new Daily(day + DAY - 1, date, (int) entry.getValue().changed().stream().filter(area::contains).count()));
        }
        long oldest = daily.isEmpty() ? Math.max(cutoff, firstTerrain(latest)) : daily.getFirst().at();
        return new Timeline(started, oldest, latest, List.copyOf(grouped.values()), List.copyOf(daily),
                List.copyOf(landmarks), waterline != 0 && !paused(), paused());
    }

    private static boolean inside(Bounds area, MapLandmarks.Pin pin) {
        return pin != null && area.contains(new WorldTiles.Key(pin.dimension(), (int) Math.floor(pin.x() / 16),
                (int) Math.floor(pin.z() / 16)));
    }

    synchronized void prune() throws IOException {
        if (paused()) {
            if (bytes > 0) discardArchive();
            return;
        }
        rememberFloor();
        expire(floor());
        for (long day : List.copyOf(pendingCleanup.keySet())) {
            var selected = pendingCleanup.get(day);
            removeSuperseded(day, selected);
            pendingCleanup.remove(day);
        }
        long detail = detailFrom();
        for (long day = midnight(Math.max(floor(), firstTerrain(detail))); day < detail; day += DAY) {
            if (!days.containsKey(day)) compact(day);
        }
        trimSize();
    }

    private void compact(long day) throws IOException {
        Map<WorldTiles.Key, Revision> selected = new LinkedHashMap<>();
        for (var revision : revisionsFor(day).values()) {
            if (revision.key() != null) selected.put(revision.key(), revision);
        }
        var references = new ArrayList<TileRef>();
        for (var revision : selected.values()) {
            String hash = HEX.formatHex(digest(HistoryFiles.readTile(revision.file())));
            references.add(new TileRef(revision.file().getFileName().toString(), hash));
        }
        var rollup = new Rollup(day, List.copyOf(references));
        Path file = directory.resolve(day + ".daily.gz");
        HistoryFiles.commit(file, tmp -> {
            try (var writer = new OutputStreamWriter(HistoryFiles.compress(tmp), StandardCharsets.UTF_8)) {
                JSON.toJson(rollup, writer);
            }
        }, tmp -> {
            if (!rollup.equals(readRollup(tmp))) throw new IOException("Could not verify UTC terrain rollup " + day);
        });
        registerDay(day, file, selected.keySet());
        pendingCleanup.put(day, selected);
        removeSuperseded(day, selected);
        pendingCleanup.remove(day);
    }

    private static Rollup readRollup(Path path) throws IOException {
        try (var input = new InputStreamReader(HistoryFiles.decompress(path), StandardCharsets.UTF_8)) {
            var rollup = JSON.fromJson(input, Rollup.class);
            if (rollup == null || rollup.tiles() == null) throw new IOException("Empty terrain rollup: " + path);
            return rollup;
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid terrain rollup: " + path, invalid);
        }
    }

    private Map<WorldTiles.Key, Revision> verify(Rollup rollup) throws IOException {
        Map<WorldTiles.Key, Revision> selected = new HashMap<>();
        var available = revisionsFor(rollup.day());
        for (var ref : rollup.tiles()) {
            Revision entry;
            if (!ref.name().endsWith(".gz")) throw new IOException("Invalid terrain rollup entry: " + ref.name());
            String[] segments = ref.name().substring(0, ref.name().length() - 3).split("_");
            if (segments.length != 5 && segments.length != 6) throw new IOException("Invalid terrain rollup entry: " + ref.name());
            try { entry = available.get(stamp(segments, 5)); }
            catch (NumberFormatException invalid) { throw new IOException("Invalid terrain rollup entry: " + ref.name(), invalid); }
            if (entry == null || entry.key() == null || !entry.file().getFileName().toString().equals(ref.name())
                    || selected.putIfAbsent(entry.key(), entry) != null
                    || !HEX.formatHex(digest(HistoryFiles.readTile(entry.file()))).equals(ref.sha256())) {
                throw new IOException("Missing or changed terrain rollup entry: " + ref.name());
            }
        }
        for (var entry : available.values()) {
            if (entry.key() == null) continue;
            var expected = selected.get(entry.key());
            if (expected == null || expected.stamp().compareTo(entry.stamp()) < 0)
                throw new IOException("Incomplete terrain rollup: " + rollup.day());
        }
        return selected;
    }

    private void registerDay(long day, Path path, Set<WorldTiles.Key> changed) throws IOException {
        long size = Files.size(path);
        days.put(day, new CommittedDay(path, size, Set.copyOf(changed)));
        bytes += size;
    }

    private void removeSuperseded(long day, Map<WorldTiles.Key, Revision> selected) throws IOException {
        var iterator = revisionsFor(day).values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.key() == null || selected.get(entry.key()) == entry) continue;
            Files.deleteIfExists(entry.file());
            iterator.remove();
            forget(entry);
        }
    }

    private void expire(long cutoff) throws IOException {
        // Remove the older listing before removing payloads to which it refers.
        while (!days.isEmpty() && days.firstKey() + DAY - 1 < cutoff) {
            var day = days.firstEntry();
            Files.deleteIfExists(day.getValue().file());
            days.pollFirstEntry();
            pendingCleanup.remove(day.getKey());
            bytes -= day.getValue().size();
        }
        long landmarkCutoff = Math.max(cutoff, detailFrom());
        var iterator = revisions.headMap(end(landmarkCutoff), true).values().iterator();
        while (iterator.hasNext()) {
            var revision = iterator.next();
            if (revision.key() == null) {
                if (revision.at() >= landmarkCutoff) continue;
            } else if (revision.at() > cutoff || revision.stamp().equals(tiles.get(revision.key()).floorKey(end(cutoff)))) {
                continue;
            }
            Files.deleteIfExists(revision.file());
            iterator.remove();
            forget(revision);
        }
    }

    private void trimSize() throws IOException {
        if (bytes <= storageLimit) return;
        var release = new TreeMap<Long, Long>();
        for (var tile : tiles.values()) {
            Revision previous = null;
            for (var version : tile.values()) {
                if (previous != null) release.merge(version.at(), previous.size(), Long::sum);
                previous = version;
            }
        }
        for (var revision : revisions.values()) {
            if (revision.key() == null) release.merge(revision.at() + 1, revision.size(), Long::sum);
        }
        for (var day : days.entrySet()) release.merge(day.getKey() + DAY, day.getValue().size(), Long::sum);
        long remaining = bytes;
        for (var choice : release.entrySet()) {
            remaining -= choice.getValue();
            if (remaining <= storageLimit) {
                setFloor(new RetentionFloor(Math.max(choice.getKey(), floor()), 0));
                expire(floor());
                return;
            }
        }
        // No complete checkpoint fits. Hide the archive durably before removing its data.
        setFloor(new RetentionFloor(Math.max(last.at() + 1, clock.millis()), storageLimit));
        discardArchive();
    }

    private void discardArchive() throws IOException {
        try (var paths = Files.newDirectoryStream(directory, "*.daily.gz")) {
            for (Path path : paths) Files.deleteIfExists(path);
        }
        for (var revision : revisions.values()) Files.deleteIfExists(revision.file());
        days.clear();
        pendingCleanup.clear();
        revisions.clear();
        tiles.clear();
        digests.clear();
        bytes = 0;
    }

    private void setFloor(RetentionFloor floor) throws IOException {
        HistoryFiles.commit(directory.resolve("retention-floor.json"),
                file -> Files.writeString(file, JSON.toJson(floor)), file -> {});
        retained = floor;
    }

    private void rememberFloor() throws IOException {
        long minimum = floor();
        if (minimum > retained.at()) setFloor(new RetentionFloor(minimum, 0));
    }

    private long firstTerrain(long fallback) {
        return revisions.values().stream().filter(r -> r.key() != null).findFirst().map(Revision::at).orElse(fallback);
    }

    private static long midnight(long instant) { return Math.floorDiv(instant, DAY) * DAY; }
    private static Stamp start(long at) { return new Stamp(at, 0); }
    private static Stamp end(long at) { return new Stamp(at, Long.MAX_VALUE); }
    private static Stamp stamp(String[] segments, int legacyLength) {
        long sequence = segments.length == legacyLength ? 0 : Long.parseLong(segments[legacyLength]);
        return new Stamp(Long.parseLong(segments[0]), sequence);
    }
    private NavigableMap<Stamp, Revision> revisionsFor(long day) {
        return revisions.subMap(start(day), true, start(day + DAY), false);
    }
    private long detailFrom() { return midnight(clock.millis()) - detailDays * DAY; }
    private long floor() { return Math.max(started, Math.max(midnight(clock.millis()) - archiveDays * DAY, retained.at())); }

    private void forget(Revision revision) {
        bytes -= revision.size();
        if (revision.key() == null) return;
        var list = tiles.get(revision.key());
        list.remove(revision.stamp());
        if (list.isEmpty()) tiles.remove(revision.key());
    }

    private Stamp timestamp() {
        long earliest = days.isEmpty() ? retained.at() : Math.max(retained.at(), days.lastKey() + DAY);
        long at = Math.max(earliest, Math.max(clock.millis(), last.at()));
        return new Stamp(at, at == last.at() ? last.sequence() + 1 : 0);
    }

    private void add(Revision revision) {
        revisions.put(revision.stamp(), revision);
        bytes += revision.size();
        if (last.compareTo(revision.stamp()) < 0) last = revision.stamp();
        if (revision.key() != null)
            tiles.computeIfAbsent(revision.key(), key -> new TreeMap<>()).put(revision.stamp(), revision);
    }

    private Path write(String name, byte[] data) throws IOException {
        Path target = directory.resolve(name + ".gz");
        HistoryFiles.commit(target, file -> {
            try (var stream = HistoryFiles.compress(file)) { stream.write(data); }
        }, file -> {});
        return target;
    }

    private static byte[] digest(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
}
