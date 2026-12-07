package dev.modreloader.client;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;

/** Loads provider PNG thumbnails without blocking rendering or the install queue. */
final class CatalogIcons {
    private record Icon(ResourceLocation location, int width, int height) {}
    private static final Set<String> HOSTS = Set.of("cdn.modrinth.com", "cdn-raw.modrinth.com",
            "media.forgecdn.net", "mediafilez.forgecdn.net", "edge.forgecdn.net");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private static final LinkedHashMap<String, Icon> CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Set<String> REQUESTING = new HashSet<>();
    private static final int MAX_BYTES = 384 * 1024;
    private static final int MAX_DIMENSION = 512;

    private CatalogIcons() {}

    static boolean draw(GuiGraphics graphics, String url, int x, int y, int size) {
        if (url.isBlank()) return false;
        Icon icon = CACHE.get(url);
        if (icon == null) {
            if (!CACHE.containsKey(url) && REQUESTING.size() < 6 && REQUESTING.add(url)) request(url);
            return false;
        }
        graphics.blit(icon.location(), x, y, size, size, 0, 0,
                icon.width(), icon.height(), icon.width(), icon.height());
        return true;
    }

    private static void request(String url) {
        Minecraft minecraft = Minecraft.getInstance();
        Thread.startVirtualThread(() -> {
            NativeImage decoded = null;
            try {
                URI uri = URI.create(url);
                if ("https".equals(uri.getScheme()) && uri.getHost() != null && HOSTS.contains(uri.getHost())
                        && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443)) {
                    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                            .header("User-Agent", "MCM8").GET().build();
                    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
                    try (var body = response.body()) {
                        if (response.statusCode() == 200) {
                            byte[] png = body.readNBytes(MAX_BYTES + 1);
                            if (validPng(png)) decoded = NativeImage.read(png);
                        }
                    }
                }
            } catch (IOException | IllegalArgumentException ignored) {
                // A missing, unsupported, or malformed image retains the built-in icon.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            NativeImage image = decoded;
            minecraft.execute(() -> publish(minecraft, url, image));
        });
    }

    private static boolean validPng(byte[] png) {
        if (png.length < 24 || png.length > MAX_BYTES) return false;
        ByteBuffer header = ByteBuffer.wrap(png);
        if (header.getLong() != 0x89504e470d0a1a0aL || header.getInt() != 13
                || header.getInt() != 0x49484452) return false;
        int width = header.getInt();
        int height = header.getInt();
        return width > 0 && width <= MAX_DIMENSION && height > 0 && height <= MAX_DIMENSION;
    }

    private static void publish(Minecraft minecraft, String url, NativeImage image) {
        REQUESTING.remove(url);
        var manager = minecraft.getTextureManager();
        Icon icon = null;
        if (image != null) {
            ResourceLocation location = manager.register("neo_live_switch_icon", new DynamicTexture(image));
            icon = new Icon(location, image.getWidth(), image.getHeight());
        }
        CACHE.put(url, icon);
        if (CACHE.size() > 48) {
            var oldest = CACHE.pollFirstEntry();
            if (oldest.getValue() != null) manager.release(oldest.getValue().location());
        }
    }
}
