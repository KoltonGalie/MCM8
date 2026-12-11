package dev.modreloader.server;

import static org.junit.jupiter.api.Assertions.*;
import static dev.modreloader.server.ServerRestart.Action.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ServerRestartTest {
    private static long seconds(int n) { return TimeUnit.SECONDS.toNanos(n); }

    @Test void countdownWarnsOnceAndRequestsOneRestart() {
        var timer = new ServerRestart();
        assertTrue(timer.begin(0));
        assertFalse(timer.begin(seconds(15)));
        assertEquals(NONE, timer.poll(seconds(49)));
        assertEquals(WARN, timer.poll(seconds(50)));
        assertEquals(NONE, timer.poll(seconds(59)));
        assertEquals(REQUEST, timer.poll(seconds(60)));
        assertEquals(NONE, timer.poll(seconds(61)));
    }

    @Test void cancellationDisarmsAndDelayedTicksDoNotRepeat() {
        var timer = new ServerRestart();
        assertFalse(timer.clear());
        assertTrue(timer.begin(0));
        assertTrue(timer.clear());
        assertEquals(NONE, timer.poll(seconds(80)));
        assertTrue(timer.begin(seconds(90)));
        assertEquals(REQUEST, timer.poll(seconds(161)));
        assertEquals(NONE, timer.poll(seconds(162)));
    }
}
