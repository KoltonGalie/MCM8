package dev.modreloader.pack;

import com.google.gson.Gson;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

public final class PackTransaction {
    private static final Gson JSON = new Gson();
    private static final Set<String> CONFIG_TYPES = Set.of("json", "json5", "toml", "cfg", "txt",
            "png", "jpg", "jpeg", "ogg", "webp");
    private static final Set<String> DEFAULT_CONFIGS = Set.of("config/discordrpc.toml", "config/discordrpc.json",
            "config/simple-rpc/simple-rpc.toml", "config/sdrp-common.json5",
            PackManifest.FTB_CHUNKS_CONFIG, PackManifest.DIORAMA_CONFIG);
    public record Owned(String id, String target, String sha256) {}
    public record State(String server, String revision, List<Owned> files, boolean trusted, boolean optional) {
        public static State empty() { return new State("", "", List.of(), false, false); }
    }
    private record Change(String target, String previous, String next) {}
    private record Journal(State state, List<Change> changes) {}
    private final Path root;
    private final Path work;
    private final Path stateFile;

    public PackTransaction(Path game) throws IOException {
        root = game.toRealPath();
        work = safe("modreloader/pack");
        Files.createDirectories(work);
        stateFile = safe("modreloader/pack/state.json");
    }

    public State state() throws IOException {
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) return State.empty();
        return read(stateFile, State.class);
    }

    public void setState(State state) throws IOException {
        write(stateFile, state);
    }

    public List<PackManifest.Entry> changes(PackManifest pack, URI source, boolean includeOptional)
            throws IOException {
        List<PackManifest.Entry> out = new ArrayList<>();
        for (var entry : pack.files()) {
            pack.source(entry, source);
            if (!includeOptional && entry.optional()) continue;
            if (entry.config() && !configAllowed(entry.target()))
                throw new IOException("Allow this config locally before syncing: " + entry.target());
            Path path = safe(entry.target());
            if (!entry.sha256().equals(hash(path))) out.add(entry);
        }
        return out;
    }

    public boolean matches(State state, String server, PackManifest pack, boolean includeOptional) {
        return state.server().equals(server) && state.revision().equals(pack.revision()) && state.optional() == includeOptional;
    }

    public static boolean requiresRelaunch(State state, PackManifest pack, boolean optional,
                                           List<PackManifest.Entry> changed) {
        if (!changed.isEmpty()) return true;
        if (state.files().isEmpty()) return false;
        Set<Owned> selected = new HashSet<>();
        for (var entry : pack.files()) {
            if (optional || !entry.optional()) selected.add(new Owned(entry.id(), entry.target(), entry.sha256()));
        }
        // Missing old entries represent removals or replacements even if no download is due.
        if (!selected.containsAll(state.files())) return true;
        return !state.revision().equals(pack.revision()) && selected.size() != state.files().size();
    }

    public void apply(String server, PackManifest manifest, URI source, boolean trust, boolean optional,
                      Consumer<PackManifest.Entry> check, Consumer<String> progress) throws IOException {
        State previous = state();
        if (!previous.server().isBlank() && !previous.server().equals(server) && !previous.files().isEmpty())
            throw new IOException("A different server manages files in this instance.");
        if (Files.exists(safe("modreloader/pack/pending.json"))) throw new IOException("An update is already pending.");
        Map<String, Owned> owned = new LinkedHashMap<>();
        if (previous.server().equals(server)) previous.files().forEach(file -> owned.put(file.id(), file));
        List<PackManifest.Entry> changed = changes(manifest, source, optional);
        for (var entry : changed) {
            check.accept(entry);
            Path target = safe(entry.target());
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                Owned old = owned.get(entry.id());
                if (old == null || !safe(old.target()).equals(target) || !old.sha256().equals(hash(target)))
                    throw new IOException("Conflicts with an unmanaged or locally changed file: " + entry.target());
            }
        }
        List<Change> actions = new ArrayList<>();
        List<Owned> installed = new ArrayList<>();
        var chosen = manifest.files().stream().filter(entry -> optional || !entry.optional()).toList();
        Set<Path> kept = new HashSet<>();
        for (var entry : chosen) kept.add(safe(entry.target()));
        for (Owned entry : owned.values()) {
            Path target = safe(entry.target());
            if (kept.contains(target)) continue;
            if (entry.sha256().equals(hash(target))) actions.add(new Change(entry.target(), entry.sha256(), null));
        }
        for (var entry : chosen) {
            Owned old = owned.get(entry.id());
            if (changed.contains(entry) || old != null && safe(old.target()).equals(safe(entry.target())))
                installed.add(new Owned(entry.id(), entry.target(), entry.sha256()));
            if (changed.contains(entry)) actions.add(new Change(entry.target(), hash(safe(entry.target())), entry.sha256()));
        }

        for (Change action : actions) {
            if (action.previous() != null) {
                Path backup = backup(action.previous());
                if (!Files.exists(backup)) copyAtomic(safe(action.target()), backup);
                if (!action.previous().equals(hash(backup))) throw new IOException("Previous file backup failed verification.");
            }
        }
        int fileNumber = 0;
        for (var entry : changed) {
            progress.accept("Downloading " + ++fileNumber + "/" + changed.size() + " · " + entry.target());
            Path temporary = Files.createTempFile(work, "download-", ".part");
            try {
                PackHttp.download(manifest.source(entry, source), entry, temporary);
                if (!entry.config()) {
                    try (var zip = new java.util.zip.ZipFile(temporary.toFile())) {
                        if (!zip.entries().hasMoreElements()) throw new IOException("Empty mod archive.");
                        if (zip.size() > 100000 || zip.stream().anyMatch(content -> {
                            String name = content.getName();
                            return name.startsWith("/") || name.contains("\\") || name.contains(":")
                                    || java.util.Arrays.asList(name.split("/")).contains("..");
                        })) throw new IOException("Mod archive has unsafe entries: " + entry.target());
                    }
                }
                replace(temporary, staged(entry.sha256()));
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        write(safe("modreloader/pack/pending.json"), new Journal(previous, actions));
        try {
            for (Change action : actions) {
                Path target = safe(action.target());
                if (!Objects.equals(hash(target), action.previous())) throw new IOException("File changed during download: " + action.target());
                if (action.next() == null) Files.delete(target);
                else copyAtomic(staged(action.next()), target);
            }
            setState(new State(server, manifest.revision(), installed, trust, optional));
        } catch (IOException | RuntimeException failure) {
            try { rollback(); } catch (IOException undo) { failure.addSuppressed(undo); }
            throw failure;
        }
    }

    public void rollback() throws IOException {
        Path pending = safe("modreloader/pack/pending.json");
        if (!Files.exists(pending)) return;
        Journal journal = read(pending, Journal.class);
        IOException failure = null;
        for (Change change : journal.changes().reversed()) {
            try {
                Path target = safe(change.target());
                String current = hash(target);
                if (Objects.equals(current, change.previous())) continue;
                if (!Objects.equals(current, change.next()))
                    throw new IOException("Cannot restore a file changed outside MCM8: " + change.target());
                if (change.previous() == null) Files.delete(target);
                else copyAtomic(backup(change.previous()), target);
            } catch (IOException undo) {
                if (failure == null) failure = undo;
                else failure.addSuppressed(undo);
            }
        }
        if (failure != null) throw failure;
        setState(journal.state());
        finish();
    }

    public void finish() throws IOException {
        Files.deleteIfExists(safe("modreloader/pack/pending.json"));
    }

    public Path safe(String relative) throws IOException {
        if (!PackManifest.validPath(relative)) throw new IOException("Invalid path.");
        Path path = root;
        for (String segment : relative.split("/")) {
            path = path.resolve(segment);
            if (Files.isSymbolicLink(path) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && (Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isOther() || !path.toRealPath().startsWith(root)))
                throw new IOException("Unsafe Minecraft instance path: " + relative);
        }
        return path;
    }

    private boolean configAllowed(String target) throws IOException {
        int dot = target.lastIndexOf('.');
        String extension = dot < 0 ? "" : target.substring(dot + 1).toLowerCase(Locale.ROOT);
        boolean fancyMenu = target.startsWith("config/fancymenu/");
        boolean fancyIcon = target.startsWith("config/fancymenu/assets/") && extension.equals("icns");
        if (!CONFIG_TYPES.contains(extension) && !fancyIcon && !PackManifest.FTB_CHUNKS_CONFIG.equals(target)) return false;
        for (String segment : target.toLowerCase(Locale.ROOT).split("/")) {
            if (segment.matches(".*(token|secret|credential|password|account|launcher|auth).*")) return false;
        }
        if (fancyMenu || DEFAULT_CONFIGS.contains(target)) return true;
        Path allow = safe("config/mcm8-sync-allowlist.txt");
        if (target.equals("config/mcm8-sync-allowlist.txt")) return false;
        return Files.isRegularFile(allow) && Files.size(allow) <= 16384 && Files.readAllLines(allow).contains(target);
    }

    private Path backup(String digest) throws IOException { return safe("modreloader/pack/backup-" + digest); }
    private Path staged(String digest) throws IOException { return safe("modreloader/pack/staged-" + digest); }

    private static String hash(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a regular file.");
        return PackHttp.hash(path);
    }

    private static <T> T read(Path path, Class<T> type) throws IOException {
        // The rollback journal may contain both the prior manifest's files and all new targets.
        if (Files.size(path) > 2L * PackManifest.MAX_MANIFEST) throw new IOException("Local pack state exceeds its size limit.");
        try {
            T value = JSON.fromJson(Files.readString(path), type);
            if (value == null) throw new IOException("Missing pack state.");
            return value;
        } catch (RuntimeException e) {
            throw new IOException("Invalid local pack state.", e);
        }
    }

    private void write(Path path, Object value) throws IOException {
        Path temporary = Files.createTempFile(work, "state-", ".tmp");
        try {
            Files.writeString(temporary, JSON.toJson(value));
            replace(temporary, path);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void copyAtomic(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".mcm8-", ".part");
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            replace(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void replace(Path source, Path target) throws IOException {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
