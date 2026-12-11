package dev.modreloader.server;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import dev.modreloader.ModReloader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import net.neoforged.fml.loading.FMLPaths;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;

final class MapWeb implements AutoCloseable {
    private record Player(UUID id, String name, double x, double z, String dimension, String skin, float yaw, Activity activity) {}
    private record Activity(float bodyYaw, float headYaw, float pitch, double y, int cover, boolean swinging, boolean leftHanded, String mainHand,
                            String offHand, List<String> armor, List<List<String>> armorLayers, String boat, float boatYaw, int paddles) {}
    private record Live(int online, List<Player> players) {}
    private record OverviewKey(String dimension, int x, int z, int lod) {}
    private record Cached(long until, byte[] bytes) {}
    private static final Gson JSON = new Gson();
    private static final byte[] EMPTY = new byte[0];
    private final MapCameras cameras = new MapCameras();
    private final WorldTiles tiles;
    private final MapLayers layers;
    private final byte[] layerScript;
    private final String access, historyAccess, password, historyPassword;
    private final boolean positions, saveEdits;
    private record Edited(net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> level, int x, int z) {}
    private final SequencedSet<Edited> edited = new LinkedHashSet<>();
    private final ScheduledThreadPoolExecutor background = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("mcm8-map-", 0).factory());
    private final Semaphore queueSlots = new Semaphore(64);
    private final Map<OverviewKey, Cached> overview = new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<OverviewKey, Cached> entry) { return size() > 256; }
    };
    private final byte[] page, script, textureScript;
    private final Path textures = FMLPaths.CONFIGDIR.get().resolve("mcm8-map-textures");
    private volatile Live live = new Live(0, List.of());
    private volatile MapHistory history;
    private volatile MapLandmarks landmarks;

    MapWeb(MinecraftServer server, Path world, Properties options, String access, String password) throws IOException {
        this.tiles = new WorldTiles(server, world.resolve("cache"));
        this.layers = new MapLayers(options);
        layerScript = resource("/mcm8/map-layers.js");
        this.access = access;
        this.password = password;
        page = resource("/mcm8/map.html");
        var scripts = new java.io.ByteArrayOutputStream();
        scripts.write(resource("/mcm8/signs.js"));
        scripts.write(resource("/mcm8/map.js"));
        script = scripts.toByteArray();
        textureScript = resource("/mcm8/face-textures.js");
        positions = Boolean.parseBoolean(options.getProperty("map.players", "false"));
        saveEdits = Boolean.parseBoolean(options.getProperty("map.liveSaveEdits", "true"));
        historyAccess = options.getProperty("map.history.access", "private");
        if (!Set.of("off", "private", "public").contains(historyAccess)) throw new IOException("Invalid map.history.access");
        historyPassword = System.getenv("MCM8_MAP_HISTORY_PASSWORD");
        boolean recording = Boolean.parseBoolean(options.getProperty("map.history.record", "true"));
        int days = setting(options, "map.history.retentionDays", 30, 1, 365);
        int megabytes = setting(options, "map.history.maxMiB", 256, 1, 8192);
        int windowSeconds = setting(options, "map.history.windowSeconds", 300, 1, 86400);
        int budget = setting(options, "map.history.chunksPerSlice", 24, 1, 256);
        background.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        var spawn = server.overworld().getSharedSpawnPos();
        background.execute(() -> {
            try {
                MapHistory recordingHistory = recording ? new MapHistory(world.resolve("history-v1"),
                        days, 90, 1024L * 1024 * megabytes,
                        TimeUnit.SECONDS.toMillis(windowSeconds), Clock.systemUTC()) : null;
                var state = new MapLandmarks(world.resolve("landmarks.json"), recordingHistory);
                state.spawn(spawn);
                landmarks = state;
                history = recordingHistory;
                if (recordingHistory != null && !background.isShutdown()) {
                    var recorder = new TerrainRecorder(tiles, recordingHistory, budget);
                    background.scheduleWithFixedDelay(recorder::scan, 0, 200, TimeUnit.MILLISECONDS);
                }
            } catch (IOException | RuntimeException failure) {
                ModReloader.LOGGER.error("[MCM8] Cannot initialize map recording or landmarks", failure);
            }
        });
    }

    void edited(net.minecraft.world.level.LevelAccessor level, net.minecraft.core.BlockPos pos) {
        if (saveEdits && level instanceof ServerLevel serverLevel && serverLevel.getServer().isSameThread()
                && edited.size() < 512) edited.add(new Edited(serverLevel.dimension(), pos.getX() >> 4, pos.getZ() >> 4));
    }

    void tick(MinecraftServer server) {
        layers.tick(server);
        if (server.getTickCount() % 10 == 0) cameras.tick(server);
        if (server.getTickCount() % 20 == 0 && server.getAverageTickTimeNanos() < TimeUnit.MILLISECONDS.toNanos(40) && !edited.isEmpty()) {
            var key = edited.removeFirst();
            var level = server.getLevel(key.level());
            if (level != null && !level.noSave()) {
                var cache = level.getChunkSource();
                var chunk = cache.getChunkNow(key.x(), key.z());
                if (chunk != null && chunk.isUnsaved())
                    ((dev.modreloader.server.mixin.ChunkMapSaveInvoker) cache.chunkMap).mcm8SaveChunk(chunk);
            }
        }
        if (server.getTickCount() % 5 != 0) return;
        var place = landmarks;
        if (place != null && server.getTickCount() % 10 == 0) place.spawn(server.overworld().getSharedSpawnPos());
        var online = server.getPlayerList().getPlayers();
        var visible = positions && place != null
                ? online.stream().filter(player -> place.visible(player.getUUID())).map(this::snapshot).toList()
                : List.<Player>of();
        live = new Live(online.size(), visible);
    }

    void logout(UUID id) {
        skins.remove(id);
        Live previous = live;
        live = new Live(Math.max(0, previous.online() - 1), previous.players().stream().filter(p -> !p.id().equals(id)).toList());
    }

    MapLandmarks landmarks() { return landmarks; }

    boolean submit(Runnable operation) {
        if (!queueSlots.tryAcquire()) return false;
        try {
            background.execute(() -> {
                try { operation.run(); } finally { queueSlots.release(); }
            });
            return true;
        } catch (RejectedExecutionException stopped) {
            queueSlots.release();
            return false;
        }
    }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                ServerWeb.send(exchange, 405, "text/plain", EMPTY);
                return;
            }
            boolean historian = ServerWeb.authorized(exchange, "historian", historyPassword);
            if ("password".equals(access) && !ServerWeb.authorized(exchange, "viewer", password) && !historian) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"MCM8 map\", charset=\"UTF-8\"");
                ServerWeb.send(exchange, 401, "text/plain", EMPTY);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            var archive = history;
            if ((path.equals("/map/history") || path.startsWith("/map/history/"))
                    && (archive == null || "off".equals(historyAccess)
                    || (!"public".equals(historyAccess) && !historian))) {
                ServerWeb.send(exchange, 404, "text/plain", EMPTY);
                return;
            }
            if (path.equals("/map/")) {
                ServerWeb.send(exchange, 200, "text/html; charset=utf-8", page);
                return;
            }
            if (path.equals("/map/map-layers.js")) {
                ServerWeb.send(exchange, 200, "text/javascript; charset=utf-8", layerScript);
                return;
            }
            if (path.equals("/map/face-textures.js")) {
                ServerWeb.send(exchange, 200, "text/javascript; charset=utf-8", textureScript);
                return;
            }
            boolean index = path.equals("/map/texture-index.json");
            if (index || path.matches("/map/texture-atlas-[0-9a-f]{64}\\.png")) {
                Path file = textures.resolve(path.substring("/map/".length()));
                if (Files.isSymbolicLink(textures) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(file) > (index ? 4 : 16) * 1024 * 1024) {
                    ServerWeb.send(exchange, 404, "text/plain", EMPTY);
                } else {
                    ServerWeb.send(exchange, 200, index ? "application/json" : "image/png", Files.readAllBytes(file));
                }
                return;
            }
            if (path.equals("/map/viewer.js")) {
                ServerWeb.send(exchange, 200, "text/javascript; charset=utf-8", script);
                return;
            }
            byte[] data;
            try {
                data = switch (path) {
                    case "/map/dimensions" -> json(tiles.dimensions());
                    case "/map/layers" -> json(layers.capabilities());
                    case "/map/online" -> json(Map.of("online", live.online(), "positions", positions));
                    case "/map/renderer-flight" -> {
                        if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()) throw new IllegalArgumentException();
                        cameras.requestFlight(exchange.getRequestHeaders().getFirst("X-MCM8-Camera"), System.nanoTime());
                        yield EMPTY;
                    }
                    case "/map/camera" -> {
                        cameras.heartbeat(exchange.getRequestHeaders().getFirst("X-MCM8-Camera"), System.nanoTime());
                        exchange.getResponseHeaders().set("Cache-Control", "no-store");
                        yield EMPTY;
                    }
                    case "/map/players" -> json(visible());
                    case "/map/landmarks" -> json(landmarks == null ? List.of() : landmarks.pins());
                    case "/map/history" -> json(Map.of("available", true));
                    default -> route(path, archive);
                };
            } catch (IllegalArgumentException malformed) {
                data = null;
            } catch (IOException failure) {
                ServerWeb.send(exchange, 503, "text/plain", EMPTY);
                return;
            }
            ServerWeb.send(exchange, data == null ? 404 : 200, "application/json", data == null ? EMPTY : data);
        }
    }

    private byte[] route(String path, MapHistory archive) throws IOException {
        String[] parts = path.split("/", -1);
        if (parts.length == 7 && parts[2].equals("layers")) {
            var id=net.minecraft.resources.ResourceLocation.parse(dimension(parts[3]));
            var key=net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,id);
            return json(layers.request(key,coordinate(parts[4]),coordinate(parts[5]),coordinate(parts[6])));
        }
        if (parts.length == 8 && parts[2].equals("terrain-stamp")) {
            return tiles.terrainStamp(dimension(parts[3]), coordinate(parts[4]), coordinate(parts[5]),
                    coordinate(parts[6]), coordinate(parts[7]));
        }
        if (parts.length == 6 && parts[2].equals("blocks")) {
            return tiles.blocks(dimension(parts[3]), coordinate(parts[4]), coordinate(parts[5]));
        }
        if (parts.length == 6 && parts[2].equals("tile")) {
            return tiles.tile(dimension(parts[3]), coordinate(parts[4]), coordinate(parts[5]), true);
        }
        if (parts.length == 7 && parts[2].equals("overview")) {
            return overview(dimension(parts[3]), coordinate(parts[5]), coordinate(parts[6]), lod(parts[4]));
        }
        if (parts.length == 9 && parts[2].equals("history") && parts[3].equals("timeline")) {
            int minX = coordinate(parts[5]), minZ = coordinate(parts[6]);
            int maxX = coordinate(parts[7]), maxZ = coordinate(parts[8]);
            if (minX > maxX || minZ > maxZ || maxX - minX > 255 || maxZ - minZ > 255) return null;
            return json(archive.timeline(new MapHistory.Bounds(dimension(parts[4]), minX, minZ, maxX, maxZ)));
        }
        if (parts.length == 9 && parts[2].equals("history") && parts[3].equals("tile")
                && parts[6].matches("[0-9]{1,16}")) {
            String dimension = dimension(parts[4]);
            long at = Long.parseLong(parts[6]);
            return WorldTiles.overview(coordinate(parts[7]), coordinate(parts[8]), lod(parts[5]),
                    (x, z) -> archive.at(new WorldTiles.Key(dimension, x, z), at));
        }
        return null;
    }

    private byte[] overview(String dimension, int x, int z, int lod) throws IOException {
        if (lod == 0) return tiles.tile(dimension, x, z);
        var key = new OverviewKey(dimension, x, z, lod);
        long now = System.currentTimeMillis();
        synchronized (overview) {
            var old = overview.get(key);
            if (old != null && now < old.until()) return old.bytes();
        }
        var data = WorldTiles.overview(x, z, lod, (cx, cz) -> tiles.tile(dimension, cx, cz));
        synchronized (overview) { overview.put(key, new Cached(now + 10000, data)); }
        return data;
    }

    private List<Map<String, Object>> visible() {
        var labels = landmarks;
        if (!positions || labels == null) return List.of();
        return live.players().stream().filter(player -> labels.visible(player.id()))
                .map(player -> Map.<String, Object>of("name", player.name(), "x", player.x(), "z", player.z(),
                        "dimension", player.dimension(), "skin", player.skin(), "yaw", player.yaw(), "activity", player.activity())).toList();
    }

    private final Map<UUID,String> skins = new HashMap<>();

    private static String skin(ServerPlayer player) {
        String skin = "";
        var property = player.getGameProfile().getProperties().get("textures").stream().findFirst().orElse(null);
        if (property != null && property.value().length() < 16384) {
            try {
                var payload = new String(Base64.getDecoder().decode(property.value()), StandardCharsets.UTF_8);
                var data = com.google.gson.JsonParser.parseString(payload).getAsJsonObject();
                var url = URI.create(data.getAsJsonObject("textures").getAsJsonObject("SKIN").get("url").getAsString());
                if ("textures.minecraft.net".equals(url.getHost()) && url.getPath().matches("/texture/[0-9a-f]{1,128}"))
                    skin = "https://textures.minecraft.net" + url.getPath();
            } catch (RuntimeException ignored) {
                // Players without a usable skin use the bundled pixel face.
            }
        }
        return skin;
    }

    private static String item(net.minecraft.world.item.ItemStack stack) {
        return stack.isEmpty() ? "" : net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private Player snapshot(ServerPlayer player) {
        var chunk = player.serverLevel().getChunkSource().getChunkNow(player.getBlockX() >> 4, player.getBlockZ() >> 4);
        int cover = chunk == null ? 0 : Math.max(0, chunk.getHeight(
                net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
                player.getBlockX() & 15, player.getBlockZ() & 15) - (int)Math.floor(player.getEyeY()));
        var boat = player.getVehicle() instanceof net.minecraft.world.entity.vehicle.Boat b ? b : null;
        var armor = new ArrayList<String>(4);
        var armorLayers = new ArrayList<List<String>>(4);
        for (var stack : player.getArmorSlots()) {
            armor.add(item(stack));
            if (stack.getItem() instanceof net.minecraft.world.item.ArmorItem piece) {
                boolean inner = piece.getEquipmentSlot() == net.minecraft.world.entity.EquipmentSlot.LEGS;
                armorLayers.add(piece.getMaterial().value().layers().stream()
                        .map(layer -> layer.texture(inner).toString()).toList());
            } else armorLayers.add(List.of());
        }
        var activity = new Activity(player.yBodyRot, player.getYHeadRot(), player.getXRot(), player.getY(), cover, player.swinging,
                player.getMainArm() == net.minecraft.world.entity.HumanoidArm.LEFT,
                item(player.getMainHandItem()), item(player.getOffhandItem()), List.copyOf(armor), List.copyOf(armorLayers),
                boat == null ? "" : boat.getVariant().getName(), boat == null ? 0 : boat.getYRot(),
                boat == null ? 0 : (boat.getPaddleState(0) ? 1 : 0) | (boat.getPaddleState(1) ? 2 : 0));
        String skin = skins.computeIfAbsent(player.getUUID(), ignored -> skin(player));
        return new Player(player.getUUID(), player.getGameProfile().getName(), player.getX(), player.getZ(),
                player.level().dimension().location().toString(), skin, net.minecraft.util.Mth.wrapDegrees(player.getYRot()), activity);
    }

    private String dimension(String raw) {
        int index = coordinate(raw);
        var dimensions = tiles.dimensions();
        if (index < 0 || index >= dimensions.size()) throw new IllegalArgumentException("Unknown dimension");
        return dimensions.get(index).id();
    }

    private static int coordinate(String raw) {
        if (!raw.matches("-?[0-9]{1,7}")) throw new IllegalArgumentException("Invalid coordinate");
        return Integer.parseInt(raw);
    }

    private static int lod(String raw) {
        if (!raw.matches("[0-3]")) throw new IllegalArgumentException("Invalid level of detail");
        return raw.charAt(0) - '0';
    }

    private static int setting(Properties options, String key, int value, int min, int max) throws IOException {
        int configured = Integer.parseInt(options.getProperty(key, Integer.toString(value)));
        if (configured < min || configured > max) throw new IOException("Invalid " + key);
        return configured;
    }

    private static byte[] json(Object data) { return JSON.toJson(data).getBytes(StandardCharsets.UTF_8); }

    private static byte[] resource(String path) throws IOException {
        try (InputStream stream = MapWeb.class.getResourceAsStream(path)) {
            if (stream == null) throw new IOException("Missing map resource " + path);
            return stream.readAllBytes();
        }
    }

    @Override public void close() {
        background.shutdown();
        try {
            if (!background.awaitTermination(2, TimeUnit.SECONDS)) background.shutdownNow();
        } catch (InterruptedException failure) {
            background.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
