package dev.modreloader.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.modreloader.ModReloader;
import dev.modreloader.catalog.ModUpload;
import dev.modreloader.inspect.ModInspector;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

public final class ServerUploads {
    private static volatile ServerUploads active;
    private final MinecraftServer server;
    private final UploadInbox inbox;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), Thread.ofPlatform().daemon().name("mcm8-server-uploads").factory());
    private final Map<ServerPlayer,Transfer> transfers = new HashMap<>(); // owned by worker
    private final Set<ServerPlayer> busy = ConcurrentHashMap.newKeySet();

    private static final class Transfer {
        final ModUpload.Begin offer;
        final Path part;
        final MessageDigest digest = UploadInbox.digest();
        int offset;
        long last = System.nanoTime();
        Transfer(ModUpload.Begin offer, Path part) { this.offer = offer; this.part = part; }
    }

    private ServerUploads(MinecraftServer server) {
        this.server = server;
        inbox = new UploadInbox(FMLPaths.GAMEDIR.get().resolve("modreloader/server-uploads"));
    }

    static void start(MinecraftServer server) {
        var service = new ServerUploads(server);
        service.worker.execute(() -> {
            try { service.inbox.open(); }
            catch (IOException e) { ModReloader.LOGGER.error("MCM8 upload inbox is unavailable",e); service.worker.shutdown(); }
        });
        active = service;
    }

    static void stop() {
        var service = active; active = null;
        if (service == null) return;
        service.worker.shutdownNow();
        // Orphaned partial files are discarded on the next start and never become eligible for review.
    }

    private boolean authorized(ServerPlayer player) {
        return active == this && server.getPlayerList().getPlayer(player.getUUID()) == player
                && server.getPlayerList().isOp(player.getGameProfile());
    }

    @FunctionalInterface private interface Operation { ModUpload.Reply run(ServerUploads s) throws Exception; }

    private static void submit(ServerPlayer player, UUID id, Operation operation) {
        var s = active;
        if (!player.connection.hasChannel(ModUpload.Reply.TYPE)) return;
        if (s == null || !s.authorized(player)) {
            player.connection.send(new ModUpload.Reply(id,-2,"Only operators of this dedicated server can upload mods.")); return;
        }
        if (!s.busy.add(player)) return;
        try {
            s.worker.execute(() -> {
                ModUpload.Reply response;
                try { response = operation.run(s); }
                catch (Exception e) {
                    s.discard(player);
                    response = new ModUpload.Reply(id,-2,e instanceof IOException && e.getMessage() != null
                            ? e.getMessage().substring(0,Math.min(e.getMessage().length(),230)) : "Upload interrupted.");
                }
                var reply = response;
                s.server.execute(() -> {
                    s.busy.remove(player);
                    if (s.server.getPlayerList().getPlayer(player.getUUID()) == player) player.connection.send(reply);
                });
            });
        } catch (RejectedExecutionException e) {
            s.busy.remove(player);
            player.connection.send(new ModUpload.Reply(id,-2,"The upload inbox is busy. Try again."));
        }
    }

    public static void begin(ServerPlayer player, ModUpload.Begin offer) {
        submit(player,offer.id(),s -> {
            s.expire();
            s.discard(player);
            if (s.transfers.size() >= 4) throw new IOException("Four uploads are already in progress.");
            long reserved = s.transfers.values().stream().mapToLong(t -> t.offer.size()).sum();
            var t = new Transfer(offer,s.inbox.create(offer,reserved));
            s.transfers.put(player,t);
            return new ModUpload.Reply(offer.id(),0,"");
        });
    }

    public static void block(ServerPlayer player, ModUpload.Block packet) {
        submit(player,packet.id(),s -> {
            Transfer t = s.transfers.get(player);
            if (t == null || !t.offer.id().equals(packet.id()) || t.offset != packet.offset())
                throw new IOException("Upload expired or arrived out of order.");
            byte[] bytes = packet.bytes();
            if (bytes.length < 1 || bytes.length != Math.min(ModUpload.BLOCK,t.offer.size()-t.offset))
                throw new IOException("Invalid upload block size.");
            Files.write(t.part,bytes,StandardOpenOption.APPEND);
            t.digest.update(bytes); t.offset += bytes.length; t.last = System.nanoTime();
            if (t.offset < t.offer.size()) return new ModUpload.Reply(packet.id(),t.offset,"");
            if (!HexFormat.of().formatHex(t.digest.digest()).equals(t.offer.hash())) throw new IOException("Upload checksum mismatch.");
            UploadInbox.verifyJar(t.part);
            if (!s.server.submit(() -> s.authorized(player)).get(5,TimeUnit.SECONDS))
                throw new IOException("Operator permission or connection changed.");
            s.inbox.publish(t.part,t.offer);
            s.transfers.remove(player);
            return new ModUpload.Reply(packet.id(),-1,"Received " + t.offer.name() + ". An administrator can review it with /mcm8pack uploads.");
        });
    }

    private void expire() {
        var stale = transfers.entrySet().stream()
                .filter(e -> System.nanoTime()-e.getValue().last > TimeUnit.MINUTES.toNanos(2)).map(Map.Entry::getKey).toList();
        stale.forEach(this::discard);
    }
    private void discard(ServerPlayer player) {
        var t = transfers.remove(player);
        if (t != null) try { Files.deleteIfExists(t.part); }
        catch (IOException e) { ModReloader.LOGGER.warn("Could not discard partial MCM8 upload", e); }
    }

    static void tick() {
        var s=active;
        if (s == null || s.server.getTickCount()%600!=0) return;
        try { s.worker.execute(s::expire); } catch (RejectedExecutionException ignored) {}
    }

    static void commands(RegisterCommandsEvent event) {
        var root = Commands.literal("mcm8pack").requires(source -> source.hasPermission(4));
        root.then(Commands.literal("uploads").executes(c -> review(c.getSource(),null)));
        root.then(Commands.literal("accept-upload").then(Commands.argument("sha256",StringArgumentType.word())
                .executes(c -> review(c.getSource(),StringArgumentType.getString(c,"sha256")))));
        event.getDispatcher().register(root);
    }
    private static int review(CommandSourceStack source,String hash) {
        var s=active;
        if (s==null) return 0;
        try {
            s.worker.execute(() -> {
                try {
                    if (hash == null) {
                        var names=s.inbox.ready().stream().map(p -> p.getFileName().toString()).toList();
                        s.message(source,names.isEmpty()?"No pending mod uploads.":String.join("\n",names)); return;
                    }
                    Path file=s.inbox.find(hash);
                    String name=file.getFileName().toString().substring(66);
                    if (!UploadInbox.validName(name) || !UploadInbox.hash(file).equals(hash)) throw new IOException("The staged bytes changed.");
                    UploadInbox.verifyJar(file);
                    var inspection=ModInspector.inspect(file);
                    if (!inspection.ok() && !dev.modreloader.catalog.InstallFiles.isLaunchLibrary(file))
                        throw new IOException("The archive has no loadable NeoForge metadata.");
                    if (inspection.clientSideOnly()) throw new IOException("This is a client-only mod. Keep it in the client pack.");
                    if (inspection.mods().stream().anyMatch(m -> ModList.get().isLoaded(m.modId())))
                        throw new IOException("A mod with this ID is already active. Review the version in the pack manager.");
                    boolean approved=s.server.submit(() -> active == s && source.hasPermission(4) &&
                            (!(source.getEntity() instanceof ServerPlayer p) || s.authorized(p) && p.hasPermissions(4))).get(5,TimeUnit.SECONDS);
                    if (!approved) throw new IOException("Administrative permission changed.");
                    Path target=FMLPaths.MODSDIR.get().resolve(name);
                    // Publish complete bytes without replacing another mod; both paths are in the same instance.
                    Files.createLink(target,file);
                    Files.delete(file);
                    s.message(source,"Accepted " + name + " into mods/. Use a planned restart and update the reviewed client pack if required.");
                } catch (Exception e) { s.message(source,"Upload review stopped: " + e.getMessage()); }
            });
            return 1;
        } catch (RejectedExecutionException e) { s.message(source,"The upload inbox is busy."); return 0; }
    }
    private void message(CommandSourceStack source,String text) {
        server.execute(() -> source.sendSuccess(() -> Component.literal(text),false));
    }
}
