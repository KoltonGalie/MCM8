package dev.modreloader.client;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class JeiBookmarksTest {
    private static final Path OLD = Path.of("world/server/play_example (play_example)");
    private static final Path SAVED = Path.of("world/server/My Server! (play_example)");
    private static final String ITEM = """
            {"ingredient":{"id":"minecraft:chest"},"type":"item_stack","bookmarkType":"INGREDIENT"}""";
    private static final String RECIPE = """
            {"recipe":"minecraft:chest","recipeType":"minecraft:crafting","bookmarkType":"RECIPE"}""";
    private static final String ANOTHER = """
            {"recipe":"minecraft:stick","recipeType":"minecraft:crafting","bookmarkType":"RECIPE"}""";
    @TempDir Path temp;
    private Path root, old, current;

    @BeforeEach void setup() throws IOException {
        root = temp.toRealPath();
        Path base = root.resolve("config/jei");
        old = Files.createDirectories(base.resolve(OLD)).resolve("bookmarks.json");
        current = Files.createDirectories(base.resolve(SAVED)).resolve("bookmarks.json");
    }

    private static String pins(String... pins) {
        return "[{\"version\":2}," + String.join(",", pins) + "]";
    }

    @Test void mergesOnlyOnceAndKeepsBothBackupsAndOrder() throws IOException {
        String extra = pins(ITEM, RECIPE, RECIPE);
        String saved = pins(ANOTHER, ITEM);
        Files.writeString(old, extra);
        Files.writeString(current, saved);
        Path history = Files.writeString(current.resolveSibling("lookupHistory.json"), "unchanged");
        assertEquals(1, JeiBookmarks.merge(root, OLD, SAVED));
        assertEquals(JsonParser.parseString(pins(ANOTHER, ITEM, RECIPE)), JsonParser.parseString(Files.readString(current)));
        assertEquals(extra, Files.readString(old));
        assertEquals("unchanged", Files.readString(history));
        try (Stream<Path> files = Files.walk(root.resolve("modreloader/jei-recovery"))) {
            var copies = files.filter(p -> p.toString().endsWith(".json")).toList();
            assertEquals(2, copies.size());
            for (var file : copies) {
                assertEquals(file.endsWith("rejoin.json") ? extra : saved, Files.readString(file));
            }
        }
        Files.writeString(current, pins(ITEM));
        assertEquals(0, JeiBookmarks.merge(root, OLD, SAVED));
        assertEquals(pins(ITEM), Files.readString(current));
        Files.delete(current);
        assertEquals(0, JeiBookmarks.merge(root, OLD, SAVED));
        assertFalse(Files.exists(current));
    }

    @Test void restoresMissingDestinationAndLeavesUnrelatedServerAlone() throws IOException {
        assertEquals(0, JeiBookmarks.merge(root, OLD, SAVED));
        assertFalse(Files.exists(root.resolve("modreloader")));
        Path other = Files.createDirectories(current.getParent().resolveSibling("My Server! (play_example 25566)"))
                .resolve("bookmarks.json");
        Files.writeString(other, pins(ANOTHER));
        Files.writeString(old, pins(RECIPE));
        assertEquals(1, JeiBookmarks.merge(root, OLD, SAVED));
        assertEquals(JsonParser.parseString(pins(RECIPE)), JsonParser.parseString(Files.readString(current)));
        assertEquals(pins(ANOTHER), Files.readString(other));
        assertEquals(0, JeiBookmarks.merge(root, OLD, OLD));
    }

    @Test void invalidUtf8DoesNotOverwriteEitherProfile() throws IOException {
        var invalid = pins(ITEM).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        invalid[pins(ITEM).indexOf("chest")] = (byte) 0xff;
        Files.write(old, invalid);
        Files.writeString(current, pins(RECIPE));
        assertThrows(IOException.class, () -> JeiBookmarks.merge(root, OLD, SAVED));
        assertArrayEquals(invalid, Files.readAllBytes(old));
        assertEquals(pins(RECIPE), Files.readString(current));
        assertFalse(Files.exists(root.resolve("modreloader")));
    }

    @Test void leavesUnknownFormatsAndMalformedInputUntouched() throws IOException {
        Files.writeString(old, pins(RECIPE));
        for (String invalid : new String[]{"[", "[{\"version\":3}]", "[]", "{}", "[{\"version\":2},{}]"}) {
            Files.writeString(current, invalid);
            assertThrows(IOException.class, () -> JeiBookmarks.merge(root, OLD, SAVED));
            assertEquals(invalid, Files.readString(current));
        }
        Files.writeString(current, pins(ITEM));
        Files.writeString(old, "not json");
        assertThrows(IOException.class, () -> JeiBookmarks.merge(root, OLD, SAVED));
        assertThrows(IOException.class, () -> JeiBookmarks.merge(root, OLD, Path.of("world/server/..")));
        assertEquals(pins(ITEM), Files.readString(current));
        assertFalse(Files.exists(root.resolve("modreloader")));
    }
}
