package dev.modreloader.client;

import dev.modreloader.launch.Relauncher;
import dev.modreloader.launch.ClientRelease;
import dev.modreloader.ModReloader;
import dev.modreloader.pack.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.ModList;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.List;

public final class PackJoin {
    private static boolean bypass;
    private static boolean startupChecked;
    private static int checkTicks;
    private static String lastNotice = "";
    private static String resuming;
    private static int resumeTicks;
    private static boolean restoring;
    private static final String RESUME = "modreloader/pack/resume.txt";
    private static final String UPDATE = "modreloader/self-update/";
    private static volatile String deferred = "";
    private record Endpoint(URI uri, boolean configured) {}

    private PackJoin() {}

    public static boolean begin(Screen parent, Minecraft mc, ServerAddress address, ServerData data, boolean quickPlay) {
        return begin(parent, mc, address, data, quickPlay, false);
    }

    private static boolean begin(Screen parent, Minecraft mc, ServerAddress address, ServerData data, boolean quickPlay, boolean later) {
        if (bypass || data.isLan() || data.isRealm()) return false;
        if (restoring) {
            error(mc, parent, "Close Minecraft to finish restoring the previous pack.");
            return true;
        }
        Endpoint resolved;
        try { resolved = endpoint(mc, address); } catch (IOException | IllegalArgumentException failure) {
            error(mc, parent, failure.getMessage());
            return true;
        }
        URI endpoint = resolved.uri();
        ModReloader.LOGGER.debug("[MCM8] Checking server pack on {}", endpoint.getHost());
        var screen = new Status(parent, "Checking server pack…");
        mc.setScreen(screen);
        Thread.startVirtualThread(() -> {
            try {
                var tx = new PackTransaction(mc.gameDirectory.toPath());
                var state = tx.state();
                byte[] bytes;
                try {
                    bytes = PackHttp.manifest(endpoint);
                } catch (IOException failure) {
                    if (resolved.configured() || state.server().equals(endpoint.toString())) throw failure;
                    ModReloader.LOGGER.debug("[MCM8] No pack manifest for {}: {}", endpoint.getHost(), failure.toString());
                    bytes = null;
                }
                if (bytes == null) {
                    if (resolved.configured() || state.server().equals(endpoint.toString()))
                        throw new IOException("The configured pack endpoint is unavailable.");
                    mc.execute(() -> { if (mc.screen == screen) connect(parent, mc, address, data, quickPlay); });
                    return;
                }
                if (!state.server().isBlank() && !state.server().equals(endpoint.toString()) && !state.files().isEmpty())
                    throw new IOException("This instance manages a different server pack. Use a separate Minecraft instance for this server.");
                String installed = runtimeVersion();
                String minimum = PackManifest.minimumClient(bytes);
                boolean required = minimum != null && ClientRelease.newer(minimum, installed);
                if (!later || required) {
                    mc.execute(() -> screen.message = "Checking MCM8 releases on GitHub…");
                    ClientRelease release = null;
                    try { release = ClientRelease.latest(); }
                    catch (IOException unavailable) { ModReloader.LOGGER.debug("MCM8 release check unavailable", unavailable); }
                    if (required && (release == null || ClientRelease.newer(minimum, release.version())))
                        throw new IOException("This server requires MCM8 " + minimum + " or newer. A compatible GitHub release is unavailable. Try again later.");
                    if (release != null && release.shouldOffer(installed, required, deferred)) {
                        ModReloader.LOGGER.info("[MCM8] GitHub client update available: {} to {}", installed, release.version());
                        var offer = release;
                        var policy = tx.safe(UPDATE + "automatic.txt");
                        var attempt = tx.safe(UPDATE + "attempt.txt");
                        boolean automatic = Files.isRegularFile(policy) && Files.size(policy) < 4096
                                && Files.readString(policy).equals(endpoint.toString())
                                && !(Files.isRegularFile(attempt) && Files.size(attempt) < 64 && Files.readString(attempt).equals(offer.version()));
                        mc.execute(() -> {
                            if (mc.screen != screen) return;
                            boolean prism = Relauncher.canReopenForUpdate(mc.gameDirectory.toPath());
                            var prompt = new ClientUpdateScreen(installed, offer.version(), data.ip, minimum, required, prism, offer.notes(),
                                    remember -> {
                                        try {
                                            Files.createDirectories(policy.getParent());
                                            Files.writeString(attempt, offer.version());
                                            if (remember) Files.writeString(policy, endpoint.toString());
                                            var active = ModList.get().getModFileById("modreloader").getFile().getFilePath();
                                            screen.installing = true;
                                            screen.message = "Downloading and verifying MCM8 " + offer.version() + "…";
                                            screen.hint = prism ? "Minecraft will restart, then check the server pack." : "Reopen this instance after Minecraft closes.";
                                            mc.setScreen(screen);
                                            Relauncher.updateAndRejoin(mc, offer, active, data.ip, why -> error(mc, parent, why));
                                        } catch (IOException | RuntimeException e) { error(mc, parent, e.getMessage()); }
                                    }, () -> {
                                        if (required) mc.setScreen(parent);
                                        else {
                                            deferred = offer.version();
                                            begin(parent, mc, address, data, quickPlay, true);
                                        }
                                    }, () -> mc.setScreen(parent));
                            if (automatic && prism) prompt.update(false);
                            else mc.setScreen(prompt);
                        });
                        return;
                    }
                }
                var manifest = PackManifest.parse(bytes);
                if (Files.exists(tx.safe("modreloader/pack/pending.json"))) {
                    mc.execute(() -> {
                        if (mc.screen != screen) return;
                        mc.setScreen(new ConfirmScreen(recover -> {
                            if (recover) restoreAfterExit(mc, parent);
                            else mc.setScreen(parent);
                        }, Component.literal("Previous pack install was interrupted"),
                                Component.literal("Restore the previous pack, then reopen this instance and join again. Locally edited configs are kept."),
                                Component.literal("Review recovery"), Component.literal("Later")));
                    });
                    return;
                }
                var activeJar = ModList.get().getModFileById("modreloader").getFile().getFilePath().getFileName();
                String reserved = "mods/" + activeJar;
                if (manifest.files().stream().anyMatch(entry -> entry.id().equals("modreloader") || entry.target().equalsIgnoreCase(reserved))
                        || state.files().stream().anyMatch(file -> file.target().equalsIgnoreCase(reserved)))
                    throw new IOException("MCM8 updates itself from GitHub. Remove its JAR from this server's client pack.");
                boolean sameServer = state.server().equals(endpoint.toString());
                boolean optional = sameServer && state.optional();
                boolean hasExtras = manifest.files().stream().anyMatch(PackManifest.Entry::optional);
                var changed = tx.changes(manifest, endpoint, optional);
                boolean mapConflict = tx.requiresMapReview(changed, state, endpoint.toString());
                boolean freshMatch = changed.isEmpty() && state.files().isEmpty()
                        && manifest.files().stream().noneMatch(PackManifest.Entry::optional);
                if (freshMatch && !tx.matches(state, endpoint.toString(), manifest, optional)) {
                    tx.setState(new PackTransaction.State(endpoint.toString(), manifest.revision(),
                            List.of(), sameServer && state.trusted(), optional,
                            java.util.stream.Stream.concat(state.initialized().stream(), manifest.files().stream()
                                .filter(PackManifest.Entry::initial).map(e -> e.target().toLowerCase(java.util.Locale.ROOT)))
                                .distinct().toList()));
                }
                boolean ready = freshMatch || tx.readyToJoin(state, endpoint.toString(), manifest, optional, changed);
                boolean automatic = sameServer && state.trusted() && !mapConflict;
                var requiredFiles = optional && hasExtras ? changed.stream().filter(e -> !e.optional()).toList() : changed;
                var standard = ready || automatic ? null : PackReview.plan(tx, state, manifest, requiredFiles, false);
                var available = changed;
                if (standard != null && hasExtras && !optional) {
                    var recommended = new PackManifest(manifest.schema(), manifest.revision(),
                            manifest.files().stream().filter(PackManifest.Entry::optional).toList());
                    available = java.util.stream.Stream.concat(changed.stream(),
                            tx.changes(recommended, endpoint, true).stream()).toList();
                }
                var extrasPlan = !hasExtras || standard == null ? null : PackReview.plan(tx, state, manifest, available, true);
                mc.execute(() -> {
                    if (mc.screen != screen) return;
                    if (ready) {
                        connect(parent, mc, address, data, quickPlay);
                    } else if (automatic) {
                        install(mc, parent, address, data, quickPlay, endpoint, manifest, tx, true, optional, false);
                    } else {
                        mc.setScreen(new PackConsent(parent, data.ip, state.revision(), manifest.revision(), manifest.summary(),
                                standard, extrasPlan, mapConflict, optional, (trust, extras) ->
                                install(mc, parent, address, data, quickPlay, endpoint, manifest, tx, trust, extras, mapConflict)));
                    }
                });
            } catch (IOException | RuntimeException failure) {
                mc.execute(() -> { if (mc.screen == screen) error(mc, parent, failure.getMessage()); });
            }
        });
        return true;
    }

    static boolean revoke(Minecraft mc) {
        try {
            var tx = new PackTransaction(mc.gameDirectory.toPath());
            var state = tx.state();
            tx.setState(new PackTransaction.State(state.server(), state.revision(), state.files(), false, state.optional(), state.initialized()));
            return true;
        } catch (IOException failure) {
            error(mc, mc.screen, failure.getMessage());
            return false;
        }
    }

    static boolean revokeUpdates(Minecraft mc) throws IOException {
        return Files.deleteIfExists(new PackTransaction(mc.gameDirectory.toPath()).safe(UPDATE + "automatic.txt"));
    }

    private static String runtimeVersion() {
        return ModList.get().getModContainerById("modreloader").orElseThrow().getModInfo().getVersion().toString();
    }

    private static void install(Minecraft mc, Screen parent, ServerAddress address, ServerData data,
                                boolean quickPlay, URI endpoint, PackManifest manifest, PackTransaction tx,
                                boolean trusted, boolean optional, boolean approveMapReplacement) {
        var screen = new Status(parent, "Checking files and backing up changes…", manifest.summary());
        mc.setScreen(screen);
        Thread.startVirtualThread(() -> {
            try {
                var changed = tx.changes(manifest, endpoint, optional);
                boolean restart = PackTransaction.requiresRelaunch(tx.state(), manifest, optional, changed);
                mc.execute(() -> screen.plan(data.ip, trusted, restart, changed));
                tx.apply(endpoint.toString(), manifest, endpoint, trusted, optional, approveMapReplacement, entry -> {
                    if (entry.config() || entry.asset()) return;
                    var installed = ModList.get().getModFileById(entry.id());
                    if (installed != null) {
                        try {
                            var state = tx.state();
                            var existing = installed.getFile().getFilePath().toAbsolutePath().normalize();
                            if (state.files().stream().noneMatch(file -> file.id().equals(entry.id())
                                    && mc.gameDirectory.toPath().resolve(file.target()).toAbsolutePath().normalize().equals(existing)))
                                throw new IllegalStateException("Unmanaged mod already uses ID " + entry.id());
                        } catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
                    }
                }, message -> mc.execute(() -> screen.progress(message)));
                if (!restart) {
                    tx.finish();
                    mc.execute(() -> connect(parent, mc, address, data, quickPlay));
                    return;
                }
                mc.execute(() -> {
                    screen.message = "Pack installed. Restarting Minecraft…";
                    screen.hint = "Keep your launcher open. MCM8 will rejoin for you.";
                    Relauncher.saveAndRestartAsync(mc, "MCM8 server pack", () -> {
                        Files.writeString(tx.safe(RESUME), data.ip);
                    }, reason -> {
                        try {
                            Files.deleteIfExists(tx.safe(RESUME));
                            tx.rollback();
                            error(mc, parent, reason);
                        } catch (IOException failure) {
                            error(mc, parent, reason + " Recovery needed: " + failure.getMessage());
                        }
                    }, () -> {
                        Files.deleteIfExists(tx.safe(RESUME));
                        tx.rollback();
                    });
                });
            } catch (IOException | RuntimeException failure) {
                mc.execute(() -> error(mc, parent, failure.getMessage()));
            }
        });
    }

    static void tick(Minecraft mc) {
        if (!startupChecked && mc.screen instanceof TitleScreen && mc.getOverlay() == null) {
            startupChecked = true;
            try {
                var tx = new PackTransaction(mc.gameDirectory.toPath());
                var ticket = tx.safe(UPDATE + "rejoin.txt");
                if (Files.isRegularFile(ticket)) {
                    var lines = Files.size(ticket) <= 4096 ? Files.readAllLines(ticket) : List.<String>of();
                    Files.delete(ticket);
                    if (lines.size() == 2 && lines.getFirst().equals(runtimeVersion()) && ServerAddress.isValidAddress(lines.get(1))) {
                        String host = lines.get(1);
                        Files.deleteIfExists(tx.safe(UPDATE + "attempt.txt"));
                        ModReloader.LOGGER.info("[MCM8] Resuming server pack preflight after updating to {}", runtimeVersion());
                        begin(mc.screen, mc, ServerAddress.parseString(host), new ServerData(host, host, ServerData.Type.OTHER), false);
                        return;
                    }
                }
                var file = tx.safe(RESUME);
                if (Files.isRegularFile(file)) {
                    String address = Files.size(file) < 1024 ? Files.readString(file) : "";
                    Files.delete(file);
                    if (ServerAddress.isValidAddress(address)) {
                        resuming = address;
                        connect(mc.screen, mc, ServerAddress.parseString(address),
                                new ServerData(address, address, ServerData.Type.OTHER), false);
                    } else {
                        restoreAfterExit(mc, mc.screen);
                    }
                }
            } catch (IOException | RuntimeException failure) {
                error(mc, mc.screen, failure.getMessage());
            }
        }
        if (resuming != null) {
            var server = mc.getCurrentServer();
            boolean joined = mc.player != null && server != null && resuming.equals(server.ip);
            if (joined || mc.screen instanceof net.minecraft.client.gui.screens.DisconnectedScreen
                    || ++resumeTicks > 1200) {
                resuming = null;
                Screen parent = mc.screen;
                if (!joined) {
                    restoreAfterExit(mc, parent);
                    return;
                }
                Thread.startVirtualThread(() -> {
                    try {
                        new PackTransaction(mc.gameDirectory.toPath()).finish();
                    } catch (IOException failure) {
                        mc.execute(() -> error(mc, parent, "Pack recovery needed: " + failure.getMessage()));
                    }
                });
            }
        }
        if (++checkTicks < 1200) return;
        checkTicks = 0;
        ServerData server = mc.getCurrentServer();
        if (server == null || mc.player == null || server.isLan() || server.isRealm()) return;
        var connection = mc.getConnection();
        Thread.startVirtualThread(() -> {
            try {
                var endpoint = endpoint(mc, ServerAddress.parseString(server.ip)).uri();
                var tx = new PackTransaction(mc.gameDirectory.toPath());
                var state = tx.state();
                if (!state.server().equals(endpoint.toString())) return;
                var bytes = PackHttp.manifest(endpoint);
                if (bytes == null) return;
                var manifest = PackManifest.parse(bytes);
                mc.execute(() -> {
                    if (mc.getConnection() == connection && mc.player != null && !state.revision().equals(manifest.revision())
                            && !manifest.revision().equals(lastNotice)) {
                        lastNotice = manifest.revision();
                        mc.player.displayClientMessage(Component.literal("A server pack update is ready. Rejoin to update."), false);
                    }
                });
            } catch (IOException | RuntimeException ignored) {
            }
        });
    }

    private static Endpoint endpoint(Minecraft mc, ServerAddress address) throws IOException {
        String host = address.getHost();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        String logical = host + ":" + address.getPort();
        var settings = mc.gameDirectory.toPath().resolve("config/mcm8-pack-endpoints.properties");
        if (Files.isRegularFile(settings) && Files.size(settings) <= 16384) {
            var properties = new java.util.Properties();
            try (var in = Files.newInputStream(settings)) { properties.load(in); }
            String custom = properties.getProperty(logical);
            if (custom != null) return new Endpoint(PackManifest.https(custom), true);
        }
        return new Endpoint(PackManifest.https("https://" + host + "/.well-known/mcm8/" + address.getPort() + ".json"), false);
    }

    private static void restoreAfterExit(Minecraft mc, Screen parent) {
        restoring = true;
        Thread.startVirtualThread(() -> {
            try {
                PackRollbackWorker.start(mc.gameDirectory.toPath());
                mc.execute(() -> mc.setScreen(new ConfirmScreen(close -> {
                    if (close) mc.stop();
                    else mc.setScreen(parent);
                }, Component.literal("Could not rejoin"),
                        Component.literal("Close Minecraft to restore the previous pack after the game exits."),
                        Component.literal("Close and restore"), Component.literal("See connection screen"))));
            } catch (IOException | RuntimeException failure) {
                ModReloader.LOGGER.warn("[MCM8] Cannot schedule pack recovery", failure);
                mc.execute(() -> error(mc, parent, "Pack recovery needed. The backup and transaction journal were kept."));
            }
        });
    }

    private static void connect(Screen parent, Minecraft mc, ServerAddress addr, ServerData data, boolean quickPlay) {
        bypass = true;
        try { ConnectScreen.startConnecting(parent, mc, addr, data, quickPlay, null); }
        finally { bypass = false; }
    }

    private static void error(Minecraft mc, Screen parent, String message) {
        mc.setScreen(new ConfirmScreen(answer -> mc.setScreen(parent), Component.literal("MCM8 server pack"),
                Component.literal(message == null ? "The pack update did not finish." : message),
                Component.literal("Back"), Component.literal("Close")));
    }

    static final class Status extends Screen {
        private final Screen parent;
        private final PackSummary notes;
        private String message;
        private String hint = "Checking what this server needs before joining.";
        private String info = "", size = "";
        private int completed, total;
        private boolean installing;

        Status(Screen parent, String message) {
            this(parent, message, null);
        }

        Status(Screen parent, String message, String summary) {
            super(Component.literal("MCM8"));
            this.parent = parent;
            this.message = message;
            this.installing = summary != null;
            this.notes = new PackSummary(summary == null ? "" : summary);
        }

        void plan(String host, boolean trusted, boolean restart, List<PackManifest.Entry> changed) {
            hint = restart ? "Minecraft will restart and rejoin automatically." : "Joining without a restart.";
            info = (trusted ? "Trusted pack · " : "Server pack · ") + host;
            total = changed.size();
            size = PackReview.amount(changed.stream().mapToLong(PackManifest.Entry::size).sum());
        }

        private int span() { return Math.min(380, width - 24); }
        @Override protected void init() { notes.layout(font, span(), height - 117); }
        @Override public Component getNarrationMessage() { return notes.narration(title); }

        void progress(String update) {
            message = update;
            if (update.startsWith("Downloading ") || update.startsWith("Restoring ")) completed = Math.min(total, completed + 1);
            else completed = total + 1;
        }

        @Override public void onClose() { if (!installing) minecraft.setScreen(parent); }

        @Override
        public void render(GuiGraphics gui, int mx, int my, float tick) {
            super.render(gui, mx, my, tick);
            int x = width / 2, y = (height + notes.height()) / 2, w = span();
            int noteY = y - 30 - notes.height();
            gui.fill(x-w/2-5, y-53-notes.height(), x+w/2+5, y+52, 0xe5102029);
            gui.drawCenteredString(font, font.plainSubstrByWidth(info.isEmpty() ? "MCM8" : info, w), x, y-43-notes.height(), 0x82e6cf);
            notes.draw(gui, font, x-w/2, noteY, w);
            String label = message;
            if (total > 0 && completed > 0 && completed <= total) {
                String action = message.startsWith("Restoring ") ? "Restoring verified files" : "Downloading and verifying";
                gui.drawCenteredString(font, action + " · " + completed + "/" + total + " · " + size, x, y-25, -1);
                label = message.substring(message.indexOf(" · ")+3);
                label = label.substring(label.lastIndexOf('/')+1);
            }
            gui.drawCenteredString(font, font.plainSubstrByWidth(label, w), x, y-9, -1);
            if (total > 0) {
                gui.fill(x-w/2, y+8, x+w/2, y+12, 0xff324851);
                gui.fill(x-w/2, y+8, x-w/2 + w * Math.max(0, completed-1) / total, y+12, 0xff71dfbf);
            }
            gui.drawCenteredString(font, font.plainSubstrByWidth(hint, w), x, y+22, 0xd6e2e8);
            if (!installing) gui.drawCenteredString(font, "Esc to cancel", x, y+36, 0xa6b5bc);
            notes.tooltip(gui, font, x-w/2, noteY, w, mx, my);
        }
    }
}
