package dev.modreloader.launch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Edits only Qt's General section. Keep encoded values (especially the player's JVM arguments) intact. */
final class PrismJavaSettings {
    static final String FLAG = "-XX:+AllowEnhancedClassRedefinition";
    private static final Pattern GENERAL = Pattern.compile("(?ms)^\\[General]\\r?\\n(.*?)(?=^\\[|\\z)");
    private static final List<String> KEYS = List.of("OverrideJavaLocation", "AutomaticJava", "JavaPath",
            "OverrideJavaArgs", "JvmArgs");

    private PrismJavaSettings() {}

    private static Matcher section(String ini) throws IOException {
        Matcher m = GENERAL.matcher(ini);
        if (!m.find()) throw new IOException("Prism's [General] settings could not be read.");
        return m;
    }

    private static Pattern key(String name) {
        return Pattern.compile("(?m)^" + Pattern.quote(name) + "=([^\\r\\n]*)\\r?$");
    }

    private static String value(String ini, String name) throws IOException {
        Matcher m = key(name).matcher(section(ini).group(1));
        if (!m.find()) return null;
        String val = m.group(1);
        if (m.find()) throw new IOException("Duplicate Prism setting: " + name);
        return val;
    }

    private static String replace(String ini, Map<String, String> edits) throws IOException {
        Matcher general = section(ini);
        String body = general.group(1);
        String newline = ini.contains("\r\n") ? "\r\n" : "\n";
        for (var entry : edits.entrySet()) {
            Matcher m = key(entry.getKey()).matcher(body);
            if (m.find()) {
                if (entry.getValue() == null) {
                    int end = m.end();
                    if (end < body.length() && body.charAt(end) == '\r') end++;
                    if (end < body.length() && body.charAt(end) == '\n') end++;
                    body = body.substring(0, m.start()) + body.substring(end);
                } else {
                    body = body.substring(0, m.start(1)) + entry.getValue() + body.substring(m.end(1));
                }
            } else if (entry.getValue() != null) {
                if (!body.isEmpty() && !body.endsWith("\n")) body += newline;
                body += entry.getKey() + "=" + entry.getValue() + newline;
            }
        }
        return ini.substring(0, general.start(1)) + body + ini.substring(general.end(1));
    }

    static String enable(String instance, String global, Path java) throws IOException {
        String args = "true".equalsIgnoreCase(value(instance, "OverrideJavaArgs"))
                ? value(instance, "JvmArgs") : value(global, "JvmArgs");
        if (args == null) args = "";
        boolean quoted = args.startsWith("\"") && args.endsWith("\"") && args.length() >= 2;
        String raw = quoted ? args.substring(1, args.length() - 1) : args;
        if (raw.startsWith("@") || raw.endsWith("\\") || (!quoted && args.startsWith("\""))) {
            throw new IOException("Prism's custom JVM arguments could not be extended safely.");
        }
        if (!Pattern.compile("(?:^|\\s)" + Pattern.quote(FLAG) + "\\s*$").matcher(raw).find()) {
            raw = raw.isBlank() ? FLAG : raw + " " + FLAG;
        }
        String path = java.toAbsolutePath().normalize().toString().replace(java.getFileSystem().getSeparator(), "/");
        if (path.chars().anyMatch(Character::isISOControl)) throw new IOException("Unsupported Java path.");
        path = "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        return replace(instance, Map.of("JavaPath", path, "AutomaticJava", "false",
                "OverrideJavaLocation", "true", "OverrideJavaArgs", "true", "JvmArgs", quoted ? "\"" + raw + "\"" : raw));
    }

    static String backup(String original) throws IOException {
        Map<String, String> saved = new LinkedHashMap<>();
        for (String key : KEYS) saved.put(key, value(original, key));
        return replace("[General]\n", saved);
    }

    static String restore(String current, String before, String applied) throws IOException {
        // Prism may reserialize quotes around JavaPath on a successful Java check.
        // Restore the group together, unless a player has selected different settings since.
        Map<String, String> edits = new LinkedHashMap<>();
        for (String name : KEYS) {
            String now = value(current, name);
            String ours = value(applied, name);
            if (!Objects.equals(now, ours) && !Objects.equals("\"" + now + "\"", ours)
                    && !Objects.equals(now, "\"" + ours + "\"")) return current;
            edits.put(name, value(before, name));
        }
        return replace(current, edits);
    }

    static void write(Path file, String expected, String updated) throws IOException {
        if (expected.equals(updated)) return;
        Path pending = Files.createTempFile(file.getParent(), ".mcm8-java-", ".tmp");
        try {
            Files.writeString(pending, updated);
            if (!Files.readString(file).equals(expected)) throw new IOException("Prism settings changed during setup. Retry.");
            Files.move(pending, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
