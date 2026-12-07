package dev.modreloader.inspect;

import dev.modreloader.reflect.UnsafeAccess;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.ext.Extensions;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IMixinService;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Access to the running NeoForge Mixin processor without a second Mixin agent. */
public final class MixinRuntimeApi {
    private static volatile Hooks hooks;

    private record Hooks(MethodHandle processor, MethodHandle active, MethodHandle pending,
                         MethodHandle select, MethodHandle prepare, MethodHandle service, MethodHandle setService) {}

    private MixinRuntimeApi() {}

    public static List<String> probe() {
        try {
            resolve();
            return List.of();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failure) {
            return List.of("Active Mixin processor: " + failure);
        }
    }

    public static IMixinTransformer getTransformer() {
        if (MixinEnvironment.getCurrentEnvironment().getActiveTransformer() instanceof IMixinTransformer transformer) {
            return transformer;
        }
        throw new IllegalStateException("NeoForge has not installed an active Mixin transformer");
    }

    public static void onSelect(IMixinConfig config) {
        invoke(hooks().select(), config);
    }

    public static void prepare(IMixinConfig config, IMixinTransformer transformer) {
        Hooks hooks = hooks();
        IMixinService original = (IMixinService) invoke(hooks.service(), config);
        IClassTracker tracker = original.getClassTracker();
        if (tracker == null) {
            invoke(hooks.prepare(), config, transformer.getExtensions());
            return;
        }

        // The startup check assumes a loaded target cannot be mixed later. Scope the
        // exception to this config's prepare call; the engine still checks the actual
        // loaded class and validates its replacement before redefining it.
        var preparing = new AtomicReference<>(Thread.currentThread());
        IClassTracker duringPreparation = new IClassTracker() {
            @Override
            public void registerInvalidClass(String name) {
                tracker.registerInvalidClass(name);
            }

            @Override
            public boolean isClassLoaded(String name) {
                return Thread.currentThread() != preparing.get() && tracker.isClassLoaded(name);
            }

            @Override
            public String getClassRestrictions(String name) {
                return tracker.getClassRestrictions(name);
            }
        };
        IMixinService service = (IMixinService) Proxy.newProxyInstance(
                IMixinService.class.getClassLoader(), new Class<?>[]{IMixinService.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getClassTracker")) {
                        return duringPreparation;
                    }
                    try {
                        return method.invoke(original, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
        invoke(hooks.setService(), config, service);
        try {
            invoke(hooks.prepare(), config, transformer.getExtensions());
        } finally {
            preparing.set(null);
            invoke(hooks.setService(), config, original);
        }
    }

    public static Object getProcessor(IMixinTransformer transformer) {
        return invoke(hooks().processor(), transformer);
    }

    public static List<Object> getConfigs(Object processor) {
        return new ArrayList<>(configs(hooks().active(), processor));
    }

    public static List<Object> getPendingConfigs(Object processor) {
        return new ArrayList<>(configs(hooks().pending(), processor));
    }

    public static void setConfigs(Object processor, List<Object> configs) {
        replace(configs(hooks().active(), processor), configs);
    }

    public static void setPendingConfigs(Object processor, List<Object> configs) {
        replace(configs(hooks().pending(), processor), configs);
    }

    public static void addIntoProcessor(Object processor, IMixinConfig config) {
        List<Object> active = configs(hooks().active(), processor);
        if (!active.contains(config)) {
            active.add(config);
        }
        configs(hooks().pending(), processor).remove(config);
    }

    private static synchronized Hooks resolve() throws ReflectiveOperationException {
        if (hooks != null) return hooks;
        Class<?> transformer = getTransformer().getClass();
        ClassLoader loader = transformer.getClassLoader();
        String prefix = "org.spongepowered.asm.mixin.transformer.";
        Class<?> processor = Class.forName(prefix + "MixinProcessor", false, loader);
        Class<?> config = Class.forName(prefix + "MixinConfig", false, loader);
        var lookup = UnsafeAccess.trusted();
        hooks = new Hooks(
                lookup.findGetter(transformer, "processor", processor),
                lookup.findGetter(processor, "configs", List.class),
                lookup.findGetter(processor, "pendingConfigs", List.class),
                lookup.findVirtual(config, "onSelect", MethodType.methodType(void.class)),
                lookup.findVirtual(config, "prepare", MethodType.methodType(void.class, Extensions.class)),
                lookup.findGetter(config, "service", IMixinService.class),
                lookup.findSetter(config, "service", IMixinService.class));
        return hooks;
    }

    private static Hooks hooks() {
        try {
            return hooks != null ? hooks : resolve();
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Unable to access the active Mixin processor", failure);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> configs(MethodHandle getter, Object processor) {
        return (List<Object>) invoke(getter, processor);
    }

    private static void replace(List<Object> target, List<Object> replacement) {
        target.clear();
        target.addAll(replacement);
    }

    private static Object invoke(MethodHandle handle, Object... arguments) {
        try {
            return handle.invokeWithArguments(arguments);
        } catch (Throwable failure) {
            throw new IllegalStateException("Active Mixin processor call failed: " + failure, failure);
        }
    }
}
