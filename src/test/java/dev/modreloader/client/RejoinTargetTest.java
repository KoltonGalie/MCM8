package dev.modreloader.client;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RejoinTargetTest {
    private static final String HOST = "play.example.org:25568";

    @Test
    void bothRestartTypesKeepSelectedNameAndAddress() {
        var expected = new RejoinTarget(HOST, "Craft Club!");
        assertEquals(expected, RejoinTarget.parse(List.of(HOST, expected.name()), null, ignored -> "Other"));
        assertEquals(expected, RejoinTarget.parse(List.of("1.0", HOST, expected.name()), "1.0", ignored -> "Other"));
    }

    @Test
    void oldTicketsUseSavedNameOrOriginalAddress() {
        var expected = new RejoinTarget(HOST, "Minecraft Server");
        assertEquals(expected, RejoinTarget.parse(List.of(HOST), null, key -> key.equals(HOST) ? expected.name() : null));
        assertEquals(expected, RejoinTarget.parse(List.of("1.0", HOST), "1.0", ignored -> expected.name()));
        assertEquals(new RejoinTarget(HOST, HOST), RejoinTarget.parse(List.of(HOST), null, key -> null));
    }

    @Test
    void rejectsWrongVersionExtraLinesAndBadAddress() {
        assertNull(RejoinTarget.parse(List.of("1.0", HOST, "Server"), "2.0", key -> null));
        assertNull(RejoinTarget.parse(List.of(HOST, "Server", "other"), null, key -> null));
        assertNull(RejoinTarget.parse(List.of("server:99999", "Server"), null, key -> null));
        assertNull(RejoinTarget.parse(List.of(), null, key -> null));
    }
}
