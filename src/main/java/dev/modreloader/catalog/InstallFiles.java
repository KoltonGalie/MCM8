package dev.modreloader.catalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/** Publishes a validated batch without overwriting any existing mod files. */
public final class InstallFiles {
    public record Download(Path staged, String filename) {}

    private InstallFiles() {}

    private static final String LANGUAGE_SERVICE = "net.neoforged.neoforgespi.language.IModLanguageLoader";
    private static final String TRANSFORMATION_SERVICE = "cpw.mods.modlauncher.api.ITransformationService";
    private static final List<String> LOADER_SERVICES = List.of(
            TRANSFORMATION_SERVICE,
            "net.neoforged.neoforgespi.locating.IModFileCandidateLocator",
            "net.neoforged.neoforgespi.locating.IDependencyLocator",
            "net.neoforged.neoforgespi.locating.IModFileReader",
            LANGUAGE_SERVICE);

    /**
     * NeoForge can use manifest-declared libraries and service providers during launch,
     * even when they expose no mod ID. Values identify providers across archive filenames.
     */
    public static Map<String, String> launchEntries(Path archive) throws IOException {
        try (JarFile jar = new JarFile(archive.toFile(), false)) {
            Map<String, String> entries = new HashMap<>();
            for (String service : LOADER_SERVICES) {
                var entry = jar.getJarEntry("META-INF/services/" + service);
                if (entry == null) continue;
                try (var stream = jar.getInputStream(entry)) {
                    byte[] bytes = stream.readNBytes(65537);
                    if (bytes.length > 65536) throw new IOException("Oversized launcher service descriptor.");
                    new String(bytes, java.nio.charset.StandardCharsets.UTF_8).lines()
                            .map(line -> line.split("#", 2)[0].strip())
                            .filter(provider -> provider.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}.]*"))
                            .filter(provider -> jar.getJarEntry(provider.replace('.', '/') + ".class") != null)
                            .forEach(provider -> entries.put(service + "/" + provider, provider));
                }
            }
            return Map.copyOf(entries);
        }
    }

    public static String startupReason(Map<String, String> services) {
        if (services.keySet().stream().anyMatch(key -> key.startsWith(TRANSFORMATION_SERVICE + "/"))) {
            return "registers a ModLauncher transformation service before Minecraft starts.";
        }
        return services.isEmpty() ? "supplies a NeoForge launch library."
                : "registers a NeoForge discovery service before mods are loaded.";
    }

    /** Language adapters in library archives can be registered independently of mod discovery. */
    public static Set<String> runtimeLanguageProviders(Path archive, Map<String, String> services) throws IOException {
        if (services.isEmpty() || services.keySet().stream().anyMatch(key -> !key.startsWith(LANGUAGE_SERVICE + "/"))) {
            return Set.of();
        }
        try (JarFile jar = new JarFile(archive.toFile(), false)) {
            var manifest = jar.getManifest();
            if (manifest == null) return Set.of();
            var attributes = manifest.getMainAttributes();
            String type = attributes.getValue("FMLModType");
            if (!("LIBRARY".equals(type) || "LANGPROVIDER".equals(type))
                    || attributes.getValue("MixinConfigs") != null
                    || jar.getJarEntry("META-INF/coremods.json") != null
                    || jar.getJarEntry("META-INF/accesstransformer.cfg") != null) return Set.of();
            return Set.copyOf(services.values());
        }
    }

    /** Called for a compatible, checksum-verified catalog file when no mod container was found. */
    public static boolean isLaunchLibrary(Path archive) throws IOException {
        try (JarFile jar = new JarFile(archive.toFile(), false)) {
            if (jar.getJarEntry("META-INF/neoforge.mods.toml") != null
                    || jar.getJarEntry("META-INF/mods.toml") != null
                    || jar.getJarEntry("fabric.mod.json") != null
                    || jar.getJarEntry("quilt.mod.json") != null) {
                return false;
            }
            var manifest = jar.getManifest();
            if (manifest == null) return false;
            String type = manifest.getMainAttributes().getValue("FMLModType");
            return ("LIBRARY".equals(type) || "GAMELIBRARY".equals(type) || "LANGPROVIDER".equals(type))
                    && jar.stream().anyMatch(entry -> !entry.isDirectory()
                            && entry.getName().endsWith(".class") && !entry.getName().endsWith("module-info.class"));
        }
    }

    public static boolean isJarName(String filename) {
        return filename.matches("[A-Za-z0-9_][A-Za-z0-9_.+ ()-]{0,199}\\.[jJ][aA][rR]");
    }

    public static boolean matchesExisting(Path target, Download download) throws IOException {
        return Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.mismatch(target, download.staged()) == -1;
    }

    public static List<Path> publish(Path mods, List<Download> downloads) throws IOException {
        Files.createDirectories(mods);
        Set<String> occupied = new HashSet<>();
        try (var entries = Files.list(mods)) {
            entries.forEach(entry -> occupied.add(entry.getFileName().toString().toLowerCase(Locale.ROOT)));
        }
        for (Download file : downloads) {
            if (!isJarName(file.filename())) {
                throw new IOException("Invalid mod archive filename.");
            }
            if (!occupied.add(file.filename().toLowerCase(Locale.ROOT))) {
                throw new IOException("The mods folder already has a file named " + file.filename() + ".");
            }
        }
        List<Path> installed = new ArrayList<>();
        List<Path> pending = new ArrayList<>();
        try {
            for (Download file : downloads) {
                Path temporary = Files.createTempFile(mods, ".mcm8-", ".part");
                pending.add(temporary);
                Files.copy(file.staged(), temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                Path target = mods.resolve(file.filename());
                Files.move(temporary, target);
                installed.add(target);
            }
            return List.copyOf(installed);
        } catch (IOException failure) {
            for (Path path : installed) {
                delete(path, failure);
            }
            for (Path path : pending) {
                delete(path, failure);
            }
            throw failure;
        }
    }

    private static void delete(Path path, IOException failure) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    public static boolean needsWorldReload(Path archive) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            // A hot-add while a world is open waits synchronously on its datapack reload.
            // Install before opening the world so vanilla can load its data in the usual flow.
            return zip.stream().anyMatch(entry -> !entry.isDirectory() && entry.getName().startsWith("data/"));
        }
    }
}
