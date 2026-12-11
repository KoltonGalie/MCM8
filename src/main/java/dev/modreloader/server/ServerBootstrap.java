package dev.modreloader.server;

import dev.modreloader.ModReloader;
import dev.modreloader.command.ReloaderCommands;
import dev.modreloader.hotadd.HotAddEngine;
import dev.modreloader.hotadd.MixinProbe;
import dev.modreloader.hotadd.PlatformHooks;
import dev.modreloader.watch.ModsFolderWatcher;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.minecraft.server.level.ServerPlayer;

import java.nio.file.Path;
import java.util.List;
import dev.modreloader.command.ServerCommands;

/**
 * Server-side wiring: console commands and the triggers the client obtains from
 * its tick loop. A dedicated server has no UI, so detections are reported to the
 * log and acted on through {@code /modreloader add}.
 */
public final class ServerBootstrap {
    private static boolean installed;
    private static boolean started;

    private ServerBootstrap() {
    }

    public static void install() {
        if (installed) {
            return;
        }
        installed = true;
        PlatformHooks.install(new ServerPlatformHooks());
        NeoForge.EVENT_BUS.addListener(ReloaderCommands::registerServer);
        NeoForge.EVENT_BUS.addListener(PackAdmin::register);
        NeoForge.EVENT_BUS.addListener(ServerRestart::register);
        NeoForge.EVENT_BUS.addListener(ServerRestart::tick);
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.server.ServerStoppingEvent.class, event -> ServerRestart.stopping());
        NeoForge.EVENT_BUS.addListener(ServerUploads::commands);
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> ServerUploads.start(event.getServer()));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.server.ServerStoppingEvent.class, event -> ServerUploads.stop());
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.ServerTickEvent.Post.class, event -> ServerUploads.tick());
        NeoForge.EVENT_BUS.addListener(MapCommands::register);
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> CameraRoster.prepareWorld(event.getServer()));
        NeoForge.EVENT_BUS.addListener(PlayerLoggedInEvent.class, event -> {
            if (event.getEntity() instanceof ServerPlayer player) CameraRoster.preparePlayer(player);
        });
        NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
                net.neoforged.neoforge.event.level.BlockEvent.BreakEvent.class, ServerBootstrap::mapEdit);
        NeoForge.EVENT_BUS.addListener(net.neoforged.bus.api.EventPriority.LOWEST,
                net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent.class, event -> {
                    if (event instanceof net.neoforged.neoforge.event.level.BlockEvent.EntityMultiPlaceEvent multi) {
                        var map = ServerWeb.map();
                        if (map != null) for (var block : multi.getReplacedBlockSnapshots())
                            map.edited(event.getLevel(), block.getPos());
                    } else mapEdit(event);
                });
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent.class,
                event -> {
                    var map = ServerWeb.map();
                    if (map != null) map.logout(event.getEntity().getUUID());
                });
        ServerCommands.install();
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> onServerStarted());
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, event -> ServerWeb.start(event.getServer()));
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.server.ServerStoppingEvent.class, event -> ServerWeb.stop());
        NeoForge.EVENT_BUS.addListener(net.neoforged.neoforge.event.tick.ServerTickEvent.Post.class,
                event -> ServerWeb.tick(event.getServer()));
        installDevEntry();
    }

    /**
     * Dev harnesses live in {@code src/dev} and are absent from release jars; they
     * are loaded by name so the main source set never depends on them. The
     * dedicated-server entry is separate from the client one because the client
     * list references client-only classes.
     */
    public static void signUpdated(net.minecraft.world.level.block.entity.SignBlockEntity sign) {
        var map = ServerWeb.map();
        if (map != null) map.edited(sign.getLevel(), sign.getBlockPos());
    }

    private static void mapEdit(net.neoforged.neoforge.event.level.BlockEvent event) {
        var map = ServerWeb.map();
        if (map != null) map.edited(event.getLevel(), event.getPos());
    }

    private static void installDevEntry() {
        try {
            Class.forName("dev.modreloader.dev.ServerDev")
                    .getMethod("install")
                    .invoke(null);
        } catch (ClassNotFoundException notShipped) {
            ModReloader.LOGGER.debug("[ModReloader] dev harnesses are not on the classpath");
        } catch (Throwable t) {
            ModReloader.LOGGER.error("[ModReloader] cannot install server dev harnesses", t);
        }
    }

    private static void onServerStarted() {
        if (started) {
            return;
        }
        started = true;
        ModReloader.startWatcher(ServerBootstrap::onCandidates);

        String autoAdd = System.getProperty("modreloader.autoAdd", "").trim();
        if (!autoAdd.isEmpty()) {
            HotAddEngine.Result result = HotAddEngine.add(Path.of(autoAdd));
            ModReloader.LOGGER.info("[ModReloader] autoAdd result: {}", result.message());
        }

        String probe = System.getProperty("modreloader.probe", "").trim();
        if (!probe.isEmpty()) {
            MixinProbe.probe(Path.of(probe)).forEach(ModReloader.LOGGER::info);
        }
    }

    private static void onCandidates(List<ModsFolderWatcher.Candidate> candidates) {
        for (ModsFolderWatcher.Candidate candidate : candidates) {
            ModReloader.LOGGER.info(
                    "[ModReloader] new mod detected on server: {} ({}); run /modreloader add {} "
                            + "in the console",
                    candidate.path().getFileName(), candidate.inspection().tier(), candidate.path());
        }
    }
}
