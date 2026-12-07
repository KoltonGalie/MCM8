package dev.modreloader.hotadd;

import dev.modreloader.ModReloader;
import dev.modreloader.inspect.AccessTransformerRules;
import dev.modreloader.reflect.JvmAccess;
import net.neoforged.accesstransformer.api.AccessTransformerEngine;
import net.neoforged.fml.loading.FMLLoader;
import org.antlr.v4.runtime.CharStreams;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import java.io.InputStreamReader;
import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipFile;

/** Applies AT rules at first definition when the complete set of targets is still unloaded. */
final class LoadTimeAccess {
    private LoadTimeAccess() {}

    static boolean supports(Path archive) {
        try {
            var targets = engine(archive).getTargets();
            return !targets.isEmpty() && firstLoaded(targets) == null;
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    static void install(Path archive, Rollback rollback) throws Exception {
        var engine = engine(archive);
        var targets = Set.copyOf(engine.getTargets());
        var instrumentation = JvmAccess.get();
        var gameLoader = gameLoader();
        var transformer = new ClassFileTransformer() {
            private final Set<String> changed = new HashSet<>();
            private boolean active = true;

            @Override
            public synchronized byte[] transform(Module module, ClassLoader loader, String name, Class<?> redefined,
                                                 ProtectionDomain domain, byte[] bytes) {
                if (!active || name == null || redefined != null || !gameModule(gameLoader, loader, module)) return null;
                Type type = Type.getObjectType(name);
                if (!targets.contains(type)) return null;
                try {
                    var reader = new ClassReader(bytes);
                    var node = new ClassNode();
                    reader.accept(node, 0);
                    if (!engine.transform(node, type)) return null;
                    var writer = new ClassWriter(reader, 0);
                    node.accept(writer);
                    byte[] transformed = writer.toByteArray();
                    changed.add(type.getClassName());
                    return transformed;
                } catch (RuntimeException | LinkageError failure) {
                    ModReloader.LOGGER.error("[MCM8] Access transformer failed for {}", name, failure);
                    return new byte[1];
                }
            }

            synchronized void deactivate() {
                active = false;
                if (!changed.isEmpty()) {
                    throw new IllegalStateException("Access flags changed at class definition: " + changed);
                }
            }
        };
        instrumentation.addTransformer(transformer);
        rollback.add("access rules for unloaded classes", () -> {
            instrumentation.removeTransformer(transformer);
            transformer.deactivate();
        });
        String loaded = firstLoaded(targets);
        if (loaded != null) throw new IllegalStateException(loaded + " is already loaded");
        ModReloader.LOGGER.info("[MCM8] Queued access transformers for {} unloaded targets in {}",
                targets.size(), archive.getFileName());
    }

    private static String firstLoaded(Set<Type> targets) {
        ClassLoader gameLoader = gameLoader();
        for (Class<?> type : JvmAccess.get().getAllLoadedClasses()) {
            if (gameModule(gameLoader, type.getClassLoader(), type.getModule())
                    && targets.contains(Type.getType(type))) {
                return type.getName();
            }
        }
        return null;
    }

    static String loadedTarget(Path archive) {
        try {
            var rules = AccessTransformerRules.read(archive).rules();
            ClassLoader loader = gameLoader();
            Set<String> loaded = new HashSet<>();
            for (Class<?> type : JvmAccess.get().getAllLoadedClasses()) {
                if (gameModule(loader, type.getClassLoader(), type.getModule())) loaded.add(type.getName());
            }
            return rules.stream().filter(rule -> loaded.contains(rule.targetClass()))
                    .sorted(java.util.Comparator.comparing(rule -> !rule.removeFinal() || !rule.method()))
                    .map(rule -> rule.targetClass().substring(rule.targetClass().lastIndexOf('.') + 1)
                            + (rule.member() == null ? "" : "." + rule.member()))
                    .findFirst().orElse(null);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static ClassLoader gameLoader() {
        return FMLLoader.getGameLayer().findLoader("neoforge");
    }

    private static boolean gameModule(ClassLoader game, ClassLoader owner, Module module) {
        return owner == game || (owner instanceof ModuleInjector.IsolatedLoader && module != null
                && module.isNamed() && FMLLoader.getGameLayer().findModule(module.getName()).orElse(null) == module);
    }

    private static AccessTransformerEngine engine(Path archive) throws Exception {
        var engine = AccessTransformerEngine.newEngine();
        try (var zip = new ZipFile(archive.toFile())) {
            for (String name : AccessTransformerRules.entries(archive)) {
                try (var reader = new InputStreamReader(zip.getInputStream(zip.getEntry(name)), StandardCharsets.UTF_8)) {
                    engine.loadAT(CharStreams.fromReader(reader));
                }
            }
        }
        return engine;
    }
}
