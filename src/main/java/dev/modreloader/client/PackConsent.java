package dev.modreloader.client;

import dev.modreloader.pack.PackManifest;
import dev.modreloader.pack.PackTransaction;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import java.net.URI;
import java.util.List;
import java.util.ArrayList;
import java.util.function.BiConsumer;

final class PackConsent extends Screen {
    private final Screen parent;
    private final PackManifest manifest;
    private final BiConsumer<Boolean, Boolean> accepted;
    private final List<PackTransaction.Owned> previous;
    private final boolean mapConflict;
    private int page;
    private boolean optional;

    PackConsent(Screen parent, String server, PackManifest manifest, List<PackTransaction.Owned> previous,
                boolean mapConflict, boolean optional, BiConsumer<Boolean, Boolean> accepted) {
        super(Component.literal("Trust " + server + " to install this pack?"));
        this.parent = parent;
        this.manifest = manifest;
        this.previous = previous;
        this.accepted = accepted;
        this.mapConflict = mapConflict;
        this.optional = optional;
    }

    @Override protected void init() {
        int middle = width / 2;
        int row = height - 26;
        addRenderableWidget(Button.builder(Component.literal("Install once"), b -> accepted.accept(false, optional))
                .bounds(middle - 153, row, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Trust and install"), b -> accepted.accept(true, optional))
                .bounds(middle - 50, row, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), b -> onClose())
                .bounds(middle + 53, row, 100, 20).build());
        addRenderableWidget(Button.builder(Component.literal("<"), b -> page = Math.max(0, page - 1))
                .bounds(12, row - 22, 24, 20).build());
        addRenderableWidget(Button.builder(Component.literal(">"), b -> page = Math.min(pages() - 1, page + 1))
                .bounds(width - 36, row - 22, 24, 20).build());
        if (manifest.files().stream().anyMatch(PackManifest.Entry::optional))
            addRenderableWidget(Button.builder(Component.literal("Recommended mods: " + (optional ? "on" : "off")), b -> {
                optional = !optional;
                b.setMessage(Component.literal("Recommended mods: " + (optional ? "on" : "off")));
                page = Math.min(page, pages() - 1);
            }).bounds(middle - 90, row - 22, 180, 20).build());
    }

    private int rows() { return Math.max(1, (height - (mapConflict ? 122 : 110)) / 22); }
    private record Line(String label, String detail) {}

    private List<Line> review() {
        List<Line> lines = new ArrayList<>();
        for (var entry : manifest.files()) {
            String kind = "default".equals(entry.kind()) ? "First-install default"
                    : entry.asset() ? "Optional to use" : entry.kind();
            String label = (entry.optional() && !optional ? "Skipped" : kind) + " · " + entry.target();
            String detail = entry.id() + " · " + (entry.version() == null ? manifest.revision() : entry.version())
                    + " · " + URI.create(entry.url()).getHost();
            lines.add(new Line(label, detail));
        }
        for (var entry : previous) {
            if (manifest.files().stream().noneMatch(next -> next.target().equalsIgnoreCase(entry.target())
                    && (optional || !next.optional()))) {
                lines.add(new Line("Remove managed file · " + entry.target(), entry.id()));
            }
        }
        return lines;
    }

    private int pages() { return Math.max(1, (review().size() + rows() - 1) / rows()); }
    @Override public void onClose() { minecraft.setScreen(parent); }

    @Override public void render(GuiGraphics gui, int x, int y, float tick) {
        super.render(gui, x, y, tick);
        gui.drawCenteredString(font, title, width / 2, 12, -1);
        gui.drawCenteredString(font, "Only continue if you trust the people who run this server.", width / 2, 25, 0xffe090);
        gui.drawCenteredString(font, "Mods run code with Minecraft's permissions.", width / 2, 37, 0xffe090);
        if (mapConflict) gui.drawCenteredString(font, "Installing will back up and replace local minimap settings.",
                width / 2, 49, 0xffe090);
        var lines = review();
        for (int i = 0; i < rows() && page * rows() + i < lines.size(); i++) {
            var line = lines.get(page * rows() + i);
            int top = (mapConflict ? 65 : 53) + 22 * i;
            gui.drawString(font, font.plainSubstrByWidth(line.label(), width - 24), 12, top, -1);
            gui.drawString(font, font.plainSubstrByWidth(line.detail(), width - 24), 12, top + 10, 0xaaaaaa);
        }
    }
}
