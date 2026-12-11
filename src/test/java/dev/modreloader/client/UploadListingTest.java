package dev.modreloader.client;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class UploadListingTest {
    private static final String A = "a".repeat(64), B = "b".repeat(64);

    @Test void listsOlderServersByFilenameAndKeepsTheExactApprovalHash() {
        var rows = UploadListing.parse(A + "--z.jar\n" + B + "--[Pack] Thing (1).jar").orElseThrow();
        assertEquals(new UploadListing(B, "[Pack] Thing (1).jar"), rows.getFirst());
        assertEquals(new UploadListing(A, "z.jar"), rows.getLast());
        assertTrue(UploadListing.parse("No pending mod uploads.").orElseThrow().isEmpty());
    }

    @Test void ignoresUnrelatedAndMalformedServerMessages() {
        assertTrue(UploadListing.parse("player: hello").isEmpty());
        assertTrue(UploadListing.parse(A + "--good.jar\n" + B + "--../bad.jar").isEmpty());
        assertTrue(UploadListing.parse("1234--mod.jar").isEmpty());
        assertTrue(UploadListing.parse(A + "--x.jar\n/stop").isEmpty());
        assertTrue(UploadListing.parse((A + "--x.jar\n").repeat(128) + B + "--y.jar").isEmpty());
    }
}
