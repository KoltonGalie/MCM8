package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.capability.Capabilities;
import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.catalog.ModCatalog;
import dev.modreloader.hotadd.HotAddEngine;
import dev.modreloader.hotadd.LateAccessTransformers;
import dev.modreloader.hotadd.RunState;
import dev.modreloader.hotadd.RuntimeLanguageProviders;
import dev.modreloader.hotadd.StockAccess;
import dev.modreloader.inspect.ModInspection;
import dev.modreloader.inspect.ModInspector;
import dev.modreloader.launch.Relauncher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.VersionSupportMatrix;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Prepares verified installs in the background and applies eligible changes on the game thread. */
final class CatalogInstall {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static volatile String workProgress = "";
    private static final Map<Path, String> PENDING_RESTART = new LinkedHashMap<>();
    private static final Set<Path> PENDING_SESSION = new LinkedHashSet<>();
    private record Staged(Candidate candidate, boolean reused) {}
    private static final Map<Path, Staged> READY = new LinkedHashMap<>();
    private static Plan deferredPlan;
    private static boolean restarting;
    private static String restartWorld = "";
    private static LiveBatch liveBatch;
    private static LiveBatch returningToWorld;
    private static long startedWorldReturn;
    private static int revision;
    private static final Set<HotAddEngine.FailureKind> RESTART_FAILURES = Set.of(
            HotAddEngine.FailureKind.JBR_REQUIRED, HotAddEngine.FailureKind.MIXIN_RUNTIME,
            HotAddEngine.FailureKind.MIXIN_TARGET, HotAddEngine.FailureKind.ACCESS_TRANSFORMER,
            HotAddEngine.FailureKind.COREMOD,
            HotAddEngine.FailureKind.UNSUPPORTED_TIER, HotAddEngine.FailureKind.CAPABILITY,
            HotAddEngine.FailureKind.CLIENT_REGISTRATION, HotAddEngine.FailureKind.NETWORK_PAYLOAD,
            HotAddEngine.FailureKind.RUNTIME_DIRTY);

    private record Candidate(InstallFiles.Download download, ModInspection inspection, String startupReason,
                             boolean worldReload, boolean languageProvider, boolean stockAccess,
                             String loadedAccessTarget, boolean resourceReload, String sha512) {
        boolean startupOnly() {
            return startupReason != null;
        }
    }
    private record Prepared(List<Candidate> candidates, List<Path> paths, Set<Path> reused) {}
    private record LiveBatch(Session session, List<Path> paths, Set<Path> reused, int applied, int reloadFailures,
                             String reopenWorld, Consumer<Component> success, Consumer<Component> failure) {}
    private record Session(Object connection, IntegratedServer server, boolean shared) {
        static Session capture(Minecraft minecraft) {
            var server = minecraft.getSingleplayerServer();
            return new Session(minecraft.getConnection(), server, server != null
                    && (server.isPublished() || server.getPlayerList().getPlayerCount() > 1
                            || EssentialSession.isHosting()));
        }

        boolean connected() {
            return shared || (server == null && connection != null);
        }
    }
    @FunctionalInterface
    private interface Resolver {
        List<ModCatalog.File> resolve() throws IOException, InterruptedException;
    }

    private CatalogInstall() {}

    static boolean start(ModCatalog catalog, String project, boolean stageOnly, Consumer<Component> success,
                         Consumer<Component> failure) {
        return start(catalog, () -> catalog.resolve(project), stageOnly, false,
                ModActivity.forward("Install", false, success), ModActivity.forward("Install", true, failure));
    }

    static boolean startPinned(ModCatalog catalog, List<ModCatalog.Pin> pins, Consumer<Component> success,
                               Consumer<Component> failure) {
        return start(catalog, () -> catalog.resolvePinned(pins), true, true,
                ModActivity.forward("Session", false, success), ModActivity.forward("Session", true, failure));
    }

    private static boolean start(ModCatalog catalog, Resolver resolver, boolean stageOnly, boolean pinned,
                                 Consumer<Component> success, Consumer<Component> failure) {
        if (restarting || !BUSY.compareAndSet(false, true)) return false;
        Minecraft minecraft = Minecraft.getInstance();
        Session session = Session.capture(minecraft);
        Screen owner = minecraft.screen;
        workProgress = "Resolving release and dependencies…";
        Path gameDir = minecraft.gameDirectory.toPath();
        Thread.startVirtualThread(() -> {
            List<Path> downloads = new ArrayList<>();
            Path workspace = null;
            try {
                List<ModCatalog.File> resolved = resolver.resolve();
                if (resolved.size() > 32 || resolved.stream().mapToLong(ModCatalog.File::size)
                        .filter(size -> size > 0).reduce(0L, (total, size) ->
                                total + Math.min(size, 513L * 1024 * 1024)) > 512L * 1024 * 1024) {
                    throw new IOException("The catalog batch exceeds 512 MiB or 32 projects.");
                }
                Path cache = gameDir.resolve("modreloader/downloads");
                Files.createDirectories(cache);
                workspace = Files.createTempDirectory(cache, "install-");
                List<InstallFiles.Download> fetched = new ArrayList<>();
                for (ModCatalog.File file : resolved) {
                    if (!InstallFiles.isJarName(file.name())) throw new IOException("Invalid catalog JAR filename.");
                    Path temp = workspace.resolve(file.name());
                    if (downloads.contains(temp)) throw new IOException("The batch contains duplicate JAR filenames.");
                    downloads.add(temp);
                    workProgress = "Downloading " + downloads.size() + " / " + resolved.size() + " · " + file.name();
                    catalog.download(file, temp);
                    fetched.add(new InstallFiles.Download(temp, file.name()));
                }
                workProgress = "Checking compatibility…";
                Prepared prepared = prepare(fetched, pinned);
                if ((!stageOnly || pinned) && !minecraft.submit(() -> Session.capture(minecraft).equals(session))
                        .get(10, TimeUnit.SECONDS)) {
                    throw new IOException("The world or server changed during download. Run install again.");
                }
                prepared = publish(prepared, stageOnly, session);
                Prepared installed = prepared;
                minecraft.execute(() -> {
                    BUSY.set(false);
                    revision++;
                    try {
                        activate(minecraft, session, installed, stageOnly, pinned, owner, success, failure);
                    } catch (RuntimeException | LinkageError e) {
                        installed.paths().forEach(path -> PENDING_RESTART.putIfAbsent(path, ""));
                        failure.accept(Component.literal("JARs staged. " + e.getMessage()));
                        ModReloader.LOGGER.debug("[MCM8] Catalog activation failed", e);
                    }
                });
            } catch (Exception | LinkageError e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                ModReloader.LOGGER.debug("[MCM8] Catalog installation failed", e);
                minecraft.execute(() -> {
                    BUSY.set(false);
                    failure.accept(Component.literal("Installation stopped. " + e.getMessage()));
                });
            } finally {
                cleanup(downloads, workspace);
            }
        });
        return true;
    }

    private static Prepared prepare(List<InstallFiles.Download> fetched, boolean pinned) throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        Map<String, String> installing = new HashMap<>();
        Set<Path> matchedStaged = new HashSet<>();
        Set<String> launchEntries = new HashSet<>();
        Path mods = FMLPaths.MODSDIR.get().toAbsolutePath().normalize();
        ModList loaded = ModList.get();
        for (int index = 0; index < fetched.size(); index++) {
            InstallFiles.Download download = fetched.get(index);
            Map<String, String> services = InstallFiles.launchEntries(download.staged());
            Set<String> languageServices = InstallFiles.runtimeLanguageProviders(download.staged(), services);
            boolean languageProvider = !languageServices.isEmpty();
            boolean bootstrap = !services.isEmpty() && !languageProvider;
            ModInspection inspection = ModInspector.inspect(download.staged());
            boolean hasMods = inspection.ok() && !inspection.mods().isEmpty();
            if (!hasMods && !languageProvider && !InstallFiles.isLaunchLibrary(download.staged())) {
                throw new IOException(download.filename() + " is not a loadable NeoForge mod JAR. " + inspection.error());
            }
            Path onDisk = mods.resolve(download.filename());
            if (!hasMods && bootstrap && ActiveLaunchArchives.matches(onDisk, services.keySet(), download.staged())) continue;
            if (InstallFiles.matchesExisting(onDisk, download)) {
                if (languageProvider && RuntimeLanguageProviders.active(onDisk, languageServices)) continue;
                matchedStaged.add(onDisk);
            }
            boolean root = index == fetched.size() - 1;
            if (hasMods && inspection.mods().stream().allMatch(mod -> loaded.isLoaded(mod.modId()))) {
                if (pinned || root) {
                    for (ModInspection.Mod mod : inspection.mods()) {
                        Path current = loaded.getModFileById(mod.modId()).getFile().getFilePath();
                        if (!Files.isRegularFile(current) || Files.mismatch(current, download.staged()) != -1) {
                            throw new IOException(mod.modId() + " is installed with a different build. Replace it before syncing.");
                        }
                    }
                }
                continue;
            }
            for (ModInspection.Mod mod : inspection.mods()) {
                if (loaded.isLoaded(mod.modId()) || installing.putIfAbsent(mod.modId(), mod.version()) != null) {
                    throw new IOException("The batch would duplicate mod ID " + mod.modId() + ".");
                }
            }
            for (String service : services.keySet()) {
                if (!launchEntries.add(service)) {
                    throw new IOException("The batch contains two copies of " + services.get(service) + ".");
                }
            }
            var wrapper = dev.modreloader.inspect.WrapperJars.isWrapper(download.staged())
                    ? dev.modreloader.hotadd.WrapperJar.resolve(download.staged()) : null;
            Path payload = wrapper == null ? download.staged() : wrapper.effective();
            ModInspection payloadInspection = wrapper == null ? inspection : ModInspector.inspect(payload);
            boolean stockAccess = StockAccess.canAdapt(payload, payloadInspection);
            String startupReason = bootstrap || (!hasMods && !languageProvider)
                    ? InstallFiles.startupReason(services) : wrapper == null ? null : wrapper.startupReason();
            candidates.add(new Candidate(download, payloadInspection, startupReason,
                    !languageProvider && hasMods && (payloadInspection.registry()
                            || InstallFiles.needsWorldReload(payload)), languageProvider,
                    stockAccess, payloadInspection.accessTransformers() && !stockAccess
                            ? StockAccess.loadedTarget(payload) : null,
                    hasMods && hasClientAssets(download.staged()), CatalogInventory.sha512(download.staged())));
        }
        for (Candidate candidate : candidates) {
            for (ModInspection.Dependency dependency : candidate.inspection().dependencies()) {
                if (dependency.required()) checkDependency(candidate.download().filename(), dependency, installing, loaded);
            }
        }
        checkStagedIds(mods, installing.keySet(), launchEntries, loaded, matchedStaged);
        // Standalone provider archives have no mod ID for the ordinary dependency sort.
        candidates.sort(java.util.Comparator.comparing(candidate -> !candidate.languageProvider()));
        List<Path> targets = candidates.stream().map(candidate -> mods.resolve(candidate.download().filename())).toList();
        return new Prepared(List.copyOf(candidates), targets, Set.copyOf(matchedStaged));
    }

    private static boolean hasClientAssets(Path jar) throws IOException {
        try (var zip = new java.util.zip.ZipFile(jar.toFile())) {
            if (zip.stream().anyMatch(entry -> entry.getName().startsWith("assets/"))) return true;
            if (zip.getEntry(dev.modreloader.hotadd.JarInJar.METADATA_PATH) == null) return false;
        }
        for (var nested : dev.modreloader.hotadd.JarInJar.extract(jar).nested()) {
            if (!nested.declaresMod()) continue;
            try (var zip = new java.util.zip.ZipFile(nested.file().toFile())) {
                if (zip.stream().anyMatch(entry -> entry.getName().startsWith("assets/"))) return true;
            }
        }
        return false;
    }

    private static Prepared publish(Prepared prepared, boolean stageOnly, Session session) throws IOException {
        List<Candidate> candidates = prepared.candidates();
        boolean clientOnly = candidates.stream().allMatch(candidate -> candidate.inspection().clientSideOnly());
        if (!stageOnly && session.connected() && !clientOnly && candidates.stream().noneMatch(Candidate::startupOnly)) {
            throw new IOException("The host and players need matching versions. Ask the host to share the install, "
                    + "or use /modreloader stage to prepare it for a coordinated restart.");
        }
        Path mods = FMLPaths.MODSDIR.get().toAbsolutePath().normalize();
        List<InstallFiles.Download> downloads = new ArrayList<>();
        for (Candidate candidate : candidates) {
            var download = candidate.download();
            Path target = mods.resolve(download.filename());
            if (!prepared.reused().contains(target)) downloads.add(download);
            else if (!InstallFiles.matchesExisting(target, download)) {
                throw new IOException(download.filename() + " changed while preparing the install. Try again.");
            }
        }
        List<Path> planned = downloads.stream().map(download -> mods.resolve(download.filename())).toList();
        if (ModReloader.WATCHER != null) ModReloader.WATCHER.trackCatalogInstall(planned);
        try {
            InstallFiles.publish(mods, downloads);
            return prepared;
        } catch (IOException | RuntimeException e) {
            if (ModReloader.WATCHER != null) ModReloader.WATCHER.untrackCatalogInstall(planned);
            throw e;
        }
    }

    private static void activate(Minecraft minecraft, Session session, Prepared installed, boolean stageOnly,
                                 boolean pinned, Screen owner, Consumer<Component> success, Consumer<Component> failure) {
        List<Path> paths = installed.paths();
        if ((!stageOnly || pinned) && !Session.capture(minecraft).equals(session)) {
            if (!pinned) paths.forEach(path -> PENDING_RESTART.putIfAbsent(path, ""));
            failure.accept(Component.literal("JARs staged. The world or server changed during installation."));
            return;
        }
        if (stageOnly) {
            READY.keySet().removeAll(paths);
            if (pinned) PENDING_SESSION.addAll(paths);
            else paths.forEach(path -> PENDING_RESTART.putIfAbsent(path, ""));
            success.accept(Component.literal(pinned ? "The matching catalog files are ready for the next launch."
                    : "Installed " + paths.size() + " JAR(s) for the next client launch."));
            return;
        }
        if (installed.candidates().isEmpty()) {
            success.accept(Component.literal("The requested files are already loaded or were processed at startup. No changes needed."));
            return;
        }

        String blocker = liveBlocker(installed.candidates(), session.connected());
        if (blocker != null) {
            stageRestart(paths, blocker, "", success);
            if (minecraft.screen == owner) promptRestart(minecraft, success, failure);
            return;
        }
        for (int i = 0; i < paths.size(); i++) {
            Path path = paths.get(i);
            PENDING_RESTART.remove(path);
            READY.putIfAbsent(path, new Staged(installed.candidates().get(i), installed.reused().contains(path)));
        }
        revision++;
        if (minecraft.screen == owner) {
            review(minecraft, success, failure);
        } else {
            success.accept(Component.literal("Download ready. Open MCM8 to review and apply your changes."));
        }
    }

    private enum Action {
        LIVE("Activate mods", "Activate now"),
        RESOURCES("Reload game resources", "Reload resources"),
        WORLD("Reopen your world", "Save and reopen"),
        RESTART("Restart Minecraft", "Restart now");

        final String title;
        final String button;

        Action(String title, String button) {
            this.title = title;
            this.button = button;
        }
    }

    private record Plan(Action action, String detail, Session session, Map<Path, Staged> files) {}

    private static Plan plan(Minecraft minecraft) {
        Session session = Session.capture(minecraft);
        List<Candidate> candidates = READY.values().stream().map(Staged::candidate).toList();
        String reason = liveBlocker(candidates, session.connected());
        Action action;
        String detail;
        if (reason != null) {
            action = Action.RESTART;
            detail = restartDetails(session, reason);
        } else if (session.server() != null && candidates.stream().anyMatch(Candidate::worldReload)) {
            action = Action.WORLD;
            detail = "MCM8 will save and close “" + session.server().getWorldData().getLevelName()
                    + "”, activate the files, then reopen the same world. Minecraft stays open.";
        } else if (candidates.stream().anyMatch(Candidate::resourceReload)) {
            action = Action.RESOURCES;
            detail = "MCM8 will activate the files and refresh game resources such as textures and translations."
                    + (minecraft.level == null ? " Minecraft stays open." : " You stay in your world.");
        } else {
            action = Action.LIVE;
            detail = "MCM8 will activate the files in this session."
                    + (minecraft.level == null ? "" : " You stay in your world.")
                    + " If a mod registers a resource reload listener, Minecraft can briefly refresh its resources.";
        }
        return new Plan(action, detail, session, new LinkedHashMap<>(READY));
    }

    private static String restartDetails(Session session, String reason) {
        String effect = session.server() != null ? "MCM8 will save your world, restart Minecraft and reopen the save."
                : "MCM8 will restart Minecraft to load the staged files.";
        if (session.connected()) effect += " This ends the current multiplayer session.";
        return reason.isBlank() ? effect : effect + "\n\n" + reason;
    }

    static boolean hasReady() { return !READY.isEmpty(); }

    static Set<Path> readyPaths() { return Set.copyOf(READY.keySet()); }

    static String pendingButton(Minecraft minecraft) {
        return hasReady() ? plan(minecraft).action().button : "Restart now";
    }

    static void applyPending(Minecraft minecraft, Consumer<Component> success, Consumer<Component> failure) {
        if (isBusy()) return;
        if (deferredPlan != null && deferredPlan.equals(plan(minecraft))) {
            verifyAndApply(minecraft, deferredPlan, success, failure);
        } else {
            review(minecraft, success, failure);
        }
    }

    static void review(Minecraft minecraft, Consumer<Component> success, Consumer<Component> failure) {
        if (isBusy()) return;
        if (!hasReady()) {
            promptRestart(minecraft, success, failure);
            return;
        }
        Plan plan = plan(minecraft);
        Screen previous = minecraft.screen;
        Set<Path> files = new LinkedHashSet<>(plan.files().keySet());
        if (plan.action() == Action.RESTART) files.addAll(PENDING_RESTART.keySet());
        Runnable later = () -> {
            deferredPlan = plan;
            minecraft.setScreen(previous);
            success.accept(Component.literal("Changes deferred. Open MCM8 to apply them, or start Minecraft normally."));
        };
        String details = plan.detail() + "\n\nLater keeps the files for your next launch. You can also apply them from MCM8."
                + fileList(files);
        minecraft.setScreen(new InstallReviewScreen(plan.action().title, details, plan.action().button, "Later", () -> {
            minecraft.setScreen(previous);
            verifyAndApply(minecraft, plan, success, failure);
        }, later, later));
    }

    private static String fileList(Set<Path> paths) {
        return "\n\n" + paths.size() + (paths.size() == 1 ? " staged file" : " staged files") + "\n"
                + String.join("\n", paths.stream().map(path -> path.getFileName().toString()).toList());
    }

    private static void verifyAndApply(Minecraft minecraft, Plan approved, Consumer<Component> success,
                                       Consumer<Component> failure) {
        if (restarting || !BUSY.compareAndSet(false, true)) return;
        workProgress = "Verifying staged files…";
        Thread.startVirtualThread(() -> {
            try {
                for (var entry : approved.files().entrySet()) {
                    Path path = entry.getKey();
                    if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                            || !CatalogInventory.sha512(path).equals(entry.getValue().candidate().sha512())) {
                        throw new IOException(path.getFileName() + " changed after download. Restore the verified file before applying.");
                    }
                }
                minecraft.execute(() -> {
                    BUSY.set(false);
                    if (!approved.equals(plan(minecraft))) {
                        review(minecraft, success, failure);
                        return;
                    }
                    deferredPlan = null;
                    if (approved.action() == Action.RESTART) {
                        var server = approved.session().server();
                        restartNow(minecraft, server == null ? restartWorld : worldName(server),
                                server != null && EssentialSession.isHosting(), success, failure);
                        return;
                    }
                    // Keep providers ahead of their consumers when merging several deferred installs.
                    List<Path> paths = approved.files().entrySet().stream()
                            .sorted(java.util.Comparator.comparing(entry -> !entry.getValue().candidate().languageProvider()))
                            .map(Map.Entry::getKey).toList();
                    Set<Path> reused = new HashSet<>();
                    approved.files().forEach((path, staged) -> { if (staged.reused()) reused.add(path); });
                    String world = approved.action() == Action.WORLD ? worldName(approved.session().server()) : "";
                    if (!world.isEmpty()) {
                        minecraft.level.disconnect();
                        minecraft.disconnect(new TitleScreen());
                    }
                    READY.keySet().removeAll(paths);
                    revision++;
                    BUSY.set(true);
                    liveBatch = new LiveBatch(Session.capture(minecraft), paths, reused, 0,
                            ClientResourcePacks.reloadFailures(), world, success, failure);
                });
            } catch (IOException | RuntimeException ex) {
                minecraft.execute(() -> {
                    BUSY.set(false);
                    failure.accept(Component.literal("Could not apply staged changes. " + ex.getMessage()));
                });
            }
        });
    }

    private static String liveBlocker(List<Candidate> candidates, boolean connected) {
        if (RunState.isDirty()) return "A previous change requires a clean client launch.";
        Set<String> earlier = new HashSet<>();
        boolean registryAdaptation = !connected
                && Capabilities.available(Capabilities.Capability.REGISTRY_ADAPTATION);
        boolean lateAccess = LateAccessTransformers.enabled();
        for (Candidate candidate : candidates) {
            String file = candidate.download().filename();
            if (candidate.startupOnly()) return file + " " + candidate.startupReason();
            if (connected && !candidate.inspection().clientSideOnly()) {
                return "The host and players need matching versions. Confirm the server has these mods before rejoining.";
            }
            if (candidate.languageProvider()) continue;
            if (connected && candidate.worldReload()) return file + " needs the shared world reloaded.";
            boolean eligibleAccess = lateAccess || candidate.stockAccess();
            if (candidate.inspection().accessTransformers() && !eligibleAccess) {
                String target = candidate.loadedAccessTarget();
                return file + " needs access transformers applied at startup"
                        + (target == null ? "." : ". One target is already loaded: " + target + ".");
            }
            if (!candidate.inspection().canHotLoad(registryAdaptation, eligibleAccess, earlier::contains)) {
                String reason = candidate.inspection().blockReason();
                return file + " needs normal startup" + (reason == null ? "." : " (" + reason + ").");
            }
            candidate.inspection().mods().forEach(mod -> earlier.add(mod.modId()));
        }
        return null;
    }

    static int revision() {
        return revision;
    }

    static String progress() {
        if (returningToWorld != null) return "Reopening your world…";
        LiveBatch batch = liveBatch;
        if (batch != null && ClientResourcePacks.reloadInProgress()) return "Reloading game resources…";
        if (batch != null) return "Activating " + Math.min(batch.applied() + 1, batch.paths().size())
                + " / " + batch.paths().size();
        return BUSY.get() ? workProgress : restarting ? "Restarting Minecraft…" : "";
    }

    static void tick(Minecraft minecraft) {
        if (deferredPlan != null && (minecraft.getConnection() != deferredPlan.session().connection()
                || minecraft.getSingleplayerServer() != deferredPlan.session().server())) {
            deferredPlan = null;
        }
        if (returningToWorld != null) {
            LiveBatch batch = returningToWorld;
            if (minecraft.player != null && minecraft.level != null && minecraft.getOverlay() == null
                    && !ClientResourcePacks.reloadInProgress()
                    && worldName(minecraft.getSingleplayerServer()).equals(batch.reopenWorld())) {
                finishActivation(batch);
            } else if (minecraft.screen instanceof DisconnectedScreen
                    || System.nanoTime() - startedWorldReturn > TimeUnit.MINUTES.toNanos(5)) {
                worldReturnFailed(batch);
            }
            return;
        }
        if (liveBatch == null || minecraft.getOverlay() != null || ClientResourcePacks.reloadInProgress()) return;
        LiveBatch batch = liveBatch;
        int applied = batch.applied();
        if (applied > 0 && ClientResourcePacks.reloadFailures() != batch.reloadFailures()) {
            liveBatch = null;
            BUSY.set(false);
            queueRestart(minecraft, batch.paths().subList(applied - 1, batch.paths().size()),
                    "Minecraft failed to reload resources after loading " + batch.paths().get(applied - 1).getFileName() + ".",
                    batch.reopenWorld(), () -> {}, batch.success(), batch.failure());
            return;
        }
        if (applied > 0) {
            Path activated = batch.paths().get(applied - 1);
            PENDING_RESTART.remove(activated);
            PENDING_SESSION.remove(activated);
        }
        if (applied == batch.paths().size()) {
            liveBatch = null;
            if (batch.reopenWorld().isEmpty()) {
                finishActivation(batch);
            } else {
                returningToWorld = batch;
                startedWorldReturn = System.nanoTime();
                try {
                    minecraft.createWorldOpenFlows().openWorld(batch.reopenWorld(), () -> {
                        minecraft.setScreen(new TitleScreen());
                        worldReturnFailed(batch);
                    });
                } catch (RuntimeException | LinkageError e) {
                    ModReloader.LOGGER.warn("[MCM8] Could not reopen the current save after activation", e);
                    worldReturnFailed(batch);
                }
            }
            return;
        }
        List<Path> remaining = batch.paths().subList(applied, batch.paths().size());
        if (!Session.capture(minecraft).equals(batch.session())) {
            liveBatch = null;
            BUSY.set(false);
            queueRestart(minecraft, remaining, "The world or server changed during activation.",
                    batch.success(), batch.failure());
            return;
        }
        Path path = remaining.getFirst();
        HotAddEngine.Result result = HotAddEngine.add(path);
        if (result.ok()) {
            if (ModReloader.WATCHER != null) ModReloader.WATCHER.untrackCatalogInstall(List.of(path));
            liveBatch = new LiveBatch(batch.session(), batch.paths(), batch.reused(), applied + 1,
                    batch.reloadFailures(), batch.reopenWorld(), batch.success(), batch.failure());
            revision++;
            return;
        }
        liveBatch = null;
        if (RESTART_FAILURES.contains(result.kind()) || RunState.isDirty()) {
            BUSY.set(false);
            String progress = applied == 0 ? "" : applied + " JAR(s) already active. ";
            queueRestart(minecraft, remaining, progress + result.message(), batch.reopenWorld(),
                    () -> { if (!RunState.isDirty()) reopen(minecraft, batch); }, batch.success(), batch.failure());
            return;
        }

        workProgress = "Cleaning up unapplied files…";
        Thread.startVirtualThread(() -> {
            List<String> locked = new ArrayList<>();
            List<Path> deleted = new ArrayList<>();
            for (Path pending : remaining) {
                if (batch.reused().contains(pending)) continue;
                try {
                    Files.deleteIfExists(pending);
                    deleted.add(pending);
                } catch (IOException e) {
                    locked.add(pending.getFileName().toString());
                }
            }
            if (ModReloader.WATCHER != null) ModReloader.WATCHER.untrackCatalogInstall(deleted);
            minecraft.execute(() -> {
                BUSY.set(false);
                revision++;
                String summary = locked.isEmpty() ? "Live activation stopped. "
                        : "Remove these unapplied files before restarting: " + String.join(", ", locked) + ". ";
                if (applied > 0) summary = applied + " JAR(s) already active. " + summary;
                batch.failure().accept(Component.literal(summary + result.message()));
                if (!RunState.isDirty()) reopen(minecraft, batch);
            });
        });
    }

    private static void reopen(Minecraft minecraft, LiveBatch batch) {
        if (!batch.reopenWorld().isEmpty()) {
            minecraft.createWorldOpenFlows().openWorld(batch.reopenWorld(), () -> minecraft.setScreen(new TitleScreen()));
        }
    }

    private static void finishActivation(LiveBatch batch) {
        returningToWorld = null;
        BUSY.set(false);
        revision++;
        int count = batch.paths().size();
        batch.success().accept(Component.literal("Installed and activated " + count + (count == 1 ? " JAR." : " JARs.")));
    }

    private static void worldReturnFailed(LiveBatch batch) {
        if (returningToWorld != batch) return;
        returningToWorld = null;
        BUSY.set(false);
        revision++;
        batch.failure().accept(Component.literal("The JARs loaded, but returning to the previous world was not confirmed."));
    }

    private static void checkDependency(String filename, ModInspection.Dependency dependency, Map<String, String> installing,
                                        ModList loaded) throws IOException {
        String id = dependency.modId();
        String selected = installing.get(id);
        if (selected == null && !dependency.satisfied()) throw new IOException(filename + " requires missing dependency " + id + ".");
        if (selected == null) {
            var container = loaded.getModContainerById(id);
            if (container.isEmpty()) return; // FML will validate a dependency bundled inside this JAR.
            selected = container.get().getModInfo().getVersion().toString();
        }
        // Match FML's ModSorter, including the running loader's compatibility overrides.
        String version = selected;
        if (dependency.constraint() != null && !VersionSupportMatrix.testVersionSupportMatrix(
                dependency.constraint(), id, "mod", (ignored, range) -> dependency.accepts(version) || "0.0NONE".equals(version))) {
            throw new IOException(filename + " requires " + id + " " + dependency.versionRange()
                    + ". The selected version is " + version + ".");
        }
    }

    private static void checkStagedIds(Path mods, Set<String> installing, Set<String> launchEntries,
                                        ModList loaded, Set<Path> matchedStaged) throws IOException {
        if ((installing.isEmpty() && launchEntries.isEmpty()) || !Files.isDirectory(mods)) return;
        Set<Path> loadedPaths = loaded.getModFiles().stream()
                .map(info -> info.getFile().getFilePath().toAbsolutePath().normalize())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        try (var entries = Files.list(mods)) {
            for (Path jar : entries.filter(path -> InstallFiles.isJarName(path.getFileName().toString()))
                    .filter(Files::isRegularFile)
                    .filter(path -> !matchedStaged.contains(path)).toList()) {
                if (!launchEntries.isEmpty()) {
                    try {
                        for (var service : InstallFiles.launchEntries(jar).entrySet()) {
                            if (launchEntries.contains(service.getKey())) {
                                throw new IOException(service.getValue() + " is already in " + jar.getFileName() + ".");
                            }
                        }
                    } catch (java.util.zip.ZipException ignored) {
                        // A broken existing archive has no services to conflict with this file.
                    }
                }
                if (installing.isEmpty() || loadedPaths.contains(jar)) continue;
                ModInspection inspection = ModInspector.inspect(jar);
                for (ModInspection.Mod mod : inspection.mods()) {
                    if (installing.contains(mod.modId())) {
                        throw new IOException(mod.modId() + " is already staged in " + jar.getFileName() + ".");
                    }
                }
            }
        }
    }

    private static String worldName(IntegratedServer server) {
        return server == null ? "" : server.getWorldPath(LevelResource.ROOT)
                .toAbsolutePath().normalize().getFileName().toString();
    }

    private static void queueRestart(Minecraft minecraft, List<Path> paths, String reason,
                                     Consumer<Component> success, Consumer<Component> failure) {
        queueRestart(minecraft, paths, reason, "", () -> {}, success, failure);
    }

    private static void queueRestart(Minecraft minecraft, List<Path> paths, String reason, String world,
                                     Runnable later, Consumer<Component> success, Consumer<Component> failure) {
        stageRestart(paths, reason, world, success);
        promptRestart(minecraft, later, success, failure);
    }

    private static void stageRestart(List<Path> paths, String reason, String world, Consumer<Component> success) {
        READY.keySet().removeAll(paths);
        paths.forEach(path -> PENDING_RESTART.put(path, reason.strip()));
        revision++;
        ModReloader.LOGGER.info("[MCM8] Restart needed for {}: {}",
                paths.stream().map(Path::getFileName).toList(), reason);
        restartWorld = world;
        success.accept(Component.literal("Staged for the next launch. " + reason));
    }

    static boolean isBusy() { return BUSY.get() || restarting; }

    static boolean hasPendingRestart() {
        return !PENDING_RESTART.isEmpty();
    }

    static Set<Path> pendingSessionPaths() { return Set.copyOf(PENDING_SESSION); }
    static Map<Path, String> pendingRestarts() { return Map.copyOf(PENDING_RESTART); }

    static List<String> pendingFiles() {
        return PENDING_RESTART.keySet().stream().map(path -> path.getFileName().toString()).toList();
    }

    static void promptRestart(Minecraft minecraft, Consumer<Component> success, Consumer<Component> failure) {
        promptRestart(minecraft, () -> {}, success, failure);
    }

    private static void promptRestart(Minecraft minecraft, Runnable later,
                                      Consumer<Component> success, Consumer<Component> failure) {
        if (BUSY.get() || restarting || !hasPendingRestart()) return;
        Screen previous = minecraft.screen;
        Session current = Session.capture(minecraft);
        Set<Path> files = new LinkedHashSet<>(PENDING_RESTART.keySet());
        files.addAll(READY.keySet());
        String reasons = String.join("\n", PENDING_RESTART.values().stream().filter(reason -> !reason.isBlank()).distinct().toList());
        String details = restartDetails(current, reasons) + fileList(files);
        Runnable defer = () -> {
            minecraft.setScreen(previous);
            success.accept(Component.literal("Restart deferred. Open MCM8 to restart when ready."));
            later.run();
        };
        minecraft.setScreen(new InstallReviewScreen(Action.RESTART.title, details, Action.RESTART.button, "Later", () -> {
            minecraft.setScreen(previous);
            if (!Session.capture(minecraft).equals(current)) {
                promptRestart(minecraft, later, success, failure);
                return;
            }
            var server = minecraft.getSingleplayerServer();
            restartNow(minecraft, server == null ? restartWorld : worldName(server),
                    server != null && EssentialSession.isHosting(), success, failure);
        }, defer, defer));
    }

    static void restartNow(Minecraft minecraft, String world, boolean essentialHost, Consumer<Component> success,
                           Consumer<Component> failure) {
        if (restarting || BUSY.get()) {
            failure.accept(Component.literal("Wait for the current installation or restart to finish."));
            return;
        }
        Path gameDir = minecraft.gameDirectory.toPath();
        restarting = true;
        success.accept(Component.literal("Saving and starting a new Minecraft session…"));
        Relauncher.saveAndRestartAsync(minecraft, "activate catalog install", () -> {
            if (!world.isEmpty()) CatalogResume.write(gameDir, world, essentialHost);
        }, error -> {
            restarting = false;
            failure.accept(Component.literal("JARs are staged. Restart manually or try again. " + error));
        }, () -> CatalogResume.clear(gameDir));
    }

    private static void cleanup(List<Path> files, Path workspace) {
        try {
            for (Path file : files) Files.deleteIfExists(file);
            if (workspace != null) Files.deleteIfExists(workspace);
        } catch (IOException e) {
            ModReloader.LOGGER.debug("[MCM8] Could not remove catalog download workspace", e);
        }
    }
}
