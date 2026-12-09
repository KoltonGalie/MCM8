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
import net.minecraft.client.gui.screens.ConfirmScreen;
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
    private static final Set<Path> PENDING_RESTART = new LinkedHashSet<>();
    private static final Set<Path> PENDING_SESSION = new LinkedHashSet<>();
    private static boolean restarting;
    private static String restartReason = "";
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
                             String loadedAccessTarget) {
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
                    catalog.download(file, temp);
                    fetched.add(new InstallFiles.Download(temp, file.name()));
                }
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
                        activate(minecraft, session, installed, stageOnly, pinned, success, failure);
                    } catch (RuntimeException | LinkageError e) {
                        PENDING_RESTART.addAll(installed.paths());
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
            boolean stockAccess = StockAccess.canAdapt(download.staged(), inspection);
            String startupReason = bootstrap || (!hasMods && !languageProvider)
                    ? InstallFiles.startupReason(services) : null;
            candidates.add(new Candidate(download, inspection, startupReason,
                    !languageProvider && hasMods && (inspection.registry()
                            || InstallFiles.needsWorldReload(download.staged())), languageProvider,
                    stockAccess, inspection.accessTransformers() && !stockAccess
                            ? StockAccess.loadedTarget(download.staged()) : null));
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

    private static Prepared publish(Prepared prepared, boolean stageOnly, Session session) throws IOException {
        List<Candidate> candidates = prepared.candidates();
        boolean clientOnly = candidates.stream().allMatch(candidate -> candidate.inspection().clientSideOnly());
        boolean startupOnly = candidates.stream().anyMatch(Candidate::startupOnly);
        if (!stageOnly && session.connected() && !clientOnly && !startupOnly) {
            throw new IOException("This change needs the host and players to install the same batch. "
                    + "Use stage to download it for a coordinated restart.");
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
                                 boolean pinned, Consumer<Component> success, Consumer<Component> failure) {
        List<Path> paths = installed.paths();
        if ((!stageOnly || pinned) && !Session.capture(minecraft).equals(session)) {
            if (!pinned) PENDING_RESTART.addAll(paths);
            failure.accept(Component.literal("JARs staged. The world or server changed during installation."));
            return;
        }
        if (stageOnly) {
            (pinned ? PENDING_SESSION : PENDING_RESTART).addAll(paths);
            success.accept(Component.literal(pinned ? "The matching catalog files are ready for the next launch."
                    : "Installed " + paths.size() + " JAR(s) for the next client launch."));
            return;
        }
        if (installed.candidates().isEmpty()) {
            success.accept(Component.literal("The requested files are already in the mods folder."));
            return;
        }

        String restartReason = liveBlocker(installed.candidates(), session.connected());
        if (restartReason != null) {
            queueRestart(minecraft, paths, restartReason, success, failure);
            return;
        }

        boolean reopen = session.server() != null && installed.candidates().stream().anyMatch(Candidate::worldReload);
        String world = reopen ? worldName(session.server()) : "";
        if (reopen) {
            if (minecraft.level != null) minecraft.level.disconnect();
            minecraft.disconnect(new TitleScreen());
        }
        BUSY.set(true);
        liveBatch = new LiveBatch(Session.capture(minecraft), paths, installed.reused(), 0, ClientResourcePacks.reloadFailures(), world, success, failure);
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
        if (batch != null) return "Activating " + Math.min(batch.applied() + 1, batch.paths().size())
                + " / " + batch.paths().size();
        return BUSY.get() ? "Preparing install…" : restarting ? "Restarting Minecraft…" : "";
    }

    static void tick(Minecraft minecraft) {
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
        PENDING_RESTART.addAll(paths);
        revision++;
        ModReloader.LOGGER.info("[MCM8] Restart needed for {}: {}",
                paths.stream().map(Path::getFileName).toList(), reason);
        String summary = reason.replaceAll("\\s+", " ").strip();
        restartReason = summary.length() > 180 ? summary.substring(0, 177) + "…" : summary;
        restartWorld = world;
        success.accept(Component.literal("Installed for next launch. " + reason));
        promptRestart(minecraft, later, success, failure);
    }

    static boolean isBusy() { return BUSY.get() || restarting; }

    static boolean hasPendingRestart() {
        return !PENDING_RESTART.isEmpty();
    }

    static Set<Path> pendingSessionPaths() { return Set.copyOf(PENDING_SESSION); }
    static Set<Path> pendingRestartPaths() { return Set.copyOf(PENDING_RESTART); }

    static List<String> pendingFiles() {
        return PENDING_RESTART.stream().map(path -> path.getFileName().toString()).toList();
    }

    static void promptRestart(Minecraft minecraft, Consumer<Component> success, Consumer<Component> failure) {
        promptRestart(minecraft, () -> {}, success, failure);
    }

    private static void promptRestart(Minecraft minecraft, Runnable later,
                                      Consumer<Component> success, Consumer<Component> failure) {
        if (BUSY.get() || restarting || !hasPendingRestart()) return;
        Screen previous = minecraft.screen;
        Session current = Session.capture(minecraft);
        int count = PENDING_RESTART.size();
        String details = count + (count == 1 ? " JAR will" : " JARs will") + " activate the next time Minecraft starts.";
        if (!restartReason.isBlank()) details += "\n\n" + restartReason;
        if (current.connected()) details += " Restarting will end your current multiplayer session.";
        minecraft.setScreen(new ConfirmScreen(restart -> {
            minecraft.setScreen(previous);
            if (restart) {
                var server = minecraft.getSingleplayerServer();
                restartNow(minecraft, server == null ? restartWorld : worldName(server),
                        server != null && EssentialSession.isHosting(), success, failure);
            } else {
                success.accept(Component.literal("Restart deferred. You can keep playing and restart from MCM8."));
                later.run();
            }
        }, Component.literal("Restart required"), Component.literal(details),
                Component.literal("Restart now"), Component.literal("Restart later")) {
            @Override
            public void onClose() {
                minecraft.setScreen(previous);
                success.accept(Component.literal("Restart deferred. You can keep playing and restart from MCM8."));
                later.run();
            }
        });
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
