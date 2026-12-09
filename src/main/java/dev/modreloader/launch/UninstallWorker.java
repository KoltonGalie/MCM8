package dev.modreloader.launch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Moves a confirmed JAR out of mods only after the running game releases its file handles. */
public final class UninstallWorker {
    private UninstallWorker() {}

    private static Path source(Path game, String name) throws IOException {
        Path root = game.toRealPath();
        Path mods = root.resolve("mods");
        Path file = mods.resolve(name).normalize();
        if (!file.getParent().equals(mods) || !file.getFileName().toString().equals(name)
                || !name.toLowerCase(java.util.Locale.ROOT).endsWith(".jar")
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().equals(file)) {
            throw new IOException("Uninstall requires a regular JAR directly in this instance's mods folder.");
        }
        return file;
    }

    public static String fingerprint(Path game, String name) throws IOException {
        try (var in = Files.newInputStream(source(game, name))) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var hashed = new java.security.DigestInputStream(in, digest)) {
                hashed.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static Path archive(Path game, String name, String hash) throws IOException {
        Path file = source(game, name);
        if (!fingerprint(game, name).equals(hash)) throw new IOException("Selected JAR changed. Uninstall cancelled.");
        Path backups = game.toRealPath();
        for (String directory : List.of("modreloader", "uninstalled")) {
            backups = backups.resolve(directory);
            if (!Files.exists(backups, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(backups);
            if (!Files.isDirectory(backups, LinkOption.NOFOLLOW_LINKS) || !backups.toRealPath().equals(backups)) {
                throw new IOException("Unsafe backup path.");
            }
        }
        Path target = Files.createTempDirectory(backups, "backup-").resolve(name);
        return Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
    }

    public static void main(String[] args) throws Exception {
        Path game = Path.of("").toRealPath();
        String name = args[2];
        if (!fingerprint(game, name).equals(args[3])) throw new IOException("Selected mod changed before shutdown.");
        PrismRestartWorker.awaitExit(args[0], Path.of(args[1]));
        Path backup = archive(game, name, args[3]);
        System.out.println("Uninstalled to " + backup);
        if (args.length > 4) new ProcessBuilder(List.of(args).subList(4, args.length)).inheritIO().start();
    }
}
