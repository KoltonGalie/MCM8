package dev.modreloader.pack;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

class PackCapacityTest {
    private static final long GIB = 1L << 30;

    private static byte[] manifest(long bytes, String minimum) {
        var files = new ArrayList<PackManifest.Entry>();
        while (bytes > 0) {
            long size = Math.min(bytes, 128L << 20);
            String id = "fixture-" + files.size();
            files.add(new PackManifest.Entry(id, bytes == 1 ? "recommended" : "required",
                    "mods/" + id + ".jar", "https://example.org/" + id + ".jar", "a".repeat(64), size, "1"));
            bytes -= size;
        }
        var document = new Gson().toJsonTree(new PackManifest(1, "fixture", files)).getAsJsonObject();
        document.addProperty("notes", "Keep this field");
        if (minimum != null) document.addProperty("minimumMcm8Version", minimum);
        return document.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void discoveryOnlyRaisesTheMinimumWhenNeeded() throws IOException {
        var small = manifest(GIB, null);
        assertSame(small, PackManifest.forDiscovery(small));
        var future = manifest(GIB + 1, "0.3.100");
        assertSame(future, PackManifest.forDiscovery(future));
        for (String previous : new String[]{null, "0.3.39"}) {
            var large = manifest(GIB + 1, previous);
            var served = PackManifest.forDiscovery(large);
            assertEquals("0.3.41", PackManifest.minimumClient(served));
            assertEquals(PackManifest.parse(large), PackManifest.parse(served));
            assertEquals("Keep this field", JsonParser.parseString(new String(served, StandardCharsets.UTF_8))
                    .getAsJsonObject().get("notes").getAsString());
        }
    }

    @Test
    void exactLimitAndReviewUseLongByteCounts(@TempDir Path root) throws IOException {
        var pack = PackManifest.parse(PackManifest.forDiscovery(manifest(4 * GIB, null)));
        var tx = new PackTransaction(root);
        var plan = PackReview.plan(tx, tx.state(), pack, pack.files(), false);
        assertEquals(4 * GIB, plan.bytes());
        assertEquals("4.00 GiB", PackReview.amount(plan.bytes()));
        assertEquals(32, plan.adds());
    }

    @Test
    void bothSidesRejectOneExtraRecommendedByte() {
        byte[] over = manifest(4 * GIB + 1, null);
        assertThrows(IOException.class, () -> PackManifest.forDiscovery(over));
        assertThrows(IOException.class, () -> PackManifest.parse(over));
    }
}
