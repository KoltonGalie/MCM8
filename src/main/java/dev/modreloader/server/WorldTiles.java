package dev.modreloader.server;

import com.google.gson.Gson;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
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
    private record DetailedTile(int[] heights, int[] colors, String materials) {}
    private record Overview(int[] heights, int[] colors, int[] signatures) {}
    record Key(String dimension, int x, int z) {}
    record Region(String dimension, Path path, int x, int z) {}
    record Saved(Key key, long modified) {}
    private record Source(Dimension dimension, Path regions) {}
    private record BiomeColors(int grass, int foliage, int water) {}
    private static final Gson JSON = new Gson();
    private final Map<String, Source> sources;
    private final Map<String, Integer> colors;
    private final Map<String, BiomeColors> biomes;
    private final Path cache;
    private final Set<String> openModels = new HashSet<>();
    private final Set<String> invisible = new HashSet<>();
    private record ChunkEntry(long stamp, ExposedTerrain.Decoded chunk) {}
    private record MeshEntry(long[] stamps, byte[] data) {}
    private final Map<Key, ChunkEntry> blockChunks = boundedMap(36);
    private final Map<Key, MeshEntry> meshes = boundedMap(48);

    private static <T> Map<Key,T> boundedMap(int limit) {
        return new LinkedHashMap<>(limit, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Key,T> entry) { return size() > limit; }
        };
    }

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
                var state = entry.getValue().defaultBlockState();
                if (entry.getValue() instanceof net.minecraft.world.level.block.SignBlock) openModels.add(entry.getKey().location().toString());
                else if (state.isAir() || (state.getRenderShape() == net.minecraft.world.level.block.RenderShape.INVISIBLE
                        && state.getFluidState().isEmpty())) invisible.add(entry.getKey().location().toString());
                // Crossed plants have visible artwork but leave a clear path to the supporting terrain.
                if (state.getRenderShape() == net.minecraft.world.level.block.RenderShape.MODEL
                        && !state.canOcclude() && state.getFluidState().isEmpty()
                        && state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                    openModels.add(entry.getKey().location().toString());
                }
                int rgb = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                palette.put(entry.getKey().location().toString(), rgb);
            } catch (RuntimeException ignored) {
            }
        });
        colors = Map.copyOf(palette);
        var biomePalette = new HashMap<String, BiomeColors>();
        server.registryAccess().registryOrThrow(Registries.BIOME).entrySet().forEach(entry -> {
            var biome = entry.getValue();
            var climate = biome.getModifiedClimateSettings();
            var effects = biome.getSpecialEffects();
            double warmth = Math.clamp(climate.temperature(), 0, 1);
            double moisture = Math.clamp(climate.downfall(), 0, 1) * warmth;
            int grass = mix(mix(0x80b497, 0xbfb171, warmth), 0x55a644, moisture);
            int foliage = mix(mix(0x62a077, 0xb9a65a, warmth), 0x388d48, moisture);
            // Dedicated servers do not load the client grass and foliage colormap textures.
            grass = effects.getGrassColorModifier().modifyColor(0, 0, effects.getGrassColorOverride().orElse(grass));
            biomePalette.put(entry.getKey().location().toString(), new BiomeColors(grass,
                    effects.getFoliageColorOverride().orElse(foliage), biome.getWaterColor()));
        });
        biomes = Map.copyOf(biomePalette);
    }

    List<Dimension> dimensions() {
        return sources.values().stream().map(Source::dimension).toList();
    }

    byte[] terrainStamp(String dimension, int minX, int minZ, int maxX, int maxZ) throws IOException {
        var source = sources.get(dimension);
        if (source == null || maxX < minX || maxZ < minZ || (long) maxX - minX > 64 || (long) maxZ - minZ > 64)
            return null;
        var stamps = new ArrayList<String>(16);
        for (int z = minZ >> 5; z <= (maxZ >> 5); z++) for (int x = minX >> 5; x <= (maxX >> 5); x++) {
            var region = source.regions().resolve("r." + x + "." + z + ".mca");
            try {
                stamps.add(Long.toString(Files.getLastModifiedTime(region).to(java.util.concurrent.TimeUnit.NANOSECONDS)));
            } catch (NoSuchFileException missing) {
                stamps.add("-");
            }
        }
        return JSON.toJson(stamps).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    byte[] tile(String dimension, int x, int z) throws IOException {
        return tile(dimension, x, z, false);
    }

    byte[] tile(String dimension, int x, int z, boolean detail) throws IOException {
        Source source = sources.get(dimension);
        if (source == null || Math.abs((long) x) > 1875000 || Math.abs((long) z) > 1875000) return null;
        Path region = source.regions().resolve("r." + (x >> 5) + "." + (z >> 5) + ".mca");
        if (!Files.isRegularFile(region)) return null;
        long modified = Files.getLastModifiedTime(region).toMillis();
        String identifier = HexFormat.of().formatHex(dimension.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path file = cache.resolve(detail ? "surface-detail-v1" : "surface-v3").resolve(identifier).resolve("tile-" + x + "-" + z + ".json");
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
            sections.put((int) section.getByte("Y"), section);
        }
        int[] y = new int[256];
        int[] rgb = new int[256];
        char[] materials = detail ? new char[256] : null;
        if (detail) Arrays.fill(materials, '.');
        for (int p = 0; p < y.length; p++) {
            y[p] = source.dimension().minY() + packed(heights, bits, p) - 1;
            var section = sections.get(y[p] >> 4);
            rgb[p] = section == null ? 0 : color(section, ((y[p] & 15) << 8) | p, materials);
        }
        byte[] encoded = JSON.toJson(detail ? new DetailedTile(y, rgb, new String(materials)) : new Tile(y, rgb)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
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

    // HTTP worker only. Sample saved chunks on both sides of a seam, including missing neighbours.
    // Serialize cache misses to bound simultaneous region decoding and mesh allocation.
    synchronized byte[] blocks(String dimension, int x, int z) throws IOException {
        Source source = sources.get(dimension);
        if (source == null || Math.abs((long)x) > 1875000 || Math.abs((long)z) > 1875000) return null;
        Key key = new Key(dimension, x, z);
        Path[] regions = new Path[9];
        long[] stamps = new long[9];
        Map<Path,Long> checked = new HashMap<>();
        for (int n = 0; n < 9; n++) {
            int cx = x + n % 3 - 1, cz = z + n / 3 - 1;
            Path region = source.regions().resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
            Long stamp = checked.get(region);
            if (stamp == null) {
                stamp = Files.isRegularFile(region) ? Files.getLastModifiedTime(region).to(java.util.concurrent.TimeUnit.NANOSECONDS) : -1L;
                checked.put(region, stamp);
            }
            stamps[n] = stamp; regions[n] = region;
        }
        var old = meshes.get(key);
        if (old != null && Arrays.equals(stamps, old.stamps())) return old.data();
        var chunks = new ExposedTerrain.Decoded[9];
        for (int j = 0; j < 9; j++) {
            int n = (j + 4) % 9; // An unmapped centre needs no halo reads.
            int cx = x + n % 3 - 1, cz = z + n / 3 - 1;
            var neighbor = new Key(dimension, cx, cz);
            var cached = blockChunks.get(neighbor);
            if (cached == null || cached.stamp() != stamps[n]) {
                var tag = stamps[n] == -1 ? null : read(regions[n], cx, cz);
                cached = new ChunkEntry(stamps[n], ExposedTerrain.decode(tag, source.dimension().minY(),
                        source.dimension().height(), invisible::contains, openModels::contains));
                blockChunks.put(neighbor, cached);
            }
            chunks[n] = cached.chunk();
            if (n == 4 && chunks[n] == null) return null;
        }
        var tile = ExposedTerrain.build(chunks, source.dimension().minY(), this::blockColor);
        byte[] result = JSON.toJson(tile).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        meshes.put(key, new MeshEntry(stamps, result));
        return result;
    }

    static char material(String name) {
        if (name.endsWith("_leaves") || name.endsWith(":vine")) return 'l';
        if (name.endsWith("grass_block") || name.endsWith("_grass") || name.endsWith("fern") || name.endsWith(":moss_block")) return 'g';
        if (name.endsWith(":water") || name.endsWith(":bubble_column")) return 'w';
        if (name.endsWith(":sand") || name.endsWith("_sand") || name.endsWith("gravel")) return 's';
        if (name.endsWith("_log") || name.endsWith("_wood") || name.endsWith("_planks")) return 'b';
        return '.';
    }

    private int color(CompoundTag section, int index, char[] materials) {
        var states = section.getCompound("block_states");
        var palette = states.getList("palette", Tag.TAG_COMPOUND);
        if (palette.isEmpty()) return 0;
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(palette.size() - 1));
        int entry = palette.size() == 1 ? 0 : packed(states.getLongArray("data"), bits, index);
        if (entry >= palette.size()) return 0;
        String name = palette.getCompound(entry).getString("Name");
        if (materials != null) materials[index & 255] = material(name);
        return blockColor(name, section.getCompound("biomes"), index);
    }

    private int blockColor(String name, CompoundTag container, int index) {
        int tint = switch (name) {
            case "minecraft:water", "minecraft:bubble_column" -> 1;
            case "minecraft:grass_block", "minecraft:short_grass", "minecraft:tall_grass", "minecraft:fern",
                    "minecraft:large_fern", "minecraft:potted_fern", "minecraft:sugar_cane" -> 2;
            case "minecraft:oak_leaves", "minecraft:jungle_leaves", "minecraft:acacia_leaves",
                    "minecraft:dark_oak_leaves", "minecraft:mangrove_leaves", "minecraft:vine" -> 3;
            default -> 0;
        };
        if (tint != 0) {
            var names = container.getList("palette", Tag.TAG_STRING);
            if (!names.isEmpty()) {
                int biomeIndex = (index & 15) / 4 + 4 * (((index >> 4) & 15) / 4) + 16 * ((index >> 8) / 4);
                int id = names.size() == 1 ? 0 : packed(container.getLongArray("data"),
                        32 - Integer.numberOfLeadingZeros(names.size() - 1), biomeIndex);
                var biome = biomes.get(names.getString(id));
                if (biome != null) return tint == 1 ? biome.water() : tint == 2 ? biome.grass() : biome.foliage();
            }
        }
        return colors.getOrDefault(name, 0x747b65);
    }

    private static int mix(int a, int b, double weight) {
        int color = 0;
        for (int shift = 0; shift < 24; shift += 8) {
            int from = a >> shift & 255, to = b >> shift & 255;
            color |= (int) Math.round(from + (to - from) * weight) << shift;
        }
        return color;
    }

    List<Region> regions() throws IOException {
        var result = new ArrayList<Region>();
        for (var source : sources.values()) {
            if (!Files.isDirectory(source.regions())) continue;
            try (var paths = Files.newDirectoryStream(source.regions(), "r.*.*.mca")) {
                for (var path : paths) {
                    String[] parts = path.getFileName().toString().split("\\.");
                    if (parts.length != 4 || !parts[1].matches("-?[0-9]{1,6}") || !parts[2].matches("-?[0-9]{1,6}")) continue;
                    result.add(new Region(source.dimension().id(), path, Integer.parseInt(parts[1]), Integer.parseInt(parts[2])));
                }
            }
        }
        return result;
    }

    static List<Saved> saved(Region region) throws IOException {
        var result = new ArrayList<Saved>();
        try (var file = new RandomAccessFile(region.path().toFile(), "r")) {
            if (file.length() < 8192) return result;
            int[] addresses = new int[1024];
            for (int i = 0; i < addresses.length; i++) addresses[i] = file.readInt();
            for (int i = 0; i < addresses.length; i++) {
                long modified = Integer.toUnsignedLong(file.readInt()) * 1000;
                if ((addresses[i] >>> 8) < 2 || (addresses[i] & 255) == 0) continue;
                result.add(new Saved(new Key(region.dimension(), region.x() * 32 + (i & 31),
                        region.z() * 32 + (i >> 5)), modified));
            }
        }
        return result;
    }

    interface TileSource {
        byte[] read(int x, int z) throws IOException;
    }

    static byte[] overview(int x, int z, int lod, TileSource source) throws IOException {
        if (lod == 0) return source.read(x, z);
        int step = 1 << lod, side = 16 / step;
        int[] heights = new int[256], colors = new int[256], signatures = new int[256];
        boolean mapped = false;
        for (int dz = 0; dz < step; dz++) {
            for (int dx = 0; dx < step; dx++) {
                byte[] bytes = source.read(x * step + dx, z * step + dz);
                if (bytes == null) continue;
                mapped = true;
                var tile = JSON.fromJson(new String(bytes, java.nio.charset.StandardCharsets.UTF_8), Tile.class);
                for (int j = 0; j < side; j++) {
                    for (int i = 0; i < side; i++) {
                        int total = 0, red = 0, green = 0, blue = 0, samples = 0, signature = 1;
                        for (int v = 0; v < step; v++) {
                            for (int u = 0; u < step; u++) {
                                int p = (j * step + v) * 16 + i * step + u;
                                int color = tile.colors()[p];
                                signature = 31 * (31 * signature + color) + tile.heights()[p];
                                if (color == 0) continue;
                                total += tile.heights()[p];
                                red += color >> 16 & 255;
                                green += color >> 8 & 255;
                                blue += color & 255;
                                samples++;
                            }
                        }
                        if (samples == 0) continue;
                        int out = (dz * side + j) * 16 + dx * side + i;
                        heights[out] = Math.round((float) total / samples);
                        colors[out] = (red / samples << 16) | (green / samples << 8) | blue / samples;
                        signatures[out] = signature;
                    }
                }
            }
        }
        return mapped ? JSON.toJson(new Overview(heights, colors, signatures)).getBytes(java.nio.charset.StandardCharsets.UTF_8) : null;
    }

    static int packed(long[] data, int bits, int index) {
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
