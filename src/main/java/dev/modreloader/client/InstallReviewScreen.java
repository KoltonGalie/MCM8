package dev.modreloader.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.lwjgl.glfw.GLFW;

import java.util.List;

/** Keeps the two decisions visible even when a batch contains many files. */
final class InstallReviewScreen extends Screen {
    private final String details;
    private final String action;
    private final String laterLabel;
    private final Runnable apply;
    private final Runnable later;
    private final Runnable dismiss;
    private List<FormattedCharSequence> lines = List.of();
    private int left, top, panelWidth, panelHeight, visibleLines, firstLine;
    private boolean answered;

    InstallReviewScreen(String title, String details, String action, String laterLabel,
                        Runnable apply, Runnable later, Runnable dismiss) {
        super(Component.literal(title));
        this.details = details;
        this.action = action;
        this.laterLabel = laterLabel;
        this.apply = apply;
        this.later = later;
        this.dismiss = dismiss;
    }

    @Override
    protected void init() {
        panelWidth = Math.min(384, width - 20);
        lines = font.split(Component.literal(details), panelWidth - 36);
        panelHeight = Math.min(height - 16, 80 + lines.size() * 11);
        left = (width - panelWidth) / 2;
        top = (height - panelHeight) / 2;
        visibleLines = Math.max(1, (panelHeight - 72) / 11);
        scroll(0);
        int y = top + panelHeight - 29;
        int w = (panelWidth - 30) / 2;
        addRenderableWidget(new DashboardButton(action, left + 12, y, w, 20, DashboardButton.Style.PRIMARY,
                button -> answer(apply)));
        addRenderableWidget(new DashboardButton(laterLabel, left + 18 + w, y, w, 20, DashboardButton.Style.SECONDARY,
                button -> answer(later)));
    }

    private void answer(Runnable choice) {
        if (answered) return;
        answered = true;
        choice.run();
    }

    @Override public void onClose() { answer(dismiss); }
    @Override public boolean isPauseScreen() { return false; }
    @Override public Component getNarrationMessage() { return getTitle().copy().append(". ").append(details); }

    private void scroll(int delta) {
        firstLine = Math.clamp(firstLine + delta, 0, Math.max(0, lines.size() - visibleLines));
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (vertical == 0 || lines.size() <= visibleLines) return super.mouseScrolled(x, y, horizontal, vertical);
        scroll(vertical > 0 ? -3 : 3);
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scan, int modifiers) {
        if (key == GLFW.GLFW_KEY_PAGE_DOWN || key == GLFW.GLFW_KEY_PAGE_UP) {
            scroll(key == GLFW.GLFW_KEY_PAGE_DOWN ? visibleLines : -visibleLines);
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
        g.fill(0, 0, width, height, 0xC00A1119);
        int right = left + panelWidth, bottom = top + panelHeight;
        g.fill(left, top, right, bottom, 0xFF16232D);
        g.renderOutline(left, top, panelWidth, panelHeight, 0xFF394D5B);
        g.fill(left, top, right, top + 2, 0xFF71DFBF);
        DashboardIcon.PACKAGE.draw(g, left + 12, top + 13, 1, 0xFF71DFBF);
        g.drawString(font, getTitle(), left + 25, top + 12, 0xFFF3F7FA, false);
        g.fill(left + 1, top + 29, right - 1, bottom - 36, 0xFF111B24);
        for (int i = 0; i < visibleLines && firstLine + i < lines.size(); i++) {
            g.drawString(font, lines.get(firstLine + i), left + 12, top + 34 + i * 11, 0xFFD5E2EA, false);
        }
        if (lines.size() > visibleLines) {
            int track = visibleLines * 11;
            int thumb = Math.max(5, track * visibleLines / lines.size());
            int y = top + 33 + (track - thumb) * firstLine / (lines.size() - visibleLines);
            g.fill(right - 8, y, right - 6, y + thumb, 0xFF71DFBF);
        }
    }
}
