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
    public record State(String server, String revision, List<Owned> files, boolean trusted, boolean optional,
                        List<String> initialized) {
        public State {
            initialized = initialized == null ? List.of() : List.copyOf(initialized);
        }
        public State(String server, String revision, List<Owned> files, boolean trusted, boolean optional) {
            this(server, revision, files, trusted, optional, List.of());
        }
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
        var current = state();
        var initialized = new HashSet<>(current.initialized());
        for (var entry : pack.files()) {
            pack.source(entry, source);
            if (!includeOptional && entry.optional()) continue;
            if (entry.initial()) {
                // A mod preset may arrive long after a player first joined the pack.
                // Keep launcher and shader defaults restricted to the first sync.
                if ((!entry.config() || current.revision().isBlank()
                        || PackManifest.SPATIAL_GUI_DEFAULT.equals(entry.target()))
                        && !initialized.contains(entry.target().toLowerCase(Locale.ROOT))
                        && (entry.optionDefaults() || !Files.exists(safe(entry.target()), LinkOption.NOFOLLOW_LINKS))) out.add(entry);
                continue;
            }
            if (entry.config() && !configAllowed(entry.target()))
                throw new IOException("Allow this config locally before syncing: " + entry.target());
            Path path = safe(entry.target());
            // These two mods persist zoom, icon visibility and other per-player settings
            // during play. Compare the last installed preset to the server's pin first.
            if (mapSettings(entry) && current.server().equals(source.toString())
                    && current.files().contains(new Owned(entry.id(), entry.target(), entry.sha256()))
                    && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(path) > 0 && Files.size(path) <= PackManifest.MAX_CONFIG_SIZE) continue;
            if (!matchesInstalled(entry.target(), path, entry.sha256())) out.add(entry);
        }
        return out;
    }

    public boolean matches(State state, String server, PackManifest pack, boolean includeOptional) {
        return state.server().equals(server) && state.revision().equals(pack.revision()) && state.optional() == includeOptional;
    }

    public boolean readyToJoin(State state, String server, PackManifest pack, boolean optional,
                               List<PackManifest.Entry> changed) throws IOException {
        if (!state.server().equals(server) || state.optional() != optional
                || requiresRelaunch(state, pack, optional, changed)) return false;
        if (!state.revision().equals(pack.revision())) {
            if (state.files().isEmpty()) return false;
            setState(new State(server, pack.revision(), state.files(), state.trusted(), optional, state.initialized()));
        }
        return true;
    }

    public static boolean requiresRelaunch(State state, PackManifest pack, boolean optional,
                                           List<PackManifest.Entry> changed) {
        if (!changed.isEmpty()) return true;
        if (state.files().isEmpty()) return false;
        Set<Owned> selected = new HashSet<>();
        for (var entry : pack.files()) {
            if (!entry.initial() && (optional || !entry.optional())) selected.add(new Owned(entry.id(), entry.target(), entry.sha256()));
        }
        // Missing old entries represent removals or replacements even if no download is due.
        if (!selected.containsAll(state.files())) return true;
        return !state.revision().equals(pack.revision()) && selected.size() != state.files().size();
    }

    boolean removable(Owned entry) throws IOException {
        return entry.sha256().equals(hash(safe(entry.target())));
    }

    private static boolean mapSettings(PackManifest.Entry entry) {
        return "config".equals(entry.kind()) && (PackManifest.DIORAMA_CONFIG.equals(entry.target())
                || PackManifest.FTB_CHUNKS_CONFIG.equals(entry.target()));
    }

    private static boolean trustedMapUpdate(State previous, String server, PackManifest.Entry entry) {
        return previous.trusted() && previous.server().equals(server) && mapSettings(entry)
                && previous.files().stream().anyMatch(old -> old.id().equals(entry.id())
                && old.target().equals(entry.target()) && !old.sha256().equals(entry.sha256()));
    }

    public boolean requiresMapReview(List<PackManifest.Entry> changes, State previous, String server) throws IOException {
        return hasLocalMapConflict(changes.stream().filter(e -> !trustedMapUpdate(previous, server, e)).toList(), previous);
    }

    private boolean matchesInstalled(String relative, Path path, String expected) throws IOException {
        if (expected.equals(hash(path))) return true;
        if (!PackManifest.FTB_CHUNKS_CONFIG.equals(relative) || !Files.isRegularFile(path)
                || Files.size(path) > 1024 * 1024) return false;
        Path original = staged(expected);
        if (!Files.isRegularFile(original) || Files.size(original) > 1024 * 1024
                || !expected.equals(hash(original))) return false;
        try {
            var baseline = Files.readAllLines(original);
            var pinnedLines = new HashSet<>(baseline);
            return normalizedIconOrder(Files.readAllLines(path), pinnedLines).equals(normalizedIconOrder(baseline, pinnedLines));
        } catch (java.nio.charset.CharacterCodingException invalidText) {
            return false;
        }
    }

    // FTB Chunks writes this boolean map in registry iteration order on each launch.
    // Only reorder unique icon keys. Other settings, duplicates and comments retain their order.
    private static List<String> normalizedIconOrder(List<String> lines, Set<String> pinnedLines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).strip().equals("entity_icon: {")) continue;
            int start = i + 1;
            Set<String> keys = new HashSet<>();
            int end = start;
            while (end < lines.size()) {
                var match = ICON_SETTING.matcher(lines.get(end));
                if (!match.matches() || !keys.add(match.group(1))) break;
                end++;
            }
            if (end < lines.size() && lines.get(end).strip().equals("}")) {
                var icons = lines.subList(start, end);
                // New entity types may add enabled icons absent from the server's preset.
                icons.removeIf(line -> line.stripTrailing().endsWith(": true") && !pinnedLines.contains(line));
                icons.sort(String::compareTo);
                i = start + icons.size();
            }
        }
        return lines;
    }

    private static final java.util.regex.Pattern ICON_SETTING =
            java.util.regex.Pattern.compile("\\s*\"([a-z0-9_.-]+:[a-z0-9_./-]+)\"\\s*:\\s*(?:true|false)\\s*");

    public boolean hasLocalMapConflict(List<PackManifest.Entry> changes, State previous) throws IOException {
        for (var entry : changes) {
            if (!mapSettings(entry)) continue;
            Path path = safe(entry.target());
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            Owned old = previous.files().stream().filter(f -> f.id().equals(entry.id())
                    && f.target().equals(entry.target())).findFirst().orElse(null);
            if (old == null || !matchesInstalled(entry.target(), path, old.sha256())) return true;
        }
        return false;
    }

    public void apply(String server, PackManifest manifest, URI source, boolean trust, boolean optional,
                      Consumer<PackManifest.Entry> check, Consumer<String> progress) throws IOException {
        apply(server, manifest, source, trust, optional, false, check, progress);
    }

    public void apply(String server, PackManifest manifest, URI source, boolean trust, boolean optional,
                      boolean replaceLocalMapSettings, Consumer<PackManifest.Entry> check,
                      Consumer<String> progress) throws IOException {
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
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !entry.optionDefaults()) {
                Owned old = owned.get(entry.id());
                if (!(replaceLocalMapSettings && mapSettings(entry))
                        && !trustedMapUpdate(previous, server, entry)
                        && (old == null || !safe(old.target()).equals(target) || !matchesInstalled(entry.target(), target, old.sha256())))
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
            if (removable(entry)) actions.add(new Change(entry.target(), entry.sha256(), null));
        }
        for (var entry : chosen) {
            Owned old = owned.get(entry.id());
            if (!entry.initial() && (changed.contains(entry) || old != null && safe(old.target()).equals(safe(entry.target()))))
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
            Path cache = staged(entry.sha256());
            boolean reuse = new Owned(entry.id(), entry.target(), entry.sha256()).equals(owned.get(entry.id()))
                    && Files.isRegularFile(cache, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(cache) == entry.size() && entry.sha256().equals(hash(cache));
            progress.accept((reuse ? "Restoring " : "Downloading ") + ++fileNumber + "/" + changed.size() + " · " + entry.target());
            Path temporary = Files.createTempFile(work, "download-", ".part");
            try {
                if (reuse) {
                    Files.copy(cache, temporary, StandardCopyOption.REPLACE_EXISTING);
                    if (Files.size(temporary) != entry.size() || !entry.sha256().equals(hash(temporary)))
                        throw new IOException("Cached file changed during restore: " + entry.target());
                } else PackHttp.download(manifest.source(entry, source), entry, temporary);
                if (!entry.config()) {
                    try (var zip = new java.util.zip.ZipFile(temporary.toFile())) {
                        if (!zip.entries().hasMoreElements()) throw new IOException("Empty pack archive.");
                        if (zip.size() > 100000 || zip.stream().anyMatch(content -> {
                            String name = content.getName();
                            return name.startsWith("/") || name.contains("\\") || name.contains(":")
                                    || java.util.Arrays.asList(name.split("/")).contains("..");
                        })) throw new IOException("Pack archive has unsafe entries: " + entry.target());
                    }
                }
                replace(temporary, cache);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        if (!actions.isEmpty()) progress.accept("Applying verified files…");
        for (int i = 0; i < actions.size(); i++) {
            var action = actions.get(i);
            if (!"options.txt".equals(action.target())) continue;
            if (action.next() == null) throw new IOException("Cannot remove player options.");
            var existing = action.previous() == null ? List.<String>of() : Files.readAllLines(backup(action.previous()));
            var defaults = Files.readAllLines(staged(action.next()));
            Path temporary = Files.createTempFile(work, "options-", ".part");
            try {
                Files.write(temporary, mergeOptionDefaults(existing, defaults));
                String digest = hash(temporary);
                replace(temporary, staged(digest));
                actions.set(i, new Change(action.target(), action.previous(), digest));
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
            var initialized = new LinkedHashSet<>(previous.initialized());
            chosen.stream().filter(PackManifest.Entry::initial)
                    .forEach(entry -> initialized.add(entry.target().toLowerCase(Locale.ROOT)));
            setState(new State(server, manifest.revision(), installed, trust, optional, List.copyOf(initialized)));
        } catch (IOException | RuntimeException failure) {
            try { rollback(); } catch (IOException undo) { failure.addSuppressed(undo); }
            throw failure;
        }
    }

    static List<String> mergeOptionDefaults(List<String> existing, List<String> defaults) throws IOException {
        Map<String,String> selected = new LinkedHashMap<>();
        for (String line : defaults) {
            int split = line.indexOf(':');
            if (split < 1) continue;
            String key = line.substring(0, split);
            String value = line.substring(split + 1);
            if (key.matches("key_[A-Za-z0-9_.-]+") &&
                    value.matches("key\\.(keyboard|mouse)\\.[a-z0-9_.-]+(?::[A-Z_]+)?")) selected.put(key, line);
            if ("resourcePacks".equals(key) || "incompatibleResourcePacks".equals(key)) {
                String[] packs;
                try { packs = JSON.fromJson(value, String[].class); }
                catch (com.google.gson.JsonParseException e) { throw new IOException("Invalid default resource pack list", e); }
                if (packs == null || Arrays.stream(packs).anyMatch(name ->
                        name == null || name.length() > 200 || name.contains("..") || name.contains("\\")
                        || name.chars().anyMatch(Character::isISOControl)))
                    throw new IOException("Invalid default resource pack name");
                selected.put(key, key + ":" + JSON.toJson(packs));
            }
        }
        var result = new ArrayList<String>();
        for (String old : existing) {
            int split = old.indexOf(':');
            String key = split < 0 ? "" : old.substring(0, split);
            result.add(selected.containsKey(key) ? selected.remove(key) : old);
        }
        result.addAll(selected.values());
        return result;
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
                // The game and its config watchers may rewrite preferences during shutdown.
                // Leave those local edits in place. A retry will still use normal conflict checks.
                if (current != null && !Objects.equals(current, change.next())
                        && (change.target().equals("options.txt") || change.target().startsWith("config/"))) continue;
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
