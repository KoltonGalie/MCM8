package dev.modreloader.catalog;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogTest {
    @Test
    void enforcesProviderCdnAndSecureTransport() throws IOException {
        ModCatalog modrinth = new ModCatalog(ModCatalog.Provider.MODRINTH, null);
        assertEquals("cdn.modrinth.com", modrinth.downloadUri("https://cdn.modrinth.com/file.jar").getHost());
        assertThrows(IOException.class, () -> modrinth.downloadUri("http://cdn.modrinth.com/file.jar"));
        assertThrows(IOException.class, () -> modrinth.downloadUri("https://cdn.modrinth.com.attacker.invalid/file.jar"));
        assertThrows(IOException.class, () -> modrinth.downloadUri("https://cdn.modrinth.com@attacker.invalid/file.jar"));
        ModCatalog curseForge = new ModCatalog(ModCatalog.Provider.CURSEFORGE, null);
        assertEquals("edge.forgecdn.net", curseForge.downloadUri("https://edge.forgecdn.net/file.jar").getHost());
        assertThrows(IOException.class, () -> curseForge.downloadUri("https://cdn.modrinth.com/file.jar"));
    }

    @Test
    void publishesCompleteFilesAndRefusesExistingNamesBeforeAnyCopy(@TempDir Path root) throws IOException {
        Path mods = root.resolve("mods");
        Files.createDirectories(mods);
        Files.writeString(mods.resolve("Existing.jar"), "original");
        Path source = Files.writeString(root.resolve("staged.jar"), "verified");
        var newFile = new InstallFiles.Download(source, "new.jar");
        assertThrows(IOException.class, () -> InstallFiles.publish(mods,
                List.of(newFile, new InstallFiles.Download(source, "existing.jar"))));
        assertFalse(Files.exists(mods.resolve("new.jar")));
        assertEquals("original", Files.readString(mods.resolve("Existing.jar")));
        assertEquals(List.of(mods.resolve("new.jar")), InstallFiles.publish(mods, List.of(newFile)));
        assertEquals("verified", Files.readString(mods.resolve("new.jar")));
        assertTrue(InstallFiles.matchesExisting(mods.resolve("new.jar"), newFile));
        Files.writeString(mods.resolve("new.jar"), "modified");
        assertFalse(InstallFiles.matchesExisting(mods.resolve("new.jar"), newFile));
        assertFalse(InstallFiles.isJarName("../escape.jar"));
        assertFalse(InstallFiles.isJarName("nested\\escape.jar"));
    }

    @Test
    void rollsBackAFileBatchIfTheSecondCopyFails(@TempDir Path root) throws IOException {
        Path mods = root.resolve("mods");
        Path source = Files.writeString(root.resolve("staged.jar"), "verified");
        assertThrows(IOException.class, () -> InstallFiles.publish(mods, List.of(
                new InstallFiles.Download(source, "one.jar"),
                new InstallFiles.Download(root.resolve("missing"), "two.jar"))));
        try (var files = Files.list(mods)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void reopensWorldForServerDataAndLeavesClientAssetsLive(@TempDir Path root) throws IOException {
        assertTrue(InstallFiles.needsWorldReload(zip(root.resolve("world.jar"), "data/example/worldgen/biome/test.json")));
        assertTrue(InstallFiles.needsWorldReload(zip(root.resolve("dimension.jar"), "data/example/dimension/test.json")));
        assertTrue(InstallFiles.needsWorldReload(zip(root.resolve("recipe.jar"), "data/example/recipe/item.json")));
        assertFalse(InstallFiles.needsWorldReload(zip(root.resolve("textures.jar"), "assets/example/textures/item.png")));
    }

    @Test
    void recognizesLaunchLibrariesAndTheirServiceProviders(@TempDir Path root) throws IOException {
        String service = "cpw.mods.modlauncher.api.ITransformationService";
        Path jar = zip(root.resolve("bootstrap.jar"), Map.of(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nFMLModType: LIBRARY\r\n\r\n",
                "META-INF/services/" + service, "# startup service\nexample.Bootstrap # valid\nmissing.Bootstrap\n",
                "example/Bootstrap.class", "fixture"));
        assertTrue(InstallFiles.isLaunchLibrary(jar));
        assertEquals(Map.of(service + "/example.Bootstrap", "example.Bootstrap"), InstallFiles.launchEntries(jar));
    }

    @Test
    void acceptsIndependentLanguageAdaptersAndDefersMixedStartupServices(@TempDir Path root) throws IOException {
        String language = "net.neoforged.neoforgespi.language.IModLanguageLoader";
        String transformer = "cpw.mods.modlauncher.api.ITransformationService";
        var entries = new java.util.HashMap<>(Map.of(
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nFMLModType: LIBRARY\r\n\r\n",
                "META-INF/services/" + language, "example.OtherAdapter\n",
                "example/OtherAdapter.class", "fixture",
                "META-INF/neoforge.mods.toml", "# some language libraries also have metadata"));
        Path adapter = zip(root.resolve("adapter.jar"), entries);
        assertEquals(java.util.Set.of("example.OtherAdapter"),
                InstallFiles.runtimeLanguageProviders(adapter, InstallFiles.launchEntries(adapter)));

        entries.put("META-INF/services/" + transformer, "example.Startup\n");
        entries.put("example/Startup.class", "fixture");
        Path startup = zip(root.resolve("startup.jar"), entries);
        assertTrue(InstallFiles.runtimeLanguageProviders(startup, InstallFiles.launchEntries(startup)).isEmpty());
    }

    @Test
    void doesNotTreatPlainArchivesOrBrokenModMetadataAsLaunchLibraries(@TempDir Path root) throws IOException {
        assertFalse(InstallFiles.isLaunchLibrary(zip(root.resolve("plain.jar"), "example/Plain.class")));
        String manifest = "Manifest-Version: 1.0\r\nFMLModType: LIBRARY\r\n\r\n";
        for (String metadata : List.of("fabric.mod.json", "quilt.mod.json", "META-INF/neoforge.mods.toml")) {
            assertFalse(InstallFiles.isLaunchLibrary(zip(root.resolve("mixed.jar"), Map.of(
                    "META-INF/MANIFEST.MF", manifest, "example/Plain.class", "fixture", metadata, "invalid"))));
        }
        assertFalse(InstallFiles.isLaunchLibrary(zip(root.resolve("resources.jar"),
                Map.of("META-INF/MANIFEST.MF", manifest, "assets/example/text.txt", "fixture"))));
    }

    @Test
    void sharedOfferRoundTripsExactPinsAndRejectsOversizedBatches() {
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
        try {
            var offer = new CatalogSync.Offer(UUID.randomUUID(), ModCatalog.Provider.MODRINTH,
                    List.of(new ModCatalog.Pin("project", "release", "a".repeat(128))));
            CatalogSync.Offer.CODEC.encode(buffer, offer);
            assertEquals(offer, CatalogSync.Offer.CODEC.decode(buffer));
            buffer.clear();
            buffer.writeUUID(offer.id());
            buffer.writeEnum(offer.provider());
            buffer.writeVarInt(33);
            assertThrows(DecoderException.class, () -> CatalogSync.Offer.CODEC.decode(buffer));
        } finally {
            buffer.release();
        }
    }

    @Test
    void automaticRestartRequiresEveryPeerToBeStagedWithRelaunchAvailable() {
        var ready = CatalogSync.State.STAGED;
        assertTrue(CatalogSync.mayCommit(List.of(ready, ready)));
        assertFalse(CatalogSync.mayCommit(List.of(ready, CatalogSync.State.WAITING)));
        assertFalse(CatalogSync.mayCommit(List.of(ready, CatalogSync.State.UNAVAILABLE)));
        assertFalse(CatalogSync.mayCommit(List.of(ready, CatalogSync.State.STAGED_MANUALLY)));
        assertFalse(CatalogSync.mayCommit(List.of(ready, CatalogSync.State.FAILED)));
    }

    private static Path zip(Path path, String entry) throws IOException {
        return zip(path, Map.of(entry, ""));
    }

    private static Path zip(Path path, Map<String, String> contents) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : contents.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return path;
    }
}
