package dev.modreloader.client;

import java.util.List;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;

/** Reviews files on the connected server using its permission-checked pack commands. */
final class ServerUploadScreen extends Screen {
    private enum Waiting { NONE, LIST, APPROVAL }
    private final Screen parent;
    private final ClientPacketListener connection;
    private List<UploadListing> files = List.of();
    private int page;
    private Waiting waiting = Waiting.NONE;
    private String status = "";
    private String approvalName;
    private long deadline;
    private boolean opened;

    ServerUploadScreen(Screen parent, ClientPacketListener connection) {
        super(Component.literal("Server uploads"));
        this.parent = parent;
        this.connection = connection;
    }

    static boolean available(Minecraft mc) {
        return ClientUploads.available(mc) && mc.player.hasPermissions(4);
    }

    @Override protected void init() {
        if (!opened) {
            opened = true;
            request(Waiting.LIST, "mcm8pack uploads", "Loading uploads…");
        } else layoutButtons();
    }

    private void request(Waiting next, String command, String progress) {
        if (minecraft.getConnection() != connection || !available(minecraft)) {
            onClose();
            return;
        }
        waiting = next;
        deadline = Util.getMillis() + 15000;
        status = progress;
        layoutButtons();
        connection.sendCommand(command);
    }

    private int rows() { return Math.max(1, (height - 112) / 23); }

    private void layoutButtons() {
        clearWidgets();
        int w = Math.min(360, width - 20), x = (width - w) / 2;
        int last = Math.max(0, (files.size() - 1) / rows());
        page = Math.min(page, last);
        for (int i = page * rows(); i < Math.min(files.size(), (page + 1) * rows()); i++) {
            var entry = files.get(i);
            var row = button(font.plainSubstrByWidth(entry.filename(), w - 16), x, 46 + i % rows() * 23, w,
                    () -> confirm(entry));
            row.active = waiting == Waiting.NONE;
            row.setTooltip(Tooltip.create(Component.literal(entry.filename() + "\nSHA-256 " + entry.hash())));
        }
        int y = height - 28;
        button("Back", x, y, 55, this::onClose);
        button("Refresh", x + 59, y, 58, () -> request(Waiting.LIST, "mcm8pack uploads", "Refreshing…"))
                .active = waiting == Waiting.NONE;
        if (last > 0) {
            button("<", x + w - 52, y, 24, () -> { page--; layoutButtons(); }).active = page > 0;
            button(">", x + w - 24, y, 24, () -> { page++; layoutButtons(); }).active = page < last;
        }
    }

    private Button button(String label, int x, int y, int w, Runnable action) {
        return addRenderableWidget(Button.builder(Component.literal(label), b -> action.run())
                .bounds(x, y, w, 20).build());
    }

    private void confirm(UploadListing entry) {
        minecraft.setScreen(new ConfirmScreen(yes -> {
            if (minecraft.getConnection() != connection || !available(minecraft)) {
                onClose();
                return;
            }
            minecraft.setScreen(this);
            if (yes) {
                approvalName = entry.filename();
                request(Waiting.APPROVAL, "mcm8pack accept-upload " + entry.hash(), "Installing " + approvalName);
            }
        }, Component.literal("Install " + entry.filename() + "?"),
            Component.literal("This adds the JAR to the server’s mods folder. A restart may be required. Client pack updates are published separately."),
            Component.literal("Install on server"), Component.literal("Cancel")));
    }

    static void message(ClientChatReceivedEvent.System event) {
        if (event.isOverlay() || !(Minecraft.getInstance().screen instanceof ServerUploadScreen s)
                || s.minecraft.getConnection() != s.connection) return;
        String message = event.getMessage().getString();
        if (s.waiting == Waiting.LIST) {
            var result = UploadListing.parse(message);
            if (result.isPresent()) {
                s.files = result.get();
                if (s.approvalName != null) {
                    s.status = "Installed " + s.approvalName + " to the server mods folder.";
                    s.approvalName = null;
                } else s.status = s.files.isEmpty() ? "No pending uploads." : "Select a file to review.";
                s.waiting = Waiting.NONE;
                event.setCanceled(true);
                s.layoutButtons();
                return;
            }
        } else if (s.waiting == Waiting.APPROVAL && message.startsWith("Accepted " + s.approvalName + " into mods/.")) {
            s.request(Waiting.LIST, "mcm8pack uploads", "Refreshing…");
            return;
        }
        if (s.waiting != Waiting.NONE && (message.startsWith("Upload review stopped:") || message.equals("The upload inbox is busy."))) {
            s.waiting = Waiting.NONE;
            s.approvalName = null;
            s.status = message;
            s.layoutButtons();
        }
    }

    @Override public void tick() {
        if (minecraft.getConnection() != connection || !available(minecraft)) { onClose(); return; }
        if (waiting != Waiting.NONE && Util.getMillis() >= deadline) {
            waiting = Waiting.NONE;
            approvalName = null;
            status = "No reply yet. Refresh to check the inbox.";
            files = List.of();
            layoutButtons();
        }
    }

    @Override public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        super.render(g, mouseX, mouseY, delta);
        g.drawCenteredString(font, getTitle(), width / 2, 12, 0x71DFBF);
        g.drawCenteredString(font, font.plainSubstrByWidth(status, width - 16), width / 2, 30, 0xE4EBF0);
    }

    @Override public void onClose() {
        minecraft.setScreen(minecraft.getConnection() == connection ? parent : null);
    }
}
