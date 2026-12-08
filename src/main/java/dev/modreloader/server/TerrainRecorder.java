package dev.modreloader.server;

import dev.modreloader.ModReloader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

final class TerrainRecorder {
    private final WorldTiles tiles;
    private final MapHistory history;
    private final int budget;
    private final Map<Path, Long> complete = new HashMap<>();
    private final Set<Path> retry = new HashSet<>();
    private Iterator<WorldTiles.Region> regions = Collections.emptyIterator();
    private Iterator<WorldTiles.Saved> chunks = Collections.emptyIterator();
    private WorldTiles.Region current;
    private long modified;
    private long started;
    private long nextCycle;

    TerrainRecorder(WorldTiles tiles, MapHistory history, int budget) {
        this.tiles = tiles;
        this.history = history;
        this.budget = budget;
    }

    void scan() {
        try {
            if (history.paused()) {
                history.prune();
                return;
            }
            long now = System.currentTimeMillis();
            if (started == 0) {
                if (now < nextCycle) return;
                history.prune();
                var available = tiles.regions();
                var paths = new HashSet<Path>();
                for (var region : available) paths.add(region.path());
                complete.keySet().retainAll(paths);
                retry.retainAll(paths);
                regions = available.iterator();
                started = now;
            }
            for (int i = 0; i < budget && !Thread.currentThread().isInterrupted(); i++) {
                if (chunks.hasNext()) {
                    var chunk = chunks.next();
                    var key = chunk.key();
                    byte[] tile = tiles.tile(key.dimension(), key.x(), key.z());
                    if (tile != null) history.record(key, chunk.modified(), tile);
                    continue;
                }
                if (current != null) {
                    if (Files.getLastModifiedTime(current.path()).toMillis() == modified) {
                        complete.put(current.path(), modified);
                        retry.remove(current.path());
                    } else retry.add(current.path());
                    current = null;
                }
                if (!regions.hasNext()) {
                    history.scanned(started / 1000 * 1000 - 1000);
                    started = 0;
                    nextCycle = now + 5000;
                    return;
                }
                var candidate = regions.next();
                long stamp = Files.getLastModifiedTime(candidate.path()).toMillis();
                if (stamp <= history.waterline() && !complete.containsKey(candidate.path()) && !retry.contains(candidate.path())) continue;
                if (Objects.equals(stamp, complete.get(candidate.path()))) continue;
                current = candidate;
                modified = stamp;
                chunks = WorldTiles.saved(candidate).iterator();
            }
        } catch (IOException | RuntimeException failure) {
            // The game may be writing a region while the recorder has it open.
            chunks = Collections.emptyIterator();
            if (current != null) retry.add(current.path());
            current = null;
            ModReloader.LOGGER.debug("[MCM8] Terrain recorder will retry after a read failure", failure);
        }
    }
}
