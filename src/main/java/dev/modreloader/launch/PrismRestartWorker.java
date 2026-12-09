package dev.modreloader.launch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Runs in a plain JVM while Prism's current game process shuts down. */
public final class PrismRestartWorker {
    private PrismRestartWorker() {}

    static void awaitExit(String pid, Path ready) throws Exception {
        ProcessHandle parent = ProcessHandle.of(Long.parseLong(pid)).filter(ProcessHandle::isAlive).orElseThrow();
        Files.writeString(ready, Long.toString(ProcessHandle.current().pid()));
        parent.onExit().get(120, TimeUnit.SECONDS);
        Thread.sleep(2_000); // Prism saves instance settings and unlocks the previous session.
    }

    public static void main(String[] args) throws Exception {
        Path ready = Path.of(args[1]);
        Path resume = Path.of(args[2]);
        awaitExit(args[0], ready);
        Files.writeString(resume, "prism");
        try {
            new ProcessBuilder(Arrays.asList(args).subList(3, args.length)).inheritIO().start();
        } catch (Exception e) {
            Files.deleteIfExists(resume);
            throw e;
        }
    }
}
