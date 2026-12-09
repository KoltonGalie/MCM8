package dev.modreloader.server;

import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.catalog.ModUpload;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.ZipFile;

final class UploadInbox {
    static final long CAPACITY = 512L * 1024 * 1024;
    private final Path root;

    UploadInbox(Path root) { this.root = root; }

    void open() throws IOException {
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(root.getParent())) throw new IOException("Unsafe upload directory.");
        try (var files = Files.newDirectoryStream(root, ".upload-*.part")) {
            for (Path file : files) Files.delete(file);
        }
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static boolean validName(String name) {
        return name.length() <= 150 && name.matches("[A-Za-z0-9_+\\[\\(][A-Za-z0-9_.+()\\[\\] -]*\\.jar")
                && !name.toLowerCase(Locale.ROOT).matches("(con|prn|aux|nul|com[1-9]|lpt[1-9])\\..*");
    }

    List<Path> ready() throws IOException {
        try (var files = Files.list(root)) {
            return files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().matches("[0-9a-f]{64}--.+\\.jar")).sorted().toList();
        }
    }

    Path create(ModUpload.Begin offer, long reserved) throws IOException {
        if (!validName(offer.name()) || !offer.hash().matches("[0-9a-f]{64}") || offer.size() <= 0 || offer.size() > ModUpload.MAX)
            throw new IOException("Choose a NeoForge JAR up to 128 MiB with a portable filename.");
        List<Path> files = ready();
        long total = reserved + offer.size();
        for (Path file : files) {
            if (file.getFileName().toString().startsWith(offer.hash() + "--"))
                throw new IOException("These exact bytes are already in the server upload inbox.");
            total += Files.size(file);
        }
        if (total > CAPACITY || files.size() >= 128) throw new IOException("The server upload inbox is full.");
        return Files.createTempFile(root, ".upload-", ".part");
    }

    static void verifyJar(Path path) throws IOException {
        try (var jar = new ZipFile(path.toFile())) {
            if (jar.size() > 65536) throw new IOException("Too many archive entries.");
            boolean candidate = jar.getEntry("META-INF/neoforge.mods.toml") != null
                    || jar.getEntry("META-INF/jarjar/metadata.json") != null || InstallFiles.isLaunchLibrary(path);
            if (!candidate) throw new IOException("The upload is not a NeoForge mod or launch library.");
            long total = 0;
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains(":")
                        || Arrays.asList(name.split("/")).contains("..") || entry.getSize() < 0
                        || entry.getSize() > ModUpload.MAX || (total += entry.getSize()) > CAPACITY)
                    throw new IOException("Unsafe or oversized archive entry.");
            }
        }
    }

    void publish(Path part, ModUpload.Begin offer) throws IOException {
        Path target = root.resolve(offer.hash() + "--" + offer.name());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("That upload is already staged.");
        Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
    }

    Path find(String hash) throws IOException {
        if (!hash.matches("[0-9a-f]{64}")) throw new IOException("Use the full SHA-256 from the upload list.");
        return ready().stream().filter(p -> p.getFileName().toString().startsWith(hash + "--")).findFirst()
                .orElseThrow(() -> new IOException("No staged upload matches that SHA-256."));
    }

    static String hash(Path file) throws IOException {
        var digest = digest();
        try (var in = new java.security.DigestInputStream(Files.newInputStream(file),digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
