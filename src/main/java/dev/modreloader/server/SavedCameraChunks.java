package dev.modreloader.server;

import java.util.Comparator;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/** Short camera leases. Disk checks finish before any chunk ticket is issued. */
final class SavedCameraChunks {
    private static final int RADIUS = 3;
    private static final TicketType<ChunkPos> CAMERA = TicketType.create("mcm8_saved_camera",
        Comparator.comparingLong(ChunkPos::toLong), 80);
    private record Area(ServerLevel level, ChunkPos pos) {}
    private record Probe(CompletableFuture<Boolean> saved, long created) {}
    private final HashMap<Area, Probe> probes = new HashMap<>();

    void request(ServerLevel level, ChunkPos pos, long now) {
        probes.values().removeIf(p -> p.saved.isDone() && now - p.created > 60_000_000_000L);
        var key = new Area(level, pos);
        if (!probes.containsKey(key) && probes.size() >= 16) return;
        var probe = probes.computeIfAbsent(key, area -> new Probe(check(level, pos), now));
        if (probe.saved.getNow(false))
            level.getChunkSource().addRegionTicket(CAMERA, pos, RADIUS, pos);
    }

    private static CompletableFuture<Boolean> check(ServerLevel level, ChunkPos center) {
        var scanner = level.getChunkSource().chunkMap.chunkScanner();
        int outer = RADIUS + ChunkLevel.RADIUS_AROUND_FULL_CHUNK;
        var ok = CompletableFuture.completedFuture(true);
        for (int ring = 0; ring <= outer; ring++) {
            ChunkStatus needed = ChunkLevel.getStatusAroundFullChunk(Math.max(0, ring - RADIUS));
            for (int x = -ring; x <= ring; x++) for (int z = -ring; z <= ring; z++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;
                var pos = new ChunkPos(center.x + x, center.z + z);
                ok = ok.thenCompose(valid -> {
                    if (!valid) return CompletableFuture.completedFuture(false);
                    var visitor = new CollectFields(new FieldSelector(StringTag.TYPE, "Status"));
                    return scanner.scanChunk(pos, visitor).thenApply(unused -> {
                        if (!(visitor.getResult() instanceof CompoundTag tag)) return false;
                        var status = ChunkStatus.byName(tag.getString("Status"));
                        return status != null && status.isOrAfter(needed);
                    });
                });
            }
        }
        return ok.exceptionally(error -> false);
    }
}
