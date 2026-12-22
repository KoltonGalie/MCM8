package dev.modreloader.client;

import dev.modreloader.pack.PackReview;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.util.List;
import java.util.function.BiConsumer;

final class PackConsent extends Screen {
    private final Screen parent;
    private final String server, revisions;
    private final PackSummary notes;
    private final BiConsumer<Boolean, Boolean> accepted;
    private final PackReview standard, extras;
    private final boolean mapConflict;
    private int page;
    private boolean optional, showAll;
    private Button prev, next, toggle;

    PackConsent(Screen parent, String server, String previous, String revision, String summary,
                PackReview standard, PackReview extras, boolean mapConflict, boolean optional,
                BiConsumer<Boolean, Boolean> accepted) {
        super(Component.literal(previous.isBlank() ? "Set up the server pack" : "Review pack changes"));
        this.server = server;
        this.notes = new PackSummary(summary);
        revisions = previous.isBlank() ? revision : previous + " → " + revision;
        this.parent = parent;
        this.standard = standard;
        this.extras = extras;
        this.accepted = accepted;
        this.mapConflict = mapConflict;
        this.optional = optional;
    }

    private PackReview plan() { return optional && extras != null ? extras : standard; }
    private List<PackReview.Row> list() { return showAll ? plan().all() : plan().changes(); }
    private int listSpace() { return height - (mapConflict ? 174 : 162); }
    private int rows() { return Math.max(1, (listSpace() - notes.height()) / 23); }
    @Override public Component getNarrationMessage() { return notes.narration(title); }
    private int pages() { return Math.max(1, (list().size()+rows()-1)/rows()); }
    private int span() { return Math.min(476, width-16); }
    private void move(int to) {
        page = Math.clamp(to, 0, pages()-1);
        prev.active = page > 0;
        next.active = page+1 < pages();
        toggle.setMessage(Component.literal(showAll ? "Changes" : "All files"));
    }

    private Button button(String text, int x, int y, int w, Runnable action) {
        return addRenderableWidget(Button.builder(Component.literal(text), b -> action.run()).bounds(x,y,w,20).build());
    }

    @Override protected void init() {
        int left = (width-span())/2, right = left+span(), mid = width/2;
        int bottom = height-26;
        notes.layout(font, span(), Math.min(50, listSpace() - 23));
        int tools = 42 + notes.height();
        int unit = Math.min(128, (span()-8)/3);
        button("Install once", mid-unit*3/2-4, bottom, unit, () -> accepted.accept(false, optional))
                .setTooltip(Tooltip.create(Component.literal("Ask me before future pack changes.")));
        button("Trust and install", mid-unit/2, bottom, unit, () -> accepted.accept(true, optional))
                .setTooltip(Tooltip.create(Component.literal("Allow future pack updates and restarts for this server.")));
        button("Cancel", mid-unit/2+unit+4, bottom, unit, this::onClose);
        toggle = button("", left, tools, 75, () -> { showAll = !showAll; move(0); });
        if (extras != null) {
            addRenderableWidget(Button.builder(extrasLabel(), b -> {
                optional = !optional;
                b.setMessage(extrasLabel());
                move(0);
            }).bounds(left+78, tools, 119, 20).build());
        }
        prev = button("<", right-97, tools, 20, () -> move(page-1));
        next = button(">", right-20, tools, 20, () -> move(page+1));
        move(page);
    }

    private Component extrasLabel() { return Component.literal("Recommended " + (optional ? "ON" : "OFF")); }
    @Override public void onClose() { minecraft.setScreen(parent); }
    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (dy == 0) return false;
        move(page + (dy > 0 ? -1 : 1));
        return true;
    }
    private String fit(String value, int space) {
        return font.width(value) <= space ? value : font.plainSubstrByWidth(value, space-9) + "…";
    }
    @Override public void render(GuiGraphics gui, int mx, int my, float tick) {
        super.render(gui, mx, my, tick);
        int mid = width/2, left = (width-span())/2, right = left+span();
        var p = plan();
        gui.drawCenteredString(font, title, mid, 5, 0x83efd5);
        gui.drawCenteredString(font, fit(server, span()), mid, 17, -1);
        String summary = p.adds()+" new   "+p.updates()+" updated   "+p.removals()+" removed   "+PackReview.amount(p.bytes());
        gui.drawCenteredString(font, fit(summary, span()), mid, 30, 0xdceafa);
        notes.draw(gui, font, left, 42, span());
        gui.drawCenteredString(font, (page+1) + "/" + pages(), right-48, 48 + notes.height(), -1);
        var entries = list();
        String hover = my < 28 ? server + "\nPack " + revisions : null;
        if (entries.isEmpty()) gui.drawCenteredString(font, "No downloads needed for this selection.", mid, 71 + notes.height(), 0xbcd1dc);
        for (int i = 0; i < rows() && page*rows()+i < entries.size(); i++) {
            var e = entries.get(page*rows()+i);
            int y = 65 + notes.height() + i*23;
            boolean over = mx >= left && mx < right && my >= y && my < y+22;
            gui.fill(left,y,right,y+22,over ? 0xee294451 : 0xc20e1c26);
            int color = switch (e.action()) {
                case "Remove" -> 0xffa48f;
                case "Add", "Preset" -> 0x91f6cd;
                case "Update", "Restore" -> 0xffda82;
                default -> 0xb1c6cc;
            };
            gui.drawString(font,e.action(),left+4,y+2,color);
            String target = e.target();
            if (font.width(target) > span()-74) target = "…" + font.plainSubstrByWidth(target,span()-83,true);
            gui.drawString(font,target,left+67,y+2,-1);
            gui.drawString(font,fit(e.description(),span()-8),left+4,y+12,0xb2cbd4);
            if (over) hover = e.target()+"\n"+e.description()+"\n"+e.details();
        }
        int footer = height-94;
        if (mapConflict) gui.drawCenteredString(font, "Local minimap settings will be backed up and replaced.",mid,footer-12,0xffaa87);
        gui.drawCenteredString(font,p.restart() ? "MCM8 backs up changes and verifies downloads." : "Your files are ready.",mid,footer,0xe3f1f4);
        gui.drawCenteredString(font,p.restart() ? "Minecraft will restart and rejoin automatically." : "Minecraft will join without restarting.",mid,footer+12,0x83efd5);
        gui.drawCenteredString(font,"Only install from server owners you trust.",mid,footer+28,0xffdd96);
        gui.drawCenteredString(font,"Mods run with Minecraft's permissions.",mid,footer+39,0xffdd96);
        gui.drawCenteredString(font,"Trust allows future updates and automatic restarts.",mid,footer+51,0xd3dce3);
        if (hover != null && mx >= left && mx < right) {
            gui.renderTooltip(font, font.split(Component.literal(hover), Math.min(width/2-22,260)),mx,my);
        }
        notes.tooltip(gui, font, left, 42, span(), mx, my);
    }
}
