package dev.modreloader.client;

import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/** Bounded, literal text from a server. Keep it separate from MCM8's own file counts and warnings. */
final class PackSummary {
    private final String note;
    private List<FormattedCharSequence> lines = List.of();
    private boolean cropped;

    PackSummary(String text) {
        note = text.isBlank() ? "" : "Server notes · " + text;
    }

    void layout(Font font, int width, int available) {
        lines = note.isEmpty() ? List.of() : font.split(Component.literal(note), width - 14);
        int limit = Math.max(0, (available - 6) / 11);
        cropped = lines.size() > limit;
        if (cropped) lines = lines.subList(0, limit);
    }

    int height() { return lines.isEmpty() ? 0 : 6 + lines.size() * 11; }

    Component narration(Component title) {
        return note.isEmpty() ? title : title.copy().append(". ").append(note);
    }

    void draw(GuiGraphics gui, Font font, int x, int top, int width) {
        if (lines.isEmpty()) return;
        gui.fill(x, top, x + width, top + height() - 2, 0xee103133);
        gui.fill(x, top, x + 2, top + height() - 2, 0xff80e5ca);
        for (int i = 0; i < lines.size(); i++) {
            gui.drawString(font, lines.get(i), x + 6, top + 4 + i * 11, 0xcaefe4);
        }
        if (cropped) gui.drawString(font, "…", x + width - 8, top + height() - 13, 0xcaefe4);
    }

    void tooltip(GuiGraphics gui, Font font, int x, int y, int width, int mx, int my) {
        if (cropped && mx >= x && mx < x + width && my >= y && my < y + height()) {
            gui.renderTooltip(font, font.split(Component.literal(note), Math.min(width / 2 - 12, 260)), mx, my);
        }
    }
}
