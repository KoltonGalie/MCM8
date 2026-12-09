package dev.modreloader.hotadd;

import cpw.mods.cl.JarModuleFinder;
import cpw.mods.cl.ModuleClassLoader;
import cpw.mods.jarhandling.SecureJar;
import dev.modreloader.ModReloader;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleReference;
import java.lang.module.ResolvedModule;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import dev.modreloader.reflect.UnsafeAccess;
import dev.modreloader.reflect.JvmAccess;

/**
 * Inserts a mod's automatic module into FML's game {@link ModuleLayer}.
 *
 * <p>FML/CSL keeps its own maps in addition to the JDK's, so all of them have to
 * be updated. The JDK's {@code Module} and {@code ResolvedModule} constructors
 * are private; we call them through a trusted lookup and write final fields with
 * {@link UnsafeAccess}.
 */
public final class ModuleInjector {
    /**
     * The JVM cannot undefine a module. After rollback we remove the module
     * from FML's maps, but a retry must reuse the original Module object;
     * constructing a second Module with the same name throws
     * "Module ... is already defined".
     */
    private static final Map<String, Module> DEFINED_MODULES = new HashMap<>();
    private static final Map<String, Path> DEFINED_PATHS = new HashMap<>();

    static final class IsolatedLoader extends ModuleClassLoader {
        private final ModuleLayer layer;
        private final ClassLoader gameLoader;
        private final MethodHandle transformGameClass;
        private final Map<String, Module> modules = new HashMap<>();
        private final Map<String, Path> paths = new HashMap<>();

        IsolatedLoader(ModuleLayer parent) throws ReflectiveOperationException {
            this(parent, parent.configuration().resolve(ModuleFinder.of(), ModuleFinder.of(), Set.of()));
        }

        private IsolatedLoader(ModuleLayer parent, Configuration configuration) throws ReflectiveOperationException {
            super("MCM8 language libraries", configuration, List.of(parent), parent.findLoader("neoforge"));
            gameLoader = parent.findLoader("neoforge");
            transformGameClass = UnsafeAccess.trusted().findVirtual(ModuleClassLoader.class,
                    "maybeTransformClassBytes",
                    MethodType.methodType(byte[].class, byte[].class, String.class, String.class))
                    .bindTo(gameLoader);
            layer = parent.defineModules(configuration, ignored -> this);
        }

        ModuleLayer layer() {
            return layer;
        }

        @Override
        protected byte[] maybeTransformClassBytes(byte[] bytes, String name, String reason) {
            int dot = name.lastIndexOf('.');
            if (dot == -1) return bytes;
            Map<String, ClassLoader> exported = UnsafeAccess.get(gameLoader, ModuleClassLoader.class, "parentLoaders");
            if (exported.get(name.substring(0, dot)) != this) return bytes;
            try {
                return (byte[]) transformGameClass.invokeExact(bytes, name, reason);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new LinkageError("Cannot transform isolated mod class " + name, failure);
            }
        }
    }

    static final class ModuleConflict extends IllegalStateException {
        ModuleConflict(String detail) {
            super(detail + ". Restart so NeoForge can resolve the libraries together.");
        }
    }

    /**
     * Full snapshot of the maps that {@link #addToGameLayer} mutates. Read
     * edges added with {@code Instrumentation.redefineModule} cannot be
     * removed, but the layers/classloader maps can be restored.
     */
    public record Snapshot(Set<Module> modules, Map<String, Module> nameToModule,
                           Set<ResolvedModule> configurationModules,
                           Map<String, ResolvedModule> configurationNameToModule,
                           Map<String, Object> resolvedRoots,
                           Map<String, Object> packageLookup,
                           Map<String, ClassLoader> parentLoaders) {
    }

    private ModuleInjector() {
    }

    public static Snapshot snapshot() throws Throwable {
        return snapshot(null);
    }

    static Snapshot snapshot(IsolatedLoader isolated) throws Throwable {
        var gameLayer = isolated == null ? FMLLoader.getGameLayer() : isolated.layer();
        ClassLoader gameLoader = isolated == null ? gameLayer.findLoader("neoforge") : isolated;
        if (!(gameLoader instanceof ModuleClassLoader moduleClassLoader)) {
            throw new IllegalStateException("game layer loader is not ModuleClassLoader: " + gameLoader);
        }
        Configuration configuration = gameLayer.configuration();

        Map<String, Object> resolvedRoots = new HashMap<>();
        Object roots = UnsafeAccess.get(moduleClassLoader, ModuleClassLoader.class, "resolvedRoots");
        if (roots instanceof Map<?, ?> map) {
            map.forEach((k, v) -> resolvedRoots.put(String.valueOf(k), v));
        }

        Map<String, Object> packageLookup = new HashMap<>();
        Object packages = UnsafeAccess.get(moduleClassLoader, ModuleClassLoader.class, "packageLookup");
        if (packages instanceof Map<?, ?> map) {
            map.forEach((k, v) -> packageLookup.put(String.valueOf(k), v));
        }

        return new Snapshot(new HashSet<>(gameLayer.modules()),
                new HashMap<>(UnsafeAccess.get(gameLayer, ModuleLayer.class, "nameToModule")),
                new HashSet<>(configuration.modules()),
                new HashMap<>(UnsafeAccess.get(configuration, Configuration.class, "nameToModule")),
                resolvedRoots, packageLookup, new HashMap<>(UnsafeAccess.get(
                        moduleClassLoader, ModuleClassLoader.class, "parentLoaders")));
    }

    public static void restore(Snapshot snapshot) throws Throwable {
        restore(snapshot, null);
    }

    static void restore(Snapshot snapshot, IsolatedLoader isolated) throws Throwable {
        var gameLayer = isolated == null ? FMLLoader.getGameLayer() : isolated.layer();
        ClassLoader gameLoader = isolated == null ? gameLayer.findLoader("neoforge") : isolated;
        if (!(gameLoader instanceof ModuleClassLoader moduleClassLoader)) {
            throw new IllegalStateException("game layer loader is not ModuleClassLoader: " + gameLoader);
        }
        Configuration configuration = gameLayer.configuration();

        UnsafeAccess.set(gameLayer, ModuleLayer.class, "modules", new HashSet<>(snapshot.modules()));
        UnsafeAccess.set(gameLayer, ModuleLayer.class, "nameToModule",
                new HashMap<>(snapshot.nameToModule()));
        UnsafeAccess.set(configuration, Configuration.class, "modules",
                new HashSet<>(snapshot.configurationModules()));
        UnsafeAccess.set(configuration, Configuration.class, "nameToModule",
                new HashMap<>(snapshot.configurationNameToModule()));
        UnsafeAccess.set(moduleClassLoader, ModuleClassLoader.class, "resolvedRoots",
                new HashMap<>(snapshot.resolvedRoots()));
        UnsafeAccess.set(moduleClassLoader, ModuleClassLoader.class, "packageLookup",
                new HashMap<>(snapshot.packageLookup()));
        UnsafeAccess.set(moduleClassLoader, ModuleClassLoader.class, "parentLoaders",
                new HashMap<>(snapshot.parentLoaders()));
        UnsafeAccess.set(gameLayer, ModuleLayer.class, "servicesCatalog", null);
    }

    public static Set<String> addToGameLayer(java.util.Collection<ModFileInfo> newFiles) throws Throwable {
        return addToGameLayer(newFiles, java.util.List.of());
    }

    /**
     * @param newFiles   mod files that carry a mods.toml (they also get a ModContainer)
     * @param extraJars  jars without a mod definition — a mod's {@code META-INF/jarjar}
     *                   libraries. They only need to be resolvable as modules; see
     *                   {@link JarInJar}.
     */
    public static Set<String> addToGameLayer(java.util.Collection<ModFileInfo> newFiles,
                                             java.util.Collection<SecureJar> extraJars) throws Throwable {
        return addToLayer(newFiles, extraJars, null);
    }

    static Set<String> addToLayer(java.util.Collection<ModFileInfo> newFiles,
                                  java.util.Collection<SecureJar> extraJars,
                                  IsolatedLoader isolated) throws Throwable {
        var gameLayer = isolated == null ? FMLLoader.getGameLayer() : isolated.layer();
        ClassLoader gameLoader = isolated == null ? gameLayer.findLoader("neoforge") : isolated;
        Map<String, Module> defined = isolated == null ? DEFINED_MODULES : isolated.modules;
        Map<String, Path> definedPaths = isolated == null ? DEFINED_PATHS : isolated.paths;
        if (!(gameLoader instanceof ModuleClassLoader moduleClassLoader)) {
            throw new IllegalStateException("game layer loader is not ModuleClassLoader: " + gameLoader);
        }
        Configuration configuration = gameLayer.configuration();

        Set<Module> modules = new HashSet<>(gameLayer.modules());
        Map<String, Module> nameToModule = new HashMap<>(
                UnsafeAccess.get(gameLayer, ModuleLayer.class, "nameToModule"));

        Set<ResolvedModule> configurationModules = new HashSet<>(configuration.modules());
        Map<String, ResolvedModule> configurationNameToModule = new HashMap<>();
        for (ResolvedModule resolved : configurationModules) {
            configurationNameToModule.put(resolved.name(), resolved);
        }

        Map<String, Object> resolvedRoots = new HashMap<>();
        Object roots = UnsafeAccess.get(moduleClassLoader, ModuleClassLoader.class, "resolvedRoots");
        if (roots instanceof Map<?, ?> map) {
            map.forEach((k, v) -> resolvedRoots.put(String.valueOf(k), v));
        } else {
            for (ResolvedModule resolved : configurationModules) {
                resolvedRoots.put(resolved.name(), resolved.reference());
            }
        }

        Map<String, ResolvedModule> packageLookup = new HashMap<>();
        Object packages = UnsafeAccess.get(moduleClassLoader, ModuleClassLoader.class, "packageLookup");
        if (packages instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                if (v instanceof ResolvedModule resolved) {
                    packageLookup.put(String.valueOf(k), resolved);
                }
            });
        } else {
            for (ResolvedModule resolved : configurationModules) {
                for (String pkg : resolved.reference().descriptor().packages()) {
                    packageLookup.put(pkg, resolved);
                }
            }
        }

        MethodHandle moduleCtor = UnsafeAccess.trusted().findConstructor(
                Module.class,
                MethodType.methodType(void.class, ModuleLayer.class, ClassLoader.class,
                        ModuleDescriptor.class, URI.class));
        MethodHandle resolvedCtor = UnsafeAccess.trusted().findConstructor(
                ResolvedModule.class,
                MethodType.methodType(void.class, Configuration.class, ModuleReference.class));

        Set<Module> added = new HashSet<>();
        Set<String> addedNames = new HashSet<>();

        record Source(SecureJar jar, ModuleReference reference, boolean extra) {
        }
        List<Source> sources = new ArrayList<>();
        for (ModFileInfo modFileInfo : newFiles) {
            ModFile modFile = (ModFile) modFileInfo.getFile();
            SecureJar secureJar = modFile.getSecureJar();
            for (ModuleReference reference : JarModuleFinder.of(secureJar).findAll()) {
                sources.add(new Source(secureJar, reference, false));
            }
        }
        for (SecureJar extraJar : extraJars) {
            for (ModuleReference reference : JarModuleFinder.of(extraJar).findAll()) {
                sources.add(new Source(extraJar, reference, true));
            }
        }

        // ModuleClassLoader searches local packages before delegating to a parent.
        // An injected copy can shadow classes already resolved by the running JVM.
        Map<String, ClassLoader> parentLoaders = UnsafeAccess.get(moduleClassLoader,
                ModuleClassLoader.class, "parentLoaders");
        List<Source> newSources = new ArrayList<>();
        Map<String, Source> plannedPackages = new HashMap<>();
        for (Source source : sources) {
            ModuleDescriptor descriptor = source.reference().descriptor();
            Module active = isolated == null
                    ? gameLayer.findModule(descriptor.name()).orElse(null)
                    : nameToModule.get(descriptor.name());
            Path incoming = source.jar().getPrimaryPath();
            if (active != null && (isolated != null || active != defined.get(descriptor.name()))) {
                Path existing = moduleArchive(active);
                if (source.extra() && sameArchive(incoming, existing)) {
                    ModReloader.LOGGER.info("[MCM8] Reusing existing library {}", descriptor.name());
                    continue;
                }
                String activeName = existing == null ? active.getName() : existing.getFileName().toString();
                throw new ModuleConflict(activeName + " is already loaded and conflicts with " + incoming.getFileName());
            }

            for (String pkg : descriptor.packages()) {
                ClassLoader parent = parentLoaders.get(pkg);
                if (parent != null && parent != gameLoader && isolated == null) {
                    throw new ModuleConflict(incoming.getFileName() + " would replace the already loaded library package "
                            + pkg + " in " + parent.getName());
                }
                Source previous = plannedPackages.putIfAbsent(pkg, source);
                ResolvedModule owner = packageLookup.get(pkg);
                if (isolated != null && (previous != null || owner != null)) {
                    throw new ModuleConflict(incoming.getFileName() + " overlaps an isolated library package " + pkg);
                }
                boolean shadowsActive = source.extra() && owner != null && !owner.name().equals(descriptor.name());
                boolean sharesNewPackage = previous != null && (source.extra() || previous.extra())
                        && !previous.jar().getPrimaryPath().equals(incoming);
                if (shadowsActive || sharesNewPackage) {
                    throw new ModuleConflict(incoming.getFileName() + " overlaps another module's package " + pkg);
                }
            }
            newSources.add(source);
        }

        for (Source source : newSources) {
            SecureJar secureJar = source.jar();
            ModuleReference reference = source.reference();
            String moduleName = reference.descriptor().name();
            Module module = defined.get(moduleName);
            Path primaryPath = secureJar.getPrimaryPath();
            if (module == null) {
                module = (Module) moduleCtor.invoke(gameLayer, moduleClassLoader,
                        reference.descriptor(), reference.location().orElseThrow());
                defined.put(moduleName, module);
                definedPaths.put(moduleName, primaryPath);
            } else {
                Path previous = definedPaths.get(moduleName);
                if (previous != null && !previous.equals(primaryPath)) {
                    throw new IllegalStateException("Module name " + moduleName
                            + " was already used by " + previous
                            + "; restart is required to load " + primaryPath);
                }
            }
            ResolvedModule resolved = (ResolvedModule) resolvedCtor.invoke(configuration, reference);

            modules.add(module);
            added.add(module);
            addedNames.add(reference.descriptor().name());

            nameToModule.put(reference.descriptor().name(), module);
            nameToModule.put(secureJar.name(), module);
            configurationModules.add(resolved);
            configurationNameToModule.put(reference.descriptor().name(), resolved);
            configurationNameToModule.put(secureJar.name(), resolved);
            resolvedRoots.put(reference.descriptor().name(), reference);
            for (String pkg : reference.descriptor().packages()) {
                if (source.extra()) {
                    // A bundled library must never shadow the mod's own packages:
                    // the mod jar is the primary owner of a package it also ships.
                    ResolvedModule previous = packageLookup.putIfAbsent(pkg, resolved);
                    if (previous != null && !previous.name().equals(resolved.name())) {
                        ModReloader.LOGGER.warn(
                                "[ModReloader] nested jar {} claims package {} which already belongs "
                                        + "to {}; keeping the existing owner",
                                secureJar.name(), pkg, previous.name());
                    }
                } else {
                    packageLookup.put(pkg, resolved);
                }
            }
        }

        // The new modules must read the game modules, and the game modules must
        // read the new modules (FML reflects into mod classes).
        Instrumentation instrumentation = JvmAccess.get();
        // net.neoforged.bus / fml_loader live in the boot layer, not the game
        // layer, so collect every layer in the parent chain.
        Set<Module> readable = new HashSet<>(modules);
        java.util.ArrayDeque<ModuleLayer> layers = new java.util.ArrayDeque<>();
        layers.add(gameLayer);
        Set<ModuleLayer> seenLayers = new HashSet<>();
        while (!layers.isEmpty()) {
            ModuleLayer layer = layers.poll();
            if (!seenLayers.add(layer)) {
                continue;
            }
            readable.addAll(layer.modules());
            layers.addAll(layer.parents());
        }
        for (Module addedModule : added) {
            Set<Module> reads = new HashSet<>(readable);
            reads.remove(addedModule);
            instrumentation.redefineModule(addedModule, reads, Map.of(), Map.of(), Set.of(), Map.of());
        }
        for (Module module : modules) {
            if (added.contains(module)) {
                continue;
            }
            instrumentation.redefineModule(module, new HashSet<>(added), Map.of(), Map.of(), Set.of(), Map.of());
        }

        UnsafeAccess.set(gameLayer, ModuleLayer.class, "modules", modules);
        UnsafeAccess.set(gameLayer, ModuleLayer.class, "nameToModule", nameToModule);
        UnsafeAccess.set(configuration, Configuration.class, "modules", configurationModules);
        UnsafeAccess.set(configuration, Configuration.class, "nameToModule", configurationNameToModule);
        UnsafeAccess.set(moduleClassLoader, ModuleClassLoader.class, "resolvedRoots", resolvedRoots);
        UnsafeAccess.set(moduleClassLoader, ModuleClassLoader.class, "packageLookup", packageLookup);

        // Force the services catalog to be rebuilt on next access.
        UnsafeAccess.set(gameLayer, ModuleLayer.class, "servicesCatalog", null);

        return addedNames;
    }

    /** FML must find the mod's module. Its private libraries remain invisible to the game loader. */
    static void exposeMod(IsolatedLoader isolated, String name) {
        ModuleLayer game = FMLLoader.getGameLayer();
        ClassLoader loader = game.findLoader("neoforge");
        Module mod = isolated.layer().findModule(name).orElseThrow();
        Map<String, Module> names = new HashMap<>(UnsafeAccess.get(game, ModuleLayer.class, "nameToModule"));
        if (game.findModule(name).isPresent()) throw new ModuleConflict("Existing game module " + name);
        names.put(name, mod);
        Map<String, ResolvedModule> local = UnsafeAccess.get(loader, ModuleClassLoader.class, "packageLookup");
        Map<String, ClassLoader> parents = new HashMap<>(UnsafeAccess.get(
                loader, ModuleClassLoader.class, "parentLoaders"));
        for (String pkg : mod.getPackages()) {
            if (local.containsKey(pkg) || parents.putIfAbsent(pkg, isolated) != null) {
                throw new ModuleConflict("Existing game package " + pkg);
            }
        }
        UnsafeAccess.set(loader, ModuleClassLoader.class, "parentLoaders", parents);
        UnsafeAccess.set(game, ModuleLayer.class, "nameToModule", names);
    }

    private static Path moduleArchive(Module module) {
        return module.getLayer().configuration().findModule(module.getName())
                .flatMap(resolved -> resolved.reference().location())
                .map(ModuleInjector::archivePath)
                .orElse(null);
    }

    private static boolean sameArchive(Path incoming, Path existing) {
        if (existing == null || !Files.isRegularFile(existing)) return false;
        try {
            return Files.mismatch(incoming, existing) == -1;
        } catch (IOException ignored) {
            return false;
        }
    }

    public static Path archivePath(URI location) {
        try {
            if ("file".equals(location.getScheme())) return Path.of(location).toAbsolutePath().normalize();
            if ("union".equals(location.getScheme())) {
                String path = location.getPath();
                int delimiter = path.lastIndexOf('#');
                if (delimiter > 0) {
                    return Path.of(new URI("file", null, path.substring(0, delimiter), null))
                            .toAbsolutePath().normalize();
                }
            }
        } catch (URISyntaxException | IllegalArgumentException ignored) {
            // A non-file location cannot be compared against an incoming archive.
        }
        return null;
    }

}
