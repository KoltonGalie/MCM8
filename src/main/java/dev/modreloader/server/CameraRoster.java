package dev.modreloader.server;

import java.util.List;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;

public final class CameraRoster {
    public static final UUID ID = configured();
    private static UUID configured() {
        try { return UUID.fromString(System.getenv().getOrDefault("MCM8_CAMERA_UUID", "")); }
        catch (IllegalArgumentException ignored) { return null; }
    }
    static void prepareWorld(MinecraftServer server) {
        if (ID != null) {
            var rule = server.overworld().getGameRules().getRule(GameRules.RULE_SPECTATORSGENERATECHUNKS);
            if (rule.get()) rule.set(false, server);
        }
    }

    static void preparePlayer(ServerPlayer player) {
        if (player.getUUID().equals(ID) && !player.isSpectator()) {
            player.setGameMode(GameType.SPECTATOR);
        }
    }

    public static List<ServerPlayer> listed(List<ServerPlayer> players) {
        return ID == null ? players : players.stream().filter(p -> !ID.equals(p.getUUID())).toList();
    }
}
