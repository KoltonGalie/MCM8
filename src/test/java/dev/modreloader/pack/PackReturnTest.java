package dev.modreloader.pack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PackReturnTest {
    private static final URI ENDPOINT = URI.create("https://example.org/.well-known/mcm8/25565.json");
    private static final String SERVER = ENDPOINT.toString();

    private static PackManifest.Entry entry(String target, String hash) {
        return new PackManifest.Entry("preset", "config", target, "https://example.org/settings", hash, 6, "1");
    }

    private static PackTransaction.State prior(PackManifest.Entry entry, boolean trust) {
        return new PackTransaction.State(SERVER, "old", List.of(new PackTransaction.Owned(
                entry.id(), entry.target(), entry.sha256())), trust, false, List.of("options.txt"));
    }

    @Test void modifiedMapsKeepTheirLocalValuesAndTrustAcrossJoins(@TempDir Path root) throws Exception {
        for (String file : List.of(PackManifest.FTB_CHUNKS_CONFIG, PackManifest.DIORAMA_CONFIG)) {
            var tx = new PackTransaction(root);
            var item = entry(file, "a".repeat(64));
            Files.createDirectories(tx.safe(file).getParent());
            Files.writeString(tx.safe(file), "zoom changed during play");
            for (boolean trust : List.of(true, false)) {
                tx.setState(prior(item, trust));
                for (String revision : List.of("old", "notes-only")) {
                    var pack = new PackManifest(1, revision, List.of(item));
                    var changed = tx.changes(pack, ENDPOINT, false);
                    assertTrue(changed.isEmpty());
                    assertTrue(tx.readyToJoin(tx.state(), SERVER, pack, false, changed));
                    var reopened = new PackTransaction(root).state();
                    assertEquals(trust, reopened.trusted());
                    assertEquals(revision, reopened.revision());
                    assertEquals(List.of("options.txt"), reopened.initialized());
                    assertEquals("zoom changed during play", Files.readString(tx.safe(file)));
                    assertFalse(Files.exists(tx.safe("modreloader/pack/pending.json")));
                }
            }
        }
    }

    @Test void trustOnlyCoversRevisedManagedMapsAtTheSameEndpoint(@TempDir Path root) throws Exception {
        var tx = new PackTransaction(root);
        String file = PackManifest.FTB_CHUNKS_CONFIG;
        Files.createDirectories(tx.safe(file).getParent());
        Files.writeString(tx.safe(file), "local edits");
        var original = entry(file, "1".repeat(64));
        var replacement = entry(file, "2".repeat(64));
        var pack = new PackManifest(1, "new", List.of(replacement));
        var state = prior(original, true);
        tx.setState(state);
        var edits = tx.changes(pack, ENDPOINT, false);
        assertEquals(List.of(replacement), edits);
        assertFalse(tx.readyToJoin(state, SERVER, pack, false, edits));
        assertFalse(tx.requiresMapReview(edits, state, SERVER));
        assertTrue(tx.requiresMapReview(edits, prior(original, false), SERVER));
        assertTrue(tx.requiresMapReview(edits, state, SERVER + ".other"));
        assertTrue(tx.requiresMapReview(edits, new PackTransaction.State(SERVER, "old", List.of(), true, false), SERVER));
        assertTrue(tx.requiresMapReview(edits, prior(entry(PackManifest.DIORAMA_CONFIG, original.sha256()), true), SERVER));
        assertTrue(tx.requiresMapReview(edits, prior(replacement, true), SERVER));
        var removed = new PackManifest(1, "new", List.of());
        assertFalse(tx.readyToJoin(state, SERVER, removed, false, List.of()));
        assertEquals(state, tx.state());
    }

    @Test void missingManagedFileCanBeRepairedOfflineFromVerifiedBytes(@TempDir Path root) throws Exception {
        var tx = new PackTransaction(root);
        var source = Files.writeString(root.resolve("original"), "preset");
        var file = entry(PackManifest.DIORAMA_CONFIG, PackHttp.hash(source));
        var pack = new PackManifest(1, "old", List.of(file));
        Files.copy(source, tx.safe("modreloader/pack/staged-" + file.sha256()));
        tx.setState(prior(file, true));
        assertEquals(List.of(file), tx.changes(pack, ENDPOINT, false));
        var messages = new ArrayList<String>();
        tx.apply(SERVER, pack, ENDPOINT, true, false, e -> {}, messages::add);
        assertTrue(messages.getFirst().startsWith("Restoring "));
        assertEquals("preset", Files.readString(tx.safe(file.target())));
        assertTrue(tx.state().trusted());
        tx.rollback();
        assertFalse(Files.exists(tx.safe(file.target())));
        assertEquals(prior(file, true), tx.state());
    }

    @Test void otherManagedConfigsAreStillVerified(@TempDir Path root) throws Exception {
        var tx = new PackTransaction(root);
        var item = entry("config/fancymenu/options.txt", "b".repeat(64));
        tx.setState(prior(item, true));
        Files.createDirectories(tx.safe(item.target()).getParent());
        Files.writeString(tx.safe(item.target()), "changed");
        var pack = new PackManifest(1, "old", List.of(item));
        assertEquals(List.of(item), tx.changes(pack, ENDPOINT, false));
        assertThrows(java.io.IOException.class, () -> tx.apply(SERVER, pack, ENDPOINT, true, false, e -> {}, msg -> {}));
        assertEquals("changed", Files.readString(tx.safe(item.target())));
    }
}
