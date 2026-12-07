package dev.modreloader.hotadd;

import dev.modreloader.ModReloader;
import dev.modreloader.Platform;
import dev.modreloader.inspect.ModInspection;
import dev.modreloader.inspect.ModInspector;
import net.neoforged.bus.EventBus;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforgespi.language.IModInfo;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

/** Session-only switching for client mods whose behavior runs through the game event bus. */
public final class LiveSwitch {
    public enum Action { PREVIEW, OFF, ON, STATUS }

    public record Result(boolean ok, String message) {}

    private record Paused(ListenerGate gate, int listeners) {}

    private static final Map<String, Paused> PAUSED = new HashMap<>();
    private static final Map<String, ListenerGate> GATES = new HashMap<>();

    private LiveSwitch() {}

    public static synchronized boolean isPaused(String id) {
        return PAUSED.containsKey(id);
    }

    public static synchronized Result run(String id, Action action) {
        if (!Platform.isClient()) {
            return refused("Live switching is available on the client.");
        }
        Paused paused = PAUSED.get(id);
        if (action == Action.ON && paused != null) {
            paused.gate().setEnabled(true);
            PAUSED.remove(id);
            ModReloader.LOGGER.info("[MCM8] Resumed {} ({} listeners)", id, paused.listeners());
            return new Result(true, id + " client listeners resumed.");
        }

        ModList mods = ModList.get();
        if (!mods.isLoaded(id)) {
            return refused("There is no loaded mod with ID " + id + ".");
        }
        if (action == Action.STATUS || action == Action.ON || paused != null) {
            String status = paused == null ? "client listeners are unpaused."
                    : paused.listeners() + " client listeners are paused.";
            return new Result(true, id + ": " + status);
        }
        if (RunState.isDirty()) {
            return refused("The live loader needs a restart after a failed hot-add.");
        }
        if (Set.of(ModReloader.MOD_ID, "minecraft", "neoforge").contains(id)) {
            return refused(id + " is part of the runtime.");
        }
        if (!(NeoForge.EVENT_BUS instanceof EventBus bus)) {
            return refused("This NeoForge event bus is unsupported.");
        }

        try {
            var info = mods.getModFileById(id);
            if (info == null || info.getFile().getModInfos().size() != 1) {
                return refused("Live switching needs a JAR containing exactly one mod.");
            }
            Path path = info.getFile().getFilePath();
            if (!Files.isRegularFile(path)) {
                return refused("Live switching needs a packaged mod JAR.");
            }
            String reason = inspect(path, id);
            if (reason != null) {
                return refused(reason);
            }

            var dependents = mods.getMods().stream()
                    .filter(mod -> !mod.getModId().equals(id))
                    .filter(mod -> mod.getDependencies().stream().anyMatch(dep -> dep.getModId().equals(id)
                            && dep.getSide().isCorrectSide() && dep.getType() == IModInfo.DependencyType.REQUIRED))
                    .map(IModInfo::getModId)
                    .sorted()
                    .toList();
            if (!dependents.isEmpty()) {
                return refused("Required by loaded mods: " + String.join(", ", dependents));
            }

            Set<String> classes = info.getFile().getScanResult().getClasses().stream()
                    .map(data -> data.clazz())
                    .map(Type::getClassName)
                    .collect(Collectors.toUnmodifiableSet());
            ListenerGate gate = GATES.getOrDefault(id, new ListenerGate());
            int count = gate.install(bus, classes,
                    type -> type.getPackageName().startsWith("net.neoforged.neoforge.client.event"),
                    action == Action.OFF);
            if (count == 0) {
                return refused("No NeoForge client game-event listeners can be attributed to " + id + ".");
            }
            if (action == Action.PREVIEW) {
                return new Result(true, "Can pause " + count + " client game-event listeners for " + id + ".");
            }

            gate.setEnabled(false);
            GATES.put(id, gate);
            PAUSED.put(id, new Paused(gate, count));
            ModReloader.LOGGER.info("[MCM8] Paused {} ({} listeners)", id, count);
            return new Result(true, "Paused " + count + " client game-event listeners for " + id + ".");
        } catch (IOException | RuntimeException | LinkageError failure) {
            ModReloader.LOGGER.warn("[MCM8] Could not switch {}", id, failure);
            return refused("Could not switch " + id + ": " + failure.getMessage());
        }
    }

    private static Result refused(String reason) {
        return new Result(false, reason);
    }

    private static String inspect(Path path, String id) throws IOException {
        ModInspection inspection = ModInspector.inspect(path);
        if (!inspection.ok()) {
            return inspection.error();
        }
        if (inspection.mods().size() != 1 || !inspection.mods().getFirst().modId().equals(id)) {
            return "The mod metadata does not match the loaded mod.";
        }
        if (!inspection.clientSideOnly()) {
            return "The mod must declare clientSideOnly=true.";
        }
        if (inspection.tier() != ModInspection.Tier.PIN || inspection.accessTransformers()) {
            return "This mod uses mixins, access transformers, registry content, or native code. Restart to disable it.";
        }
        try (ZipFile zip = new ZipFile(path.toFile())) {
            boolean unsupported = zip.stream().map(entry -> entry.getName()).anyMatch(name ->
                    name.startsWith("data/") || name.startsWith("META-INF/services/")
                            || name.startsWith("META-INF/jarjar/") || name.equals("META-INF/coremods.json"));
            return unsupported ? "The mod ships datapacks, services, coremods, or bundled libraries." : null;
        }
    }
}
