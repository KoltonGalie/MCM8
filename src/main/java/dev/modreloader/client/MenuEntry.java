package dev.modreloader.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.modreloader.ModReloader;
import net.minecraft.client.KeyMapping;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;
import dev.modreloader.hotadd.ModernUIAdapter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;


/**
 * Persistent entry point for the pending-mods screen.
 *
 * <p>Without this, the only ways in were the automatic title-screen prompt and
 * {@code /modreloader gui} (which needs a world). After "Ignore" the jar would
 * be unreachable unless the user edited {@code watcher.json} by hand.
 */
public final class MenuEntry {
    private static final int SIZE = 20;
    private static final int MARGIN = 4;

    private MenuEntry() {
    }

    private static final KeyMapping OPEN = new KeyMapping("key.modreloader.dashboard",
            KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_H, "key.categories.modreloader");

    public static void install(IEventBus modBus) {
        modBus.addListener(RegisterKeyMappingsEvent.class, event -> event.register(OPEN));
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> {
            var mc = Minecraft.getInstance();
            while (OPEN.consumeClick()) {
                if (mc.player != null && mc.screen == null && mc.getOverlay() == null) open();
            }
        });
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class, MenuEntry::onScreenInit);
        // Every screen, not only title/pause: ChatScreen's EditBox draws strings too.
        NeoForge.EVENT_BUS.addListener(ScreenEvent.Init.Post.class,
                event -> ModernUIAdapter.ensureFontBackfilled());
    }

    private static void onScreenInit(ScreenEvent.Init.Post event) {
        Screen screen = event.getScreen();
        if (!(screen instanceof TitleScreen) && !(screen instanceof PauseScreen)) {
            return;
        }
        // Top-right corner: vanilla title/pause screens keep it empty, unlike the
        // bottom-left where the version/copyright line sits.
        int x = screen.width - SIZE - MARGIN;
        int y = MARGIN;
        event.addListener(new LogoButton(x, y, SIZE,
                Component.translatable("modreloader.gui.entry"), MenuEntry::open));
        // Opt-in ModernUI adapter: a screen opened after the add may use a Font that
        // missed the mixin field; fill it before the first draw.
        ModernUIAdapter.ensureFontBackfilled();
        ModReloader.LOGGER.debug("[ModReloader] menu entry added to {}",
                screen.getClass().getSimpleName());
    }

    private static void open() {
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.setScreen(new CatalogScreen(minecraft.screen));
    }
}
