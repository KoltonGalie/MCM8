package dev.modreloader.client;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.modreloader.ModReloader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.HashSet;
import java.util.StringJoiner;
import java.util.UUID;
import net.neoforged.fml.ModList;

/** Recover the second JEI profile created by the old address-as-name reconnect.
 * Runs before joining a managed pack, while JEI has no active world. */
final class JeiBookmarks {
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Path PROFILES = Path.of("world", "server");

    private JeiBookmarks() {}

    static void recover(Path game, String name, String address) {
        if (name.equals(address) || !ModList.get().isLoaded("jei")) return;
        try {
            Path root = game.toRealPath();
            Path base = checked(root, Path.of("config", "jei"));
            if (!Files.isDirectory(base)) return;
            // Optional dependency. Let JEI resolve legacy paths, default ports and filename escaping.
            var resolver = Class.forName("mezz.jei.common.util.ServerConfigPathUtil")
                    .getMethod("getServerPath", Path.class, String.class, String.class, boolean.class);
            Path old = (Path) resolver.invoke(null, base, address, address, false);
            Path current = (Path) resolver.invoke(null, base, name, address, false);
            int restored = merge(root, old, current);
            if (restored > 0) ModReloader.LOGGER.info("[MCM8] Recovered {} JEI bookmarks from earlier rejoins", restored);
        } catch (ReflectiveOperationException | LinkageError e) {
            ModReloader.LOGGER.debug("[MCM8] JEI profile lookup unavailable", e);
        } catch (IOException | RuntimeException e) {
            ModReloader.LOGGER.warn("[MCM8] Skipped JEI bookmark recovery. Joining normally.", e);
        }
    }

    static synchronized int merge(Path root, Path old, Path current) throws IOException {
        if (old.equals(current)) return 0;
        Path source = bookmarks(root, old);
        if (Files.notExists(source)) return 0;
        Path target = bookmarks(root, current);
        if (Files.exists(target) && Files.isSameFile(source, target)) return 0;

        // Remember the exact pair even after a player removes some or all pins.
        String pair = old.getFileName() + "\n" + current.getFileName();
        String id = UUID.nameUUIDFromBytes(pair.getBytes(StandardCharsets.UTF_8)).toString();
        Path folder = checked(root, Path.of("modreloader", "jei-recovery", id));
        Path done = checked(root, root.relativize(folder.resolve("complete")));
        if (Files.exists(done)) return 0;

        byte[] previous = read(source);
        byte[] active = Files.notExists(target) ? null : read(target);
        JsonArray extra = parse(previous);
        JsonArray pins = active == null ? new JsonArray() : parse(active);
        if (active == null) pins.add(extra.get(0));
        int before = pins.size();
        var seen = new HashSet<JsonElement>();
        pins.forEach(seen::add);
        for (int i = 1; i < extra.size(); i++) {
            JsonElement pin = extra.get(i);
            if (seen.add(pin)) pins.add(pin);
        }

        Files.createDirectories(folder);
        if (pins.size() > before) {
            // Match JEI's one-entry-per-line format and preserve explicit nulls in item components.
            var json = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
            var output = new StringJoiner(",\n  ", "[\n  ", "\n]");
            pins.forEach(pin -> output.add(json.toJson(pin)));
            byte[] merged = output.toString().getBytes(StandardCharsets.UTF_8);
            if (merged.length > MAX_BYTES) throw new IOException("Merged bookmarks exceed recovery limit.");
            Path backup = Files.createTempDirectory(folder, "originals-");
            Files.write(backup.resolve("rejoin.json"), previous);
            if (active != null) Files.write(backup.resolve("saved-server.json"), active);
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), ".mcm8-jei-", ".tmp");
            try {
                Files.write(tmp, merged);
                if (!Arrays.equals(previous, read(source))
                        || (active == null ? !Files.notExists(target) : !Arrays.equals(active, read(target))))
                    throw new IOException("JEI bookmarks changed during recovery.");
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        Files.createFile(done);
        return pins.size() - before;
    }

    private static Path bookmarks(Path root, Path profile) throws IOException {
        if (!PROFILES.equals(profile.getParent())) throw new IOException("Unexpected JEI profile directory.");
        return checked(root, Path.of("config", "jei").resolve(profile).resolve("bookmarks.json"));
    }

    private static Path checked(Path root, Path relative) throws IOException {
        Path path = root;
        if (relative.isAbsolute() || !relative.equals(relative.normalize()) || relative.startsWith(".."))
            throw new IOException("Invalid local path.");
        for (Path segment : relative) {
            path = path.resolve(segment);
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            var attr = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attr.isSymbolicLink() || attr.isOther() || !path.toRealPath().startsWith(root))
                throw new IOException("Linked JEI recovery path.");
        }
        return path;
    }

    private static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES)
            throw new IOException("Invalid JEI bookmark file.");
        return Files.readAllBytes(path);
    }

    private static JsonArray parse(byte[] contents) throws IOException {
        try {
            var decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(contents));
            var array = JsonParser.parseString(decoded.toString()).getAsJsonArray();
            if (array.isEmpty() || !"2".equals(array.get(0).getAsJsonObject().get("version").getAsString()))
                throw new IOException("Unsupported JEI bookmark version.");
            for (int i = 1; i < array.size(); i++) {
                var kind = array.get(i).getAsJsonObject().get("bookmarkType");
                if (kind == null || !kind.isJsonPrimitive() || !kind.getAsJsonPrimitive().isString())
                    throw new IOException("Unrecognized JEI bookmark.");
            }
            return array;
        } catch (RuntimeException malformed) {
            throw new IOException("Invalid JEI bookmark data.", malformed);
        }
    }
}
