package dev.modreloader.pack;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PackSecurityTest {
    @Test
    void distinguishesRevisionOnlyUpdatesFromFileChanges() {
        var entry = new PackManifest.Entry("sample", "required", "mods/sample.jar", "https://example.org/sample.jar",
                "1".repeat(64), 100, "1.0");
        var owned = new PackTransaction.Owned(entry.id(), entry.target(), entry.sha256());
        var before = new PackTransaction.State("fixture", "a", List.of(owned), false, false);
        var bumped = new PackManifest(1, "b", List.of(entry));
        assertFalse(PackTransaction.requiresRelaunch(before, bumped, false, List.of()));
        assertTrue(PackTransaction.requiresRelaunch(before, bumped, false, List.of(entry)));
        assertTrue(PackTransaction.requiresRelaunch(before, new PackManifest(1, "a", List.of()), false, List.of()));
    }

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
                "config/sdrp-common.json5", "config/ftbchunks-client.snbt", "diorama/config.json")) {
            var file = entry("config", path, url, digest, 3);
            assertEquals(List.of(file), tx.changes(manifest(file), ORIGIN, false));
        }
        for (String path : List.of("config/simple-rpc/server-entries.toml", "config/fancymenu/options.icns",
                "config/random/launcher-settings.json", "config/mcm8-sync-allowlist.txt", "config/ftbchunks-world.snbt")) {
            var file = entry("config", path, url, digest, 3);
            assertThrows(IOException.class, () -> tx.changes(manifest(file), ORIGIN, false));
        }
        for (String path : List.of("options.txt", "servers.dat", "shaderpacks/personal.zip", "resourcepacks/personal.zip", "diorama/waypoints.json"))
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
        for (int i = 300; i < 322; i++) {
            if (i == 321) assertEquals(321, parse(files).files().size());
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

    @Test
    void recoveryPreservesRewrittenConfigsAndProtectsChangedJars(@TempDir Path root) throws Exception {
        var tx = new PackTransaction(root);
        var journal = tx.safe("modreloader/pack/pending.json");
        var changes = new java.util.ArrayList<java.util.Map<String,String>>();
        for (String target : List.of("options.txt", "config/iris.properties", "config/ftbchunks-client.snbt", "mods/test.jar")) {
            Path file = tx.safe(target);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "installed");
            changes.add(java.util.Map.of("target", target, "next", PackHttp.hash(file)));
            Files.writeString(file, "locally changed");
        }
        Files.writeString(journal, JSON.toJson(java.util.Map.of("state", PackTransaction.State.empty(), "changes", changes)));
        assertThrows(IOException.class, tx::rollback);
        assertTrue(Files.exists(journal));
        assertEquals("locally changed", Files.readString(tx.safe("mods/test.jar")));
        Files.writeString(tx.safe("mods/test.jar"), "installed");
        tx.rollback();
        tx.rollback();
        assertFalse(Files.exists(journal));
        assertFalse(Files.exists(tx.safe("mods/test.jar")));
        for (String target : List.of("options.txt", "config/iris.properties", "config/ftbchunks-client.snbt"))
            assertEquals("locally changed", Files.readString(tx.safe(target)));
    }

    @Test
    void reconnectRecoveryWaitsUntilTheGameStopsWritingConfigs(@TempDir Path root) throws Exception {
        String target = "config/simple-rpc/simple-rpc.toml";
        var transaction = new PackTransaction(root);
        Path config = transaction.safe(target);
        Files.createDirectories(config.getParent());
        Files.writeString(config, "managed config");
        Path journal = transaction.safe("modreloader/pack/pending.json");
        Files.writeString(journal, JSON.toJson(java.util.Map.of("state", PackTransaction.State.empty(), "changes",
                List.of(java.util.Map.of("target", target, "next", PackHttp.hash(config))))));

        Path driver = root.resolve("RecoveryDriver.java");
        Files.writeString(driver, """
                import dev.modreloader.pack.PackRollbackWorker;
                import java.nio.file.*;
                class RecoveryDriver {
                    public static void main(String[] args) throws Exception {
                        Path root = Path.of(args[0]);
                        PackRollbackWorker.start(root);
                        if (!Files.readString(root.resolve("config/simple-rpc/simple-rpc.toml")).equals("managed config"))
                            throw new AssertionError("Rollback ran before the game exited");
                        Files.writeString(root.resolve("watcher-finished"), "closed");
                    }
                }
                """);
        String classPath = Path.of(PackTransaction.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator + Path.of(Gson.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path java = Files.isRegularFile(bin.resolve("java.exe")) ? bin.resolve("java.exe") : bin.resolve("java");
        var process = new ProcessBuilder(java.toString(), "-cp", classPath, driver.toString(), root.toString())
                .redirectErrorStream(true).redirectOutput(root.resolve("driver.log").toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> readDiagnostic(root.resolve("driver.log")));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (Files.exists(journal) && System.nanoTime() < deadline) Thread.sleep(40);
            assertTrue(Files.exists(root.resolve("watcher-finished")));
            assertFalse(Files.exists(journal), () -> readDiagnostic(root.resolve("modreloader/pack/rollback-worker.log")));
            assertFalse(Files.exists(config));
            assertEquals(PackTransaction.State.empty(), transaction.state());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test
    void spatialGuiPresetIsMissingOnlyEvenOnPackUpgrades(@TempDir Path root) throws IOException {
        var tx = new PackTransaction(root);
        String path = "config/spatial-gui.json5";
        String url = ORIGIN + "/preset";
        String digest = "1".repeat(64);
        var preset = entry("default", path, url, digest, 32);
        var pack = manifest(preset);
        assertEquals(List.of(preset), tx.changes(pack, ORIGIN, false));
        tx.setState(new PackTransaction.State(ORIGIN.toString(), "previous", List.of(), true, false));
        assertEquals(List.of(preset), tx.changes(pack, ORIGIN, false));
        Files.createDirectories(root.resolve("config"));
        Files.writeString(root.resolve(path), "{seenScreens: []}");
        assertTrue(tx.changes(pack, ORIGIN, false).isEmpty());
        tx.apply(ORIGIN.toString(), pack, ORIGIN, true, false, e -> fail(), s -> fail());
        assertEquals("{seenScreens: []}", Files.readString(root.resolve(path)));
        assertTrue(tx.state().files().isEmpty());
        assertTrue(tx.state().initialized().contains(path));
        Files.delete(root.resolve(path));
        assertTrue(tx.changes(pack, ORIGIN, false).isEmpty());
        assertThrows(IOException.class, () -> manifest(entry("config", path, url, digest, 32)));
        assertThrows(IOException.class, () -> manifest(entry("default", "config/other.json5", url, digest, 32)));
    }

    @Test
    void defaultsNeverOverwritePlayerChoicesAndDeletedAssetsStayDeleted(@TempDir Path root) throws IOException {
        var tx = new PackTransaction(root);
        String iris = "config/iris.properties", shader = "shaderpacks/Example.zip";
        var def = entry("default", iris, ORIGIN + "/iris", "0".repeat(64), 20);
        var asset = entry("asset", shader, ORIGIN + "/shader", "1".repeat(64), 100);
        assertEquals(List.of(def), tx.changes(manifest(def), ORIGIN, false));
        assertEquals(List.of(asset), tx.changes(manifest(asset), ORIGIN, false));
        Files.createDirectories(root.resolve("config"));
        Files.writeString(root.resolve(iris), "enableShaders=true");
        assertTrue(tx.changes(manifest(def), ORIGIN, false).isEmpty());
        tx.setState(new PackTransaction.State(ORIGIN.toString(), "previous", List.of(), true, false,
                List.of(shader.toLowerCase(java.util.Locale.ROOT))));
        Files.delete(root.resolve(iris));
        assertTrue(tx.changes(manifest(def), ORIGIN, false).isEmpty());
        assertTrue(tx.changes(manifest(asset), ORIGIN, false).isEmpty());
        assertFalse(PackTransaction.requiresRelaunch(tx.state(), manifest(asset), false, List.of()));
        assertThrows(IOException.class, () -> manifest(entry("asset", "mods/Example.zip", ORIGIN + "/file", "0".repeat(64), 8)));
        assertThrows(IOException.class, () -> manifest(entry("config", iris, ORIGIN + "/file", "0".repeat(64), 8)));
        assertThrows(IOException.class, () -> manifest(entry("config", "options.txt", ORIGIN + "/file", "0".repeat(64), 8)));
        assertEquals(List.of("gamma:0.5", "key_key.jump:key.keyboard.j", "resourcePacks:[\"vanilla\"]"),
                PackTransaction.mergeOptionDefaults(List.of("gamma:0.5", "key_key.jump:key.keyboard.space"),
                        List.of("gamma:1.0", "key_key.jump:key.keyboard.j", "resourcePacks:[\"vanilla\"]")));
    }

    private static String readDiagnostic(Path path) {
        try { return Files.readString(path); }
        catch (IOException failure) { return failure.getMessage(); }
    }

    @Test
    void ftbIconOrderDoesNotTriggerReinstallButLocalEditsStillDo(@TempDir Path root) throws IOException {
        String first = "  \"minecraft:cow\": true\n";
        String second = "  \"minecraft:salmon\": false\n";
        String original = "entity_icon: {\n" + first + second + "}\nenabled: false\n";
        String reordered = "entity_icon: {\n" + second + first + "}\nenabled: false\n";
        String target = PackManifest.FTB_CHUNKS_CONFIG;
        Path file = root.resolve(target);
        Files.createDirectories(file.getParent());
        Files.writeString(file, original);
        String digest = PackHttp.hash(file);
        var tx = new PackTransaction(root);
        Path staged = root.resolve("modreloader/pack/staged-" + digest);
        Files.copy(file, staged);
        var item = entry("config", target, ORIGIN.toString(), digest, Files.size(file));
        var pack = manifest(item);
        var prior = new PackTransaction.State(ORIGIN.toString(), pack.revision(),
                List.of(new PackTransaction.Owned(item.id(), target, digest)), false, false);
        Files.writeString(file, reordered);
        assertTrue(tx.changes(pack, ORIGIN, false).isEmpty());
        assertFalse(tx.hasLocalMapConflict(List.of(item), prior));
        Files.writeString(file, reordered.replace(first, first + "  \"minecraft:armadillo\": true\n"));
        assertTrue(tx.changes(pack, ORIGIN, false).isEmpty());
        Files.writeString(file, reordered.replace(first, first + "  \"minecraft:armadillo\": false\n"));
        assertEquals(List.of(item), tx.changes(pack, ORIGIN, false));
        Files.writeString(file, reordered.replace("salmon\": false", "salmon\": true"));
        assertEquals(List.of(item), tx.changes(pack, ORIGIN, false));
        assertTrue(tx.hasLocalMapConflict(List.of(item), prior));
        Files.writeString(file, reordered);
        Files.writeString(staged, reordered);
        assertEquals(List.of(item), tx.changes(pack, ORIGIN, false));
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
