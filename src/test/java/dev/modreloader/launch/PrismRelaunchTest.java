package dev.modreloader.launch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrismRelaunchTest {
    @Test
    void launcherCommandUsesTheInstanceFolderAndDataRoot(@TempDir Path root) throws Exception {
        Path launcher = Files.createFile(root.resolve("prismlauncher.exe"));
        Path folder = root.resolve("instances/NeoLive Testing");
        Path game = Files.createDirectories(folder.resolve("minecraft"));
        Files.createFile(folder.resolve("instance.cfg"));
        Files.createFile(folder.resolve("mmc-pack.json"));
        assertTrue(PrismRelaunch.instance(game, launcher).isEmpty());
        Files.createFile(root.resolve("prismlauncher.cfg"));
        assertEquals(List.of(launcher.toString(), "--dir", root.toString(), "--launch", "NeoLive Testing"),
                PrismRelaunch.instance(game, launcher).orElseThrow().command());
    }

    @Test
    void resumeMarkerIsFreshAndSingleUse(@TempDir Path root) throws Exception {
        Path marker = PrismRelaunch.resumeMarker(root);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "prism");
        assertTrue(PrismRelaunch.consumeResume(root));
        assertFalse(PrismRelaunch.consumeResume(root));

        Files.writeString(marker, "prism");
        Files.setLastModifiedTime(marker, FileTime.from(Instant.now().minusSeconds(360)));
        assertFalse(PrismRelaunch.consumeResume(root));
        assertFalse(Files.exists(marker));
    }

    @Test
    void workerWaitsForTheOriginalProcessBeforeInvokingTheLauncher(@TempDir Path root) throws Exception {
        Path testClasses = Path.of(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String java = ProcessHandle.current().info().command().orElseThrow();
        Path ready = root.resolve("ready");
        Path resume = root.resolve("resume");
        Path dispatched = root.resolve("dispatched");
        Path log = root.resolve("worker.log");
        Process parent = new ProcessBuilder(java, "-cp", testClasses.toString(), Probe.class.getName()).start();
        Process worker = null;
        try {
            var command = new ArrayList<>(List.of(java, "-cp", PrismRelaunch.installWorker(root).toString(),
                    PrismRestartWorker.class.getName(), Long.toString(parent.pid()), ready.toString(), resume.toString(),
                    java, "-cp", testClasses.toString(), Probe.class.getName(), dispatched.toString(),
                    "NeoLive Testing"));
            worker = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            awaitFile(ready);
            assertFalse(Files.exists(dispatched));
            assertFalse(Files.exists(resume));
            parent.destroy();
            assertTrue(parent.waitFor(5, TimeUnit.SECONDS));
            assertTrue(worker.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, worker.exitValue(), Files.readString(log));
            awaitFile(dispatched);
            assertEquals("NeoLive Testing", Files.readString(dispatched));
            assertEquals("prism", Files.readString(resume));
        } finally {
            parent.destroyForcibly();
            if (worker != null && worker.isAlive()) worker.destroyForcibly();
        }
    }

    private static void awaitFile(Path path) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(path) && Files.size(path) > 0) return;
            Thread.sleep(30);
        }
        throw new AssertionError("No marker contents written to " + path);
    }

    public static final class Probe {
        public static void main(String[] args) throws Exception {
            if (args.length == 0) {
                Thread.sleep(60_000);
            } else {
                Files.writeString(Path.of(args[0]), args[1]);
            }
        }
    }
}
