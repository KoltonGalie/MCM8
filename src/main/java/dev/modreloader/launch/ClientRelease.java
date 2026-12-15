package dev.modreloader.launch;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import dev.modreloader.pack.PackHttp;

/** Release coordinates come only from the upstream GitHub repository. */
public record ClientRelease(String version, URI url, int size, String sha256, String notes) {
    public ClientRelease(String version, URI url, int size, String sha256) {
        this(version, url, size, sha256, "");
    }

    // Show GitHub's published notes as bounded, inert text. Never interpret links or Minecraft formatting.
    static String plainNotes(String body) {
        String cleaned = body.substring(0, Math.min(4096, body.length()))
                .replaceAll("(?m)^#+[ ]*MCM8[ v0-9.]*\\r?$", "")
                .replaceAll("(?m)^#+[ ]*", "")
                .replaceAll("\\[([^\\]\\n]{1,160})\\]\\([^\\)\\n]{1,512}\\)", "$1")
                .replaceAll("[§\\p{Cf}][0-9a-fA-FkmnorKLMNOR]?", "")
                .replaceAll("[\\p{Cc}&&[^\\n]]", " ")
                .replace("**", "").replace("`", "")
                .replaceAll(" *\\n\\s*", "\n").strip();
        return cleaned.length() <= 1500 ? cleaned : cleaned.substring(0, 1499) + "…";
    }
    private static final String REPO = "KoltonGalie/MCM8";
    private static final URI FEED = URI.create("https://api.github.com/repos/" + REPO + "/releases?per_page=30");
    private static final Set<String> CDN = Set.of("release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private static long checkedUntil;
    private static ClientRelease cached;

    public static boolean validVersion(String version) { return version.matches("[0-9]{1,5}\\.[0-9]{1,5}\\.[0-9]{1,5}"); }
    public static boolean newer(String candidate, String installed) {
        return new DefaultArtifactVersion(candidate).compareTo(new DefaultArtifactVersion(installed)) > 0;
    }

    public boolean shouldOffer(String installed, boolean required, String deferred) {
        return newer(version, installed) && (required || !version.equals(deferred));
    }

    public static synchronized ClientRelease latest() throws IOException {
        long now = System.nanoTime();
        if (checkedUntil != 0 && now - checkedUntil < 0) return cached;
        var connection = open(FEED);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("GitHub release check unavailable.");
            try (var input = connection.getInputStream()) {
                byte[] json = input.readNBytes(2_000_001);
                if (json.length > 2_000_000) throw new IOException("GitHub release list is too large.");
                cached = select(new String(json, StandardCharsets.UTF_8));
                checkedUntil = now + TimeUnit.MINUTES.toNanos(10);
                return cached;
            }
        } catch (IOException | RuntimeException e) {
            cached = null;
            checkedUntil = now + TimeUnit.MINUTES.toNanos(1);
            throw new IOException("Could not check MCM8 releases on GitHub.", e);
        } finally { connection.disconnect(); }
    }

    static ClientRelease select(String json) {
        ClientRelease best = null;
        for (var element : JsonParser.parseString(json).getAsJsonArray()) {
            var release = element.getAsJsonObject();
            String tag = release.get("tag_name").getAsString();
            if (release.get("draft").getAsBoolean() || release.get("prerelease").getAsBoolean()
                    || !tag.startsWith("v") || !validVersion(tag.substring(1))) continue;
            String version = tag.substring(1);
            String name = "mcm8-1.21.1-" + version + ".jar";
            String url = "https://github.com/" + REPO + "/releases/download/" + tag + "/" + name;
            for (var value : release.getAsJsonArray("assets")) {
                var asset = value.getAsJsonObject();
                if (!name.equals(asset.get("name").getAsString()) || !url.equals(asset.get("browser_download_url").getAsString())
                        || !asset.has("digest") || asset.get("digest").isJsonNull()) continue;
                String digest = asset.get("digest").getAsString();
                long size = asset.get("size").getAsLong();
                if (digest.matches("sha256:[0-9a-f]{64}") && size > 0 && size <= 32 * 1024 * 1024
                        && (best == null || newer(version, best.version))) {
                    var body = release.get("body");
                    String notes = body != null && body.isJsonPrimitive() && body.getAsJsonPrimitive().isString()
                            ? plainNotes(body.getAsString()) : "";
                    best = new ClientRelease(version, URI.create(url), (int)size, digest.substring(7), notes);
                }
            }
        }
        return best;
    }

    private static HttpURLConnection open(URI uri) throws IOException {
        var connection = (HttpURLConnection)uri.toURL().openConnection();
        connection.setConnectTimeout(3500);
        connection.setReadTimeout(6000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "MCM8-client-updater");
        return connection;
    }

    public void download(Path stage, java.util.Map<String,String> installed) throws IOException {
        URI next = url;
        for (int hop = 0; hop < 4; hop++) {
            var c = open(next);
            try {
                int status = c.getResponseCode();
                if (status == 200) {
                    try (var in = c.getInputStream(); var out = Files.newOutputStream(stage)) {
                        byte[] buffer = new byte[32768];
                        int total = 0;
                        long start = System.nanoTime();
                        for (int n; (n = in.read(buffer)) >= 0;) {
                            total += n;
                            if (total > size || System.nanoTime() - start > TimeUnit.MINUTES.toNanos(2))
                                throw new IOException("MCM8 download exceeded its limits.");
                            out.write(buffer, 0, n);
                        }
                        if (total != size) throw new IOException("Incomplete MCM8 download.");
                    }
                    verify(stage, installed);
                    return;
                }
                if (status < 300 || status > 399 || c.getHeaderField("Location") == null) break;
                next = next.resolve(c.getHeaderField("Location"));
                if (!"https".equals(next.getScheme()) || next.getHost() == null || !CDN.contains(next.getHost())
                        || next.getUserInfo() != null || next.getPort() != -1) break;
            } finally { c.disconnect(); }
        }
        throw new IOException("GitHub did not deliver the pinned MCM8 release.");
    }

    void verify(Path file, java.util.Map<String,String> installed) throws IOException {
        if (Files.size(file) != size || !PackHttp.hash(file).equals(sha256)) throw new IOException("MCM8 checksum mismatch.");
        try (var jar = new ZipFile(file.toFile())) {
            var entry = jar.getEntry("META-INF/neoforge.mods.toml");
            if (entry == null || entry.getSize() < 1 || entry.getSize() > 65536) throw new IOException("Missing NeoForge metadata.");
            try (var input = jar.getInputStream(entry)) {
                var meta = new TomlParser().parse(new String(input.readNBytes(65537), StandardCharsets.UTF_8));
                List<UnmodifiableConfig> mods = meta.getOrElse("mods", List.of());
                if (mods.size() != 1 || !"modreloader".equals(mods.getFirst().get("modId")) || !version.equals(mods.getFirst().get("version")))
                    throw new IOException("Release metadata does not match MCM8 " + version + ".");
                List<UnmodifiableConfig> dependencies = meta.getOrElse("dependencies.modreloader", List.of());
                for (var dep : dependencies) {
                    if (!"required".equals(dep.getOrElse("type", "required")) || "SERVER".equals(dep.get("side"))) continue;
                    String id = dep.get("modId"), range = dep.getOrElse("versionRange", "");
                    String current = installed.get(id);
                    try {
                        if (current == null || (!range.isEmpty() && !org.apache.maven.artifact.versioning.VersionRange
                                .createFromVersionSpec(range).containsVersion(new DefaultArtifactVersion(current))))
                            throw new IOException("MCM8 " + version + " requires " + id + " " + range + ".");
                    } catch (org.apache.maven.artifact.versioning.InvalidVersionSpecificationException bad) {
                        throw new IOException("Invalid dependency metadata in the MCM8 release.", bad);
                    }
                }
            }
        }
    }
}
