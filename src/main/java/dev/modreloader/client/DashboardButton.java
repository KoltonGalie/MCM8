package dev.modreloader.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

final class DashboardButton extends Button {
    enum Style { TAB, SELECTED_TAB, SECONDARY, PRIMARY }

    private final Style style;
    private final DashboardIcon icon;

    DashboardButton(String label, int x, int y, int width, int height, Style style, OnPress press) {
        this(label, x, y, width, height, style, null, press);
    }

    DashboardButton(String label, int x, int y, int width, int height, Style style, DashboardIcon icon, OnPress press) {
        super(x, y, width, height, Component.literal(label), press, DEFAULT_NARRATION);
        this.style = style;
        this.icon = icon;
    }

    @Override
    public void renderWidget(GuiGraphics gui, int mouseX, int mouseY, float partialTick) {
        boolean highlighted = isHoveredOrFocused();
        int fill = switch (style) {
            case PRIMARY -> highlighted ? 0xFF63E2C1 : 0xFF4AC5A6;
            case SECONDARY -> highlighted ? 0xFF324756 : 0xFF253440;
            case SELECTED_TAB -> 0xFF213D3B;
            case TAB -> highlighted ? 0xFF243441 : 0xFF182630;
        };
        if (!active) fill = 0xFF202B34;
        int x = getX();
        int y = getY();
        int right = x + getWidth();
        int bottom = y + getHeight();
        gui.fill(x + 1, y, right - 1, bottom, fill);
        gui.fill(x, y + 1, right, bottom - 1, fill);
        if (style == Style.SELECTED_TAB) gui.fill(x + 6, bottom - 2, right - 6, bottom, 0xFF58D4B4);
        if (isFocused() && active) gui.renderOutline(x, y, getWidth(), getHeight(), 0xFF79E3CB);
        int text = !active ? 0xFF8998A6 : style == Style.PRIMARY ? 0xFF102B28 : 0xFFE6F0F3;
        var font = Minecraft.getInstance().font;
        String message = getMessage().getString();
        int iconWidth = icon != null && font.width(message) + 20 <= getWidth() ? 12 : 0;
        String label = font.plainSubstrByWidth(message, getWidth() - 8 - iconWidth);
        int start = x + (getWidth() - font.width(label) - iconWidth) / 2;
        if (iconWidth != 0) icon.draw(gui, start, y + (getHeight() - 7) / 2, 1, text);
        gui.drawString(font, label, start + iconWidth,
                y + (getHeight() - 8) / 2, text, false);
    }
}
