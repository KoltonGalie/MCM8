package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.catalog.CatalogSync;
import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.catalog.ModCatalog;
import dev.modreloader.hotadd.LiveSwitch;
import dev.modreloader.ui.ModReloaderScreen;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.PlayerFaceRenderer;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.PlayerSkin;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.ModList;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static dev.modreloader.client.DashboardButton.Style.PRIMARY;
import static dev.modreloader.client.DashboardButton.Style.SECONDARY;
import static dev.modreloader.client.DashboardButton.Style.SELECTED_TAB;
import static dev.modreloader.client.DashboardButton.Style.TAB;

/** Native mod-manager interface shared by the title and pause menus. */
final class CatalogScreen extends Screen {
    private enum Tab {
        BROWSE("Browse", DashboardIcon.BROWSE), INSTALLED("Installed", DashboardIcon.PACKAGE),
        PLAYERS("Players", DashboardIcon.PLAYERS), ACTIVITY("Activity", DashboardIcon.ACTIVITY);

        final String title;
        final DashboardIcon icon;

        Tab(String title, DashboardIcon icon) {
            this.title = title;
            this.icon = icon;
        }
    }

    private record Row(String id, String name, String subtitle, String badge, int color, PlayerSkin skin,
                       String icon) {
        Row(String id, String name, String subtitle, String badge, int color, PlayerSkin skin) {
            this(id, name, subtitle, badge, color, skin, "");
        }
    }
    private record Feedback(Component message, boolean error) {}

    record Layout(int left, int top, int right, int bottom, int divider, int listTop, int actions, int capacity) {
        static Layout forSize(int width, int height) {
            int span = Math.min(width - 18, 650);
            int depth = Math.min(height - 16, 374);
            int left = (width - span) / 2;
            int top = (height - depth) / 2;
            int right = left + span;
            int bottom = top + depth;
            int divider = span >= 470 ? right - 178 : right;
            int listTop = top + 89;
            int actions = bottom - 44;
            int capacity = Math.max(1, (actions - listTop - 3) / ROW_HEIGHT);
            return new Layout(left, top, right, bottom, divider, listTop, actions, capacity);
        }

        boolean wide() { return divider < right; }
    }

    private static final int ROW_HEIGHT = 26;
    private static final int PANEL = 0xFF16232D;
    private static final int CANVAS = 0xFF111B24;
    private static final int LINE = 0xFF2E4150;
    private static final int TEXT = 0xFFF3F7FA;
    private static final int MUTED = 0xFF9FB3C1;
    private static final int TEAL = 0xFF71DFBF;
    private static final int AMBER = 0xFFFFCE87;
    private static final int RED = 0xFFF4A6A1;
    private static final int BLUE = 0xFFA9CAFF;

    private final Screen parent;
    private final boolean offerJava = !dev.modreloader.inspect.JbrSupport.available();
    private Tab tab = Tab.BROWSE;
    private ModCatalog.Provider provider = ModCatalog.Provider.MODRINTH;
    private List<ModCatalog.Project> projects = List.of();
    private List<Row> entries = List.of();
    private final Map<Tab, Feedback> feedback = new EnumMap<>(Tab.class);
    private Layout layout;
    private String selectedId;
    private String query = "";
    private String installedQuery = "";
    private EditBox searchBox;
    private int page;
    private int request;
    private int refreshTicks;
    private boolean firstOpen = true;
    private boolean working;
    private boolean openingLocal;
    private boolean searching;
    private int searchDelay;
    private int inventoryRevision = -1;
    private int inventoryModCount = -1;
    private int inventoryRequest;
    private Map<String, CatalogInventory.Status> inventory = Map.of();

    CatalogScreen(Screen parent) {
        super(Component.literal("MCM8"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        layout = Layout.forSize(width, height);
        if (firstOpen) {
            firstOpen = false;
            requestProjects();
            requestInventory();
        }
        build();
    }

    private void build() {
        boolean restoreSearch = searchBox != null && searchBox.isFocused();
        int cursor = restoreSearch ? searchBox.getCursorPosition() : 0;
        setFocused(null);
        clearWidgets();
        entries = rowsForTab();
        page = Math.min(page, lastPage());
        int start = page * layout.capacity();
        int end = Math.min(entries.size(), start + layout.capacity());
        if (start < end && entries.subList(start, end).stream().noneMatch(row -> row.id().equals(selectedId))) {
            selectedId = entries.get(start).id();
        }
        int left = layout.left();
        int right = layout.right();
        int top = layout.top();
        action("Close", right - 62, top + 8, 51, SECONDARY, this::onClose);
        boolean pending = CatalogInstall.hasReady() || CatalogInstall.hasPendingRestart();
        if (pending) {
            action(CatalogInstall.pendingButton(minecraft), right - 174, top + 8, 106, PRIMARY,
                    () -> CatalogInstall.applyPending(minecraft,
                            ModActivity.forward("Install", false, message -> report(message, false)),
                            ModActivity.forward("Install", true, message -> report(message, true))))
                    .active = !CatalogInstall.isBusy();
        }

        if (offerJava) {
            int rightEdge = pending ? right - 179 : right - 67;
            action("Set up Java", rightEdge - 72, top + 8, 72, SECONDARY,
                    () -> minecraft.setScreen(new dev.modreloader.ui.JbrSetupScreen(this, null))).active = !working;
        }

        int tabWidth = (right - left - 22 - 3 * 4) / 4;
        for (Tab option : Tab.values()) {
            action(option.title, left + 11 + option.ordinal() * (tabWidth + 4), top + 34, tabWidth,
                    option == tab ? SELECTED_TAB : TAB, option.icon, () -> open(option));
        }

        searchBox = null;
        if (tab == Tab.BROWSE || tab == Tab.INSTALLED) {
            addSearch();
            if (restoreSearch) {
                setFocused(searchBox);
                searchBox.setCursorPosition(Math.min(cursor, searchBox.getValue().length()));
            }
        }
        for (int index = start; index < end; index++) {
            Row row = entries.get(index);
            addRenderableWidget(new RowButton(row, left + 11,
                    layout.listTop() + (index % layout.capacity()) * ROW_HEIGHT,
                    layout.divider() - left - 21));
        }

        if (tab == Tab.ACTIVITY && ServerUploadScreen.available(minecraft)) {
            action("Server uploads", layout.divider() - 105, top + 61, 95, SECONDARY,
                    this::openServerUploads);
        }
        addActions();
        action("Local JARs", left + 11, layout.bottom() - 25, 73, SECONDARY,
                DashboardIcon.PACKAGE, this::openLocal).active = !openingLocal;
        if (lastPage() > 0) {
            action("<", right - 58, layout.bottom() - 25, 21, SECONDARY, () -> goPage(-1)).active = page > 0;
            action(">", right - 32, layout.bottom() - 25, 21, SECONDARY, () -> goPage(1)).active = page < lastPage();
        }
    }

    private void addSearch() {
        int left = layout.left() + 11;
        int right = layout.divider() - 10;
        boolean browsing = tab == Tab.BROWSE;
        int sourceWidth = browsing ? 75 : 0;
        int y = layout.top() + 61;
        if (browsing) {
            action(provider == ModCatalog.Provider.MODRINTH ? "Modrinth" : "CurseForge", left, y, sourceWidth,
                    SECONDARY, this::changeProvider).active = !working;
        }
        int start = left + (browsing ? sourceWidth + 6 : 0);
        searchBox = new EditBox(font, start + 6, y + 5, Math.max(24, right - start - 68), 12,
                Component.literal(browsing ? "Search mods" : "Filter installed mods"));
        searchBox.setBordered(false);
        searchBox.setEditable(!working);
        searchBox.setMaxLength(128);
        searchBox.setHint(Component.literal(browsing ? "Find a mod…" : "Filter by name or ID…"));
        searchBox.setValue(browsing ? query : installedQuery);
        searchBox.setResponder(text -> {
            if (browsing) query = text;
            else installedQuery = text;
            searchDelay = browsing ? 7 : 1;
        });
        addRenderableWidget(searchBox);
        action(browsing ? "Search" : "Filter", right - 55, y, 55, SECONDARY, DashboardIcon.BROWSE,
                this::submitSearch).active = !working;
    }

    private void addActions() {
        Row row = selected();
        int x = layout.wide() ? layout.divider() + 11 : layout.left() + 11;
        int width = layout.right() - x - 11;
        int y = layout.actions();
        if (tab == Tab.PLAYERS && SharedCatalog.hasOffer()) {
            action("Review install offer", x, y, Math.min(width, 154), PRIMARY, () -> SharedCatalog.review(this));
        } else if (tab == Tab.PLAYERS && !SharedCatalog.localProgress().isEmpty()) {
            action("Restart client", x, y, Math.min(width, 154), SECONDARY, SharedCatalog::restart);
        } else if (tab == Tab.ACTIVITY && row != null && row.id().startsWith("pending-")) {
            action("Restart now", x, y, Math.min(width, 154), PRIMARY, DashboardIcon.RESTART,
                    () -> CatalogInstall.promptRestart(minecraft, text -> report(text, false), text -> report(text, true)))
                    .active = !CatalogInstall.isBusy();
        } else if (tab == Tab.ACTIVITY) {
            Path log = minecraft.gameDirectory.toPath().resolve("logs/latest.log");
            action("Open game log", x, y, Math.min(width, 154), SECONDARY,
                    () -> Util.getPlatform().openFile(log.toFile())).active = Files.isRegularFile(log);
        } else if (row != null && tab == Tab.BROWSE) {
            boolean shared = hosted();
            var state = inventory.get(row.id());
            boolean missing = state == null;
            boolean ready = state == CatalogInventory.Status.READY;
            boolean restart = state == CatalogInventory.Status.RESTART;
            boolean retry = state == CatalogInventory.Status.PENDING && !shared && minecraft.getCurrentServer() == null;
            String label = restart ? "Restart now" : ready ? CatalogInstall.pendingButton(minecraft)
                    : retry ? "Review install" : missing ? (shared ? "Install for session" : "Install") : row.badge();
            boolean actionable = missing || retry || ready || restart;
            boolean upload = ClientUploads.available(minecraft);
            int buttonWidth = ((shared && missing) || upload) && !layout.wide() ? Math.min(154, (width - 5) / 2)
                    : Math.min(width, 154);
            action(label, x, y, buttonWidth, actionable ? PRIMARY : SECONDARY,
                    restart ? DashboardIcon.RESTART : retry || ready ? DashboardIcon.POWER : missing ? DashboardIcon.DOWNLOAD : DashboardIcon.CHECK,
                    () -> {
                        if (restart) CatalogInstall.promptRestart(minecraft, text -> report(text, false), text -> report(text, true));
                        else if (ready) CatalogInstall.applyPending(minecraft, text -> report(text, false), text -> report(text, true));
                        else install(row, shared, true);
                    }).active = actionable && !working && !searching && !CatalogInstall.isBusy();
            if (upload) {
                action("Send to server", layout.wide() ? x : x + buttonWidth + 5,
                        layout.wide() ? y - 24 : y, buttonWidth, SECONDARY, () -> {
                            working = true;
                            build();
                            ClientUploads.send(minecraft,CatalogQueries.catalog(provider),row.id(),
                                    text -> setMessage(Tab.BROWSE,text,false),
                                    (text,failed) -> {
                                        report(Tab.BROWSE,Component.literal(text),failed);
                                        if (!failed && minecraft.screen == this && tab == Tab.BROWSE
                                                && ServerUploadScreen.available(minecraft)) openServerUploads();
                                    });
                        }).active = !working && !searching;
            }
            if (shared && missing) {
                action("Stage for session", layout.wide() ? x : x + buttonWidth + 5,
                        layout.wide() ? y - 24 : y, buttonWidth, SECONDARY, DashboardIcon.CLOCK,
                        () -> install(row, true, false)).active = !working && !searching;
            }
        } else if (row != null && tab == Tab.INSTALLED) {
            boolean actionable = !working && !LiveSwitch.isRuntime(row.id());
            boolean paused = LiveSwitch.isPaused(row.id());
            int column = Math.min(105,(width - 8) / 3);
            int actionWidth = layout.wide() ? width : column;
            action(paused ? "Turn on" : "Turn off", x, y, actionWidth, paused ? PRIMARY : SECONDARY,
                    DashboardIcon.POWER, () -> switchMod(row, paused ? LiveSwitch.Action.ON : LiveSwitch.Action.OFF))
                    .active = actionable;
            action("Check updates", layout.wide() ? x : x + column + 4,
                    layout.wide() ? y - 24 : y, actionWidth, SECONDARY, () -> checkUpdate(row)).active = actionable;
            action("Uninstall", layout.wide() ? x : x + 2 * (column + 4), layout.wide() ? y - 48 : y,
                    actionWidth, SECONDARY, () -> uninstall(row)).active = actionable;
        }
    }

    private List<Row> rowsForTab() {
        return switch (tab) {
            case BROWSE -> projects.stream().map(project -> {
                var status = inventory.get(project.id());
                String badge = status == CatalogInventory.Status.INSTALLED ? "Installed"
                        : status == CatalogInventory.Status.READY ? "Ready to apply"
                        : status == CatalogInventory.Status.SESSION_PENDING ? "Staged for session"
                        : status == CatalogInventory.Status.PENDING || status == CatalogInventory.Status.RESTART ? "Pending restart" : "";
                int color = status == CatalogInventory.Status.INSTALLED ? TEAL
                        : status != null ? AMBER : BLUE;
                String description = project.description().isBlank() ? providerName() + " / " + project.slug()
                        : project.description();
                return new Row(project.id(), project.title(), description, badge, color, null, project.icon());
            }).toList();
            case INSTALLED -> {
                String filter = installedQuery.strip().toLowerCase(Locale.ROOT);
                yield ModList.get().getMods().stream()
                        .filter(mod -> !mod.getModId().equals("minecraft") && !mod.getModId().equals("neoforge"))
                        .filter(mod -> mod.getModId().toLowerCase(Locale.ROOT).contains(filter)
                                || mod.getDisplayName().toLowerCase(Locale.ROOT).contains(filter))
                        .sorted(Comparator.comparing(mod -> mod.getDisplayName().toLowerCase(Locale.ROOT)))
                        .map(mod -> {
                            boolean paused = LiveSwitch.isPaused(mod.getModId());
                            boolean runtime = LiveSwitch.isRuntime(mod.getModId());
                            return new Row(mod.getModId(), mod.getDisplayName(),
                                    mod.getModId() + "  /  " + mod.getVersion(),
                                    runtime ? "Runtime" : paused ? "Off · session" : "Loaded",
                                    runtime ? BLUE : paused ? AMBER : TEAL, null);
                        }).toList();
            }
            case PLAYERS -> playerRows();
            case ACTIVITY -> java.util.stream.Stream.concat(java.util.stream.Stream.concat(
                    CatalogInstall.readyPaths().stream().map(path -> new Row("ready-" + path, path.getFileName().toString(),
                            "Apply from the dashboard or at the next launch", "Ready to apply", AMBER, null)),
                    CatalogInstall.pendingFiles().stream()
                    .map(name -> new Row("pending-" + name, name, "Activates when Minecraft restarts",
                            "Pending", AMBER, null))), ModActivity.entries().stream().map(entry ->
                    new Row(Long.toString(entry.id()), entry.action() + "  /  " + entry.time(),
                            entry.message().getString(), entry.failed() ? "Needs attention" : "",
                            entry.failed() ? RED : TEAL, null))).toList();
        };
    }

    private List<Row> playerRows() {
        if (minecraft.getConnection() == null) return List.of();
        Map<UUID, CatalogSync.PlayerProgress> progress = CatalogSync.playerProgress(minecraft.getSingleplayerServer())
                .stream().collect(Collectors.toMap(CatalogSync.PlayerProgress::id, Function.identity()));
        UUID local = minecraft.getUser().getProfileId();
        return minecraft.getConnection().getOnlinePlayers().stream()
                .sorted(Comparator.<net.minecraft.client.multiplayer.PlayerInfo, Boolean>comparing(
                                player -> !player.getProfile().getId().equals(local))
                        .thenComparing(player -> player.getProfile().getName(), String.CASE_INSENSITIVE_ORDER))
                .map(player -> {
                    UUID id = player.getProfile().getId();
                    var peer = progress.get(id);
                    boolean you = id.equals(local);
                    String state = peer == null ? you ? SharedCatalog.localProgress() : "" : peer.state();
                    String ping = player.getLatency() < 0 ? "Connected" : player.getLatency() + " ms";
                    return new Row(id.toString(), player.getProfile().getName(), you ? "You  /  " + ping : ping,
                            state, peer == null ? BLUE : peer.blocked() ? RED : peer.ready() ? TEAL : AMBER,
                            player.getSkin());
                }).toList();
    }

    private void open(Tab option) {
        if (tab == option) return;
        if (searchDelay != 0 && tab == Tab.BROWSE) requestProjects();
        searchDelay = 0;
        if (searchBox != null) searchBox.setFocused(false);
        tab = option;
        page = 0;
        selectedId = null;
        build();
    }

    private void changeProvider() {
        provider = provider == ModCatalog.Provider.MODRINTH ? ModCatalog.Provider.CURSEFORGE : ModCatalog.Provider.MODRINTH;
        inventory = Map.of();
        projects = List.of();
        requestProjects();
        requestInventory();
        build();
    }

    private void submitSearch() {
        if (working) return;
        searchDelay = 0;
        page = 0;
        selectedId = null;
        if (tab == Tab.BROWSE) requestProjects();
        build();
    }

    private void requestProjects() {
        int ticket = ++request;
        page = 0;
        selectedId = null;
        searchDelay = 0;
        searching = true;
        setMessage(Tab.BROWSE, "Searching " + providerName() + "…", false);
        CatalogQueries.search(provider, query, results -> {
            if (ticket != request) return;
            projects = results;
            searching = false;
            setMessage(Tab.BROWSE, results.isEmpty() ? "No compatible results." : "", false);
            if (tab == Tab.BROWSE) refresh();
        }, failure -> {
            if (ticket != request) return;
            searching = false;
            setMessage(Tab.BROWSE, failure, true);
            if (tab == Tab.BROWSE) refresh();
        });
    }

    private void requestInventory() {
        inventoryRevision = CatalogInstall.revision();
        inventoryModCount = ModList.get().getMods().size();
        int ticket = ++inventoryRequest;
        CatalogInventory.check(provider, statuses -> {
            if (ticket != inventoryRequest) return;
            inventory = statuses;
            if (tab == Tab.BROWSE) refresh();
        });
    }

    private void install(Row row, boolean shared, boolean autoRestart) {
        if (shared && autoRestart) {
            var server = minecraft.getSingleplayerServer();
            Runnable cancel = () -> minecraft.setScreen(this);
            minecraft.setScreen(new InstallReviewScreen("Restart the hosted session",
                    row.name() + " and its dependencies will be offered to your players. When everyone approves, "
                            + "MCM8 will save the world and restart Minecraft. Staging lets everyone keep playing.",
                    "Restart together", "Stage for later",
                    () -> startShared(row, server, true), () -> startShared(row, server, false), cancel));
            return;
        }
        startInstall(row, shared, autoRestart);
    }

    private void startShared(Row row, net.minecraft.client.server.IntegratedServer server, boolean restart) {
        minecraft.setScreen(this);
        if (minecraft.getSingleplayerServer() != server || !hosted()) {
            report(Component.literal("The hosted session changed. Review this install again."), true);
            return;
        }
        startInstall(row, true, restart);
    }

    private void startInstall(Row row, boolean shared, boolean autoRestart) {
        working = true;
        setMessage("Checking releases and dependencies…", false);
        build();
        boolean started = shared ? SharedCatalog.share(provider, row.id(), autoRestart,
                text -> report(Tab.BROWSE, text, false))
                : CatalogInstall.start(CatalogQueries.catalog(provider), row.id(), false,
                        text -> report(Tab.BROWSE, text, false), text -> report(Tab.BROWSE, text, true));
        if (!started && working) report(Component.literal("An installation is already in progress."), true);
    }

    private void switchMod(Row row, LiveSwitch.Action action) {
        working = true;
        setMessage("Checking " + row.name() + "…", false);
        build();
        LiveSwitch.switchFromDashboard(row.id(), action, minecraft, result -> {
            Component text = Component.literal(result.message());
            ModActivity.add("Installed", text, !result.ok());
            report(Tab.INSTALLED, text, !result.ok());
        });
    }

    private void uninstall(Row row) {
        if (CatalogInstall.isBusy()) {
            report(Component.literal("Finish the current installation first."), true);
            return;
        }
        working = true;
        build();
        var mc = minecraft;
        Path game = mc.gameDirectory.toPath().toAbsolutePath().normalize();
        Thread.startVirtualThread(() -> {
            try {
                var plan = ModUninstall.inspect(game, row.id());
                mc.execute(() -> {
                    working = false;
                    if (mc.screen != this) return;
                    mc.setScreen(new ConfirmScreen(approved -> {
                        mc.setScreen(this);
                        if (!approved) return;
                        working = true;
                        build();
                        Thread.startVirtualThread(() -> {
                            try {
                                if (!plan.equals(ModUninstall.inspect(game, row.id()))) throw new IOException("The installed mod changed.");
                                mc.execute(() -> {
                                    if (CatalogInstall.isBusy()) {
                                        report(Component.literal("Finish the current installation first."), true);
                                        return;
                                    }
                                    dev.modreloader.launch.Relauncher.uninstallAndQuit(mc, plan.filename(), plan.sha256(),
                                            error -> report(Component.literal(error), true));
                                });
                            } catch (IOException | RuntimeException e) {
                                mc.execute(() -> report(Component.literal("Cannot uninstall: " + e.getMessage()), true));
                            }
                        });
                    }, Component.literal("Uninstall " + row.name() + "?"),
                            Component.literal("Minecraft will save and close. MCM8 will move " + plan.filename()
                                    + " (" + String.join(", ", plan.ids()) + ") to modreloader/uninstalled/. "
                                    + (dev.modreloader.launch.Relauncher.prismRuntimeRoot(game).isPresent()
                                            ? "Prism will reopen this instance. " : "Open this instance again from your launcher. ")
                                    + "Worlds using this mod may lose content if saved without it."),
                            Component.literal("Save and uninstall"), Component.literal("Cancel")));
                });
            } catch (IOException | RuntimeException error) {
                mc.execute(() -> report(Component.literal("Cannot uninstall: " + error.getMessage()), true));
            }
        });
    }

    private void checkUpdate(Row row) {
        var file = ModList.get().getModFileById(row.id());
        if (file == null || !Files.isRegularFile(file.getFile().getFilePath())) {
            report(Component.literal("Update checks require an installed mod JAR."), true);
            return;
        }
        working = true;
        setMessage("Checking the installed JAR against Modrinth…", false);
        build();
        CatalogQueries.checkUpdate(file.getFile().getFilePath(), version -> {
            Component result = Component.literal(version.isBlank() ? row.name() + " is current on Modrinth."
                    : row.name() + " has a newer NeoForge release on Modrinth: " + version + ".");
            ModActivity.add("Update check", result, false);
            report(Tab.INSTALLED, result, false);
        }, failure -> {
            Component result = Component.literal(failure);
            ModActivity.add("Update check", result, true);
            report(Tab.INSTALLED, result, true);
        });
    }

    private void openLocal() {
        if (openingLocal) return;
        var watcher = ModReloader.WATCHER;
        if (watcher == null) {
            minecraft.setScreen(new ModReloaderScreen(List.of(), null, this));
            return;
        }
        openingLocal = true;
        Tab origin = tab;
        setMessage(origin, "Scanning local JARs…", false);
        refresh();
        Thread.startVirtualThread(() -> {
            try {
                var local = watcher.scanNow();
                minecraft.execute(() -> {
                    openingLocal = false;
                    setMessage(origin, "", false);
                    if (minecraft.screen == this) minecraft.setScreen(new ModReloaderScreen(local, null, this));
                });
            } catch (RuntimeException | LinkageError failure) {
                minecraft.execute(() -> {
                    openingLocal = false;
                    report(origin, Component.literal("Could not scan local JARs. " + failure.getMessage()), true);
                });
            }
        });
    }

    @Override
    public void onFilesDrop(List<Path> paths) {
        List<InstallFiles.Download> jars = paths.stream().filter(Files::isRegularFile)
                .filter(path -> InstallFiles.isJarName(path.getFileName().toString()))
                .map(path -> new InstallFiles.Download(path, path.getFileName().toString())).toList();
        if (jars.isEmpty()) {
            setMessage("Drop a mod JAR to add it to your local queue.", true);
            return;
        }
        minecraft.setScreen(new ConfirmScreen(accepted -> {
            minecraft.setScreen(this);
            if (!accepted) return;
            Path inbox = minecraft.gameDirectory.toPath().resolve("modreloader/inbox");
            Thread.startVirtualThread(() -> {
                try {
                    InstallFiles.publish(inbox, jars);
                    minecraft.execute(() -> {
                        ModActivity.add("Import", Component.literal("Added " + jars.size() + " JAR(s) to the local queue."), false);
                        if (minecraft.screen == this && ModReloader.WATCHER != null) openLocal();
                        else report(Component.literal("JARs added to the local queue."), false);
                    });
                } catch (IOException | RuntimeException failure) {
                    minecraft.execute(() -> report(Component.literal("Could not import JARs. " + failure.getMessage()), true));
                }
            });
        }, Component.literal("Review local mods"), Component.literal(
                "Add " + jars.size() + " JAR(s) to the local queue for review?")));
    }

    @Override
    public void tick() {
        if (searchDelay > 0 && --searchDelay == 0) submitSearch();
        if (++refreshTicks % 15 != 0) return;
        if (inventoryRevision != CatalogInstall.revision() || inventoryModCount != ModList.get().getMods().size()) {
            requestInventory();
            build();
        }
        if ((tab == Tab.PLAYERS || tab == Tab.ACTIVITY || tab == Tab.INSTALLED)
                && !entries.equals(rowsForTab())) build();
    }

    private void openServerUploads() {
        minecraft.setScreen(new ServerUploadScreen(this, minecraft.getConnection()));
    }

    private void report(Component text, boolean failed) {
        report(tab, text, failed);
    }

    private void report(Tab source, Component text, boolean failed) {
        working = false;
        feedback.put(source, new Feedback(text, failed));
        minecraft.gui.getChat().addMessage(text);
        refresh();
    }

    private void setMessage(String text, boolean failed) {
        setMessage(tab, text, failed);
    }

    private void setMessage(Tab source, String text, boolean failed) {
        feedback.put(source, new Feedback(Component.literal(text), failed));
    }

    private void refresh() {
        if (minecraft.screen == this) build();
    }

    private boolean hosted() {
        var server = minecraft.getSingleplayerServer();
        return server != null && (server.isPublished() || server.getPlayerList().getPlayerCount() > 1
                || EssentialSession.isHosting());
    }

    private String providerName() { return provider == ModCatalog.Provider.MODRINTH ? "Modrinth" : "CurseForge"; }

    private Row selected() {
        return entries.stream().filter(row -> row.id().equals(selectedId)).findFirst().orElse(null);
    }

    private int lastPage() { return Math.max(0, (entries.size() - 1) / layout.capacity()); }

    private void goPage(int direction) {
        int next = Math.clamp(page + direction, 0, lastPage());
        if (next == page) return;
        page = next;
        selectedId = null;
        build();
    }

    private DashboardButton action(String label, int x, int y, int width, DashboardButton.Style style, Runnable run) {
        return addRenderableWidget(new DashboardButton(label, x, y, width, 19, style, ignored -> run.run()));
    }

    private DashboardButton action(String label, int x, int y, int width, DashboardButton.Style style,
                                   DashboardIcon icon, Runnable run) {
        return addRenderableWidget(new DashboardButton(label, x, y, width, 19, style, icon, ignored -> run.run()));
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (key == GLFW.GLFW_KEY_F && hasControlDown() && searchBox != null) {
            setFocused(searchBox);
            searchBox.moveCursorToStart(false);
            searchBox.moveCursorToEnd(true);
            return true;
        }
        if ((key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) && searchBox != null && searchBox.isFocused()) {
            submitSearch();
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (vertical != 0 && lastPage() > 0 && y >= layout.listTop() && y < layout.actions()
                && x >= layout.left() && x < layout.divider()) {
            goPage(vertical > 0 ? -1 : 1);
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float delta) {
        g.fill(0, 0, width, height, 0xE00A1119);
        g.fill(layout.left() + 3, layout.top() + 4, layout.right() + 3, layout.bottom() + 4, 0x8504090D);
        g.fill(layout.left(), layout.top(), layout.right(), layout.bottom(), PANEL);
        g.renderOutline(layout.left(), layout.top(), layout.right() - layout.left(),
                layout.bottom() - layout.top(), LINE);
        g.fill(layout.left(), layout.top(), layout.right(), layout.top() + 2, TEAL);
        g.fill(layout.left() + 1, layout.top() + 57, layout.right() - 1, layout.bottom() - 29, CANVAS);
        if (layout.wide()) g.fill(layout.divider(), layout.top() + 57, layout.divider() + 1, layout.bottom() - 29, LINE);
        g.fill(layout.left() + 11, layout.top() + 7, layout.left() + 33, layout.top() + 29, 0xFF24423E);
        DashboardIcon.SWITCH.draw(g, layout.left() + 15, layout.top() + 11, 2, TEAL);
        if (layout.right() - layout.left() >= 330 || !offerJava
                || !(CatalogInstall.hasReady() || CatalogInstall.hasPendingRestart())) {
            g.drawString(font, getTitle(), layout.left() + 39, layout.top() + 13, TEXT, false);
        }
        if (searchBox != null) {
            int y = layout.top() + 61;
            g.fill(searchBox.getX() - 6, y, layout.divider() - 70, y + 19,
                    searchBox.isFocused() ? 0xFF2A4551 : 0xFF243440);
            g.fill(searchBox.getX() - 6, y + 18, layout.divider() - 70, y + 19, LINE);
        } else {
            g.drawString(font, tab == Tab.PLAYERS ? entries.size() + " connected" : "Recent operations",
                    layout.left() + 12, layout.top() + 70, MUTED, false);
        }
        if (entries.isEmpty()) {
            String empty = tab == Tab.BROWSE && searching ? "Loading projects…" : switch (tab) {
                case BROWSE -> "Search the catalog or drop a local JAR.";
                case INSTALLED -> "No matching installed mods.";
                case PLAYERS -> "Join a world to see its players.";
                case ACTIVITY -> "No recent mod activity.";
            };
            g.drawString(font, font.plainSubstrByWidth(empty, layout.divider() - layout.left() - 22),
                    layout.left() + 12, layout.listTop() + 8, MUTED, false);
        }
        if (layout.wide()) drawDetail(g);
        Feedback current = feedback.get(tab);
        String progress = CatalogInstall.progress();
        boolean busy = tab == Tab.BROWSE && (searching || searchDelay > 0 || working) || !progress.isEmpty();
        if (busy) {
            int left = layout.left() + 1;
            int span = layout.right() - left - 1;
            int pos = (int) ((Util.getMillis() / 10) % (span + 32)) - 32;
            g.fill(left + Math.max(0, pos), layout.bottom() - 30, left + Math.min(span, pos + 32),
                    layout.bottom() - 28, TEAL);
            if (!progress.isEmpty()) current = new Feedback(Component.literal(progress), false);
        }
        if (current != null) {
            int statusWidth = layout.right() - layout.left() - (lastPage() > 0 ? 158 : 106);
            g.drawString(font, font.plainSubstrByWidth(current.message().getString(), statusWidth),
                    layout.left() + 94, layout.bottom() - 20, current.error() ? RED : MUTED, false);
        }
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float delta) {
        super.render(g, mouseX, mouseY, delta);
        Feedback current = feedback.get(tab);
        if (current != null && !current.message().getString().isEmpty()
                && mouseY >= layout.bottom() - 25 && mouseY < layout.bottom() - 5
                && mouseX >= layout.left() + 94 && mouseX < layout.right() - (lastPage() > 0 ? 62 : 11)) {
            g.renderTooltip(font, current.message(), mouseX, mouseY);
        }
    }

    private void drawDetail(GuiGraphics g) {
        Row row = selected();
        int x = layout.divider() + 11;
        int y = layout.top() + 68;
        int width = layout.right() - x - 11;
        String title = row == null ? tab.title : row.name();
        String description = row == null ? switch (tab) {
            case BROWSE -> "Find a compatible NeoForge release.";
            case INSTALLED -> "Select a mod to inspect it.";
            case PLAYERS -> "Offers and readiness appear here while connected.";
            case ACTIVITY -> "Install and switch results appear here.";
        } : row.subtitle();
        if (tab == Tab.INSTALLED && row != null && !LiveSwitch.isRuntime(row.id())) {
            description += LiveSwitch.isPaused(row.id())
                    ? " · Client events are off for this session." : " · Turn off pauses supported client events for this session.";
        }
        DashboardIcon detailIcon = row != null && row.badge().equals("Installed") ? DashboardIcon.CHECK : tab.icon;
        g.fill(x, y - 1, x + 18, y + 17, 0xFF263B49);
        if (row == null || !CatalogIcons.draw(g, row.icon(), x + 1, y, 16)) {
            detailIcon.draw(g, x + 5, y + 4, 1, row == null ? BLUE : row.color());
        }
        g.drawString(font, font.plainSubstrByWidth(title, width - 23), x + 23, y + 4, TEXT, false);
        var lines = font.split(Component.literal(description), width);
        int maxLines = Math.max(1, (layout.actions() - y - 48) / 11);
        for (int i = 0; i < Math.min(lines.size(), maxLines); i++) {
            g.drawString(font, lines.get(i), x, y + 27 + i * 11, MUTED, false);
        }
        if (row != null && !row.badge().isEmpty()) {
            g.drawString(font, font.plainSubstrByWidth(row.badge(), width),
                    x, y + 29 + Math.min(lines.size(), maxLines) * 11, row.color(), false);
        }
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.setScreen(parent); }

    private final class RowButton extends Button {
        private final Row row;

        RowButton(Row row, int x, int y, int width) {
            super(x, y, width, ROW_HEIGHT - 3, Component.literal(row.name()), ignored -> {
                selectedId = row.id();
                build();
            }, DEFAULT_NARRATION);
            this.row = row;
            if (tab == Tab.ACTIVITY || tab == Tab.BROWSE && row.subtitle().length() > 44) {
                setTooltip(Tooltip.create(Component.literal(row.subtitle())));
            }
        }

        @Override
        public void renderWidget(GuiGraphics g, int mouseX, int mouseY, float delta) {
            int x = getX();
            int y = getY();
            boolean chosen = row.id().equals(selectedId);
            int right = x + getWidth();
            g.fill(x, y, right, y + getHeight(), chosen ? 0xFF29433F : isHoveredOrFocused() ? 0xFF263A48 : 0xFF202E39);
            if (chosen) g.fill(x, y, x + 2, y + getHeight(), TEAL);
            if (isFocused()) g.renderOutline(x, y, getWidth(), getHeight(), TEAL);
            if (row.skin() != null) {
                PlayerFaceRenderer.draw(g, row.skin(), x + 6, y + 4, 15);
            } else if (!CatalogIcons.draw(g, row.icon(), x + 6, y + 4, 15)) {
                g.fill(x + 6, y + 4, x + 21, y + 19, 0xFF334858);
                DashboardIcon icon = switch (row.badge()) {
                    case "Installed" -> DashboardIcon.CHECK;
                    case "Off · session" -> DashboardIcon.POWER;
                    case "Pending", "Pending restart", "Ready to apply" -> DashboardIcon.CLOCK;
                    case "Needs attention" -> DashboardIcon.ALERT;
                    default -> tab == Tab.BROWSE ? DashboardIcon.PACKAGE : tab.icon;
                };
                icon.draw(g, x + 10, y + 8, 1, row.color());
            }
            int badgeWidth = row.badge().isBlank() ? 0 : Math.min(116, Math.max(46, getWidth() / 3));
            int textWidth = Math.max(6, getWidth() - 35 - badgeWidth);
            g.drawString(font, font.plainSubstrByWidth(row.name(), textWidth), x + 27, y + 3, TEXT, false);
            g.drawString(font, font.plainSubstrByWidth(row.subtitle(), textWidth), x + 27, y + 13, MUTED, false);
            if (badgeWidth > 0) {
                String badge = font.plainSubstrByWidth(row.badge(), badgeWidth - 6);
                int badgeLeft = right - 9 - font.width(badge);
                g.fill(badgeLeft - 4, y + 4, right - 4, y + 19, 0xFF17262F);
                g.drawString(font, badge, badgeLeft, y + 8, row.color(), false);
            }
        }
    }
}
