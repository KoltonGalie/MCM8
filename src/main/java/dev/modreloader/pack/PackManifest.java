package dev.modreloader.pack;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

public record PackManifest(int schema, String revision, List<Entry> files, String summary) {
    public PackManifest(int schema, String revision, List<Entry> files) {
        this(schema, revision, files, "");
    }

    // A server note is optional display text, never a Minecraft component or a sync instruction.
    public PackManifest {
        if (summary == null || summary.length() > 160 || summary.codePoints().anyMatch(c ->
                c == '§' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.SURROGATE || c == 0x2028 || c == 0x2029)) {
            summary = "";
        } else {
            summary = summary.strip();
        }
    }

    public static final int MAX_MANIFEST = 1024 * 1024;
    public static final int MAX_FILES = 1024;
    static final long LEGACY_BATCH = 1L << 30;
    public static final long MAX_BATCH = 4L << 30;
    private static final String LARGE_PACK_CLIENT = "0.3.41";
    public static final long MAX_MOD_SIZE = 160L * 1024 * 1024;
    public static final long MAX_CONFIG_SIZE = 8L * 1024 * 1024;
    static final String SPATIAL_GUI_DEFAULT = "config/spatial-gui.json5";
    static final String DIORAMA_CONFIG = "diorama/config.json";
    static final String FTB_CHUNKS_CONFIG = "config/ftbchunks-client.snbt";
    private static final Gson JSON = new Gson();
    private static final Set<String> CDNS = Set.of("cdn.modrinth.com", "edge.forgecdn.net",
            "mediafilez.forgecdn.net", "media.forgecdn.net");

    public record Entry(String id, String kind, String target, String url, String sha256, long size, String version) {
        public boolean optional() { return "recommended".equals(kind); }
        public boolean config() { return "config".equals(kind) || "default".equals(kind); }
        public boolean optionDefaults() { return "default".equals(kind) && "options.txt".equals(target); }
        public boolean asset() { return "asset".equals(kind); }
        public boolean initial() { return asset() || "default".equals(kind); }
    }

    public static String minimumClient(byte[] bytes) throws IOException {
        if (bytes.length > MAX_MANIFEST) throw new IOException("Pack manifest exceeds the size limit.");
        try {
            var field = com.google.gson.JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8))
                    .getAsJsonObject().get("minimumMcm8Version");
            if (field == null) return null;
            if (field.isJsonPrimitive() && field.getAsJsonPrimitive().isString()
                    && field.getAsString().matches("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}")) return field.getAsString();
        } catch (RuntimeException invalid) { throw new IOException("Invalid MCM8 pack manifest.", invalid); }
        throw new IOException("Invalid minimum MCM8 client version.");
    }

    /** Older clients read the required version before applying their 1 GiB parser limit. */
    public static byte[] forDiscovery(byte[] bytes) throws IOException {
        PackManifest pack = parse(bytes);
        if (pack.files.stream().mapToLong(Entry::size).sum() <= LEGACY_BATCH) return bytes;
        String minimum = minimumClient(bytes);
        if (minimum != null && !dev.modreloader.launch.ClientRelease.newer(LARGE_PACK_CLIENT, minimum)) return bytes;
        var document = com.google.gson.JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        document.addProperty("minimumMcm8Version", LARGE_PACK_CLIENT);
        byte[] response = document.toString().getBytes(StandardCharsets.UTF_8);
        if (response.length > MAX_MANIFEST) throw new IOException("Pack manifest exceeds the size limit.");
        return response;
    }

    public static PackManifest parse(byte[] bytes) throws IOException {
        if (bytes.length > MAX_MANIFEST) throw new IOException("Pack manifest exceeds its size limit.");
        try {
            var document = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!document.isJsonObject()) throw new IOException("Invalid MCM8 pack manifest.");
            var note = document.getAsJsonObject().get("summary");
            if (note != null && (!note.isJsonPrimitive() || !note.getAsJsonPrimitive().isString())) {
                document.getAsJsonObject().remove("summary");
            }
            PackManifest pack = JSON.fromJson(document, PackManifest.class);
            if (pack == null || pack.schema != 1 || pack.revision == null
                    || !pack.revision.matches("[A-Za-z0-9_.-]{1,80}") || pack.files == null)
                throw new IOException("Invalid MCM8 pack manifest.");
            if (pack.files.size() > MAX_FILES) throw new IOException("Pack manifest exceeds the file count limit.");
            Set<String> ids = new HashSet<>();
            Set<String> targets = new HashSet<>();
            long total = 0;
            for (var file : pack.files) {
                if (file == null || file.id == null || !file.id.matches("[a-z0-9_.-]{1,100}") || !ids.add(file.id)
                        || file.kind == null || !Set.of("required", "recommended", "client", "config", "default", "asset").contains(file.kind)
                        || file.target == null || !validPath(file.target) || !targets.add(file.target.toLowerCase(Locale.ROOT))
                        || file.sha256 == null || !file.sha256.matches("[a-f0-9]{64}")
                        || file.version != null && (file.version.length() > 100 || file.version.chars().anyMatch(Character::isISOControl))
                        || file.size <= 0 || file.size > MAX_MOD_SIZE)
                    throw new IOException("Invalid or duplicate pack file.");
                boolean validTarget = switch (file.kind()) {
                    case "default" -> file.size <= MAX_CONFIG_SIZE && Set.of("config/iris.properties",
                            "options.txt", SPATIAL_GUI_DEFAULT).contains(file.target());
                    case "config" -> file.size <= MAX_CONFIG_SIZE
                            && ((file.target.startsWith("config/") && !file.target.equals("config/iris.properties")
                                    && !file.target.equals(SPATIAL_GUI_DEFAULT))
                                || DIORAMA_CONFIG.equals(file.target));
                    case "asset" -> file.target.matches("(shaderpacks|resourcepacks)/[A-Za-z0-9_][A-Za-z0-9_+. ()-]{0,199}\\.zip");
                    default -> file.target.matches("mods/[A-Za-z0-9_][A-Za-z0-9_+. ()-]{0,199}\\.jar");
                };
                if (!validTarget)
                    throw new IOException("Invalid target for " + file.id);
                https(file.url);
                total += file.size;
            }
            if (total > MAX_BATCH) throw new IOException("Pack exceeds the 4 GiB download limit.");
            return new PackManifest(pack.schema, pack.revision, List.copyOf(pack.files), pack.summary);
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException("Invalid pack manifest.", e);
        }
    }

    static boolean validPath(String path) {
        return path.length() < 240 && Arrays.stream(path.split("/", -1)).allMatch(segment ->
                segment.matches("[A-Za-z0-9_][A-Za-z0-9_.+ ()-]*") && !segment.endsWith(".") && !segment.endsWith(" ")
                && !segment.toLowerCase(Locale.ROOT).matches("(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?"));
    }

    public static URI https(String value) throws IOException {
        try {
            URI uri = URI.create(value);
            if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getFragment() == null && uri.getPort() != 0) return uri;
        } catch (RuntimeException ignored) {
        }
        throw new IOException("Pack sources must use HTTPS.");
    }

    public URI source(Entry entry, URI origin) throws IOException {
        URI source = https(entry.url());
        int port = source.getPort() == -1 ? 443 : source.getPort();
        int originPort = origin.getPort() == -1 ? 443 : origin.getPort();
        if ((source.getHost().equalsIgnoreCase(origin.getHost()) && port == originPort)
                || (port == 443 && CDNS.contains(source.getHost().toLowerCase(Locale.ROOT)))) return source;
        throw new IOException("Unapproved download host for " + entry.id());
    }
}
