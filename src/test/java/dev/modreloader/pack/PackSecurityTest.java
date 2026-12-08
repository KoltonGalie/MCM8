package dev.modreloader.pack;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PackSecurityTest {
    private static final Gson JSON = new Gson();
    private static final URI ORIGIN = URI.create("https://minecraft.example/pack.json");

    @Test
    void rejectsTraversalAndUnapprovedSources() throws IOException {
        assertThrows(IOException.class, () -> manifest(entry("config", "config/fancymenu/../credentials.json",
                "https://minecraft.example/file", "0".repeat(64), 3)));
        assertThrows(IOException.class, () -> manifest(entry("required", "mods/test.jar",
                "http://minecraft.example/file", "0".repeat(64), 3)));
        var impersonator = entry("required", "mods/test.jar", "https://minecraft.example.evil.example/file", "0".repeat(64), 3);
        var parsed = manifest(impersonator);
        assertThrows(IOException.class, () -> parsed.source(impersonator, ORIGIN));
    }

    @Test
    void refusesExistingUnmanagedFilesAndCredentialPaths(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve("mods"));
        Path local = root.resolve("mods/test.jar");
        Files.writeString(local, "unmanaged");
        var tx = new PackTransaction(root);
        var malicious = entry("config", "config/fancymenu/session-token.json", "https://minecraft.example/file", "0".repeat(64), 3);
        assertThrows(IOException.class, () -> tx.changes(manifest(malicious), ORIGIN, false));
        var conflicting = entry("required", "mods/test.jar", "https://minecraft.example/file", "0".repeat(64), 3);
        assertThrows(IOException.class, () -> tx.apply(ORIGIN.toString(), manifest(conflicting), ORIGIN, false, false,
                file -> {}, status -> {}));
        assertEquals("unmanaged", Files.readString(local));
        assertEquals(PackTransaction.State.empty(), tx.state());
    }

    @Test
    void acceptsPackBrandingOnAnEmptyClientButKeepsPlayerSettingsLocal(@TempDir Path root) throws IOException {
        var tx = new PackTransaction(root);
        String digest = "0".repeat(64);
        String url = "https://minecraft.example/file";
        for (String path : List.of("config/fancymenu/customization/goofy_sux_title.txt",
                "config/fancymenu/assets/goofy_sux/window.icns", "config/simple-rpc/simple-rpc.toml",
                "config/sdrp-common.json5")) {
            var file = entry("config", path, url, digest, 3);
            assertEquals(List.of(file), tx.changes(manifest(file), ORIGIN, false));
        }
        for (String path : List.of("config/simple-rpc/server-entries.toml", "config/fancymenu/options.icns",
                "config/random/launcher-settings.json", "config/mcm8-sync-allowlist.txt")) {
            var file = entry("config", path, url, digest, 3);
            assertThrows(IOException.class, () -> tx.changes(manifest(file), ORIGIN, false));
        }
        for (String path : List.of("options.txt", "servers.dat", "shaderpacks/personal.zip", "resourcepacks/personal.zip"))
            assertThrows(IOException.class, () -> manifest(entry("config", path, url, digest, 3)));
    }

    @Test
    void acceptsLargePrismPacksAndEnforcesTheNewBudget() throws IOException {
        var files = new java.util.ArrayList<PackManifest.Entry>();
        for (int i = 0; i < 300; i++) {
            files.add(new PackManifest.Entry("test-" + i, "required", "mods/test-" + i + ".jar",
                    "https://minecraft.example/file", "0".repeat(64), 2 * 1024 * 1024, "1"));
        }
        assertEquals(300, parse(files).files().size());
        for (int i = 300; i < 304; i++) {
            files.add(new PackManifest.Entry("test-" + i, "required", "mods/test-" + i + ".jar",
                    "https://minecraft.example/file", "0".repeat(64), PackManifest.MAX_MOD_SIZE, "1"));
        }
        assertThrows(IOException.class, () -> parse(files));
    }

    @Test
    void rollbackRestoresPreviousFilesAndLeavesUnrelatedMods(@TempDir Path root) throws IOException {
        Files.createDirectories(root.resolve("mods"));
        Path managed = root.resolve("mods/test.jar");
        Path unrelated = root.resolve("mods/freecam.jar");
        Files.writeString(unrelated, "leave alone");
        Files.writeString(managed, "old");
        String old = PackHttp.hash(managed);
        var tx = new PackTransaction(root);
        Files.copy(managed, tx.safe("modreloader/pack/backup-" + old));
        Files.writeString(managed, "replacement");
        String replacement = PackHttp.hash(managed);
        var previous = new PackTransaction.State(ORIGIN.toString(), "previous",
                List.of(new PackTransaction.Owned("test", "mods/test.jar", old)), false, false);
        var journal = new com.google.gson.JsonObject();
        journal.add("state", JSON.toJsonTree(previous));
        journal.add("changes", JSON.toJsonTree(List.of(java.util.Map.of("target", "mods/test.jar",
                "previous", old, "next", replacement))));
        Files.writeString(tx.safe("modreloader/pack/pending.json"), journal.toString());
        tx.rollback();
        assertEquals("old", Files.readString(managed));
        assertEquals("leave alone", Files.readString(unrelated));
        assertEquals(previous, tx.state());
    }

    private static PackManifest.Entry entry(String kind, String target, String url, String hash, long size) {
        return new PackManifest.Entry("test", kind, target, url, hash, size, "1");
    }

    private static PackManifest manifest(PackManifest.Entry entry) throws IOException {
        return parse(List.of(entry));
    }

    private static PackManifest parse(List<PackManifest.Entry> files) throws IOException {
        return PackManifest.parse(JSON.toJson(new PackManifest(1, "test", files)).getBytes(StandardCharsets.UTF_8));
    }
}
