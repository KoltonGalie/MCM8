package dev.modreloader.launch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Runs in a plain JVM while Prism's current game process shuts down. */
public final class PrismRestartWorker {
    private PrismRestartWorker() {}

    public static void main(String[] args) throws Exception {
        long pid = Long.parseLong(args[0]);
        Path ready = Path.of(args[1]);
        Path resume = Path.of(args[2]);
        ProcessHandle parent = ProcessHandle.of(pid).filter(ProcessHandle::isAlive).orElseThrow();
        Files.writeString(ready, Long.toString(ProcessHandle.current().pid()));
        parent.onExit().get(60, TimeUnit.SECONDS);
        // Prism handles game exit asynchronously. Give it time to unlock the instance before the request.
        Thread.sleep(2_000);
        Files.writeString(resume, "prism");
        try {
            new ProcessBuilder(Arrays.asList(args).subList(3, args.length)).inheritIO().start();
        } catch (Exception e) {
            Files.deleteIfExists(resume);
            throw e;
        }
    }
}
