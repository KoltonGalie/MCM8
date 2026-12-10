package dev.modreloader.catalog;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Provider metadata and verified downloads, independent of the Minecraft client. */
public final class ModCatalog {
    public enum Provider { MODRINTH, CURSEFORGE }

    public record Project(String id, String title, String slug, String description, String icon) {}
    public record File(String project, String version, String name, URI url, String algorithm,
                       String hash, long size, List<Dependency> dependencies) {}
    public record Dependency(String project, String version) {}
    public record Pin(String project, String version, String hash) {
        public Pin {
            if (!ID.matcher(project).matches() || !ID.matcher(version).matches()
                    || !hash.matches("[a-fA-F0-9]{40}|[a-fA-F0-9]{128}")) {
                throw new IllegalArgumentException("Invalid catalog pin.");
            }
        }
    }

    private static final String GAME_VERSION = "1.21.1";
    private static final String MR_FILTER = "loaders=%5B%22neoforge%22%5D&game_versions=%5B%221.21.1%22%5D";
    private static final String CF_FILTER = "gameVersion=" + GAME_VERSION + "&modLoaderType=6";
    private static final long MAX_FILE_BYTES = 256L * 1024 * 1024;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final Provider provider;
    private final String curseForgeKey;

    public ModCatalog(Provider provider, String curseForgeKey) {
        this.provider = provider;
        this.curseForgeKey = curseForgeKey;
    }

    public List<Project> search(String query) throws IOException, InterruptedException {
        if (query.length() > 128) throw new IOException("Search is limited to 128 characters.");
        if (provider == Provider.MODRINTH) {
            String facets = encode("[[\"project_type:mod\"],[\"categories:neoforge\"],[\"versions:1.21.1\"]]");
            String ordering = query.isBlank() ? "&index=downloads" : "&query=" + encode(query);
            return array(json("/v2/search?limit=16&facets=" + facets + ordering)
                    .getAsJsonObject(), "hits").asList().stream().map(JsonElement::getAsJsonObject)
                    .map(hit -> new Project(string(hit, "project_id"), string(hit, "title"),
                            string(hit, "slug"), string(hit, "description"), string(hit, "icon_url"))).toList();
        }
        String ordering = query.isBlank() ? "&sortField=6&sortOrder=desc" : "&searchFilter=" + encode(query);
        return array(json("/v1/mods/search?gameId=432&classId=6&pageSize=16&" + CF_FILTER
                + ordering).getAsJsonObject(), "data").asList().stream()
                .map(JsonElement::getAsJsonObject)
                .map(hit -> new Project(string(hit, "id"), string(hit, "name"),
                        string(hit, "slug"), string(hit, "summary"), projectLogo(hit))).toList();
    }

    private static String projectLogo(JsonObject project) {
        var logo = project.get("logo");
        return logo != null && logo.isJsonObject() ? string(logo.getAsJsonObject(), "thumbnailUrl") : "";
    }

    public Map<String, String> projectsForFiles(List<String> identifiers) throws IOException, InterruptedException {
        if (identifiers.isEmpty()) return Map.of();
        JsonObject body = new JsonObject();
        JsonArray values = new JsonArray();
        Map<String, String> projects = new LinkedHashMap<>();
        if (provider == Provider.MODRINTH) {
            identifiers.forEach(values::add);
            body.add("hashes", values);
            body.addProperty("algorithm", "sha512");
            var versions = json("/v2/version_files", body.toString()).getAsJsonObject();
            for (String identifier : identifiers) {
                if (!versions.has(identifier)) continue;
                String project = string(versions.getAsJsonObject(identifier), "project_id");
                if (!project.isBlank()) projects.put(identifier, project);
            }
        } else {
            identifiers.forEach(identifier -> values.add(Long.parseUnsignedLong(identifier)));
            body.add("fingerprints", values);
            var matches = json("/v1/fingerprints/432", body.toString()).getAsJsonObject().getAsJsonObject("data");
            for (JsonElement entry : array(matches, "exactMatches")) {
                var file = entry.getAsJsonObject().getAsJsonObject("file");
                String fingerprint = string(file, "fileFingerprint");
                String project = string(file, "modId");
                if (!fingerprint.isBlank() && !project.isBlank()) projects.put(fingerprint, project);
            }
        }
        return projects;
    }

    public String latestModrinthRelease(String sha512) throws IOException, InterruptedException {
        if (provider != Provider.MODRINTH || !sha512.matches("[0-9a-f]{128}")) {
            throw new IOException("A Modrinth file checksum is required.");
        }
        String filters = "{\"loaders\":[\"neoforge\"],\"game_versions\":[\"" + GAME_VERSION + "\"]}";
        JsonObject release = json("/v2/version_file/" + sha512 + "/update?algorithm=sha512", filters).getAsJsonObject();
        if (array(release, "files").asList().stream().map(JsonElement::getAsJsonObject)
                .anyMatch(file -> sha512.equals(string(file.getAsJsonObject("hashes"), "sha512")))) return "";
        String version = string(release, "version_number");
        if (version.isBlank()) throw new IOException("Modrinth did not return a compatible release.");
        return version;
    }

    public File latestFile(String project) throws IOException, InterruptedException {
        return file(project, "");
    }

    public List<File> resolve(String project) throws IOException, InterruptedException {
        Map<String, File> files = new LinkedHashMap<>();
        resolve(new Dependency(project, ""), files, new HashSet<>());
        return List.copyOf(files.values());
    }

    public List<File> resolvePinned(List<Pin> pins) throws IOException, InterruptedException {
        List<File> files = new ArrayList<>();
        Set<String> projects = new HashSet<>();
        for (Pin pin : pins) {
            if (!projects.add(pin.project())) throw new IOException("The shared plan contains a duplicate project.");
            File file = file(pin.project(), pin.version());
            if (!pin.hash().equalsIgnoreCase(file.hash())) {
                throw new IOException("The published checksum differs from the host's plan.");
            }
            files.add(file);
        }
        return List.copyOf(files);
    }

    private void resolve(Dependency dependency, Map<String, File> files, Set<String> visiting)
            throws IOException, InterruptedException {
        File file = file(dependency.project(), dependency.version());
        File existing = files.get(file.project());
        if (existing != null) {
            if (!dependency.version().isEmpty() && !existing.version().equals(file.version())) {
                throw new IOException("Conflicting required versions for project " + file.project() + ".");
            }
            return;
        }
        if (files.size() + visiting.size() >= 32) throw new IOException("Dependency plan exceeds 32 projects.");
        if (!visiting.add(file.project())) throw new IOException("Circular dependency at " + file.project() + ".");
        for (Dependency required : file.dependencies()) resolve(required, files, visiting);
        visiting.remove(file.project());
        files.put(file.project(), file);
    }

    private File file(String project, String version) throws IOException, InterruptedException {
        if (!ID.matcher(project).matches() || (!version.isEmpty() && !ID.matcher(version).matches())) {
            throw new IOException("Invalid project or release ID.");
        }
        if (provider == Provider.MODRINTH) {
            JsonObject selected;
            if (version.isEmpty()) {
                JsonArray versions = json("/v2/project/" + project + "/version?" + MR_FILTER).getAsJsonArray();
                selected = selectRelease(versions, item -> "release".equals(string(item, "version_type")));
            } else {
                selected = json("/v2/version/" + version).getAsJsonObject();
                if (!project.equals(string(selected, "project_id"))) {
                    throw new IOException("Release and project IDs do not match.");
                }
            }
            if (!contains(array(selected, "game_versions"), GAME_VERSION)
                    || !contains(array(selected, "loaders"), "neoforge")) {
                throw new IOException("The required release does not support NeoForge " + GAME_VERSION + ".");
            }
            JsonObject primary = array(selected, "files").asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(item -> bool(item, "primary") && InstallFiles.isJarName(string(item, "filename")))
                    .findFirst().orElseThrow(() -> new IOException("No primary mod JAR is available."));
            List<Dependency> dependencies = new ArrayList<>();
            for (JsonElement element : array(selected, "dependencies")) {
                JsonObject required = element.getAsJsonObject();
                if (!"required".equals(string(required, "dependency_type"))) continue;
                String dependencyProject = string(required, "project_id");
                String dependencyVersion = string(required, "version_id");
                if (dependencyProject.isEmpty() && ID.matcher(dependencyVersion).matches()) {
                    dependencyProject = string(json("/v2/version/" + dependencyVersion).getAsJsonObject(), "project_id");
                }
                if (dependencyProject.isEmpty()) throw new IOException("An external dependency must be installed first.");
                dependencies.add(new Dependency(dependencyProject, dependencyVersion));
            }
            return new File(string(selected, "project_id"), string(selected, "id"), string(primary, "filename"),
                    downloadUri(string(primary, "url")), "SHA-512",
                    string(primary.getAsJsonObject("hashes"), "sha512"), longValue(primary, "size"), dependencies);
        }

        if (!project.matches("[0-9]{1,12}")) throw new IOException("Enter a CurseForge numeric project ID.");
        JsonObject details = json("/v1/mods/" + project).getAsJsonObject().getAsJsonObject("data");
        if (details.has("allowModDistribution") && !details.get("allowModDistribution").isJsonNull()
                && !bool(details, "allowModDistribution")) {
            throw new IOException("The author requires downloading this mod from CurseForge.");
        }
        JsonObject selected;
        if (version.isEmpty()) {
            JsonArray files = array(json("/v1/mods/" + project + "/files?pageSize=25&" + CF_FILTER)
                    .getAsJsonObject(), "data");
            selected = selectRelease(files, item -> longValue(item, "releaseType") == 1);
        } else {
            if (!version.matches("[0-9]{1,12}")) throw new IOException("Invalid CurseForge file ID.");
            selected = json("/v1/mods/" + project + "/files/" + version).getAsJsonObject().getAsJsonObject("data");
            JsonArray tags = array(selected, "gameVersions");
            if (!project.equals(string(selected, "modId")) || !contains(tags, GAME_VERSION)
                    || !(contains(tags, "NeoForge") || contains(tags, "Neo Forge"))) {
                throw new IOException("The pinned file does not match the NeoForge project and game version.");
            }
        }
        String url = string(selected, "downloadUrl");
        if (url.isEmpty()) throw new IOException("CurseForge has no direct download for this file.");
        String hash = array(selected, "hashes").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(item -> longValue(item, "algo") == 1).findFirst()
                .map(item -> string(item, "value")).orElse("");
        List<Dependency> dependencies = array(selected, "dependencies").asList().stream()
                .map(JsonElement::getAsJsonObject).filter(item -> longValue(item, "relationType") == 3)
                .map(item -> new Dependency(string(item, "modId"), "")).toList();
        return new File(project, string(selected, "id"), string(selected, "fileName"), downloadUri(url),
                "SHA-1", hash, longValue(selected, "fileLength"), dependencies);
    }

    public void download(File file, Path target) throws IOException, InterruptedException {
        if (!InstallFiles.isJarName(file.name()) || file.size() <= 0 || file.size() > MAX_FILE_BYTES) {
            throw new IOException("The provider returned an unsupported JAR filename or size.");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(file.algorithm());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Unsupported file checksum algorithm.", e);
        }
        if (!file.hash().matches("[a-fA-F0-9]{" + (digest.getDigestLength() * 2) + "}")) {
            throw new IOException("The provider did not publish a valid file checksum.");
        }
        boolean valid = false;
        boolean created = false;
        try (InputStream response = openFile(downloadUri(file.url().toString()), 0);
                InputStream input = new DigestInputStream(response, digest);
                var output = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW)) {
            created = true;
            byte[] buffer = new byte[8192];
            long written = 0;
            for (int count; (count = input.read(buffer)) != -1;) {
                written += count;
                if (written > file.size()) throw new IOException("Download exceeded the published file size.");
                output.write(buffer, 0, count);
            }
            valid = written == file.size() && HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(file.hash());
            if (!valid) throw new IOException("Downloaded file failed size or checksum verification.");
        } finally {
            if (created && !valid) Files.deleteIfExists(target);
        }
    }

    private InputStream openFile(URI uri, int redirects) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = HTTP.send(request(uri).build(), HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() == 200) return response.body();
        try (var ignored = response.body()) {
            if (redirects < 3 && List.of(301, 302, 303, 307, 308).contains(response.statusCode())) {
                String location = response.headers().firstValue("location").orElseThrow(
                        () -> new IOException("Download redirect had no destination."));
                return openFile(downloadUri(uri.resolve(location).toString()), redirects + 1);
            }
            throw new IOException("Download returned HTTP " + response.statusCode() + ".");
        }
    }

    private JsonElement json(String route) throws IOException, InterruptedException {
        return json(route, null);
    }

    private JsonElement json(String route, String requestBody) throws IOException, InterruptedException {
        String host = provider == Provider.MODRINTH ? "api.modrinth.com" : "api.curseforge.com";
        HttpRequest.Builder builder = request(URI.create("https://" + host + route));
        if (requestBody != null) {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(requestBody));
        }
        if (provider == Provider.CURSEFORGE) {
            if (curseForgeKey == null || curseForgeKey.isBlank()) {
                throw new IOException("Set CURSEFORGE_API_KEY in the environment before launching Minecraft.");
            }
            if (!curseForgeKey.matches("[!-~]{1,512}")) throw new IOException("Invalid CurseForge API key format.");
            builder.header("x-api-key", curseForgeKey);
        }
        HttpResponse<InputStream> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) throw new IOException(host + " returned HTTP " + response.statusCode() + ".");
            byte[] bytes = body.readNBytes(2_000_001);
            if (bytes.length > 2_000_000) throw new IOException("Catalog response was too large.");
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
        }
    }

    private static HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                .header("User-Agent", "MCM8 (private NeoForge client)");
    }

    URI downloadUri(String url) throws IOException {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("The provider returned an invalid download URL.", e);
        }
        Set<String> hosts = provider == Provider.MODRINTH ? Set.of("cdn.modrinth.com")
                : Set.of("edge.forgecdn.net", "mediafilez.forgecdn.net", "media.forgecdn.net");
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || !hosts.contains(uri.getHost())
                || uri.getUserInfo() != null || uri.getPort() != -1) {
            throw new IOException("The provider returned a download outside its approved CDN.");
        }
        return uri;
    }

    private static JsonObject selectRelease(JsonArray versions, Predicate<JsonObject> stable) throws IOException {
        if (versions.isEmpty()) throw new IOException("No compatible NeoForge " + GAME_VERSION + " release was found.");
        return versions.asList().stream().map(JsonElement::getAsJsonObject).filter(stable).findFirst()
                .orElseGet(() -> versions.get(0).getAsJsonObject());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static boolean contains(JsonArray values, String expected) {
        return values.asList().stream().anyMatch(value -> expected.equals(value.getAsString()));
    }

    private static JsonArray array(JsonObject parent, String key) {
        return parent.has(key) && parent.get(key).isJsonArray() ? parent.getAsJsonArray(key) : new JsonArray();
    }

    private static String string(JsonObject parent, String key) {
        return parent != null && parent.has(key) && parent.get(key).isJsonPrimitive()
                ? parent.get(key).getAsString() : "";
    }

    private static long longValue(JsonObject parent, String key) {
        return parent.has(key) && parent.get(key).isJsonPrimitive() ? parent.get(key).getAsLong() : 0;
    }

    private static boolean bool(JsonObject parent, String key) {
        return parent.has(key) && parent.get(key).isJsonPrimitive() && parent.get(key).getAsBoolean();
    }
}
