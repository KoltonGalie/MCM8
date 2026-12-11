package dev.modreloader.server;

import dev.modreloader.ModReloader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Only the host supervisor can restart the JVM. All countdown state belongs to the server thread. */
final class ServerRestart {
    private static final ServerRestart INSTANCE = new ServerRestart();
    private boolean pending;
    private boolean warned;
    private long started;

    static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("restart").requires(source -> source.hasPermission(4))
                .executes(c -> INSTANCE.schedule(c.getSource()))
                .then(Commands.literal("cancel").executes(c -> INSTANCE.cancel(c.getSource()))));
    }

    private int schedule(CommandSourceStack source) {
        String file = System.getenv("MCM8_RESTART_REQUEST");
        if (file == null || file.isBlank() || !Path.of(file).isAbsolute()) {
            source.sendFailure(Component.literal("Set up the host restart supervisor before using /restart."));
            return 0;
        }
        if (!begin(System.nanoTime())) {
            source.sendFailure(Component.literal("A server restart is already scheduled. Use /restart cancel to cancel it."));
            return 0;
        }
        ModReloader.LOGGER.info("Server restart requested by {}", source.getTextName());
        announce(source.getServer(), "Server restarting in 60 seconds. You can reconnect after it comes back online.");
        return 1;
    }

    private int cancel(CommandSourceStack source) {
        if (!clear()) {
            source.sendFailure(Component.literal("There is no restart countdown to cancel."));
            return 0;
        }
        announce(source.getServer(), "Server restart canceled.");
        return 1;
    }

    boolean begin(long now) {
        if (pending) return false;
        pending = true;
        started = now;
        warned = false;
        return true;
    }

    boolean clear() {
        boolean wasPending = pending;
        pending = false;
        return wasPending;
    }

    enum Action { NONE, WARN, REQUEST }

    Action poll(long now) {
        if (!pending) return Action.NONE;
        long seconds = TimeUnit.NANOSECONDS.toSeconds(now - started);
        if (seconds >= 60) {
            clear();
            return Action.REQUEST;
        }
        if (seconds >= 50 && !warned) {
            warned = true;
            return Action.WARN;
        }
        return Action.NONE;
    }

    static void tick(ServerTickEvent.Post event) {
        switch (INSTANCE.poll(System.nanoTime())) {
            case NONE -> { }
            case WARN -> announce(event.getServer(), "Server restarting in 10 seconds.");
            case REQUEST -> {
                try {
                    Files.createFile(Path.of(System.getenv("MCM8_RESTART_REQUEST")));
                    ModReloader.LOGGER.info("Sent restart request to the host supervisor");
                } catch (IOException | SecurityException e) {
                    announce(event.getServer(), "Could not request a restart. Check the host restart supervisor.");
                    ModReloader.LOGGER.error("Could not create the restart request file", e);
                }
            }
        }
    }

    static void stopping() { INSTANCE.clear(); }

    private static void announce(MinecraftServer server, String text) {
        server.getPlayerList().broadcastSystemMessage(Component.literal(text), false);
    }
}
