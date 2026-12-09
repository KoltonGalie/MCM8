package dev.modreloader.launch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Standalone worker for a player-approved persistent runtime switch. No Minecraft or launcher credentials. */
public final class PrismRuntimeSwitch {
    private static final String ACK = "prism-java-confirmation";

    private PrismRuntimeSwitch() {}

    static void acknowledge(Path game) throws IOException {
        Path marker = game.resolve("modreloader/relaunch").resolve(ACK);
        if (!Files.isRegularFile(marker) || Files.size(marker) != 36) return;
        String id = Files.readString(marker);
        if (UUID.fromString(id).toString().equals(id)) Files.writeString(marker, "ready " + id);
    }

    public static void main(String[] args) throws Exception {
        Path game = Path.of("").toAbsolutePath();
        Path cfg = game.getParent().resolve("instance.cfg");
        Path ready = Path.of(args[1]);
        Path work = ready.getParent();
        try (var channel = java.nio.channels.FileChannel.open(work.resolve("prism-java.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("Another Prism runtime switch is still pending.");
            switchRuntime(args, cfg, ready, work);
        }
    }

    private static void switchRuntime(String[] args, Path cfg, Path ready, Path work) throws Exception {
        Path targetJava = Path.of(args[3]);
        Path global = Path.of(args[6]).resolve("prismlauncher.cfg");
        List<String> launch = List.of(args).subList(4, args.length);
        String globalSettings = Files.readString(global);
        String initial = Files.readString(cfg);
        PrismJavaSettings.enable(initial, globalSettings, targetJava);
        // Check that both the runtime and the configuration directory are usable before the game closes.
        Process probe = new ProcessBuilder(targetJava.toString(), PrismJavaSettings.FLAG, "-version").inheritIO().start();
        if (!probe.waitFor(15, TimeUnit.SECONDS) || probe.exitValue() != 0) {
            probe.destroyForcibly();
            throw new IOException("JetBrains Runtime could not start with enhanced redefinition.");
        }
        Path backup = Files.createTempFile(work, "prism-instance-before-java-", ".cfg");
        Files.writeString(backup, PrismJavaSettings.backup(initial));
        if (!Files.isWritable(cfg) || !Files.isWritable(cfg.getParent())) throw new IOException("Prism instance is read-only.");
        PrismRestartWorker.awaitExit(args[0], ready);
        // Prism saves playtime and other settings while handling the previous game's exit.
        launchAndConfirm(cfg, global, targetJava, work, backup, Path.of(args[2]), launch, TimeUnit.MINUTES.toSeconds(5));
    }

    static void launchAndConfirm(Path cfg, Path global, Path targetJava, Path work, Path backup, Path resume,
                                 List<String> launch, long timeoutSeconds) throws Exception {
        String before = Files.readString(cfg);
        String updated = PrismJavaSettings.enable(before, Files.readString(global), targetJava);
        Files.writeString(backup, PrismJavaSettings.backup(before));
        String id = UUID.randomUUID().toString();
        Path ack = work.resolve(ACK);
        Files.writeString(ack, id);
        try {
            PrismJavaSettings.write(cfg, before, updated);
            Files.writeString(resume, "prism");
            Process request = new ProcessBuilder(launch).inheritIO().start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (System.nanoTime() < deadline) {
                if (Files.exists(ack) && ("ready " + id).equals(Files.readString(ack))) return;
                if (!request.isAlive() && request.exitValue() != 0) break;
                Thread.sleep(500);
            }
            throw new IOException("Prism did not start MCM8 on enhanced Java. Backup: " + backup);
        } catch (Exception e) {
            String current = Files.readString(cfg);
            PrismJavaSettings.write(cfg, current, PrismJavaSettings.restore(current, before, updated));
            Files.deleteIfExists(resume);
            throw e;
        } finally {
            Files.deleteIfExists(ack);
        }
    }
}
