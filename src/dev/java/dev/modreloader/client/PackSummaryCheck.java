package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.pack.PackManifest;
import dev.modreloader.pack.PackReview;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Opt-in screen check. No downloads, credentials or network connection to a game server. */
public final class PackSummaryCheck {
    private static final String NOTE = "The Field Guide adds 250 quests across 12 chapters. Try flight computers, two-way radios and film photography.";
    private static final String HOST = "play.example.org";
    private static int ticks;
    private static int shot;
    private static Screen parent;

    private PackSummaryCheck() {}

    public static void start() {
        NeoForge.EVENT_BUS.addListener(PackSummaryCheck::tick);
    }

    private static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (mc.getOverlay() != null || shot == 5) return;
        if (parent == null) {
            if (!(mc.screen instanceof TitleScreen)) return;
            parent = mc.screen;
        }
        if (++ticks < 18) return;
        ticks = 0;
        if (shot > 0) {
            Path output = mc.gameDirectory.toPath().resolve("summary-" + shot + ".png");
            try (var image = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
                image.writeToFile(output);
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }
        ++shot;
        if (shot == 5) {
            ModReloader.LOGGER.info("[PackSummaryCheck] PASS");
            mc.stop();
            return;
        }
        if (shot == 2) {
            var status = new PackJoin.Status(parent, "Checking files…", NOTE);
            var entry = new PackManifest.Entry("example", "required", "mods/example.jar",
                    "https://example.org/mod.jar", "a".repeat(64), 1234567, "1.0");
            status.plan(HOST, true, true, List.of(entry, entry, entry));
            status.progress("Downloading 1 · mods/example.jar");
            status.progress("Downloading 2 · mods/example-two.jar");
            mc.setScreen(status);
        } else {
            var rows = IntStream.range(1, 11).mapToObj(n -> new PackReview.Row("Add", "mods/example-" + n + ".jar",
                    "Required mod · example.org · 1.0", "Example")).toList();
            var review = new PackReview(rows, rows, rows.size(), 0, 0, 12345678, true);
            String note = shot == 1 ? NOTE : shot == 3 ? "W".repeat(160) : "";
            mc.setScreen(new PackConsent(parent, HOST, shot == 1 ? "" : "v1", "v2", note, review, review,
                    shot == 3, false, (a, b) -> { throw new AssertionError("Unexpected install"); }));
        }
        if (shot <= 2 && !mc.screen.getNarrationMessage().getString().contains(NOTE)) {
            throw new AssertionError("Missing server summary");
        }
    }
}
