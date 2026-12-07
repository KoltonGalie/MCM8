package dev.modreloader.hotadd;

import cpw.mods.jarhandling.JarContents;
import cpw.mods.jarhandling.SecureJar;
import dev.modreloader.ModReloader;
import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.LanguageProviderLoader;
import net.neoforged.neoforgespi.language.IModLanguageLoader;
import org.apache.maven.artifact.versioning.ArtifactVersion;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;

import java.lang.invoke.MethodType;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Connects library-only language services to FML's existing language lookup. */
public final class RuntimeLanguageProviders {
    private RuntimeLanguageProviders() {}

    public static boolean active(Path archive, Set<String> implementations) {
        if (implementations.isEmpty()) return false;
        var loader = FMLLoader.getLanguageLoadingProvider();
        if (loader == null) return false;
        var present = new HashSet<String>();
        loader.forEach(service -> {
            Class<?> type = service.getClass();
            if (implementations.contains(type.getName())
                    && archive.equals(archiveOf(type))) {
                present.add(type.getName());
            }
        });
        return present.containsAll(implementations);
    }

    public static boolean activeArchive(Path archive) {
        var loader = FMLLoader.getLanguageLoadingProvider();
        Path normalized = archive.toAbsolutePath().normalize();
        return loader != null && loader.applyForEach(service -> archiveOf(service.getClass()))
                .anyMatch(normalized::equals);
    }

    static synchronized HotAddEngine.Result add(Path archive, Set<String> implementations) {
        if (active(archive, implementations)) {
            return new HotAddEngine.Result(true, archive.getFileName() + " already provides its language services");
        }
        Rollback rollback = new Rollback();
        try {
            var loader = FMLLoader.getLanguageLoadingProvider();
            if (loader == null) throw new IllegalStateException("FML language discovery has not initialized");
            var wrapper = Class.forName(LanguageProviderLoader.class.getName() + "$ModLanguageWrapper",
                    false, LanguageProviderLoader.class.getClassLoader());
            var wrap = UnsafeAccess.trusted().findConstructor(wrapper,
                    MethodType.methodType(void.class, IModLanguageLoader.class, ArtifactVersion.class));

            var bundled = JarInJar.extract(archive);
            if (!bundled.skipped().isEmpty() || !bundled.libraryMixinConfigs().isEmpty()
                    || bundled.nested().stream().anyMatch(JarInJar.Nested::declaresMod)) {
                throw new IllegalStateException("language provider includes unsupported nested components: "
                        + bundled.skipped());
            }
            var primary = SecureJar.from(JarContents.of(archive));
            var libraries = new ArrayList<>(bundled.libraryJars());
            libraries.add(primary);
            var snapshot = ModuleInjector.snapshot();
            rollback.add("language provider modules", () -> ModuleInjector.restore(snapshot));
            ModuleInjector.addToGameLayer(List.of(), libraries);

            ClassLoader gameLoader = FMLLoader.getGameLayer().findLoader(primary.name());
            Map<String, Object> before = UnsafeAccess.get(loader, LanguageProviderLoader.class, "languageProviderMap");
            List<IModLanguageLoader> beforeList = UnsafeAccess.get(loader, LanguageProviderLoader.class, "languageProviders");
            Map<String, Object> updated = new HashMap<>(before);
            List<IModLanguageLoader> all = new ArrayList<>(beforeList);
            List<String> names = new ArrayList<>();
            for (String implementation : implementations.stream().sorted().toList()) {
                Class<?> type = Class.forName(implementation, false, gameLoader);
                if (type.getModule() != FMLLoader.getGameLayer().findModule(primary.name()).orElseThrow()) {
                    throw new IllegalStateException("another module owns " + implementation);
                }
                IModLanguageLoader provider = type.asSubclass(IModLanguageLoader.class).getConstructor().newInstance();
                String name = provider.name();
                String version = provider.version();
                if (name == null || name.isBlank() || version == null || version.isBlank()) {
                    throw new IllegalStateException(implementation + " has no language name or version");
                }
                if (updated.containsKey(name)) throw new IllegalStateException(name + " already has an active provider");
                updated.put(name, wrap.invoke(provider, new DefaultArtifactVersion(version)));
                all.add(provider);
                names.add(name + " " + version);
            }
            rollback.add("language registry", () -> {
                UnsafeAccess.set(loader, LanguageProviderLoader.class, "languageProviders", beforeList);
                UnsafeAccess.set(loader, LanguageProviderLoader.class, "languageProviderMap", before);
            });
            UnsafeAccess.set(loader, LanguageProviderLoader.class, "languageProviders", List.copyOf(all));
            UnsafeAccess.set(loader, LanguageProviderLoader.class, "languageProviderMap", updated);
            String message = "Activated language provider " + String.join(", ", names);
            ModReloader.LOGGER.info("[MCM8] {}", message);
            return new HotAddEngine.Result(true, message);
        } catch (Throwable failure) {
            ModReloader.LOGGER.warn("[MCM8] Live language provider failed for {}", archive.getFileName(), failure);
            var errors = rollback.run();
            if (!errors.isEmpty()) RunState.markDirty(RunState.Reason.ROLLBACK_PARTIAL);
            return new HotAddEngine.Result(false, "Could not activate " + archive.getFileName() + ": " + failure,
                    HotAddEngine.Stage.MODULE, HotAddEngine.FailureKind.CAPABILITY, errors);
        }
    }

    private static Path archiveOf(Class<?> implementation) {
        try {
            var source = implementation.getProtectionDomain().getCodeSource().getLocation().toURI();
            if (source.getScheme().equals("file")) return Path.of(source).toAbsolutePath().normalize();
            if (source.getScheme().equals("union")) {
                String raw = source.getPath();
                int delimiter = raw.lastIndexOf('#');
                if (delimiter > 0) {
                    return Path.of(new URI("file", null, raw.substring(0, delimiter), null))
                            .toAbsolutePath().normalize();
                }
            }
        } catch (Exception ignored) {
            // An unrecognized module location cannot prove that the installed JAR matches.
        }
        return null;
    }
}
