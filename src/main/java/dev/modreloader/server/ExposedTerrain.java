package dev.modreloader.server;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;
import java.util.function.Predicate;

/** Read-only cut of saved block states. Coordinates in a slice include an eight-block border. */
final class ExposedTerrain {
    static final int TOP = 1, EAST = 2, SOUTH = 4;
    private static final int BORDER = 8, WIDTH = 16 + 2 * BORDER, AREA = WIDTH * WIDTH;
    private static final int MAX_FACE_INTS = 4 * 32768;

    record Decoded(int[] heights, Map<Integer, Section> sections, Map<Integer,MapSign> signs) {}

    static final class Section {
        final String[] names;
        final String[] stateKeys;
        final boolean[] air, openModel;
        final byte[] modelHeights;
        final int bits;
        final long[] data;
        final byte[] sky;
        final CompoundTag biomes;

        Section(CompoundTag tag, Predicate<String> invisible, Predicate<String> open) {
            var states = tag.getCompound("block_states");
            var palette = states.getList("palette", Tag.TAG_COMPOUND);
            names = new String[palette.size()];
            stateKeys = new String[names.length];
            air = new boolean[names.length];
            openModel = new boolean[names.length];
            modelHeights = new byte[names.length];
            Arrays.fill(modelHeights, (byte) 16);
            for (int i = 0; i < names.length; i++) {
                names[i] = palette.getCompound(i).getString("Name");
                var props = palette.getCompound(i).getCompound("Properties");
                stateKeys[i] = props.isEmpty() ? names[i] : names[i] + props.getAllKeys().stream().sorted()
                        .map(key -> key + "=" + props.getString(key)).collect(Collectors.joining(",", "[", "]"));
                if (names[i].equals("minecraft:snow")) {
                    String layers = props.getString("layers");
                    if (layers.length() == 1 && layers.charAt(0) >= '1' && layers.charAt(0) <= '8')
                        modelHeights[i] = (byte) (2 * (layers.charAt(0) - '0'));
                }
                air[i] = invisible.test(names[i]);
                openModel[i] = open.test(names[i]);
            }
            bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(names.length - 1));
            data = states.getLongArray("data");
            sky = tag.getByteArray("SkyLight");
            biomes = tag.getCompound("biomes");
        }

        int state(int index) {
            return names.length <= 1 ? 0 : WorldTiles.packed(data, bits, index);
        }

        boolean sunlit(int index) {
            return sky.length == 2048 && ((sky[index >> 1] >> (4 * (index & 1))) & 15) != 0;
        }
    }

    static Decoded decode(CompoundTag chunk, int minY, int height, Predicate<String> invisible, Predicate<String> open) {
        if (chunk == null) return null;
        var maps = chunk.getCompound("Heightmaps");
        long[] data = maps.getLongArray("WORLD_SURFACE");
        if (data.length == 0) data = maps.getLongArray("WORLD_SURFACE_WG");
        int bits = 32 - Integer.numberOfLeadingZeros(height);
        if (bits < 1 || bits > 16 || data.length * (64 / bits) < 256) return null;
        int[] heights = new int[256];
        for (int i = 0; i < 256; i++) {
            int value = WorldTiles.packed(data, bits, i);
            if (value > height) return null;
            heights[i] = minY + value - 1;
        }
        Map<Integer,Section> sections = new HashMap<>();
        var tags = chunk.getList("sections", Tag.TAG_COMPOUND);
        for (int i = 0; i < tags.size(); i++) {
            var tag = tags.getCompound(i);
            sections.put((int) tag.getByte("Y"), new Section(tag, invisible, open));
        }
        return new Decoded(heights, sections, MapSign.read(chunk));
    }

    @FunctionalInterface interface Color {
        int get(String name, CompoundTag biomes, int index);
    }

    record Tile(int[] heights, int[] colors, String materials, int[] faces, String[] palette, int[] faceStates, int[] backFaces, Map<Integer,MapSign> signs) {}

    // Each visible voxel has four integers: column, saved Y, exposed directions + material, RGB.
    // The client draws in column depth order and from bottom to top inside each column.
    static Tile build(Decoded[] chunks, int minY, Color color) {
        Decoded center = chunks[4];
        if (center == null) return null;
        var columns = new Decoded[AREA];
        int[] indices = new int[AREA], skyline = new int[AREA];
        int highest = minY - 1;
        for (int z = 0; z < WIDTH; z++) for (int x = 0; x < WIDTH; x++) {
            int pos = z * WIDTH + x, bx = x - BORDER, bz = z - BORDER;
            var chunk = chunks[(1 + (bz >> 4)) * 3 + 1 + (bx >> 4)];
            columns[pos] = chunk;
            indices[pos] = ((bz & 15) << 4) + (bx & 15);
            if (chunk != null) {
                skyline[pos] = chunk.heights[indices[pos]];
                highest = Math.max(highest, skyline[pos]);
            }
        }
        int[] renderedHeights = new int[256], colors = new int[256];
        Arrays.fill(renderedHeights, minY - 1);
        boolean[] clearSky = new boolean[AREA];
        Arrays.fill(clearSky, true);
        char[] materials = new char[256];
        Arrays.fill(materials, '.');
        int[] faces = new int[2048];
        int[] faceStates = new int[faces.length / 4];
        int[] backFaces = new int[faceStates.length];
        var palette = new LinkedHashMap<String,Integer>();
        var signs = new HashMap<Integer,MapSign>();
        int used = 0;
        boolean overflow = false;
        var above = new byte[AREA];
        var layer = new byte[AREA];
        var modelHeights = new byte[AREA];
        for (int i = 0; i < AREA; i++) if (columns[i] != null) above[i] = 2;
        int[] queue = new int[AREA], states = new int[AREA];
        var sections = new Section[AREA];
        for (int y = highest; y >= minY; y--) {
            if (y == highest || (y & 15) == 15) {
                for (int i = 0; i < AREA; i++)
                    sections[i] = columns[i] == null ? null : columns[i].sections.get(y >> 4);
            }
            int end = 0, row = (y & 15) << 8;
            for (int i = 0; i < AREA; i++) {
                layer[i] = 0; // Unknown neighbours and solids both occlude a face.
                states[i] = -1;
                modelHeights[i] = 16;
                if (columns[i] == null) continue;
                Section section = sections[i];
                int index = row + indices[i];
                if (y <= skyline[i] && section != null && section.names.length > 0) {
                    int state = section.state(index);
                    if (state >= section.names.length) { states[i] = -1; clearSky[i] = false; continue; }
                    if (!section.air[state]) {
                        states[i] = state;
                        modelHeights[i] = section.modelHeights[state];
                        if (!section.openModel[state]) { clearSky[i] = false; continue; }
                    }
                }
                // Air and open models transmit exterior visibility. Sealed unlit interiors stay hidden.
                if (clearSky[i] || (section != null && section.sunlit(index))) {
                    layer[i] = 2;
                    queue[end++] = i;
                } else layer[i] = 1;
            }
            // Spread across air at this elevation, including beneath a canopy, overhang or deck.
            for (int cursor = 0; cursor < end; cursor++) {
                int p = queue[cursor], x = p % WIDTH;
                if (x > 0) end = visit(layer, queue, end, p - 1);
                if (x + 1 < WIDTH) end = visit(layer, queue, end, p + 1);
                if (p >= WIDTH) end = visit(layer, queue, end, p - WIDTH);
                if (p + WIDTH < AREA) end = visit(layer, queue, end, p + WIDTH);
            }
            for (int p = 0; p < 256; p++) {
                int i = (BORDER + (p >> 4)) * WIDTH + BORDER + (p & 15);
                Section section = sections[i];
                if (states[i] < 0) continue;
                int height = modelHeights[i];
                int mask = (above[i] == 2 ? TOP : 0)
                        | (visibleSide(layer, above, modelHeights, height, i + 1) ? EAST : 0)
                        | (visibleSide(layer, above, modelHeights, height, i + WIDTH) ? SOUTH : 0);
                if (section.openModel[states[i]] && layer[i] == 2) mask |= TOP;
                int back = (visibleSide(layer, above, modelHeights, height, i - 1) ? 1 : 0)
                        | (visibleSide(layer, above, modelHeights, height, i - WIDTH) ? 2 : 0);
                if (mask == 0 && back == 0) continue;
                String name = section.names[states[i]];
                int rgb = color.get(name, section.biomes, row + p);
                if (rgb == 0) rgb = 0xaab6b9; // Transparent blocks with no map colour still have geometry.
                char material = WorldTiles.material(name);
                if (colors[p] == 0) { renderedHeights[p] = y; colors[p] = rgb; materials[p] = material; }
                if (overflow) continue;
                if (used == MAX_FACE_INTS) { overflow = true; continue; }
                if (used == faces.length) {
                    faces = Arrays.copyOf(faces, faces.length * 2);
                    faceStates = Arrays.copyOf(faceStates, faceStates.length * 2);
                    backFaces = Arrays.copyOf(backFaces, faceStates.length);
                }
                if (name.endsWith("_sign")) {
                    int key=y*256+p;
                    var sign=center.signs().get(key);
                    if(sign!=null) signs.put(key,sign);
                }
                backFaces[used / 4] = back;
                faceStates[used / 4] = palette.computeIfAbsent(section.stateKeys[states[i]], key -> palette.size());
                faces[used++] = p;
                faces[used++] = y;
                faces[used++] = (material << 3) | mask;
                faces[used++] = rgb;
            }
            byte[] swap = above; above = layer; layer = swap;
        }
        return new Tile(renderedHeights, colors, new String(materials),
                overflow ? null : Arrays.copyOf(faces, used), overflow ? null : palette.keySet().toArray(String[]::new),
                overflow ? null : Arrays.copyOf(faceStates, used / 4), overflow ? null : Arrays.copyOf(backFaces, used / 4),overflow ? Map.of() : signs);
    }

    private static boolean visibleSide(byte[] layer, byte[] above, byte[] heights, int height, int neighbor) {
        // A lower snow layer leaves exterior space in the top of its block cell.
        return layer[neighbor] == 2 || (heights[neighbor] < height && above[neighbor] == 2);
    }

    private static int visit(byte[] layer, int[] queue, int end, int p) {
        if (layer[p] == 1) { layer[p] = 2; queue[end++] = p; }
        return end;
    }

    private ExposedTerrain() {}
}
