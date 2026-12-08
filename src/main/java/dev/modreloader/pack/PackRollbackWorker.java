package dev.modreloader.pack;

import com.google.gson.Gson;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Restores a failed reconnect only after Minecraft and its config watchers have exited. */
public final class PackRollbackWorker {
    private PackRollbackWorker() {}

    public static void main(String[] args) throws IOException {
        var transaction = new PackTransaction(Path.of(args[0]));
        var parent = ProcessHandle.of(Long.parseLong(args[1]));
        Files.writeString(Path.of(args[2]), "ready");
        parent.ifPresent(process -> process.onExit().join());
        transaction.rollback();
    }

    public static void start(Path game) throws IOException {
        var transaction = new PackTransaction(game);
        Path work = transaction.safe("modreloader/pack/rollback-worker");
        for (var type : List.of(PackRollbackWorker.class, PackTransaction.class, PackManifest.class, PackHttp.class))
            copyClasses(type, work);
        String classPath = installGson(work);

        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path javaw = bin.resolve("javaw.exe");
        Path java = Files.isRegularFile(javaw) ? javaw : bin.resolve("java");
        Path ready = transaction.safe("modreloader/pack/rollback-worker/ready");
        Files.deleteIfExists(ready);
        var worker = new ProcessBuilder(java.toString(), "-cp", classPath, PackRollbackWorker.class.getName(),
                game.toAbsolutePath().toString(), Long.toString(ProcessHandle.current().pid()), ready.toString())
                .directory(game.toFile()).redirectErrorStream(true)
                .redirectOutput(transaction.safe("modreloader/pack/rollback-worker.log").toFile()).start();
        boolean started = false;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (worker.isAlive() && System.nanoTime() < deadline) {
                if (Files.isRegularFile(ready)) {
                    started = true;
                    return;
                }
                Thread.sleep(50);
            }
            throw new IOException("The pack recovery worker did not start.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Pack recovery was interrupted.", interrupted);
        } finally {
            if (!started) worker.destroy();
            Files.deleteIfExists(ready);
        }
    }

    private static String installGson(Path work) throws IOException {
        try {
            Path source = Path.of(Gson.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (source.getFileSystem().equals(work.getFileSystem())) return work + java.io.File.pathSeparator + source;

            // NeoForge exposes its libraries through a virtual filesystem. Copy the package for the plain JVM.
            Path gson = source.resolve("com/google/gson");
            try (var classes = Files.walk(gson)) {
                for (Path entry : classes.filter(path -> path.getFileName().toString().endsWith(".class")).toList()) {
                    Path target = work.resolve(source.relativize(entry).toString());
                    Files.createDirectories(target.getParent());
                    Files.copy(entry, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (URISyntaxException | RuntimeException failure) {
            throw new IOException("Cannot locate the Gson library for pack recovery.", failure);
        }
        return work.toString();
    }

    private static void copyClasses(Class<?> type, Path work) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        try (var bytes = type.getResourceAsStream("/" + resource)) {
            if (bytes == null) throw new IOException("Missing pack recovery class " + type.getName());
            Path target = work.resolve(resource);
            Files.createDirectories(target.getParent());
            Files.copy(bytes, target, StandardCopyOption.REPLACE_EXISTING);
        }
        for (var nested : type.getDeclaredClasses()) copyClasses(nested, work);
    }
}
