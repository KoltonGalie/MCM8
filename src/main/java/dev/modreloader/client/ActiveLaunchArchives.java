package dev.modreloader.client;

import cpw.mods.modlauncher.Launcher;
import cpw.mods.modlauncher.TransformationServiceDecorator;
import cpw.mods.modlauncher.api.ITransformationService;
import dev.modreloader.ModReloader;
import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Records the identities of mod-folder archives whose transformation services actually ran at launch. */
final class ActiveLaunchArchives {
    private record Archive(Set<String> entries, String sha512) {}
    private static Map<Path, Archive> archives = Map.of();

    private ActiveLaunchArchives() {}

    static void capture() {
        Path mods = FMLPaths.MODSDIR.get().toAbsolutePath().normalize();
        try {
            var launcher = Launcher.INSTANCE;
            Object handler = UnsafeAccess.get(launcher, Launcher.class, "transformationServicesHandler");
            Map<String, TransformationServiceDecorator> services = UnsafeAccess.get(handler, handler.getClass(), "serviceLookup");
            Map<Path, Set<String>> byFile = new HashMap<>();
            for (var decorator : services.values()) {
                if (!UnsafeAccess.getBoolean(decorator, TransformationServiceDecorator.class, "isValid")) continue;
                ITransformationService service = UnsafeAccess.get(decorator, TransformationServiceDecorator.class, "service");
                Class<?> type = service.getClass();
                var code = type.getProtectionDomain().getCodeSource();
                if (code == null) continue;
                Path file = dev.modreloader.hotadd.ModuleInjector.archivePath(code.getLocation().toURI());
                if (file != null && mods.equals(file.getParent()) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    byFile.computeIfAbsent(file, ignored -> new HashSet<>()).add(ITransformationService.class.getName() + "/" + type.getName());
                }
            }
            var snapshot = new HashMap<Path, Archive>();
            for (var entry : byFile.entrySet()) {
                try {
                    snapshot.put(entry.getKey(), new Archive(Set.copyOf(entry.getValue()), CatalogInventory.sha512(entry.getKey())));
                } catch (IOException unavailable) {
                    ModReloader.LOGGER.debug("[MCM8] Could not fingerprint startup archive {}", entry.getKey(), unavailable);
                }
            }
            archives = Map.copyOf(snapshot);
        } catch (Exception | LinkageError unavailable) {
            ModReloader.LOGGER.debug("[MCM8] Could not inspect initialized transformation services", unavailable);
        }
    }

    static boolean matches(Path target, Set<String> declared, Path download) throws IOException {
        if (declared.isEmpty()) return false;
        Path requested = target.toAbsolutePath().normalize();
        String digest = null;
        for (var entry : archives.entrySet()) {
            Archive active = entry.getValue();
            if (!active.entries().containsAll(declared)) continue;
            Path source = entry.getKey();
            if (!source.getParent().equals(requested.getParent())) continue;
            // An occupied catalog filename must identify the original active archive.
            if (!source.equals(requested) && !Files.notExists(requested, LinkOption.NOFOLLOW_LINKS)) continue;
            if (digest == null) digest = CatalogInventory.sha512(download);
            if (active.sha512().equals(digest) && Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    && Files.mismatch(source, download) == -1) return true;
        }
        return false;
    }
}
