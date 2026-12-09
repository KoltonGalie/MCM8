package dev.modreloader.launch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class UninstallWorkerTest {
    @TempDir Path game;

    @Test void archivesOnlyTheApprovedJarAndKeepsItsBytes() throws Exception {
        Path mods = Files.createDirectories(game.resolve("mods"));
        Path target = Files.writeString(mods.resolve("mod.jar"), "original");
        Path other = Files.writeString(mods.resolve("other.jar"), "other");
        String hash = UninstallWorker.fingerprint(game, "mod.jar");
        Path backup = UninstallWorker.archive(game, "mod.jar", hash);
        assertFalse(Files.exists(target));
        assertEquals("original", Files.readString(backup));
        assertTrue(backup.startsWith(game.resolve("modreloader/uninstalled")));
        assertEquals("other", Files.readString(other));
    }

    @Test void refusesReplacementTraversalAndNonJarFiles() throws Exception {
        Path mods = Files.createDirectories(game.resolve("mods"));
        Path target = Files.writeString(mods.resolve("mod.jar"), "old");
        String hash = UninstallWorker.fingerprint(game, "mod.jar");
        Files.writeString(target, "new version");
        assertThrows(IOException.class, () -> UninstallWorker.archive(game, "mod.jar", hash));
        assertThrows(IOException.class, () -> UninstallWorker.archive(game, "../mod.jar", hash));
        assertThrows(IOException.class, () -> UninstallWorker.archive(game, "settings.txt", hash));
        assertEquals("new version", Files.readString(target));
    }
}
