package dev.modreloader.pack;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class PackHttp {
    private PackHttp() {}

    public static byte[] manifest(URI uri) throws IOException {
        var connection = connect(uri);
        try {
            if (connection.getResponseCode() == 404) return null;
            try (var input = open(connection)) {
                var result = new ByteArrayOutputStream();
                transfer(input, result, PackManifest.MAX_MANIFEST, 15000);
                return result.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    public static void download(URI uri, PackManifest.Entry entry, Path target) throws IOException {
        var connection = connect(uri);
        try {
            var digest = digest();
            try (var input = new DigestInputStream(open(connection), digest); var output = Files.newOutputStream(target)) {
                long length = transfer(input, output, entry.size(), 120000);
                if (length != entry.size() || !HexFormat.of().formatHex(digest.digest()).equals(entry.sha256()))
                    throw new IOException("Checksum or size mismatch for " + entry.target());
            }
        } finally {
            connection.disconnect();
        }
    }

    private static long transfer(InputStream input, OutputStream output, long maximum, long timeoutMillis)
            throws IOException {
        long started = System.nanoTime();
        long length = 0;
        byte[] buffer = new byte[8192];
        for (int read; (read = input.read(buffer)) != -1;) {
            length += read;
            if (length > maximum) throw new IOException("File exceeded its size limit.");
            if (Thread.currentThread().isInterrupted()
                    || (System.nanoTime() - started) / 1_000_000 > timeoutMillis)
                throw new IOException("Download cancelled or timed out.");
            output.write(buffer, 0, read);
        }
        return length;
    }

    public static String hash(Path file) throws IOException {
        var digest = digest();
        try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
            stream.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static HttpURLConnection connect(URI uri) throws IOException {
        var connection = (HttpURLConnection) PackManifest.https(uri.toString()).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(8000);
        connection.setRequestProperty("User-Agent", "MCM8 pack sync");
        return connection;
    }

    private static InputStream open(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status != 200) throw new IOException("Pack endpoint returned HTTP " + status);
        return connection.getInputStream();
    }
}
