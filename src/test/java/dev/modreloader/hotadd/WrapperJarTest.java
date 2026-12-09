package dev.modreloader.hotadd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WrapperJarTest {
    @TempDir Path directory;

    @Test
    void keepsPrimaryChildrenAndSiblingLibraries() throws IOException {
        var resolved = resolve(Map.of(), List.of());
        assertNull(resolved.startupReason());
        assertEquals("main.jar", resolved.nestedPath());
        assertEquals(List.of("helper.jar", "main.jar!/child.jar"),
                resolved.companions().nested().stream().map(JarInJar.Nested::declaredPath).toList());
    }

    @Test
    void siblingTransformationServiceRequiresStartup() throws IOException {
        var resolved = resolve(Map.of(
                "META-INF/services/cpw.mods.modlauncher.api.ITransformationService", bytes("test.Boot"),
                "test/Boot.class", new byte[]{1}), List.of());
        assertTrue(resolved.startupReason().contains("transformation service"));
    }

    @Test
    void missingDeclaredMemberRequiresStartup() throws IOException {
        var resolved = resolve(Map.of(), List.of("missing.jar"));
        assertTrue(resolved.startupReason().contains("missing.jar"));
    }

    private WrapperJar.Unwrapped resolve(Map<String, byte[]> helperEntries, List<String> skipped) throws IOException {
        Path main = jar("main.jar", Map.of("META-INF/neoforge.mods.toml",
                bytes("[[mods]]\nmodId=\"example\"\nversion=\"1\"\n")));
        Path helper = jar("helper.jar", helperEntries);
        Path child = jar("child.jar", Map.of());
        Path outer = jar("distribution.jar", Map.of(
                "META-INF/jarjar/metadata.json", bytes("{\"jars\":[{\"path\":\"helper.jar\"},{\"path\":\"main.jar\"}]}"),
                "main.jar", Files.readAllBytes(main), "helper.jar", Files.readAllBytes(helper)));
        var extracted = List.of(
                new JarInJar.Nested("helper.jar", helper, null, "helper", false, List.of()),
                new JarInJar.Nested("main.jar", main, null, "example", true, List.of()),
                new JarInJar.Nested("main.jar!/child.jar", child, null, "child", false, List.of()));
        return WrapperJar.resolve(outer, new JarInJar.Result(extracted, skipped));
    }

    private Path jar(String name, Map<String, byte[]> entries) throws IOException {
        Path path = directory.resolve(name);
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return path;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
