package dev.modreloader.hotadd;

import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.inspect.WrapperJars;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Resolves a distribution wrapper to the mod jar it carries.
 *
 * <p>The inspection half (is this a wrapper, which modIds does it bundle) lives
 * in {@link WrapperJars} so the watcher and this package can share it without
 * inverting the package layering. Extraction reuses {@link JarInJar}, which is
 * content-addressed and idempotent.
 */
public final class WrapperJar {
    private WrapperJar() {
    }

    /** The mod jar a wrapper carries. */
    public record Unwrapped(Path effective, String nestedPath, JarInJar.Result companions, String startupReason) {
    }

    /**
     * @return {@code null} when {@code jar} is not a wrapper
     */
    public static Unwrapped resolve(Path jar) throws IOException {
        return resolve(jar, JarInJar.extract(jar));
    }

    static Unwrapped resolve(Path jar, JarInJar.Result bundle) throws IOException {
        WrapperJars.Nested wrapper = WrapperJars.nestedMod(jar);
        if (wrapper == null) return null;
        String primary = JarInJar.checkedPath(wrapper.nestedPath());
        for (var mod : bundle.nested()) {
            if (!mod.declaresMod() || !mod.declaredPath().equals(primary)) continue;
            // extract() already traversed the whole distribution. Keep the primary's children
            // and its sibling libraries; only the primary itself is passed as the outer mod.
            var companions = new JarInJar.Result(bundle.nested().stream().filter(entry -> entry != mod).toList(),
                    bundle.skipped());
            return new Unwrapped(mod.file(), primary, companions, startupReason(jar, mod, companions));
        }
        throw new IOException("The declared mod payload could not be resolved: " + wrapper.nestedPath());
    }

    private static String startupReason(Path archive, JarInJar.Nested primary, JarInJar.Result bundle) throws IOException {
        var outerServices = InstallFiles.launchEntries(archive);
        if (!outerServices.isEmpty()) return InstallFiles.startupReason(outerServices);
        var primaryServices = InstallFiles.launchEntries(primary.file());
        if (!primaryServices.isEmpty()) return InstallFiles.startupReason(primaryServices);
        if (!bundle.skipped().isEmpty()) return "has unresolved bundled files: " + String.join(", ", bundle.skipped());
        for (var entry : bundle.nested()) {
            if (entry.declaredPath().startsWith(primary.declaredPath() + "!/")) continue;
            if (entry.declaresMod()) return "needs discovery of multiple sibling mod entry points at startup.";
            var services = InstallFiles.launchEntries(entry.file());
            if (!services.isEmpty() && InstallFiles.runtimeLanguageProviders(entry.file(), services).isEmpty()) {
                return "bundles " + entry.file().getFileName() + " which " + InstallFiles.startupReason(services);
            }
            if (!entry.manifestMixins().isEmpty()) return "bundles a sibling library with startup mixins.";
            try (var zip = new java.util.zip.ZipFile(entry.file().toFile())) {
                if (zip.getEntry("META-INF/accesstransformer.cfg") != null || zip.getEntry("META-INF/coremods.json") != null) {
                    return "bundles a sibling library with startup transformations.";
                }
            }
        }
        return null;
    }
}
