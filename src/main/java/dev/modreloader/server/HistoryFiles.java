package dev.modreloader.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class HistoryFiles {
    private HistoryFiles() {}

    @FunctionalInterface
    interface Writer { void write(Path file) throws IOException; }

    static void commit(Path target, Writer write, Writer verify) throws IOException {
        Path parent = target.getParent();
        Path temporary = Files.createTempFile(parent, ".history-", ".tmp");
        try {
            write.write(temporary);
            try (var file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
            verify.write(temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if ("/".equals(parent.getFileSystem().getSeparator())) {
                try (var directory = FileChannel.open(parent, StandardOpenOption.READ)) { directory.force(true); }
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    static OutputStream compress(Path path) throws IOException {
        var file = Files.newOutputStream(path);
        try { return new GZIPOutputStream(file); }
        catch (IOException failure) { file.close(); throw failure; }
    }

    static InputStream decompress(Path path) throws IOException {
        var file = Files.newInputStream(path);
        try { return new GZIPInputStream(file); }
        catch (IOException failure) { file.close(); throw failure; }
    }

    static byte[] readTile(Path path) throws IOException {
        try (var stream = decompress(path)) {
            byte[] bytes = stream.readNBytes(65537);
            if (bytes.length > 65536) throw new IOException("Oversized terrain history entry " + path.getFileName());
            return bytes;
        }
    }
}
