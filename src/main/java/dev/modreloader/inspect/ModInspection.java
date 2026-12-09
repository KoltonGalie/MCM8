package dev.modreloader.inspect;

import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.apache.maven.artifact.versioning.InvalidVersionSpecificationException;
import org.apache.maven.artifact.versioning.VersionRange;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

/**
 * Lightweight, read-only preflight result for a candidate jar.
 *
 * <p>This is a prediction for the UI. It is not a proof that the mod can be
 * hot-added: pin/fei can still fail, and guifei/huanghou are deliberately not attempted.
 */
public record ModInspection(Path jar, String fileName, List<Mod> mods, Tier tier,
                            boolean mixins, boolean registry, boolean nativeCode,
                            boolean alreadyLoaded, boolean clientSideOnly,
                            boolean accessTransformers,
                            List<Dependency> dependencies, List<String> notes, String error) {

    /**
     * Hot-add tiers. The names are the project's own ranks; there is no numeric
     * tier id — T0/T1 (resources/data) are vanilla capabilities and not part of
     * this model.
     */
    public enum Tier {
        PIN("pin"),
        FEI("fei"),
        GUIFEI("guifei"),
        HUANGHOU("huanghou");

        private final String id;

        Tier(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        public String key() {
            return "modreloader.tier." + id;
        }
    }

    public record Mod(String modId, String name, String version) {
    }

    public record Dependency(String modId, VersionRange constraint, boolean required, boolean satisfied) {
        public Dependency(String modId, String declaredRange, boolean required, boolean satisfied) {
            this(modId, parseRange(declaredRange), required, satisfied);
        }

        private static VersionRange parseRange(String range) {
            try {
                return range.isBlank() ? null : VersionRange.createFromVersionSpec(range);
            } catch (InvalidVersionSpecificationException invalid) {
                throw new IllegalArgumentException("Invalid mod dependency range " + range, invalid);
            }
        }

        public String versionRange() {
            return constraint == null ? "" : constraint.toString();
        }

        public boolean accepts(String version) {
            return constraint == null || !constraint.hasRestrictions()
                    || constraint.containsVersion(new DefaultArtifactVersion(version));
        }
    }

    public boolean ok() {
        return error == null;
    }

    public boolean canHotLoad() {
        return canHotLoad(false, false);
    }

    /**
     * @param allowRegistryContent true when the registry-adaptation path is available;
     *                             guifei content is still experimental and add-only.
     */
    public boolean canHotLoad(boolean allowRegistryContent) {
        return canHotLoad(allowRegistryContent, false);
    }

    /**
     * @param allowRegistryContent        true when the registry-adaptation path is available;
     *                                    guifei content is still experimental and add-only.
     * @param allowLateAccessTransformers true when {@code -Dmodreloader.lateAt=true} is set, i.e.
     *                                    the experimental JBR path that applies a mod's access
     *                                    transformers to already-loaded classes before its own
     *                                    classes load. Off by default: FML applies ATs only while
     *                                    it loads classes, so on a stock JVM an AT is a hard gate.
     *                                    Keep this in sync with the engine's VALIDATE check.
     */
    public boolean canHotLoad(boolean allowRegistryContent, boolean allowLateAccessTransformers) {
        return canHotLoad(allowRegistryContent, allowLateAccessTransformers, id -> false);
    }

    public boolean canHotLoad(boolean allowRegistryContent, boolean allowLateAccessTransformers,
                              Predicate<String> providedByEarlierInstall) {
        if (!ok() || alreadyLoaded || tier == Tier.HUANGHOU) {
            return false;
        }
        if (accessTransformers && !allowLateAccessTransformers) {
            return false;
        }
        if (tier == Tier.GUIFEI && !allowRegistryContent) {
            return false;
        }
        for (Dependency dependency : dependencies) {
            if (dependency.required() && !dependency.satisfied()
                    && !providedByEarlierInstall.test(dependency.modId())) {
                return false;
            }
        }
        if (tier == Tier.FEI || (tier == Tier.GUIFEI && mixins)) {
            // MixinSupport checks each loaded target during preparation. Stock Java
            // can apply body changes and move supported private methods into helpers.
            return MixinRuntimeSupport.available();
        }
        return true;
    }

    /** Whether this mod needs live Mixin support that is unavailable. */
    public boolean mixinRuntimeMissing() {
        return (tier == Tier.FEI || (tier == Tier.GUIFEI && mixins)) && !MixinRuntimeSupport.available();
    }

    public String blockReason() {
        if (!ok()) {
            return error;
        }
        if (alreadyLoaded) {
            return "already loaded; updating requires a restart";
        }
        if (tier == Tier.GUIFEI) {
            return "registry content: requires restart/soft restart";
        }
        if (tier == Tier.HUANGHOU) {
            return "bundled native libraries require a full restart";
        }
        for (Dependency dependency : dependencies) {
            if (dependency.required() && !dependency.satisfied()) {
                return "missing dependency: " + dependency.modId() + " " + dependency.versionRange();
            }
        }
        if ((tier == Tier.FEI || (tier == Tier.GUIFEI && mixins)) && !JbrSupport.available()) {
            return "the running JVM supports method body changes and eligible private members; "
                    + "other class changes may need enhanced redefinition" + JbrSupport.hint();
        }
        if (mixinRuntimeMissing()) {
            return "fei-tier mixins require " + MixinRuntimeSupport.name() + " to be available";
        }
        return null;
    }

    public String summary() {
        if (!ok()) {
            return fileName + " · " + error;
        }
        String ids = mods.stream()
                .map(mod -> mod.modId() + " " + mod.version())
                .reduce((a, b) -> a + ", " + b)
                .orElse("?");
        return ids + " · " + tier.id() + (mixins ? " · mixins" : "")
                + (registry ? " · registry" : "") + (nativeCode ? " · native" : "");
    }
}
