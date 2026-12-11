package dev.modreloader.server;

import java.util.List;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;

public final class CameraRoster {
    public static final UUID ID = configured();
    private static UUID configured() {
        try { return UUID.fromString(System.getenv().getOrDefault("MCM8_CAMERA_UUID", "")); }
        catch (IllegalArgumentException ignored) { return null; }
    }
    public static List<ServerPlayer> listed(List<ServerPlayer> players) {
        return ID == null ? players : players.stream().filter(p -> !ID.equals(p.getUUID())).toList();
    }
}
