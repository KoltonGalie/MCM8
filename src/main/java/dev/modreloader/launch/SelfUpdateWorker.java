package dev.modreloader.launch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Runs from copied classes in a plain JVM, independent of both mod JARs. */
public final class SelfUpdateWorker {
    private SelfUpdateWorker() {}

    static Path directory(Path game) throws IOException {
        Path dir = game.toRealPath();
        for (String part : new String[]{"modreloader", "self-update"}) {
            dir = dir.resolve(part);
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.toRealPath().equals(dir))
                throw new IOException("Unsafe MCM8 update directory.");
        }
        return dir;
    }

    static Path replace(Path game, Path job, String name, String before, String after) throws IOException {
        Path stage = job.resolve("release.jar");
        if (!job.getParent().equals(directory(game)) || !job.equals(job.toRealPath())
                || !stage.equals(stage.toRealPath()) || !UninstallWorker.fingerprint(game, name).equals(before)
                || !hash(stage).equals(after)) throw new IOException("MCM8 files changed before replacement.");
        Path target = game.resolve("mods").resolve(name);
        Path backup = job.resolve("previous.jar");
        Files.copy(target, backup);
        if (!hash(backup).equals(before)) throw new IOException("Could not verify the MCM8 backup.");
        Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return backup;
    }

    private static String hash(Path path) throws IOException {
        try (var in = Files.newInputStream(path)) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var stream = new java.security.DigestInputStream(in, digest)) { stream.transferTo(java.io.OutputStream.nullOutputStream()); }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    public static void main(String[] args) throws Exception {
        Path game = Path.of("").toRealPath(), job = Path.of(args[1]);
        String name = args[2], before = args[3], after = args[4];
        Path dir = directory(game);
        if (!dir.equals(job.getParent()) || !job.toRealPath().equals(job)) throw new IOException("Invalid update job.");
        try (var channel = java.nio.channels.FileChannel.open(dir.resolve("update.lock"),
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("An update is already in progress.");
            PrismRestartWorker.awaitExit(args[0], job.resolve("ready"));
            Path ticket = dir.resolve("rejoin.txt");
            Files.move(job.resolve("rejoin.txt"), ticket, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try {
                Path backup = replace(game, job, name, before, after);
                if (args.length <= 5) return; // Start the updated instance manually in other launchers.
                try {
                    Process request = new ProcessBuilder(Arrays.asList(args).subList(5,args.length)).inheritIO().start();
                    if (request.waitFor(10, TimeUnit.SECONDS) && request.exitValue() != 0)
                        throw new IOException("Prism rejected the launch request.");
                } catch (IOException failure) {
                    if (Files.exists(ticket) && UninstallWorker.fingerprint(game, name).equals(after) && hash(backup).equals(before))
                        Files.move(backup, game.resolve("mods").resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    throw failure;
                }
            } catch (IOException e) {
                Files.deleteIfExists(ticket);
                throw e;
            }
        }
    }
}
