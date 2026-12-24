package dev.modreloader.client;

import com.google.gson.JsonParser;
import dev.modreloader.ModReloader;
import java.nio.file.Files;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;

/** Local integration check. Put JEI in build/jei-rejoin-check/mods and runClient -PverifyJeiRejoin. */
public final class JeiRejoinCheck {
    private static boolean ran;

    public static void start() {
        NeoForge.EVENT_BUS.addListener(JeiRejoinCheck::tick);
    }

    private static void tick(ClientTickEvent.Post event) {
        var mc = Minecraft.getInstance();
        if (ran || mc.screen == null || mc.getOverlay() != null) return;
        ran = true;
        try {
            var dir = Files.createTempDirectory(mc.gameDirectory.toPath(), "fixture-");
            var data = new ServerData("Example Club", "play.example.org", ServerData.Type.OTHER);
            for (String version : new String[]{null, "1.0"}) {
                var file = dir.resolve("ticket");
                Files.writeString(file, (version == null ? "" : version + "\n") + RejoinTarget.encode(data));
                var server = RejoinTarget.take(mc, file, version).serverData();
                if (!data.name.equals(server.name) || !data.ip.equals(server.ip) || Files.exists(file))
                    throw new AssertionError("Rejoin target mismatch");
            }
            var base = dir.resolve("config/jei/world/server");
            var old = Files.createDirectories(base.resolve("play_example_org (play_example_org)")).resolve("bookmarks.json");
            var saved = Files.createDirectories(base.resolve("Example Club (play_example_org)")).resolve("bookmarks.json");
            Files.writeString(old, """
                    [{"version":2},{"bookmarkType":"INGREDIENT","type":"item_stack","ingredient":{"id":"minecraft:stick"}}]""");
            String existing = """
                    [{"version":2},{"bookmarkType":"RECIPE","recipeType":"minecraft:crafting","recipe":"minecraft:stick"}]""";
            Files.writeString(saved, existing);
            JeiBookmarks.recover(dir, data.name, data.ip);
            if (JsonParser.parseString(Files.readString(saved)).getAsJsonArray().size() != 3)
                throw new AssertionError("JEI profile recovery failed");
            Files.writeString(saved, existing);
            JeiBookmarks.recover(dir, data.name, data.ip);
            if (!Files.readString(saved).equals(existing)) throw new AssertionError("Removed bookmark returned");
            ModReloader.LOGGER.info("[JeiRejoinCheck] PASS");
        } catch (Exception failure) {
            throw new AssertionError("JEI rejoin check failed", failure);
        } finally {
            mc.stop();
        }
    }
}
