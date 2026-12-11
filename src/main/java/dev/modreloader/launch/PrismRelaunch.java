package dev.modreloader.launch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Lets Prism create a fresh launch script, including its selected account and current JVM settings. */
public final class PrismRelaunch {
    record Instance(Path executable, Path dataRoot, String id) {
        List<String> command() {
            return List.of(executable.toString(), "--dir", dataRoot.toString(), "--launch", id);
        }
    }

    private PrismRelaunch() {}

    static Optional<Path> launcher() {
        return ProcessHandle.current().parent().stream()
                .flatMap(parent -> java.util.stream.Stream.concat(java.util.stream.Stream.of(parent),
                        parent.parent().stream()))
                .flatMap(process -> process.info().command().stream())
                .map(Path::of)
                .filter(path -> {
                    String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                    return name.equals("prismlauncher.exe") || name.equals("prismlauncher");
                })
                .findFirst();
    }

    static Optional<Instance> instance(Path gameDir, Path executable) {
        Path folder = gameDir.toAbsolutePath().normalize().getParent();
        if (folder == null || folder.getParent() == null || folder.getParent().getParent() == null) {
            return Optional.empty();
        }
        Path root = folder.getParent().getParent();
        if (!Files.isRegularFile(folder.resolve("instance.cfg")) || !Files.isRegularFile(folder.resolve("mmc-pack.json"))
                || !Files.isRegularFile(root.resolve("prismlauncher.cfg"))
                || !folder.getParent().getFileName().toString().equalsIgnoreCase("instances")
                || !Files.isRegularFile(executable)) {
            return Optional.empty();
        }
        return Optional.of(new Instance(executable, root, folder.getFileName().toString()));
    }

    static Path installWorker(Path directory) throws IOException {
        for (Class<?> type : List.of(PrismRestartWorker.class, PrismRuntimeSwitch.class, PrismJavaSettings.class, UninstallWorker.class, SelfUpdateWorker.class)) {
            copyWorkerClass(directory, type);
        }
        return directory;
    }

    private static void copyWorkerClass(Path directory, Class<?> type) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        Path target = directory.resolve(resource);
        Files.createDirectories(target.getParent());
        try (var bytes = PrismRestartWorker.class.getResourceAsStream("/" + resource)) {
            if (bytes == null) throw new IOException("Cannot read the Prism restart helper.");
            Files.copy(bytes, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static Path resumeMarker(Path gameDir) {
        return gameDir.resolve("modreloader/prism-resume-ready");
    }

    public static boolean consumeResume(Path gameDir) throws IOException {
        Path marker = resumeMarker(gameDir);
        if (!Files.isRegularFile(marker)) return false;
        Instant issued = Files.getLastModifiedTime(marker).toInstant();
        Files.deleteIfExists(marker);
        Duration age = Duration.between(issued, Instant.now());
        return !age.isNegative() && age.compareTo(Duration.ofMinutes(5)) < 0;
    }
}
