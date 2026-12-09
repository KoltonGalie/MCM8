package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.catalog.ModCatalog;
import dev.modreloader.dev.TestWorld;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.nio.file.Path;

/** Installs a catalog project after joining the test world and exercises its live behavior. */
public final class WorldInstallCheck {
    private final String project;
    private final TestWorld world = new TestWorld(35);
    private int ticks;
    private int ticksAfterInstall;
    private boolean done;
    private boolean opened;
    private String deferredAction;
    private int initialMods;
    private String message;
    private String failure;
    private Path save;
    private IntegratedServer initialServer;
    private BlockPos shaftPosition;

    private WorldInstallCheck(String project) {
        this.project = project;
    }

    public static void start(String project) {
        var check = new WorldInstallCheck(project);
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> check.tick());
    }

    private void tick() {
        if (done) return;
        var mc = Minecraft.getInstance();
        try {
            if (++ticks > 4500) {
                finish("TIMEOUT");
            } else if (initialServer == null) {
                startInstall(mc);
            } else if (failure != null) {
                finish("BLOCKED " + failure);
            } else if (mc.screen instanceof InstallReviewScreen review) {
                if ("Restart Minecraft".equals(review.getTitle().getString())) {
                    review.onClose();
                    finish("STAGED " + message);
                } else if (deferredAction == null) {
                    deferredAction = review.children().stream().filter(net.minecraft.client.gui.components.Button.class::isInstance)
                            .map(net.minecraft.client.gui.components.Button.class::cast)
                            .findFirst().orElseThrow().getMessage().getString();
                    press(review, "Later");
                    if (initialServer != mc.getSingleplayerServer() || !CatalogInstall.hasReady()) {
                        finish("FAILED: Later did not preserve the running world and pending changes");
                    }
                } else {
                    press(review, deferredAction);
                }
            } else if (deferredAction != null && CatalogInstall.hasReady() && !CatalogInstall.isBusy()) {
                if (mc.screen instanceof CatalogScreen dashboard) {
                    press(dashboard, deferredAction);
                } else if (mc.screen == null) {
                    KeyMapping.click(com.mojang.blaze3d.platform.InputConstants.getKey("key.keyboard.h"));
                }
            } else if (CatalogInstall.hasPendingRestart()) {
                finish("STAGED " + message);
            } else if (deferredAction != null && !CatalogInstall.hasReady() && !CatalogInstall.isBusy()
                    && !CatalogInstall.hasPendingRestart() && mc.player != null && mc.level != null && mc.getOverlay() == null
                    && !ClientResourcePacks.reloadInProgress() && ++ticksAfterInstall >= 80) {
                if (net.neoforged.fml.ModList.get().getMods().size() <= initialMods) {
                    finish("FAILED: the staged mod did not become active");
                    return;
                }
                if (!save.equals(worldPath(mc.getSingleplayerServer()))) {
                    finish("FAILED: activated outside the original save");
                    return;
                }
                if (mc.screen instanceof CatalogScreen dashboard) dashboard.onClose();
                switch (project) {
                    case "create" -> testCreate(mc.getSingleplayerServer(), mc.player.blockPosition());
                    case "xaeros-world-map" -> testWorldMap(mc);
                    case "xaeros-minimap" -> testMinimap(mc);
                    case "essential" -> checkHosting(mc);
                    default -> finish("LOADED " + project);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            ModReloader.LOGGER.error("[WorldInstallCheck] Gameplay check failed", error);
            finish("FAILED " + error);
        }
    }

    private void startInstall(Minecraft mc) {
        if (ticks < 80) return;
        if (mc.options.getSoundSourceVolume(SoundSource.MASTER) != 0f
                || mc.options.getSoundSourceVolume(SoundSource.MUSIC) != 0f) {
            finish("FAILED: test audio must be muted");
            return;
        }
        var state = world.tick(mc);
        if (state.error() != null) {
            finish("FAILED " + state.error());
            return;
        }
        if (!state.ready()) return;

        initialMods = net.neoforged.fml.ModList.get().getMods().size();
        initialServer = mc.getSingleplayerServer();
        save = worldPath(initialServer);
        ModReloader.LOGGER.info("MCM8_WORLD begin {} pid={} dimension={} master=0 music=0", project,
                ProcessHandle.current().pid(), mc.level.dimension().location());
        var catalog = CatalogQueries.catalog(ModCatalog.Provider.MODRINTH);
        if (!CatalogInstall.start(catalog, project, false, text -> {
            message = text.getString();
            ModReloader.LOGGER.info("MCM8_WORLD catalog {}", message);
            if (message.startsWith("Installed and activated") && (mc.player == null || mc.getSingleplayerServer() == null
                    || !save.equals(worldPath(mc.getSingleplayerServer())))) {
                failure = "Catalog reported success before returning to the original save";
            }
        }, text -> failure = text.getString())) {
            failure = "Catalog busy";
        }
    }

    private static void press(net.minecraft.client.gui.screens.Screen screen, String label) {
        screen.children().stream().filter(net.minecraft.client.gui.components.Button.class::isInstance)
                .map(net.minecraft.client.gui.components.Button.class::cast)
                .filter(button -> button.active && label.equals(button.getMessage().getString()))
                .findFirst().orElseThrow().onPress();
    }

    private static Path worldPath(IntegratedServer server) {
        return server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
    }

    private void testCreate(IntegratedServer server, BlockPos player) {
        if (shaftPosition == null) {
            var motorPosition = player.offset(0, 2, 3);
            shaftPosition = motorPosition.east();
            server.submit(() -> {
                var level = server.overworld();
                var motor = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("create:creative_motor"));
                var shaft = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("create:shaft"));
                level.setBlockAndUpdate(motorPosition, motor.defaultBlockState().setValue(BlockStateProperties.FACING, Direction.EAST));
                level.setBlockAndUpdate(shaftPosition, shaft.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.X));
            }).join();
            return;
        }
        if (ticksAfterInstall < 140) return;
        float speed = server.submit(() -> {
            var shaft = server.overworld().getBlockEntity(shaftPosition);
            if (shaft == null) return 0f;
            try {
                return (Float) shaft.getClass().getMethod("getSpeed").invoke(shaft);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException(failure);
            }
        }).join();
        finish((Float.isFinite(speed) && speed != 0 ? "PLAYABLE" : "FAILED") + " Create shaft speed=" + speed);
    }

    private void testWorldMap(Minecraft mc) throws ReflectiveOperationException {
        var session = Class.forName("xaero.map.WorldMapSession").getMethod("getCurrentSession").invoke(null);
        if (session == null) {
            finish("FAILED: map session is missing");
            return;
        }
        var processor = session.getClass().getMethod("getMapProcessor").invoke(session);
        if (!Boolean.TRUE.equals(processor.getClass().getMethod("isMapWorldUsable").invoke(processor))) {
            if (ticksAfterInstall > 420) finish("FAILED: terrain processor did not become ready");
            return;
        }
        if (!opened && mc.screen == null) {
            var key = Class.forName("xaero.map.controls.ControlsRegister").getField("keyOpenMap").get(null);
            var controls = session.getClass().getMethod("getControlsHandler").invoke(session);
            controls.getClass().getMethod("keyDown", KeyMapping.class, boolean.class, boolean.class)
                    .invoke(controls, key, false, false);
            opened = true;
            ticksAfterInstall = 80;
            return;
        }
        if (ticksAfterInstall >= 140) {
            finish(opened && mc.screen != null && mc.screen.getClass().getName().equals("xaero.map.gui.GuiMap")
                    ? "PLAYABLE map screen and terrain processor active" : "FAILED: world map did not stay open");
        }
    }

    private void testMinimap(Minecraft mc) throws ReflectiveOperationException {
        var type = Class.forName("xaero.common.XaeroMinimapSession");
        var session = type.getMethod("getCurrentSession").invoke(null);
        if (session == null) {
            finish("FAILED: minimap session is missing");
            return;
        }
        var processor = type.getMethod("getMinimapProcessor").invoke(session);
        var dimension = processor.getClass().getMethod("getLastMapDimension").invoke(processor);
        if (mc.level.dimension().equals(dimension)) {
            finish("PLAYABLE minimap tracked " + mc.level.dimension().location());
        } else if (ticksAfterInstall > 400) {
            finish("FAILED: minimap did not track the player's dimension");
        }
    }

    private void checkHosting(Minecraft mc) {
        if (!opened) {
            opened = true;
            EssentialSession.openHostingDialog(mc);
        } else if (EssentialSession.isHosting()) {
            finish("HOSTING: guest arrival requires a separate authenticated client");
        } else if (ticksAfterInstall > 400) {
            finish("HOST_UNVERIFIED: Essential did not report an active host");
        }
    }

    private void finish(String result) {
        done = true;
        ModReloader.LOGGER.info("MCM8_WORLD result {} worldReopened={}", result,
                initialServer != null && initialServer != Minecraft.getInstance().getSingleplayerServer());
        Minecraft.getInstance().stop();
    }
}
