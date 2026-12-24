package dev.modreloader.launch;

import dev.modreloader.ModReloader;
import dev.modreloader.inspect.JbrSupport;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.loading.FMLPaths;
import net.minecraft.client.server.IntegratedServer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Managed relaunch: save the game, start a new process with the same JVM and the
 * same argument list, then exit this one.
 *
 * <p>A JVM cannot replace itself, so "switch to JBR" or "apply a restart-only mod"
 * always means a new process. The new process is started by a generated script
 * that waits a few seconds, {@code cd}s to the game directory and then re-runs the
 * command line the launcher gave us; the wait keeps the two JVMs from writing the
 * same instance directory at once.
 *
 * <p><b>Deliberately does not touch {@code mods/}</b>: installing a jar there is the
 * player's/launcher's job. This class only restarts the game the user already has
 * (or, later, restarts it on JBR when they explicitly ask).
 *
 * <p>Relaunching cannot be guaranteed: the launcher that started the game may kill
 * the process tree, and some platforms do not expose the full command line. Every
 * failure path returns a message and leaves the current game running; the caller
 * shows it instead of exiting.
 */
public final class Relauncher {
    /** Set on the child so it can wait for this process to disappear and log the origin. */
    public static final String WAIT_FOR_PID = "modreloader.relaunched.waitForPid";
    public static final String RELAUNCHED = "modreloader.relaunched";
    private static final int WAIT_SECONDS = 2;
    private static final int MAX_LOG_TAIL = 4000;
    private static final AtomicBoolean RESTARTING = new AtomicBoolean();

    @FunctionalInterface
    public interface RestartAction {
        void run() throws IOException;
    }

    private Relauncher() {
    }

    /**
     * The arguments of this process, without the executable.
     *
     * <p>{@code ProcessHandle.current().info().arguments()} is empty for the
     * current process on Windows in several JDKs, which used to make managed
     * relaunch impossible there ("the launcher did not expose the game's
     * command line"). Fall back to Win32_Process.CommandLine via PowerShell/WMIC,
     * which does report it. The first token (the java executable) is dropped.
     */
    public static Optional<String[]> currentArguments() {
        Optional<String[]> direct = ProcessHandle.current().info().arguments();
        if (direct.isPresent() && direct.get().length > 0) {
            return direct;
        }
        if (!isWindows()) {
            return Optional.empty();
        }
        Optional<String> raw = windowsCommandLine();
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        List<String> parsed = RelaunchScripts.splitWindowsCommandLine(raw.get());
        if (!parsed.isEmpty() && looksLikeJavaExe(parsed.get(0))) {
            parsed.remove(0);
        }
        return parsed.isEmpty() ? Optional.empty() : Optional.of(parsed.toArray(String[]::new));
    }

    private static boolean looksLikeJavaExe(String token) {
        String lower = token.toLowerCase(Locale.ROOT);
        return lower.endsWith("java.exe") || lower.endsWith("javaw.exe")
                || lower.endsWith("/java") || lower.endsWith("\\java");
    }

    private static Optional<String> windowsCommandLine() {
        long pid = ProcessHandle.current().pid();
        // The command line contains Unicode paths. PowerShell's console output is
        // in the OEM code page (GBK on a Chinese Windows), so reading it as UTF-8
        // turned "C:\\Dstick\\[模组热重载测试]" into "[????????????]" and the child JVM
        // failed with InvalidPathException. Force UTF-8 for PowerShell and decode
        // WMIC (which cannot be forced) with the native charset.
        Optional<String> viaPowerShell = runForCommandLine(new String[]{
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; "
                        + "(Get-CimInstance Win32_Process -Filter 'ProcessId=" + pid + "').CommandLine"},
                java.nio.charset.StandardCharsets.UTF_8);
        if (viaPowerShell.isPresent()) {
            return viaPowerShell;
        }
        return runForCommandLine(new String[]{
                        "wmic", "process", "where", "processid=" + pid, "get", "commandline", "/value"},
                nativeCharset());
    }

    private static Optional<String> runForCommandLine(String[] command,
                                                      java.nio.charset.Charset charset) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] bytes = process.getInputStream().readAllBytes();
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return Optional.empty();
            }
            if (process.exitValue() != 0) {
                return Optional.empty();
            }
            String output = new String(bytes, charset).trim();
            if (output.startsWith("CommandLine=")) {
                output = output.substring("CommandLine=".length()).trim();
            }
            return output.isBlank() ? Optional.empty() : Optional.of(output);
        } catch (Throwable ignored) {
            return Optional.empty();
        }
    }

    private static java.nio.charset.Charset nativeCharset() {
        String name = System.getProperty("native.encoding",
                System.getProperty("sun.jnu.encoding", "UTF-8"));
        try {
            return java.nio.charset.Charset.forName(name);
        } catch (Throwable ignored) {
            return java.nio.charset.StandardCharsets.UTF_8;
        }
    }

    /**
     * A launchable java binary. Windows has no POSIX execute bit, so a present
     * java.exe is the contract there; on POSIX we still require +x.
     */
    public static boolean isRunnable(Path java) {
        if (java == null || !Files.isRegularFile(java)) {
            return false;
        }
        return isWindows() || Files.isExecutable(java);
    }

    /** @return null when a relaunch is possible, otherwise why it is not */
    public static String blocker() {
        Optional<Path> prism = PrismRelaunch.launcher();
        if (prism.isPresent()) {
            return PrismRelaunch.instance(FMLPaths.GAMEDIR.get(), prism.get()).isPresent() && isRunnable(executable())
                    ? null : "could not identify the Prism instance for an automatic restart";
        }
        Optional<String[]> arguments = currentArguments();
        if (arguments.isEmpty() || arguments.get().length == 0) {
            return "the launcher did not expose the game's command line";
        }
        if (unusableLaunchArguments(arguments.get())) return "the game must be restarted through its launcher";
        Path java = executable();
        if (!isRunnable(java)) {
            return "java executable not found: " + java;
        }
        if (isWindows() && !RelaunchScripts.windowsCanRepresent(stripRelaunchFlags(arguments.get()))) {
            return "the command line has characters cmd.exe cannot quote";
        }
        return null;
    }

    public static boolean canRelaunch() {
        return blocker() == null;
    }

    /**
     * Saves the world, spawns the replacement and exits. Never returns normally:
     * on failure it returns the reason and the caller keeps the game running.
     */
    public static Optional<String> saveAndRestart(Minecraft minecraft, String reason) {
        return saveAndRestart(minecraft, reason, executable(), List.of());
    }

    /**
     * For callers that must not name the client class (the hot-add engine).
     * Same behaviour as {@link #saveAndRestart(Minecraft, String)}.
     */
    public static Optional<String> saveAndRestartCurrentClient(String reason) {
        Minecraft minecraft = Minecraft.getInstance();
        return minecraft == null ? Optional.of("no client") : saveAndRestart(minecraft, reason);
    }

    /**
     * B: restart on a different JVM. The caller must have confirmed with the user -
     * this overrides the launcher's choice for this session only; the next launch
     * still uses whatever the launcher is configured with.
     *
     * @param java          the JVM to run the replacement on (JBR for the enhanced path)
     * @param extraJvmArgs flags to add (for JBR, {@code -XX:+AllowEnhancedClassRedefinition})
     */
    public static Optional<String> saveAndRestart(Minecraft minecraft, String reason, Path java,
                                                  List<String> extraJvmArgs) {
        if (minecraft == null) {
            return Optional.of("no client");
        }
        if (!RESTARTING.compareAndSet(false, true)) return Optional.of("a restart is already in progress");
        try {
            saveOptions(minecraft);
            return restart(minecraft.getSingleplayerServer(), minecraft.gameDirectory.toPath(),
                    reason, java, extraJvmArgs, false, 60, () -> System.exit(0));
        } finally {
            RESTARTING.set(false);
        }
    }

    /** Runs launcher discovery, the world-save wait and replacement startup off the client thread. */
    public static void saveAndRestartAsync(Minecraft minecraft, String reason, RestartAction before,
                                           Consumer<String> failure, RestartAction onFailure) {
        restartAsync(minecraft, reason, before, executable(), List.of(), false, failure, onFailure);
    }

    public static Optional<Path> prismRuntimeRoot(Path game) {
        return PrismRelaunch.launcher().flatMap(exe -> PrismRelaunch.instance(game, exe))
                .map(instance -> instance.dataRoot().resolve("java").resolve("mcm8-b1163.125"));
    }

    /** Only the local runtime-setup consent dialog may opt into persisting a Java selection. */
    public static void setupRuntime(Minecraft minecraft, Path java, RestartAction before, Consumer<String> failure) {
        restartAsync(minecraft, "player-approved enhanced Java setup", before, java, jbrFlags(true), true, failure, () -> {});
    }

    public static void confirmRuntime(Path game) {
        if (!JbrSupport.available()) return;
        try {
            PrismRuntimeSwitch.acknowledge(game);
        } catch (IOException | IllegalArgumentException e) {
            ModReloader.LOGGER.warn("[MCM8] Could not acknowledge enhanced Java startup", e);
        }
    }

    private static void restartAsync(Minecraft minecraft, String reason, RestartAction before,
                                     Path java, List<String> flags, boolean setup, Consumer<String> failure,
                                     RestartAction onFailure) {
        if (!RESTARTING.compareAndSet(false, true)) {
            failure.accept("A restart is already in progress.");
            return;
        }
        saveOptions(minecraft);
        IntegratedServer server = minecraft.getSingleplayerServer();
        Path gameDir = minecraft.gameDirectory.toPath();
        Thread.startVirtualThread(() -> {
            String error;
            try {
                before.run();
                error = restart(server, gameDir, reason, java, flags, setup, 120,
                        () -> minecraft.execute(minecraft::stop)).orElse(null);
            } catch (IOException | RuntimeException e) {
                error = e.toString();
            }
            if (error == null) return;
            try {
                onFailure.run();
            } catch (IOException e) {
                ModReloader.LOGGER.warn("[ModReloader] cannot remove failed relaunch bookmark", e);
            }
            String message = error;
            minecraft.execute(() -> {
                RESTARTING.set(false);
                failure.accept(message);
            });
        });
    }

    public static boolean canReopenForUpdate(Path game) {
        return PrismRelaunch.launcher().flatMap(exe -> PrismRelaunch.instance(game, exe)).isPresent();
    }

    public static void updateAndRejoin(Minecraft mc, ClientRelease release, Path installed, String rejoinTarget, Consumer<String> failure) {
        if (!RESTARTING.compareAndSet(false, true)) {
            failure.accept("Another restart is in progress.");
            return;
        }
        saveOptions(mc);
        Path instance = mc.gameDirectory.toPath();
        Thread.startVirtualThread(() -> {
            try {
                Path game = instance.toRealPath();
                String name = installed.getFileName().toString();
                if (!game.resolve("mods").resolve(name).equals(installed.toRealPath()))
                    throw new IOException("The loaded MCM8 JAR must be directly in this instance's mods folder.");
                String before = UninstallWorker.fingerprint(game, name);
                Path job = Files.createTempDirectory(SelfUpdateWorker.directory(game), "update-");
                Path stage = job.resolve("release.jar");
                var versions = new java.util.HashMap<String,String>();
                net.neoforged.fml.ModList.get().getMods().forEach(mod -> versions.put(mod.getModId(), mod.getVersion().toString()));
                release.download(stage, versions);
                ModReloader.LOGGER.info("[MCM8] Verified official client release {} for installation after exit", release.version());
                Files.writeString(job.resolve("rejoin.txt"), release.version() + "\n" + rejoinTarget);
                var command = new ArrayList<>(List.of(executable().toString(), "-cp", PrismRelaunch.installWorker(job).toString(),
                        SelfUpdateWorker.class.getName(), Long.toString(ProcessHandle.current().pid()), job.toString(),
                        name, before, release.sha256()));
                PrismRelaunch.launcher().flatMap(exe -> PrismRelaunch.instance(game, exe)).ifPresent(i -> command.addAll(i.command()));
                Process helper = new ProcessBuilder(command).directory(game.toFile()).redirectErrorStream(true)
                        .redirectOutput(job.resolve("update.log").toFile()).start();
                if (!awaitMarker(job.resolve("ready"), helper, 10)) {
                    helper.destroy();
                    throw new IOException("The MCM8 update helper could not start.");
                }
                mc.execute(mc::stop);
            } catch (IOException | RuntimeException e) {
                mc.execute(() -> { RESTARTING.set(false); failure.accept(e.getMessage()); });
            }
        });
    }

    public static void uninstallAndQuit(Minecraft mc, String name, String hash, Consumer<String> failure) {
        if (!RESTARTING.compareAndSet(false, true)) {
            failure.accept("A restart is already in progress.");
            return;
        }
        saveOptions(mc);
        Path game = mc.gameDirectory.toPath().toAbsolutePath().normalize();
        Thread.startVirtualThread(() -> {
            try {
                Path work = Files.createDirectories(game.resolve("modreloader/relaunch"));
                Path ready = Files.createTempFile(work, "uninstall-ready-", ".txt");
                try {
                    List<String> args = new ArrayList<>(List.of(executable().toString(), "-cp",
                            PrismRelaunch.installWorker(work).toString(), UninstallWorker.class.getName(),
                            Long.toString(ProcessHandle.current().pid()), ready.toString(), name, hash));
                    PrismRelaunch.launcher().flatMap(exe -> PrismRelaunch.instance(game, exe))
                            .ifPresent(prism -> args.addAll(prism.command()));
                    Process helper = new ProcessBuilder(args).directory(game.toFile()).redirectErrorStream(true)
                            .redirectOutput(work.resolve("uninstall.log").toFile()).start();
                    if (!awaitMarker(ready, helper, 60)) {
                        helper.destroy();
                        throw new IOException("Uninstall could not start. See modreloader/relaunch/uninstall.log.");
                    }
                    mc.execute(mc::stop);
                } finally {
                    Files.deleteIfExists(ready);
                }
            } catch (IOException | RuntimeException e) {
                mc.execute(() -> {
                    RESTARTING.set(false);
                    failure.accept(e.getMessage());
                });
            }
        });
    }

    private static void saveOptions(Minecraft minecraft) {
        try {
            minecraft.options.save();
        } catch (RuntimeException t) {
            ModReloader.LOGGER.warn("[ModReloader] cannot save options before relaunch", t);
        }
    }

    private static Optional<String> restart(IntegratedServer server, Path gameDir, String reason,
                                            Path java, List<String> extraJvmArgs, boolean setup, int startupTimeout, Runnable exit) {
        if (!isRunnable(java)) return Optional.of("java executable not found: " + java);
        Optional<Path> prism = PrismRelaunch.launcher();
        Optional<PrismRelaunch.Instance> instance = prism.flatMap(path -> PrismRelaunch.instance(gameDir, path));
        List<String> arguments = List.of();
        if (prism.isPresent()) {
            if (instance.isEmpty()) return Optional.of("could not identify the Prism instance for an automatic restart");
            if (!setup && (!extraJvmArgs.isEmpty() || !java.equals(executable()))) {
                return Optional.of("select the required Java runtime and JVM flags in Prism, then restart from Prism");
            }
        } else {
            Optional<String[]> sourceArguments = currentArguments();
            if (sourceArguments.isEmpty() || sourceArguments.get().length == 0) {
                return Optional.of("the launcher did not expose the game's command line");
            }
            if (unusableLaunchArguments(sourceArguments.get())) {
                return Optional.of("the game must be restarted through its launcher");
            }
            arguments = stripRelaunchFlags(sourceArguments.get());
            if (isWindows() && !RelaunchScripts.windowsCanRepresent(arguments)) {
                return Optional.of("the command line has characters cmd.exe cannot quote");
            }
        }
        ModReloader.LOGGER.info("[ModReloader] managed relaunch requested ({})", reason);
        // The new process must not see a half-written world.
        if (server != null) {
            try {
                if (server.isSameThread()) {
                    server.saveEverything(true, true, true);
                } else {
                    server.submit(() -> server.saveEverything(true, true, true)).get(30, TimeUnit.SECONDS);
                }
                ModReloader.LOGGER.info("[ModReloader] saved the integrated server before relaunch");
            } catch (Throwable t) {
                ModReloader.LOGGER.error("[ModReloader] cannot save the world before relaunch", t);
                return Optional.of("cannot save the world: " + t);
            }
        }
        if (instance.isPresent()) return restartWithPrism(gameDir, java, instance.get(), setup, exit);
        // 2. Same JVM, same arguments, plus the marker the child waits on.
        long pid = ProcessHandle.current().pid();
        // Before the main class: the JVM stops parsing options there, so these
        // must not be appended after it (they would become program arguments).
        List<String> markers = new ArrayList<>(extraJvmArgs);
        markers.add("-D" + RELAUNCHED + "=true");
        markers.add("-D" + WAIT_FOR_PID + "=" + pid);
        List<String> childArguments = RelaunchScripts.withJvmFlags(arguments, markers);
        try {
            Files.deleteIfExists(startedMarker(gameDir, pid));
            // Launch the JVM directly: a generated .cmd used to be needed to wait
            // and to detach, but cmd.exe re-encodes the file in the OEM code page,
            // so a game/JBR path with Chinese characters or brackets failed with
            // "系统找不到指定的路径". ProcessBuilder passes Unicode paths natively;
            // the child waits for this PID (awaitPreviousProcess) before writing
            // the instance directory, so no shell-side delay is needed either.
            Path relaunchDir = gameDir.resolve("modreloader").resolve("relaunch");
            Files.createDirectories(relaunchDir);
            Path log = relaunchDir.resolve("relaunch-" + System.currentTimeMillis() + ".log");
            // javaw.exe on Windows: no console window for the replacement game.
            Path javaExe = java;
            if (isWindows()) {
                Path javaw = java.resolveSibling("javaw.exe");
                if (isRunnable(javaw)) {
                    javaExe = javaw;
                }
            }
            List<String> command = new ArrayList<>();
            command.add(javaExe.toString());
            command.addAll(childArguments);
            Process child = new ProcessBuilder(command)
                    .directory(gameDir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                    .start();
            ModReloader.LOGGER.info("[ModReloader] replacement JVM spawned: pid={} java={} log={}",
                    child.pid(), java, log);
            // An alive JVM can still fail before mod loading. Wait for our child to
            // acknowledge from ClientBootstrap before closing the running instance.
            if (!awaitReplacement(gameDir, pid, child, startupTimeout)) {
                child.destroy();
                return Optional.of("the replacement game did not start" + tail(gameDir));
            }
            ModReloader.LOGGER.info("[ModReloader] replacement game started; exiting this process");
        } catch (Throwable t) {
            ModReloader.LOGGER.error("[ModReloader] cannot start the replacement process", t);
            return Optional.of(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        // 4. Leave. The world is saved; the new process waits for this PID.
        exit.run();
        return Optional.empty();
    }

    private static boolean unusableLaunchArguments(String[] arguments) {
        // Sodium can replace the observable Windows command line for a graphics-driver workaround.
        return arguments[0].equals("net.caffeinemc.sodium")
                || System.getProperty("sun.java.command", "").startsWith("org.prismlauncher.EntryPoint");
    }

    private static Optional<String> restartWithPrism(Path gameDir, Path java, PrismRelaunch.Instance instance,
                                                     boolean setup, Runnable exit) {
        Process worker = null;
        try {
            Path work = gameDir.resolve("modreloader/relaunch").toAbsolutePath().normalize();
            Files.createDirectories(work);
            Path log = work.resolve("relaunch-" + System.currentTimeMillis() + ".log");
            Path ready = Files.createTempFile(work, "prism-ready-", ".txt");
            Path resume = PrismRelaunch.resumeMarker(gameDir).toAbsolutePath().normalize();
            Files.deleteIfExists(resume);
            Path javaw = java.resolveSibling("javaw.exe");
            Path executable = isWindows() && isRunnable(javaw) ? javaw : java;
            Path workerJava = executable();
            if (isWindows() && isRunnable(workerJava.resolveSibling("javaw.exe"))) workerJava = workerJava.resolveSibling("javaw.exe");
            List<String> command = new ArrayList<>(List.of(workerJava.toString(), "-cp",
                    PrismRelaunch.installWorker(work).toString(),
                    setup ? PrismRuntimeSwitch.class.getName() : PrismRestartWorker.class.getName(),
                    Long.toString(ProcessHandle.current().pid()), ready.toString(), resume.toString()));
            if (setup) command.add(executable.toAbsolutePath().toString());
            command.addAll(instance.command());
            try {
                worker = new ProcessBuilder(command).directory(gameDir.toFile()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
                if (!awaitMarker(ready, worker, setup ? 25 : 8)) {
                    worker.destroy();
                    return Optional.of("the Prism restart helper did not start" + tail(gameDir));
                }
            } finally {
                Files.deleteIfExists(ready);
            }
            ModReloader.LOGGER.info("[ModReloader] Prism will restart this instance after Minecraft closes");
            exit.run();
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            if (worker != null) worker.destroy();
            return Optional.of("could not prepare the Prism restart: " + e.getMessage());
        }
    }

    /**
     * Writes the script next to the game (not in {@code mods/}): one file per
     * attempt, so a failed launch leaves its log for the next diagnosis.
     */
    public static Path writeScript(Path gameDir, Path executable, List<String> arguments,
                                   int waitSeconds) throws IOException {
        Path dir = gameDir.resolve("modreloader").resolve("relaunch");
        Files.createDirectories(dir);
        String stamp = String.valueOf(System.currentTimeMillis());
        boolean windows = isWindows();
        Path script = dir.resolve("relaunch-" + stamp + (windows ? ".cmd" : ".sh"));
        String text = windows
                ? RelaunchScripts.windows(executable, arguments, gameDir, waitSeconds)
                : RelaunchScripts.posix(executable, arguments, gameDir, waitSeconds);
        Files.writeString(script, text, StandardCharsets.UTF_8);
        if (!windows) {
            try {
                Set<PosixFilePermission> perms = EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE);
                Files.setPosixFilePermissions(script, perms);
            } catch (UnsupportedOperationException ignored) {
                // Not a POSIX filesystem; /bin/sh does not need the bit to read it.
            }
        }
        return script;
    }

    /** Starts the script detached-ish (own console on Windows, own shell elsewhere). */
    public static Process spawn(Path script, Path gameDir) throws IOException {
        Path log = script.resolveSibling(script.getFileName() + ".log");
        ProcessBuilder builder;
        if (isWindows()) {
            // `start` gives the new game its own console; /min keeps it out of the way.
            builder = new ProcessBuilder("cmd", "/c", "start", "", "/min", script.toString());
        } else {
            // setsid detaches from the terminal/process group when available; plain sh is
            // the fallback (the script's sleep still covers a slow launcher cleanup).
            if (Files.isExecutable(Path.of("/usr/bin/setsid"))) {
                builder = new ProcessBuilder("/usr/bin/setsid", "/bin/sh", script.toString());
            } else if (Files.isExecutable(Path.of("/bin/setsid"))) {
                builder = new ProcessBuilder("/bin/setsid", "/bin/sh", script.toString());
            } else {
                builder = new ProcessBuilder("/bin/sh", script.toString());
            }
        }
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        builder.directory(gameDir.toFile());
        return builder.start();
    }

    /**
     * Called on the child at client startup: wait for the previous process to be
     * gone before touching the instance directory.
     */
    public static void awaitPreviousProcess() {
        String raw = System.getProperty(WAIT_FOR_PID);
        if (raw == null) {
            return;
        }
        long pid;
        try {
            pid = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return;
        }
        long deadline = System.currentTimeMillis() + 15_000;
        boolean logged = false;
        while (System.currentTimeMillis() < deadline) {
            Optional<ProcessHandle> previous = ProcessHandle.of(pid);
            if (previous.isEmpty() || !previous.get().isAlive()) {
                ModReloader.LOGGER.info(
                        "[ModReloader] relaunched process: previous JVM {} is gone; continuing", pid);
                return;
            }
            if (!logged) {
                logged = true;
                ModReloader.LOGGER.info(
                        "[ModReloader] relaunched process: waiting for the previous JVM {} to exit", pid);
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        ModReloader.LOGGER.warn("[ModReloader] previous JVM {} still alive after 15s; continuing", pid);
    }

    /** Removes markers from a parent relaunch so they do not accumulate. */
    public static List<String> stripRelaunchFlags(String[] arguments) {
        List<String> kept = new ArrayList<>();
        for (String argument : arguments) {
            if (argument.startsWith("-D" + WAIT_FOR_PID + "=")
                    || argument.startsWith("-D" + RELAUNCHED + "=")) {
                continue;
            }
            kept.add(argument);
        }
        return kept;
    }

    /** The JBR that will run the replacement (same JVM for A', JBR for B). */
    public static Path executable() {
        Path home = Path.of(System.getProperty("java.home", ""));
        return home.resolve("bin").resolve(isWindows() ? "java.exe" : "java");
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** JBR that could run the replacement, if one is installed on this machine. */
    public static Optional<Path> jbrExecutable() {
        return JbrSupport.installation().map(home ->
                home.resolve("bin").resolve(isWindows() ? "java.exe" : "java"));
    }

    /**
     * B: is a JBR relaunch worth offering? Only when a JBR 21 is installed and the
     * current JVM is not already JBR with enhanced redefinition.
     */
    public static boolean jbrRelaunchAvailable() {
        return !JbrSupport.available() && jbrExecutable().isPresent();
    }

    /** Flags a JBR replacement needs on top of the launcher's arguments. */
    public static List<String> jbrFlags() {
        // The prepared environment is one action: enhanced + late AT together.
        return jbrFlags(true);
    }

    /**
     * @param enableLateAt also add {@code -Dmodreloader.lateAt=true} so the new
     *                     session can apply a hot-added mod's access transformers
     *                     (experimental, JBR-only; the caller must have warned)
     */
    public static List<String> jbrFlags(boolean enableLateAt) {
        return RelaunchFlags.jvmFlags(JbrSupport.enhancedRedefinition(), enableLateAt);
    }

    private static String tail(Path gameDir) {
        try {
            Path dir = gameDir.resolve("modreloader").resolve("relaunch");
            if (!Files.isDirectory(dir)) {
                return "";
            }
            Path latest = null;
            try (var files = Files.list(dir)) {
                latest = files.filter(p -> p.getFileName().toString().endsWith(".log"))
                        .max(Comparator.comparingLong(p -> p.toFile().lastModified()))
                        .orElse(null);
            }
            if (latest == null) {
                return "";
            }
            String text = Files.readString(latest, StandardCharsets.UTF_8);
            if (text.length() > MAX_LOG_TAIL) {
                text = text.substring(text.length() - MAX_LOG_TAIL);
            }
            return "; child log: " + text;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Polls for a process whose command line carries this relaunch marker. The
     * child JVM starts after the script's wait, so give it a few seconds; a
     * launcher that kills the process tree never produces one.
     */
    /**
     * Marker the replacement JVM writes as soon as it boots.
     *
     * <p>Scanning other processes' command lines is not portable: Windows often
     * reports them empty, which made a perfectly good relaunch look like a
     * failure ("the replacement game did not start"). The marker is written by
     * the child itself, so it works on every platform.
     */
    static Path startedMarker(Path gameDir, long parentPid) {
        return gameDir.resolve("modreloader").resolve("relaunch")
                .resolve("started-" + parentPid + ".txt");
    }

    /** Child side: called as early as possible when the relaunched JVM boots. */
    public static void signalStarted() {
        String raw = System.getProperty(WAIT_FOR_PID);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            Path marker = startedMarker(gameDir, Long.parseLong(raw.trim()));
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, Long.toString(ProcessHandle.current().pid()),
                    StandardCharsets.UTF_8);
            ModReloader.LOGGER.info("[ModReloader] relaunched process: wrote {}", marker);
        } catch (Throwable t) {
            ModReloader.LOGGER.warn("[ModReloader] cannot write the relaunch marker", t);
        }
    }

    private static boolean awaitReplacement(Path gameDir, long parentPid, Process child, int seconds) {
        return awaitMarker(startedMarker(gameDir, parentPid), child, seconds);
    }

    private static boolean awaitMarker(Path marker, Process child, int seconds) {
        String expected = Long.toString(child.pid());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (child.isAlive() && System.nanoTime() < deadline) {
            try {
                if (Files.isRegularFile(marker) && expected.equals(Files.readString(marker))) {
                    ModReloader.LOGGER.info("[ModReloader] replacement game started (marker {})", marker);
                    return true;
                }
            } catch (IOException ignored) {
                // The child can still be writing the marker.
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
