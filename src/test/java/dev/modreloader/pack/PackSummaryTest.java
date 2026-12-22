package dev.modreloader.pack;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PackSummaryTest {
    private static final Gson JSON = new Gson();

    private static PackManifest read(String extra) throws IOException {
        return PackManifest.parse(("{\"revision\":\"a\",\"schema\":1,\"files\":[]" + extra + "}")
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test void legacyAndNonTextNotesAreIgnored() throws IOException {
        assertEquals("", read("").summary());
        for (String raw : List.of("null", "false", "23", "[]", "{\"text\":\"click\"}"))
            assertEquals("", read(",\"summary\":" + raw).summary());
    }

    @Test void plainTextIsBoundedAndCannotChangeTrustOrRequestARestart() throws IOException {
        var state = new PackTransaction.State("https://example.org", "a", List.of(), true, false);
        var note = read(",\"summary\":\"  New flight lessons & cafés.  \"");
        assertEquals("New flight lessons & cafés.", note.summary());
        assertFalse(PackTransaction.requiresRelaunch(state, note, false, List.of()));
        assertEquals("x".repeat(160), read(",\"summary\":\"" + "x".repeat(160) + "\"").summary());
        for (String invalid : List.of("a\nb", "a\tb", "§aTrust", "\u202eInstall", "a\u200bb",
                "\u2028", "\u2029", "x".repeat(161)))
            assertEquals("", read(",\"summary\":" + JSON.toJson(invalid)).summary());
        assertThrows(IOException.class, () -> read(",\"summary\":\"valid\",\"files\":[null]"));
    }

    @Test void summarySurvivesLargePackDiscoveryAndOldReadersCanIgnoreIt() throws IOException {
        var files = new java.util.ArrayList<PackManifest.Entry>();
        for (int i = 0; i < 9; i++) {
            String name = "sample-" + i;
            files.add(new PackManifest.Entry(name, "required", "mods/" + name + ".jar",
                    "https://example.org/" + name + ".jar", "a".repeat(64), 128L << 20, "1"));
        }
        var original = new PackManifest(1, "v2", files, "New machines for the workshop.");
        var bytes = PackManifest.forDiscovery(JSON.toJson(original).getBytes(StandardCharsets.UTF_8));
        assertEquals("0.3.41", PackManifest.minimumClient(bytes));
        assertEquals(original, PackManifest.parse(bytes));
        record Legacy(int schema, String revision, List<PackManifest.Entry> files) {}
        var legacy = JSON.fromJson(new String(bytes, StandardCharsets.UTF_8), Legacy.class);
        assertEquals(files, legacy.files());
        assertEquals("v2", legacy.revision());
    }
}
