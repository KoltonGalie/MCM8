package dev.modreloader.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.client.multiplayer.resolver.ServerAddress;

/** A local display name is part of the identity used by per-server client mods.
 * Never use it in place of the network address or to make a trust decision. */
record RejoinTarget(String address, String name) {
    static String encode(ServerData data) {
        // Both restart paths use the same payload. The updater prefixes its version.
        if (!validHost(data.ip)) throw new IllegalArgumentException("Invalid rejoin address.");
        return validName(data.name) ? data.ip + "\n" + data.name : data.ip;
    }

    static RejoinTarget take(Minecraft mc, Path ticket, String version) throws IOException {
        var lines = Files.size(ticket) <= 4096 ? Files.readAllLines(ticket) : List.<String>of();
        Files.delete(ticket);
        return parse(lines, version, host -> {
            // Older versions only stored the address. Include hidden Direct Connect entries.
            var servers = new ServerList(mc);
            servers.load();
            var saved = servers.get(host);
            return saved == null ? null : saved.name;
        });
    }

    static RejoinTarget parse(List<String> lines, String version, Function<String, String> lookup) {
        int i = version == null ? 0 : 1;
        if (lines.size() < i + 1 || lines.size() > i + 2
                || (i == 1 && !version.equals(lines.getFirst()))) return null;
        String host = lines.get(i);
        if (!validHost(host)) return null;
        String label = lines.size() == i + 2 ? lines.get(i + 1) : null;
        if (!validName(label)) label = lookup.apply(host);
        return new RejoinTarget(host, validName(label) ? label : host);
    }

    private static boolean validHost(String host) {
        return host.length() < 1024 && host.chars().noneMatch(Character::isISOControl)
                && ServerAddress.isValidAddress(host);
    }

    private static boolean validName(String name) {
        return name != null && !name.isBlank() && name.length() <= 256
                && name.chars().noneMatch(Character::isISOControl);
    }

    ServerData serverData() {
        return new ServerData(name, address, ServerData.Type.OTHER);
    }
}
