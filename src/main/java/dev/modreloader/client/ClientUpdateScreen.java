package dev.modreloader.client;

import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

final class ClientUpdateScreen extends Screen {
    private final String installed, version, server, minimum;
    private final boolean required, prism;
    private final Consumer<Boolean> accept;
    private final Runnable later, back;
    private boolean remember;

    ClientUpdateScreen(String installed, String version, String server, String minimum, boolean required, boolean prism,
                       Consumer<Boolean> accept, Runnable later, Runnable back) {
        super(Component.literal("MCM8 update available"));
        this.installed = installed;
        this.version = version;
        this.server = server;
        this.minimum = minimum;
        this.required = required;
        this.prism = prism;
        this.accept = accept;
        this.later = later;
        this.back = back;
    }

    void update(boolean auto) { accept.accept(auto); }
    @Override public void onClose() { back.run(); }

    @Override protected void init() {
        int x = width / 2, y = height / 2 + 28;
        if (prism) addRenderableWidget(Button.builder(autoLabel(), b -> {
            remember = !remember;
            b.setMessage(autoLabel());
        }).bounds(x - 110, y, 220, 20).build());
        addRenderableWidget(Button.builder(Component.literal(prism ? "Update and rejoin" : "Update and close"), b -> update(remember))
                .bounds(x - 110, y + 25, 135, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Later"), b -> later.run()).bounds(x + 29, y + 25, 81, 20).build());
    }

    private Component autoLabel() { return Component.literal("Auto-update for this server: " + (remember ? "On" : "Off")); }

    @Override public void render(GuiGraphics g, int mx, int my, float dt) {
        super.render(g, mx, my, dt);
        int x = width / 2, y = height / 2 - 62;
        g.drawCenteredString(font, title, x, y, 0x71DFBF);
        g.drawCenteredString(font, installed + " → " + version + "   ·   GitHub: KoltonGalie/MCM8", x, y + 19, 0xffffff);
        g.drawCenteredString(font, font.plainSubstrByWidth(server, width - 16), x, y + 36, 0xd6e2e8);
        g.drawCenteredString(font, required ? "Requires MCM8 " + minimum + " or newer." : "Choose Later to join with your current version.", x, y + 50, 0xc2cbd0);
        g.drawCenteredString(font, prism ? "Prism will reopen this instance and reconnect." : "After updating, reopen this instance to reconnect.", x, y + 64, 0xc2cbd0);
    }
}
