package dev.modreloader.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogLayoutTest {
    @Test
    void compactLayoutKeepsRowsClearOfActions() {
        var layout = CatalogScreen.Layout.forSize(320, 180);
        assertFalse(layout.wide());
        assertTrue(layout.capacity() > 0);
        assertTrue(layout.listTop() + layout.capacity() * 26 <= layout.actions());
        assertTrue(layout.bottom() < 180);
    }

    @Test
    void wideLayoutLeavesRoomForTheListAndDetails() {
        var layout = CatalogScreen.Layout.forSize(854, 480);
        assertTrue(layout.wide());
        assertTrue(layout.divider() - layout.left() >= 280);
        assertTrue(layout.right() - layout.divider() >= 170);
        assertTrue(layout.listTop() + layout.capacity() * 26 <= layout.actions());
    }
}
