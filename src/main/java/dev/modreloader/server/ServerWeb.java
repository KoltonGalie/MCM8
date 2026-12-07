package dev.modreloader.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.modreloader.ModReloader;
import dev.modreloader.pack.PackManifest;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.loading.FMLPaths;

import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

final class ServerWeb {
    private static HttpServer http;
    private static ExecutorService workers;
    private static volatile MapWeb map;
    private static final byte[] NONE = new byte[0];

    private ServerWeb() {}

    static void start(MinecraftServer server) {
        var config = FMLPaths.CONFIGDIR.get().resolve("mcm8-web.properties");
        if (!Files.isRegularFile(config)) return;
        try {
            var properties = new Properties();
            try (var input = Files.newInputStream(config)) { properties.load(input); }
            int port = Integer.parseInt(properties.getProperty("port", "8787"));
            var bind = InetAddress.getByName(properties.getProperty("bind", "127.0.0.1"));
            if (!bind.isLoopbackAddress()) throw new IOException("Use a loopback bind and an HTTPS reverse proxy.");
            String mapAccess = properties.getProperty("map.access", "off");
            if (!Set.of("off", "public", "password").contains(mapAccess)) throw new IOException("Invalid map.access");
            String password = System.getenv("MCM8_MAP_PASSWORD");
            if ("password".equals(mapAccess) && (password == null || password.isBlank()))
                throw new IOException("Set MCM8_MAP_PASSWORD to serve the private map.");
            var pack = FMLPaths.CONFIGDIR.get().resolve("mcm8-pack.json");
            if (!"off".equals(mapAccess)) {
                var world = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
                map = new MapWeb(server, world.resolve("mcm8-map"), properties, mapAccess, password);
            }
            http = HttpServer.create(new InetSocketAddress(bind, port), 32);
            workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(48),
                    Thread.ofPlatform().name("mcm8-web-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());
            http.setExecutor(workers);
            http.createContext("/.well-known/mcm8/" + server.getPort() + ".json", exchange -> {
                handle(exchange, () -> {
                    if (!exchange.getRequestURI().getPath().equals("/.well-known/mcm8/" + server.getPort() + ".json")
                            || !Files.isRegularFile(pack) || Files.isSymbolicLink(pack)) return null;
                    byte[] bytes;
                    try (var in = Files.newInputStream(pack)) { bytes = in.readNBytes(PackManifest.MAX_MANIFEST + 1); }
                    PackManifest.parse(bytes);
                    return bytes;
                }, "application/json");
            });
            if (map != null) http.createContext("/map/", map::handle);
            http.start();
            ModReloader.LOGGER.info("[MCM8] Web endpoint listening on {}:{}", bind.getHostAddress(), port);
        } catch (IOException | RuntimeException failure) {
            stop();
            ModReloader.LOGGER.error("[MCM8] Cannot start the web endpoint", failure);
        }
    }

    static void tick(MinecraftServer server) {
        if (map != null) map.tick(server);
    }

    static MapWeb map() { return map; }

    static void stop() {
        if (http != null) http.stop(0);
        if (workers != null) workers.shutdownNow();
        http = null;
        workers = null;
        if (map != null) map.close();
        map = null;
    }

    static boolean authorized(HttpExchange request, String user, String password) {
        if (password == null || password.isBlank()) return false;
        String actual = request.getRequestHeaders().getFirst("Authorization");
        if (actual == null || actual.length() > 1024) return false;
        String expected = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    private interface Response { byte[] get() throws IOException; }

    private static void handle(HttpExchange exchange, Response response, String contentType) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) { send(exchange, 405, "text/plain", NONE); return; }
            byte[] body;
            try { body = response.get(); }
            catch (IOException | RuntimeException failure) {
                send(exchange, 503, "text/plain", NONE);
                return;
            }
            send(exchange, body == null ? 404 : 200, contentType, body == null ? NONE : body);
        }
    }

    static void send(HttpExchange exchange, int code, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; style-src 'unsafe-inline'; img-src 'self' https://textures.minecraft.net; frame-ancestors 'none'");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
    }
}
