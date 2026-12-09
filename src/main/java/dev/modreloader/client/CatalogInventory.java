package dev.modreloader.client;

import dev.modreloader.ModReloader;
import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.catalog.ModCatalog;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

final class CatalogInventory {
    enum Status { INSTALLED, SESSION_PENDING, READY, RESTART, PENDING }

    private record Key(ModCatalog.Provider provider, Path file) {}
    private record Match(BasicFileAttributes attributes, String project) {}
    private static final Map<Key, Match> CACHE = new ConcurrentHashMap<>();
    private static final int FINGERPRINT_MULTIPLIER = 0x5bd1e995;

    private CatalogInventory() {}

    static void check(ModCatalog.Provider provider, Consumer<Map<String, Status>> complete) {
        Minecraft minecraft = Minecraft.getInstance();
        Set<Path> sessionPending = CatalogInstall.pendingSessionPaths();
        Map<Path, String> restartPending = CatalogInstall.pendingRestarts();
        Set<Path> ready = CatalogInstall.readyPaths();
        Set<Path> loaded = new LinkedHashSet<>();
        for (var mod : ModList.get().getMods()) {
            if (mod.getModId().equals("minecraft") || mod.getModId().equals("neoforge")) continue;
            Path path = mod.getOwningFile().getFile().getFilePath();
            loaded.add(path.toAbsolutePath().normalize());
        }
        Thread.startVirtualThread(() -> {
            Map<String, Status> result = new HashMap<>();
            try {
                Path directory = FMLPaths.MODSDIR.get().toAbsolutePath().normalize();
                Set<Path> paths = new LinkedHashSet<>(loaded);
                if (Files.isDirectory(directory)) {
                    try (var files = Files.list(directory)) {
                        files.filter(path -> InstallFiles.isJarName(path.getFileName().toString()))
                                .forEach(paths::add);
                    }
                }
                CACHE.keySet().removeIf(key -> key.provider() == provider && !paths.contains(key.file()));
                Map<String, List<Path>> byIdentifier = new HashMap<>();
                Map<Path, BasicFileAttributes> seen = new HashMap<>();
                for (Path path : paths) {
                    try {
                        var attributes = Files.readAttributes(path, BasicFileAttributes.class);
                        if (!attributes.isRegularFile() || !InstallFiles.isJarName(path.getFileName().toString())) {
                            continue;
                        }
                        Match match = CACHE.get(new Key(provider, path));
                        if (match != null && attributes.size() == match.attributes().size()
                                && attributes.lastModifiedTime().equals(match.attributes().lastModifiedTime())) {
                            add(result, restartPending, sessionPending, ready, path, match.project());
                            continue;
                        }
                        if (attributes.size() > 256L * 1024 * 1024) continue;
                        String fingerprint = provider == ModCatalog.Provider.MODRINTH
                                ? sha512(path) : Long.toUnsignedString(curseForgeFingerprint(path));
                        byIdentifier.computeIfAbsent(fingerprint, ignored -> new ArrayList<>()).add(path);
                        seen.put(path, attributes);
                    } catch (IOException e) {
                        ModReloader.LOGGER.debug("[MCM8] Could not read installed JAR {}", path, e);
                    }
                }
                List<String> identifiers = List.copyOf(byIdentifier.keySet());
                var catalog = CatalogQueries.catalog(provider);
                for (int start = 0; start < identifiers.size(); start += 24) {
                    var batch = identifiers.subList(start, Math.min(identifiers.size(), start + 24));
                    Map<String, String> matches = catalog.projectsForFiles(batch);
                    for (String identifier : batch) {
                        String project = matches.getOrDefault(identifier, "");
                        for (Path path : byIdentifier.get(identifier)) {
                            CACHE.put(new Key(provider, path), new Match(seen.get(path), project));
                            add(result, restartPending, sessionPending, ready, path, project);
                        }
                    }
                }
            } catch (IOException | InterruptedException | RuntimeException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                ModReloader.LOGGER.debug("[MCM8] Could not match installed JARs to {}", provider, e);
            }
            var snapshot = Map.copyOf(result);
            minecraft.execute(() -> complete.accept(snapshot));
        });
    }

    private static void add(Map<String, Status> result, Map<Path, String> restartPending, Set<Path> sessionPending, Set<Path> ready,
                            Path path, String project) {
        if (project.isBlank()) return;
        String reason = restartPending.get(path);
        Status status = sessionPending.contains(path) ? Status.SESSION_PENDING
                : ready.contains(path) ? Status.READY
                : reason == null ? Status.INSTALLED : reason.isBlank() ? Status.PENDING : Status.RESTART;
        result.merge(project, status, (old, next) -> old.compareTo(next) < 0 ? old : next);
    }

    static String sha512(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            try (var stream = new DigestInputStream(Files.newInputStream(path), digest)) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static long curseForgeFingerprint(Path path) throws IOException {
        int count = 0;
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            for (int size; (size = input.read(buffer)) != -1;) {
                for (int i = 0; i < size; i++) {
                    if (!fingerprintWhitespace(buffer[i])) count++;
                }
            }
        }
        int hash = 1 ^ count;
        int word = 0;
        int shift = 0;
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            for (int size; (size = input.read(buffer)) != -1;) {
                for (int i = 0; i < size; i++) {
                    byte value = buffer[i];
                    if (fingerprintWhitespace(value)) continue;
                    word |= (value & 255) << shift;
                    shift += 8;
                    if (shift == 32) {
                        word *= FINGERPRINT_MULTIPLIER;
                        word ^= word >>> 24;
                        hash = (hash * FINGERPRINT_MULTIPLIER) ^ (word * FINGERPRINT_MULTIPLIER);
                        shift = 0;
                        word = 0;
                    }
                }
            }
        }
        if (shift != 0) hash = (hash ^ word) * FINGERPRINT_MULTIPLIER;
        hash = (hash ^ (hash >>> 13)) * FINGERPRINT_MULTIPLIER;
        return Integer.toUnsignedLong(hash ^ (hash >>> 15));
    }

    private static boolean fingerprintWhitespace(byte value) {
        return value == 9 || value == 10 || value == 13 || value == 32;
    }
}
