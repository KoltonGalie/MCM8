package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.launch.PrismRelaunch;
import dev.modreloader.launch.Relauncher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A one-shot local-world bookmark for an explicit catalog relaunch. */
final class CatalogResume {
    private static boolean checked;
    private static String hostWorld;
    private static int joinedTicks;

    private CatalogResume() {}

    private static Path marker(Path gameDir) {
        return gameDir.resolve("modreloader/catalog-resume.txt");
    }

    static void write(Path gameDir, String world, boolean essentialHost) throws IOException {
        if (!validWorld(world)) {
            throw new IOException("The save name cannot be restored automatically.");
        }
        Path marker = marker(gameDir);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, essentialHost ? world + "\nessential" : world);
    }

    static void clear(Path gameDir) throws IOException {
        Files.deleteIfExists(marker(gameDir));
    }

    static void tick(Minecraft minecraft) {
        if (minecraft == null) return;
        checkRestoredHosting(minecraft);
        if (checked || !(minecraft.screen instanceof TitleScreen)
                || minecraft.getOverlay() != null) return;
        checked = true;
        Path gameDir = minecraft.gameDirectory.toPath();
        try {
            boolean prismRestart = PrismRelaunch.consumeResume(gameDir);
            Path marker = marker(gameDir);
            if (!Files.isRegularFile(marker)) return;
            String[] saved = (Files.size(marker) < 1024 ? Files.readString(marker) : "").split("\n", 2);
            String world = saved[0];
            clear(gameDir);
            if ((Boolean.getBoolean(Relauncher.RELAUNCHED) || prismRestart) && validWorld(world)
                    && Files.isRegularFile(gameDir.resolve("saves").resolve(world).resolve("level.dat"))) {
                if (saved.length == 2 && saved[1].equals("essential")) hostWorld = world;
                minecraft.createWorldOpenFlows().openWorld(world, () -> {
                    hostWorld = null;
                    minecraft.setScreen(new TitleScreen());
                });
            }
        } catch (IOException | RuntimeException e) {
            ModReloader.LOGGER.warn("[MCM8] Couldn't reopen the saved world", e);
        }
    }

    private static void checkRestoredHosting(Minecraft minecraft) {
        if (hostWorld == null || minecraft.player == null || minecraft.getSingleplayerServer() == null) return;
        if (++joinedTicks < 20) return;
        String expected = hostWorld;
        hostWorld = null;
        try {
            String current = minecraft.getSingleplayerServer().getWorldPath(LevelResource.ROOT)
                    .toRealPath().getFileName().toString();
            if (expected.equals(current)) EssentialSession.openHostingDialog(minecraft);
        } catch (IOException | RuntimeException failure) {
            ModReloader.LOGGER.warn("[MCM8] Could not reopen the Essential hosting dialog", failure);
        }
    }

    private static boolean validWorld(String world) {
        return world.matches("[^/\\\\:\\p{Cntrl}]{1,255}") && !world.equals(".") && !world.equals("..");
    }
}
