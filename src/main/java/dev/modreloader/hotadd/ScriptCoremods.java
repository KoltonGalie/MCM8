package dev.modreloader.hotadd;

import cpw.mods.modlauncher.api.ITransformer;
import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.coremod.CoreMod;
import net.neoforged.coremod.CoreModScriptingEngine;
import net.neoforged.coremod.ICoreModScriptSource;
import net.neoforged.fml.loading.moddiscovery.CoreModFile;

import java.lang.invoke.MethodType;
import java.util.List;

/** Runs scripts with the same engine and resource adapter that FML uses at launch. */
final class ScriptCoremods {
    private ScriptCoremods() {}

    static List<ITransformer<?>> load(List<CoreModFile> files) throws Throwable {
        var engine = new CoreModScriptingEngine();
        var sourceType = Class.forName("net.neoforged.fml.loading.CoreModScriptLoader$ScriptSourceAdapter",
                false, CoreModFile.class.getClassLoader());
        var adapter = UnsafeAccess.trusted().findConstructor(sourceType,
                MethodType.methodType(void.class, CoreModFile.class));
        for (var file : files) {
            engine.loadCoreMod((ICoreModScriptSource) adapter.invoke(file));
        }
        List<ITransformer<?>> transformers = engine.initializeCoreMods();
        List<CoreMod> scripts = UnsafeAccess.get(engine, CoreModScriptingEngine.class, "coreMods");
        for (CoreMod script : scripts) {
            if (script.hasError()) {
                throw new IllegalStateException(script.getDebugSource(), script.getError());
            }
        }
        return transformers;
    }
}
