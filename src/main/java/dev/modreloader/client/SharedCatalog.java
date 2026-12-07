package dev.modreloader.client;

import dev.modreloader.catalog.CatalogSync;
import dev.modreloader.catalog.ModCatalog;
import dev.modreloader.launch.Relauncher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class SharedCatalog {
    private static CatalogSync.Offer pending;
    private static ClientPacketListener source;
    private static ClientPacketListener stagedConnection;
    private static UUID approvedPlan;
    private static boolean approvedRestart;
    private static boolean prompted;
    private static MinecraftServer hostWorld;
    private static MinecraftServer stagedHost;
    private static CatalogSync.Offer hostedOffer;
    private static boolean preparingOffer;
    private static boolean pollingHost;
    private static long nextPoll;
    private static long hostRestartAt;
    private static long guestRestartAt;

    private SharedCatalog() {}

    static void receive(CatalogSync.Offer offer, Connection transport) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!matches(minecraft, transport) || minecraft.getSingleplayerServer() != null) return;
        pending = offer;
        source = minecraft.getConnection();
        prompted = false;
        tell("The host offered " + offer.files().size() + " pinned mod file(s) from "
                + offer.provider().name().toLowerCase(Locale.ROOT) + ". Project "
                + offer.files().getLast().project() + ".");
        minecraft.gui.getChat().addMessage(Component.literal("[Review command to stage matching files]").withStyle(style ->
                style.withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND,
                        "/modreloader sync accept " + offer.id()))));
    }

    static boolean hasOffer() {
        return pending != null && source == Minecraft.getInstance().getConnection();
    }

    static String localProgress() {
        if (hasOffer()) return "Offer ready to review";
        if (hostRestartAt != 0) return "Restart scheduled";
        if (stagedHost != null && stagedHost == Minecraft.getInstance().getSingleplayerServer()) {
            return hostWorld == null ? "Files staged" : "Waiting for players";
        }
        if (guestRestartAt != 0) return "Restart scheduled";
        if (stagedConnection != null && stagedConnection == Minecraft.getInstance().getConnection()) {
            return approvedRestart ? "Ready to restart" : "Files staged";
        }
        return "";
    }

    static void review(Screen parent) {
        if (!hasOffer()) return;
        Minecraft minecraft = Minecraft.getInstance();
        UUID plan = pending.id();
        prompted = true;
        Component details = Component.literal("Install " + pending.files().size() + " matching file(s) from "
                + pending.provider().name().toLowerCase(Locale.ROOT) + " for project "
                + pending.files().getLast().project() + "? You can stage the files and keep playing.");
        minecraft.setScreen(new ConfirmScreen(accept -> {
            minecraft.setScreen(parent);
            if (hasOffer() && plan.equals(pending.id())) respond(plan.toString(), accept);
        }, Component.literal("Install host’s mods"), details) {
            @Override
            protected void addButtons(int y) {
                int size = Math.min(112, (width - 26) / 3);
                int x = (width - 3 * size - 8) / 2;
                addChoice(x, y, size, "Install and restart", true, true);
                addChoice(x + size + 4, y, size, "Restart later", true, false);
                addChoice(x + 2 * (size + 4), y, size, "Decline", false, false);
            }

            private void addChoice(int x, int y, int size, String label, boolean accept, boolean autoRestart) {
                addExitButton(Button.builder(Component.literal(label), button -> {
                    minecraft.setScreen(parent);
                    if (hasOffer() && plan.equals(pending.id())) respond(plan.toString(), accept, autoRestart);
                }).bounds(x, y, size, 20).build());
            }
        });
    }

    static boolean respond(String id, boolean accept) {
        return respond(id, accept, accept);
    }

    static boolean respond(String id, boolean accept, boolean autoRestart) {
        Minecraft minecraft = Minecraft.getInstance();
        if (pending == null || source != minecraft.getConnection() || !pending.id().toString().equals(id)) {
            tell("No matching plan from your current host.");
            return false;
        }
        CatalogSync.Offer offer = pending;
        ClientPacketListener connection = source;
        if (accept && !CatalogInstall.startPinned(CatalogQueries.catalog(offer.provider()), offer.files(), message -> {
            stagedConnection = connection;
            approvedPlan = offer.id();
            approvedRestart = false;
            minecraft.gui.getChat().addMessage(message);
            if (!autoRestart) {
                tell("Restart deferred. The host can see that your files are staged.");
                acknowledge(connection, offer, true, false);
                return;
            }
            Thread.startVirtualThread(() -> {
                boolean canRestart = Relauncher.canRelaunch();
                minecraft.execute(() -> {
                    if (connection != minecraft.getConnection() || !offer.id().equals(approvedPlan)) return;
                    approvedRestart = canRestart;
                    if (!canRestart) tell("Your launcher will need a manual restart.");
                    acknowledge(connection, offer, true, canRestart);
                });
            });
        }, message -> {
            minecraft.gui.getChat().addMessage(message);
            acknowledge(connection, offer, false, false);
        })) {
            tell("An install is already running.");
            return false;
        }
        if (!accept) acknowledge(connection, offer, false, false);
        pending = null;
        source = null;
        if (accept) tell("Verifying and staging the host's exact files for your next launch.");
        return true;
    }

    static boolean share(ModCatalog.Provider provider, String project) {
        return share(provider, project, Minecraft.getInstance().gui.getChat()::addMessage);
    }

    static boolean share(ModCatalog.Provider provider, String project, Consumer<Component> report) {
        return share(provider, project, true, report);
    }

    static boolean share(ModCatalog.Provider provider, String project, boolean autoRestart, Consumer<Component> report) {
        Minecraft minecraft = Minecraft.getInstance();
        var server = minecraft.getSingleplayerServer();
        if (server == null || minecraft.player == null || !server.isSingleplayerOwner(minecraft.player.getGameProfile())) {
            report.accept(Component.literal("Only the host can share a catalog plan from an integrated world."));
            return false;
        }
        if (hostRestartAt != 0) {
            report.accept(Component.literal("A shared restart is already scheduled."));
            return false;
        }
        if (preparingOffer) {
            report.accept(Component.literal("A shared installation is already being prepared."));
            return false;
        }
        preparingOffer = true;
        Thread.startVirtualThread(() -> {
            try {
                ModCatalog catalog = CatalogQueries.catalog(provider);
                var pins = catalog.resolve(project).stream()
                        .map(file -> new ModCatalog.Pin(file.project(), file.version(), file.hash())).toList();
                var offer = new CatalogSync.Offer(UUID.randomUUID(), provider, pins);
                boolean canRestart = autoRestart && Relauncher.canRelaunch();
                minecraft.execute(() -> {
                    if (minecraft.getSingleplayerServer() != server) {
                        preparingOffer = false;
                        report.accept(Component.literal("The hosted world changed during catalog lookup."));
                        return;
                    }
                    if (stagedHost == server && (hostedOffer.provider() != offer.provider()
                            || !hostedOffer.files().equals(offer.files()))) {
                        preparingOffer = false;
                        report.accept(Component.literal("Finish the current shared installation before offering another mod."));
                        return;
                    }
                    if (!CatalogInstall.startPinned(catalog, pins, message -> {
                        preparingOffer = false;
                        stagedHost = server;
                        hostedOffer = offer;
                        server.execute(() -> CatalogSync.offer(server, offer, server.getPlayerList().getPlayers()));
                        hostWorld = canRestart ? server : null;
                        pollingHost = false;
                        report.accept(Component.literal(canRestart
                                ? "Waiting for players. Restart begins when everyone is ready."
                                : autoRestart ? "Plan sent. Your launcher will need a manual restart."
                                : "Plan sent. Players can stage the files while you keep playing."));
                    }, message -> {
                        preparingOffer = false;
                        report.accept(message);
                    })) {
                        preparingOffer = false;
                        report.accept(Component.literal("An install is already running."));
                    }
                });
            } catch (IOException | InterruptedException | RuntimeException | LinkageError e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                minecraft.execute(() -> {
                    preparingOffer = false;
                    report.accept(Component.literal("Could not prepare catalog plan. " + e.getMessage()));
                });
            }
        });
        return true;
    }

    static void commit(CatalogSync.Commit commit, Connection transport) {
        Minecraft minecraft = Minecraft.getInstance();
        if (approvedRestart && commit.id().equals(approvedPlan) && matches(minecraft, transport)
                && stagedConnection == minecraft.getConnection() && guestRestartAt == 0) {
            approvedRestart = false;
            guestRestartAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            tell("Everyone is ready. Minecraft is restarting in two seconds.");
        }
    }

    private static boolean matches(Minecraft minecraft, Connection transport) {
        return minecraft.getConnection() != null && minecraft.getConnection().getConnection() == transport;
    }

    static void tick(Minecraft minecraft) {
        if (stagedHost != null && stagedHost != minecraft.getSingleplayerServer()) {
            CatalogSync.clear(stagedHost);
            stagedHost = null;
            hostedOffer = null;
        }
        if (pending != null && source != minecraft.getConnection()) {
            pending = null;
            source = null;
        }
        if (!prompted && hasOffer() && (minecraft.screen == null || minecraft.screen instanceof PauseScreen)) {
            review(minecraft.screen);
        }
        long now = System.nanoTime();
        if (guestRestartAt != 0 && now >= guestRestartAt) {
            guestRestartAt = 0;
            if (minecraft.getConnection() == null || minecraft.getConnection() == stagedConnection) {
                restartClient(minecraft, null);
            }
        }
        if (guestRestartAt == 0 && stagedConnection != minecraft.getConnection()) {
            stagedConnection = null;
            approvedRestart = false;
            approvedPlan = null;
        }
        MinecraftServer server = hostWorld;
        if (server == null || minecraft.getSingleplayerServer() != server) {
            hostWorld = null;
            hostRestartAt = 0;
            return;
        }
        if (hostRestartAt != 0) {
            if (now >= hostRestartAt) {
                hostWorld = null;
                hostRestartAt = 0;
                if (CatalogSync.readyToRestart(server, server.getPlayerList().getPlayers())) {
                    restartClient(minecraft, server);
                } else {
                    tell("A player joined during restart preparation. Share the installation again before restarting.");
                }
            }
        } else if (now >= nextPoll && !pollingHost) {
            pollingHost = true;
            nextPoll = now + TimeUnit.SECONDS.toNanos(1);
            server.execute(() -> {
                boolean start = CatalogSync.advance(server, server.getPlayerList().getPlayers());
                minecraft.execute(() -> {
                    pollingHost = false;
                    if (start && hostWorld == server && minecraft.getSingleplayerServer() == server) {
                        hostRestartAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                        tell("Everyone is ready. Saving the world and restarting Minecraft in five seconds.");
                    }
                });
            });
        }
    }

    static boolean restart() {
        Minecraft minecraft = Minecraft.getInstance();
        var server = minecraft.getSingleplayerServer();
        try {
            if (server != null) {
                if (hostRestartAt != 0) {
                    tell("A shared restart is already scheduled.");
                    return false;
                }
                if (!CatalogSync.readyToRestart(server, server.getPlayerList().getPlayers())) {
                    tell("Wait until all connected players have staged the current plan.");
                    return false;
                }
                hostWorld = server;
                hostRestartAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                server.execute(() -> CatalogSync.commitStaged(server, server.getPlayerList().getPlayers()));
                tell("Restarting in five seconds. Players who deferred can restart when ready.");
                return true;
            } else {
                if (stagedConnection == null || stagedConnection != minecraft.getConnection()) {
                    tell("No matching staged plan from your current host.");
                    return false;
                }
                guestRestartAt = 0;
            }
            return restartClient(minecraft, server);
        } catch (RuntimeException e) {
            tell("Could not prepare the restart. " + e.getMessage());
            return false;
        }
    }

    private static boolean restartClient(Minecraft minecraft, MinecraftServer server) {
        try {
            String world = server == null ? "" : server.getWorldPath(LevelResource.ROOT).toRealPath()
                    .getFileName().toString();
            CatalogInstall.restartNow(minecraft, world, server != null && EssentialSession.isHosting(),
                    minecraft.gui.getChat()::addMessage, minecraft.gui.getChat()::addMessage);
            return true;
        } catch (IOException e) {
            tell("Could not prepare the restart. " + e.getMessage());
            return false;
        }
    }

    private static void acknowledge(ClientPacketListener connection, CatalogSync.Offer offer,
                                    boolean ready, boolean canRestart) {
        if (connection == Minecraft.getInstance().getConnection() && connection.hasChannel(CatalogSync.Ack.TYPE)) {
            connection.send(new CatalogSync.Ack(offer.id(), ready, canRestart));
        }
    }

    private static void tell(String message) {
        Component text = Component.literal(message);
        ModActivity.add("Players", text, false);
        Minecraft.getInstance().gui.getChat().addMessage(text);
    }
}
