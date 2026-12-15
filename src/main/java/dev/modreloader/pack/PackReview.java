package dev.modreloader.pack;

import java.io.IOException;
import java.net.URI;
import java.util.*;

/** An immutable preview of the actual transaction, including locally preserved defaults. */
public record PackReview(List<Row> changes, List<Row> all, int adds, int updates, int removals,
                         long bytes, boolean restart) {
    public record Row(String action, String target, String description, String details) {}

    public static PackReview plan(PackTransaction tx, PackTransaction.State previous, PackManifest manifest,
                                  List<PackManifest.Entry> downloads, boolean optional) throws IOException {
        var changed = new HashSet<>(downloads);
        var owned = new HashMap<String, PackTransaction.Owned>();
        previous.files().forEach(file -> owned.put(file.id(), file));
        var selected = new HashSet<java.nio.file.Path>();
        List<Row> diff = new ArrayList<>(), all = new ArrayList<>();
        long size = 0;
        int add = 0, update = 0, remove = 0;
        for (var file : manifest.files()) {
            boolean skip = file.optional() && !optional;
            if (!skip) selected.add(java.nio.file.Path.of(file.target()));
            boolean download = !skip && changed.contains(file);
            var old = owned.get(file.id());
            String action;
            if (skip) action = "Skipped";
            else if (!download) action = file.initial() ? "Keep local" : "Current";
            else {
                size += file.size();
                if (old == null) { action = file.initial() ? "Preset" : "Add"; add++; }
                else { action = file.sha256().equals(old.sha256()) ? "Restore" : "Update"; update++; }
            }
            String kind = switch (file.kind()) {
                case "recommended" -> "Recommended mod";
                case "client" -> "Client mod";
                case "required" -> "Required mod";
                case "config" -> "Managed file";
                case "default" -> "One-time settings";
                default -> "Optional to use";
            };
            var source = URI.create(file.url()).getAuthority();
            String version = file.version() == null ? manifest.revision() : file.version();
            var row = new Row(action, file.target(), kind + " · " + source + " · " + version,
                    file.id() + " · " + amount(file.size())
                    + (download && old != null && !old.target().equals(file.target()) ? "\nPrevious file: " + old.target() : ""));
            all.add(row);
            if (download) diff.add(row);
        }
        for (var old : previous.files()) {
            if (selected.contains(java.nio.file.Path.of(old.target()))) continue;
            boolean deleted = tx.removable(old);
            // A renamed JAR with the same ID is one update, with both filenames shown.
            boolean paired = deleted && changed.stream().anyMatch(e -> old.id().equals(e.id()) && (optional || !e.optional()));
            if (deleted && !paired) remove++;
            var row = new Row(deleted ? "Remove" : "Unmanage", old.target(),
                    deleted ? "Old managed file · backed up first" : "Missing or locally changed · left alone", old.id());
            all.add(row);
            if (!paired) diff.add(row);
        }
        return new PackReview(List.copyOf(diff), List.copyOf(all), add, update, remove, size,
                PackTransaction.requiresRelaunch(previous, manifest, optional, downloads));
    }

    public static String amount(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1048576) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        if (bytes < 1L << 30) return String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GiB", bytes / (double) (1L << 30));
    }
}
