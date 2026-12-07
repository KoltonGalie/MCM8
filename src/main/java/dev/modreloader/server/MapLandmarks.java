package dev.modreloader.server;

import com.google.gson.Gson;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.UnaryOperator;

final class MapLandmarks {
    record Pin(String id, String dimension, double x, double z, String icon, String name, String description) {}
    record State(List<Pin> pins, Set<UUID> visible) {}
    private static final Set<String> ICONS = Set.of("base", "portal", "town", "landmark");
    private static final Gson JSON = new Gson();
    private final Path file;
    private final MapHistory history;
    private volatile State state = new State(List.of(), Set.of());
    private volatile Pin spawn;
    private final Map<UUID, Object> pending = new java.util.concurrent.ConcurrentHashMap<>();

    MapLandmarks(Path file, MapHistory history) throws IOException {
        this.file = file;
        this.history = history;
        if (Files.isRegularFile(file)) {
            try (Reader input = Files.newBufferedReader(file)) {
                var loaded = JSON.fromJson(input, State.class);
                if (loaded != null) state = new State(List.copyOf(loaded.pins()), Set.copyOf(loaded.visible()));
            }
        }
    }

    void spawn(BlockPos position) {
        if (spawn != null && spawn.x() == position.getX() && spawn.z() == position.getZ()) return;
        spawn = new Pin("spawn", "minecraft:overworld", position.getX(), position.getZ(), "spawn", "World spawn", "");
    }

    List<Pin> pins() {
        var result = new ArrayList<>(state.pins());
        var currentSpawn = spawn;
        if (currentSpawn != null) result.addFirst(currentSpawn);
        return result;
    }

    boolean visible(UUID id) { return !pending.containsKey(id) && state.visible().contains(id); }

    Object pendingVisibility(UUID id) {
        var token = new Object();
        pending.put(id, token);
        return token;
    }

    synchronized void visibility(UUID id, boolean visible, Object token) throws IOException {
        var ids = new HashSet<>(state.visible());
        if (visible) ids.add(id); else ids.remove(id);
        save(new State(state.pins(), Set.copyOf(ids)));
        pending.remove(id, token);
    }

    synchronized void add(Pin pin) throws IOException {
        if (state.pins().size() >= 4096) throw new IOException("Landmark limit reached.");
        if (state.pins().stream().anyMatch(existing -> existing.id().equals(pin.id())))
            throw new IOException("That landmark ID already exists.");
        validate(pin);
        var pins = new ArrayList<>(state.pins());
        pins.add(pin);
        save(new State(List.copyOf(pins), state.visible()));
        if (history != null) history.landmark(new MapHistory.LandmarkEvent("added", null, pin));
    }

    synchronized void edit(String id, UnaryOperator<Pin> change) throws IOException {
        var pins = new ArrayList<>(state.pins());
        for (int i = 0; i < pins.size(); i++) {
            Pin before = pins.get(i);
            if (!before.id().equals(id)) continue;
            Pin after = change.apply(before);
            if (before.equals(after)) return;
            if (after == null) pins.remove(i);
            else {
                validate(after);
                pins.set(i, after);
            }
            save(new State(List.copyOf(pins), state.visible()));
            if (history != null) history.landmark(new MapHistory.LandmarkEvent(after == null ? "removed" : "edited", before, after));
            return;
        }
        throw new IOException("No landmark has that ID.");
    }

    private static void validate(Pin pin) throws IOException {
        if (!pin.id().matches("[a-z0-9_-]{1,32}") || pin.id().equals("spawn") || !ICONS.contains(pin.icon())
                || pin.name().isBlank() || pin.name().length() > 64 || pin.description().length() > 240
                || !Double.isFinite(pin.x()) || !Double.isFinite(pin.z()) || Math.abs(pin.x()) > 30000000
                || Math.abs(pin.z()) > 30000000) throw new IOException("Invalid landmark. Check its ID, icon, coordinates and text lengths.");
    }

    private void save(State updated) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".landmarks-", ".tmp");
        try {
            Files.writeString(tmp, JSON.toJson(updated), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            state = updated;
        } finally { Files.deleteIfExists(tmp); }
    }
}
