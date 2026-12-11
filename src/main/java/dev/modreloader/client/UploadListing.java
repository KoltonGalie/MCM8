package dev.modreloader.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** The dedicated server's /mcm8pack uploads reply, also supported by older servers. */
record UploadListing(String hash, String filename) {
    private static final Pattern ENTRY = Pattern.compile("([a-f0-9]{64})--([a-zA-Z0-9_+\\[(][a-zA-Z0-9_.+()\\[\\] -]{0,145}\\.jar)");

    static Optional<List<UploadListing>> parse(String message) {
        if (message.equals("No pending mod uploads.")) return Optional.of(List.of());
        String[] lines = message.split("\n", -1);
        if (lines.length > 128) return Optional.empty();
        List<UploadListing> files = new ArrayList<>();
        for (String line : lines) {
            var match = ENTRY.matcher(line);
            if (!match.matches()) return Optional.empty();
            files.add(new UploadListing(match.group(1), match.group(2)));
        }
        files.sort(Comparator.comparing(UploadListing::filename, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(UploadListing::hash));
        return Optional.of(List.copyOf(files));
    }
}
