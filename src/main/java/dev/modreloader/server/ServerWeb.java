package dev.modreloader.server;

import com.google.gson.Gson;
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
    private static boolean showPlayers;
    private static volatile byte[] players = "[]".getBytes(StandardCharsets.UTF_8);
    private static final Gson JSON = new Gson();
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
            showPlayers = Boolean.parseBoolean(properties.getProperty("map.players", "false"));
            var pack = FMLPaths.CONFIGDIR.get().resolve("mcm8-pack.json");
            var tiles = "off".equals(mapAccess) ? null : new WorldTiles(server, FMLPaths.GAMEDIR.get().resolve("modreloader/map-cache"));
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
            if (tiles != null) {
                byte[] page;
                try (var resource = ServerWeb.class.getResourceAsStream("/mcm8/map.html")) { page = resource.readAllBytes(); }
                http.createContext("/map/", exchange -> {
                    if ("password".equals(mapAccess) && !authorized(exchange, password)) {
                        try (exchange) {
                            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"MCM8 map\", charset=\"UTF-8\"");
                            send(exchange, 401, "text/plain", NONE);
                        }
                        return;
                    }
                    String path = exchange.getRequestURI().getPath();
                    if (path.equals("/map/")) handle(exchange, () -> page, "text/html; charset=utf-8");
                    else handle(exchange, () -> {
                        if (path.equals("/map/dimensions")) return JSON.toJson(tiles.dimensions()).getBytes(StandardCharsets.UTF_8);
                        if (path.equals("/map/players")) return players;
                        String[] values = path.split("/", -1);
                        if (values.length != 6 || !values[2].equals("tile")
                                || !values[4].matches("-?[0-9]{1,7}") || !values[5].matches("-?[0-9]{1,7}")) return null;
                        int index;
                        try { index = Integer.parseInt(values[3]); } catch (NumberFormatException failure) { return null; }
                        var dimensions = tiles.dimensions();
                        if (index < 0 || index >= dimensions.size()) return null;
                        return tiles.tile(dimensions.get(index).id(), Integer.parseInt(values[4]), Integer.parseInt(values[5]));
                    }, "application/json");
                });
            }
            http.start();
            ModReloader.LOGGER.info("[MCM8] Web endpoint listening on {}:{}", bind.getHostAddress(), port);
        } catch (IOException | RuntimeException failure) {
            stop();
            ModReloader.LOGGER.error("[MCM8] Cannot start the web endpoint", failure);
        }
    }

    static void tick(MinecraftServer server) {
        if (!showPlayers || server.getTickCount() % 40 != 0) return;
        var visible = server.getPlayerList().getPlayers().stream()
                .map(player -> Map.of("name", player.getGameProfile().getName(), "x", player.getX(), "z", player.getZ(),
                        "dimension", player.level().dimension().location().toString())).toList();
        players = JSON.toJson(visible).getBytes(StandardCharsets.UTF_8);
    }

    static void stop() {
        if (http != null) http.stop(0);
        if (workers != null) workers.shutdownNow();
        http = null;
        workers = null;
        showPlayers = false;
        players = "[]".getBytes(StandardCharsets.UTF_8);
    }

    private static boolean authorized(HttpExchange request, String password) {
        String actual = request.getRequestHeaders().getFirst("Authorization");
        if (actual == null || actual.length() > 1024) return false;
        String expected = "Basic " + Base64.getEncoder().encodeToString(("viewer:" + password).getBytes(StandardCharsets.UTF_8));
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

    private static void send(HttpExchange exchange, int code, String contentType, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'");
        exchange.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
    }
}
