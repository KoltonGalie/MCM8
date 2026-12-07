package dev.modreloader.server;

import com.google.gson.Gson;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.*;
import java.nio.file.*;
import java.util.*;

final class WorldTiles {
    record Dimension(String id, int minY, int height, int x, int z) {}
    record Tile(int[] heights, int[] colors) {}
    private record Source(Dimension dimension, Path regions) {}
    private static final Gson JSON = new Gson();
    private final Map<String, Source> sources;
    private final Map<String, Integer> colors;
    private final Path cache;

    WorldTiles(MinecraftServer server, Path cache) {
        var dimensions = new LinkedHashMap<String, Source>();
        var world = server.getWorldPath(LevelResource.ROOT);
        for (var level : server.getAllLevels()) {
            var spawn = level.getSharedSpawnPos();
            var key = level.dimension();
            var view = new Dimension(key.location().toString(), level.getMinBuildHeight(), level.getHeight(),
                    spawn.getX(), spawn.getZ());
            dimensions.put(view.id(), new Source(view, DimensionType.getStorageFolder(key, world).resolve("region")));
        }
        sources = Collections.unmodifiableMap(dimensions);
        this.cache = cache;
        Map<String, Integer> palette = new HashMap<>();
        BuiltInRegistries.BLOCK.entrySet().forEach(entry -> {
            try {
                int rgb = entry.getValue().defaultBlockState().getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                palette.put(entry.getKey().location().toString(), rgb);
            } catch (RuntimeException ignored) {
            }
        });
        colors = Map.copyOf(palette);
    }

    List<Dimension> dimensions() {
        return sources.values().stream().map(Source::dimension).toList();
    }

    byte[] tile(String dimension, int x, int z) throws IOException {
        Source source = sources.get(dimension);
        if (source == null || Math.abs((long) x) > 1875000 || Math.abs((long) z) > 1875000) return null;
        Path region = source.regions().resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
        if (!Files.isRegularFile(region)) return null;
        long modified = Files.getLastModifiedTime(region).toMillis();
        String identifier = HexFormat.of().formatHex(dimension.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path file = cache.resolve(identifier).resolve("tile-" + x + "-" + z + ".json");
        if (Files.isRegularFile(file) && Files.getLastModifiedTime(file).toMillis() == modified)
            return Files.readAllBytes(file);
        CompoundTag chunk = read(region, x, z);
        if (chunk == null) return null;
        var surface = chunk.getCompound("Heightmaps");
        long[] heights = surface.getLongArray("WORLD_SURFACE");
        if (heights.length == 0) heights = surface.getLongArray("WORLD_SURFACE_WG");
        if (heights.length == 0) return null;
        int bits = 32 - Integer.numberOfLeadingZeros(source.dimension().height());
        if (bits < 1 || bits > 16 || (64 / bits) * heights.length < 256) return null;
        Map<Integer, CompoundTag> sections = new HashMap<>();
        var list = chunk.getList("sections", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            var section = list.getCompound(i);
            sections.put((int) section.getByte("Y"), section.getCompound("block_states"));
        }
        int[] y = new int[256];
        int[] rgb = new int[256];
        for (int p = 0; p < y.length; p++) {
            y[p] = source.dimension().minY() + packed(heights, bits, p) - 1;
            var section = sections.get(y[p] >> 4);
            rgb[p] = section == null ? 0 : color(section, ((y[p] & 15) << 8) | p);
        }
        byte[] encoded = JSON.toJson(new Tile(y, rgb)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), ".tile-", ".tmp");
        try {
            Files.write(temporary, encoded);
            Files.setLastModifiedTime(temporary, java.nio.file.attribute.FileTime.fromMillis(modified));
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return encoded;
    }

    private int color(CompoundTag section, int index) {
        var palette = section.getList("palette", Tag.TAG_COMPOUND);
        if (palette.isEmpty()) return 0;
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
        int entry = palette.size() == 1 ? 0 : packed(section.getLongArray("data"), bits, index);
        if (entry >= palette.size()) return 0;
        String name = palette.getCompound(entry).getString("Name");
        return colors.getOrDefault(name, 0x747b65);
    }

    private static int packed(long[] data, int bits, int index) {
        int perWord = 64 / bits;
        int word = index / perWord;
        return word >= data.length ? 0 : (int) ((data[word] >>> ((index % perWord) * bits)) & ((1L << bits) - 1));
    }

    private static CompoundTag read(Path region, int x, int z) throws IOException {
        try (var file = new RandomAccessFile(region.toFile(), "r")) {
            if (file.length() < 8192) return null;
            file.seek(4L * ((x & 31) + (z & 31) * 32));
            int address = file.readInt();
            int sectors = address & 255;
            int offset = address >>> 8;
            if (offset < 2 || sectors == 0 || offset * 4096L + 5 > file.length()) return null;
            file.seek(offset * 4096L);
            int size = file.readInt();
            int compression = file.readUnsignedByte();
            if (size < 1 || size > sectors * 4096 - 4) return null;
            byte[] compressed;
            if ((compression & 128) != 0) {
                Path external = region.resolveSibling("c." + x + "." + z + ".mcc");
                if (!Files.isRegularFile(external) || Files.size(external) > 16 * 1024 * 1024) return null;
                compressed = Files.readAllBytes(external);
            } else {
                compressed = new byte[size - 1];
                file.readFully(compressed);
            }
            var version = RegionFileVersion.fromId(compression & 127);
            if (version == null) return null;
            try (var input = new DataInputStream(version.wrap(new ByteArrayInputStream(compressed)))) {
                return NbtIo.read(input, NbtAccounter.create(32L * 1024 * 1024));
            }
        }
    }
}
