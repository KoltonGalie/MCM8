package dev.modreloader.client;

import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

final class ClientUpdateScreen extends Screen {
    private final String installed, version, server, minimum, notes;
    private final boolean required, prism;
    private final Consumer<Boolean> accept;
    private final Runnable later, back;
    private boolean remember;
    private List<FormattedCharSequence> lines;
    private int page, rows;
    private Button prev, next;

    ClientUpdateScreen(String installed, String version, String server, String minimum, boolean required, boolean prism,
                       String notes, Consumer<Boolean> accept, Runnable later, Runnable back) {
        super(Component.literal(required ? "MCM8 update required" : "MCM8 update available"));
        this.installed = installed;
        this.version = version;
        this.server = server;
        this.minimum = minimum;
        this.required = required;
        this.prism = prism;
        this.notes = notes.isBlank() ? "No release notes were published for this version." : notes;
        this.accept = accept;
        this.later = later;
        this.back = back;
    }

    void update(boolean auto) { accept.accept(auto); }
    @Override public void onClose() { back.run(); }
    private int span() { return Math.min(420, width-24); }
    private int pages() { return Math.max(1,(lines.size()+rows-1)/rows); }
    private void move(int to) {
        page = Math.clamp(to,0,pages()-1);
        prev.active = page > 0;
        next.active = page + 1 < pages();
        next.visible = prev.visible = pages() > 1;
    }
    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (dy == 0) return false;
        move(page + (dy > 0 ? -1 : 1));
        return true;
    }

    @Override protected void init() {
        int x = width / 2, y = height-52, right = x+span()/2;
        lines = font.split(Component.literal(notes), span()-14);
        rows = Math.max(1, (height-186)/11);
        prev = addRenderableWidget(Button.builder(Component.literal("<"), b -> move(page-1)).bounds(right-88,48,20,20).build());
        next = addRenderableWidget(Button.builder(Component.literal(">"), b -> move(page+1)).bounds(right-20,48,20,20).build());
        move(page);
        if (prism) addRenderableWidget(Button.builder(autoLabel(), b -> {
            remember = !remember;
            b.setMessage(autoLabel());
        }).bounds(x - 118, y, 236, 20).build());
        addRenderableWidget(Button.builder(Component.literal(prism ? "Update and rejoin" : "Update and close"), b -> update(remember))
                .bounds(x - 118, y + 25, 145, 20).build());
        addRenderableWidget(Button.builder(Component.literal(required ? "Back" : "Later"), b -> later.run()).bounds(x + 31, y + 25, 87, 20).build());
    }

    private Component autoLabel() { return Component.literal("Auto-update MCM8 here: " + (remember ? "On" : "Off")); }

    @Override public void render(GuiGraphics g, int mx, int my, float dt) {
        super.render(g, mx, my, dt);
        int x = width / 2, left = x-span()/2, right = x+span()/2;
        g.drawCenteredString(font, title, x, 7, 0x71dfbf);
        g.drawCenteredString(font, installed + " → " + version + "   ·   GitHub / KoltonGalie/MCM8", x, 21, -1);
        g.drawCenteredString(font, font.plainSubstrByWidth(server, span()), x, 34, 0xd6e2e8);
        g.drawString(font, "What's new in " + version, left+4, 54, 0x89ebd1);
        if (pages() > 1) g.drawCenteredString(font, (page+1)+"/"+pages(),right-44,54,-1);
        g.fill(left,70,right, height-109,0xc50e202b);
        for (int i=0; i<rows && i+page*rows<lines.size(); i++)
            g.drawString(font, lines.get(i+page*rows), left+7, 75+i*11, 0xe0e9ed);
        int y = height-101;
        g.drawCenteredString(font, required ? "This server needs MCM8 " + minimum + " or newer." : "Choose Later to continue with your current version.", x, y, 0xffdf99);
        g.drawCenteredString(font, prism ? "Prism will restart Minecraft and resume this join." : "Reopen this instance after Minecraft closes.", x, y+14, -1);
        g.drawCenteredString(font, "MCM8 then checks the server pack separately.", x, y+26, 0xc2cbd0);
        g.drawCenteredString(font, "Pack changes may require another restart.", x, y+37, 0xc2cbd0);
    }
}
