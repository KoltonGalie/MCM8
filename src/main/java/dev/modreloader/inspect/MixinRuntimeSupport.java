package dev.modreloader.inspect;

/** Availability of the built-in connection to NeoForge's running Mixin processor. */
public final class MixinRuntimeSupport {
    public static final String MOD_ID = "mr";

    private MixinRuntimeSupport() {}

    public static boolean available() {
        return MixinRuntimeApi.probe().isEmpty();
    }

    public static String name() {
        return "NeoForge's live Mixin support";
    }

    public static String describe() {
        return available() ? "available" : "unavailable";
    }
}
