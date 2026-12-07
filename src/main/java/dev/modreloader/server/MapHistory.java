package dev.modreloader.server;

import com.google.gson.Gson;
import dev.modreloader.ModReloader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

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
    record Timeline(long started, long availableFrom, long latest, List<Window> changes,
                    List<LandmarkChange> landmarks, boolean baselineComplete) {}
    private record Revision(long at, WorldTiles.Key key, String kind, long size, Path file, LandmarkEvent event) {}

    private static final Gson JSON = new Gson();
    private static final HexFormat HEX = HexFormat.of();
    private final Path directory;
    private final long retention, storageLimit, window;
    private final Clock clock;
    private final long started;
    private final NavigableMap<Long, Revision> revisions = new TreeMap<>();
    private final Map<WorldTiles.Key, NavigableMap<Long, Revision>> tiles = new HashMap<>();
    private final Map<WorldTiles.Key, byte[]> digests = new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<WorldTiles.Key, byte[]> eldest) {
            return size() > 131072;
        }
    };
    private long bytes;
    private long last;
    private volatile long waterline;

    MapHistory(Path directory, long retention, long storageLimit, long window, Clock clock) throws IOException {
        this.directory = directory;
        this.retention = retention;
        this.storageLimit = storageLimit;
        this.window = window;
        this.clock = clock;
        Files.createDirectories(directory);
        Path startFile = directory.resolve("started");
        if (!Files.exists(startFile)) Files.writeString(startFile, Long.toString(clock.millis()));
        started = Long.parseLong(Files.readString(startFile));
        Path scannedFile = directory.resolve("scanned");
        waterline = Files.exists(scannedFile) ? Long.parseLong(Files.readString(scannedFile)) : 0;
        try (var paths = Files.newDirectoryStream(directory, "*.gz")) {
            for (var path : paths) {
                try {
                    String file = path.getFileName().toString();
                    String[] segments = file.substring(0, file.length() - 3).split("_");
                    long at = Long.parseLong(segments[0]);
                    if (segments.length == 2 && segments[1].equals("landmark")) {
                        var event = JSON.fromJson(new String(read(path), StandardCharsets.UTF_8), LandmarkEvent.class);
                        add(new Revision(at, null, "landmark", Files.size(path), path, event));
                    } else if (segments.length == 5 && Set.of("baseline", "explored", "changed").contains(segments[1])) {
                        var key = new WorldTiles.Key(new String(HEX.parseHex(segments[2]), StandardCharsets.UTF_8),
                                Integer.parseInt(segments[3]), Integer.parseInt(segments[4]));
                        add(new Revision(at, key, segments[1], Files.size(path), path, null));
                    }
                } catch (IOException | RuntimeException invalid) {
                    ModReloader.LOGGER.warn("[MCM8] Skipping unreadable history file {}", path.getFileName());
                }
            }
        }
        prune();
    }

    long waterline() { return waterline; }

    void scanned(long until) throws IOException {
        Path file = directory.resolve("scanned");
        Path tmp = Files.createTempFile(directory, ".scan-", ".tmp");
        try {
            Files.writeString(tmp, Long.toString(until));
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            waterline = until;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    synchronized void record(WorldTiles.Key key, long savedAt, byte[] tile) throws IOException {
        byte[] digest = digest(tile);
        byte[] previous = digests.get(key);
        var history = tiles.get(key);
        if (previous == null && history != null) previous = digest(read(history.lastEntry().getValue().file()));
        if (Arrays.equals(previous, digest)) {
            digests.put(key, digest);
            return;
        }
        if (previous == null && savedAt != 0 && savedAt <= waterline) return;
        String kind = waterline == 0 ? "baseline" : previous == null ? "explored" : "changed";
        long at = timestamp();
        String name = at + "_" + kind + "_" + HEX.formatHex(key.dimension().getBytes(StandardCharsets.UTF_8))
                + "_" + key.x() + "_" + key.z();
        Path file = write(name, tile);
        add(new Revision(at, key, kind, Files.size(file), file, null));
        digests.put(key, digest);
        trimSize();
    }

    synchronized void landmark(LandmarkEvent event) throws IOException {
        long at = timestamp();
        Path file = write(at + "_landmark", JSON.toJson(event).getBytes(StandardCharsets.UTF_8));
        add(new Revision(at, null, "landmark", Files.size(file), file, event));
        trimSize();
    }

    synchronized byte[] at(WorldTiles.Key key, long at) throws IOException {
        if (at < Math.max(started, clock.millis() - retention)) return null;
        var list = tiles.get(key);
        var revision = list == null ? null : list.floorEntry(at);
        return revision == null ? null : read(revision.getValue().file());
    }

    synchronized Timeline timeline(Bounds area) {
        var grouped = new TreeMap<Long, Window>();
        var landmarks = new ArrayList<LandmarkChange>();
        long cutoff = Math.max(started, clock.millis() - retention);
        long latest = Math.max(clock.millis(), last);
        for (var revision : revisions.tailMap(cutoff, true).values()) {
            if (revision.event() != null) {
                var before = revision.event().before();
                var after = revision.event().after();
                if (inside(area, before) || inside(area, after)) {
                    landmarks.add(new LandmarkChange(revision.at(), revision.event()));
                    if (landmarks.size() > 200) landmarks.removeFirst();
                }
                continue;
            }
            if (!area.contains(revision.key())) continue;
            long bucket = revision.at() / window;
            var counts = grouped.getOrDefault(bucket, new Window(revision.at(), 0, 0, 0, 0));
            grouped.put(bucket, new Window(counts.from(), revision.at(), counts.baseline() + ("baseline".equals(revision.kind()) ? 1 : 0),
                    counts.explored() + ("explored".equals(revision.kind()) ? 1 : 0),
                    counts.changed() + ("changed".equals(revision.kind()) ? 1 : 0)));
            if (grouped.size() > 400) grouped.pollFirstEntry();
        }
        long oldest = revisions.isEmpty() ? latest : revisions.firstKey();
        return new Timeline(started, Math.max(cutoff, oldest), latest, List.copyOf(grouped.values()),
                List.copyOf(landmarks), waterline != 0);
    }

    private static boolean inside(Bounds area, MapLandmarks.Pin pin) {
        return pin != null && area.contains(new WorldTiles.Key(pin.dimension(), (int) Math.floor(pin.x() / 16),
                (int) Math.floor(pin.z() / 16)));
    }

    synchronized void prune() throws IOException {
        long cutoff = clock.millis() - retention;
        for (var iterator = revisions.headMap(cutoff, false).values().iterator(); iterator.hasNext();) {
            var revision = iterator.next();
            if (revision.key() != null && tiles.get(revision.key()).floorKey(cutoff) == revision.at()) continue;
            Files.deleteIfExists(revision.file());
            iterator.remove();
            forget(revision);
        }
        trimSize();
    }

    private void trimSize() throws IOException {
        while (!revisions.isEmpty() && bytes > storageLimit) {
            var oldest = revisions.firstEntry().getValue();
            Files.deleteIfExists(oldest.file());
            revisions.pollFirstEntry();
            forget(oldest);
        }
    }

    private void forget(Revision revision) {
        bytes -= revision.size();
        if (revision.key() == null) return;
        var list = tiles.get(revision.key());
        list.remove(revision.at());
        if (list.isEmpty()) tiles.remove(revision.key());
    }

    private long timestamp() { return Math.max(clock.millis(), last + 1); }

    private void add(Revision revision) {
        revisions.put(revision.at(), revision);
        bytes += revision.size();
        last = Math.max(last, revision.at());
        if (revision.key() != null) tiles.computeIfAbsent(revision.key(), key -> new TreeMap<>()).put(revision.at(), revision);
    }

    private Path write(String name, byte[] data) throws IOException {
        Path target = directory.resolve(name + ".gz");
        Path temporary = Files.createTempFile(directory, ".history-", ".tmp");
        try {
            try (var stream = new GZIPOutputStream(Files.newOutputStream(temporary))) { stream.write(data); }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
        return target;
    }

    private static byte[] read(Path path) throws IOException {
        try (var stream = new GZIPInputStream(Files.newInputStream(path))) { return stream.readNBytes(65536); }
    }

    private static byte[] digest(byte[] data) {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }
}
