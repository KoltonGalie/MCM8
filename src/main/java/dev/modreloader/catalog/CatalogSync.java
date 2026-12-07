package dev.modreloader.catalog;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Optional, bounded play packets. An offer contains catalog identifiers, never URLs or JAR bytes. */
public final class CatalogSync {
    public record Offer(UUID id, ModCatalog.Provider provider, List<ModCatalog.Pin> files)
            implements CustomPacketPayload {
        public static final Type<Offer> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("modreloader", "catalog_offer"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Offer> CODEC =
                StreamCodec.ofMember(Offer::write, Offer::read);

        public Offer {
            files = List.copyOf(files);
            if (files.isEmpty() || files.size() > 32) throw new IllegalArgumentException("Invalid shared batch size.");
        }

        private static Offer read(RegistryFriendlyByteBuf buffer) {
            UUID id = buffer.readUUID();
            ModCatalog.Provider provider = buffer.readEnum(ModCatalog.Provider.class);
            int count = buffer.readVarInt();
            if (count < 1 || count > 32) throw new DecoderException("Invalid shared batch size.");
            List<ModCatalog.Pin> files = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                files.add(new ModCatalog.Pin(buffer.readUtf(128), buffer.readUtf(128), buffer.readUtf(128)));
            }
            return new Offer(id, provider, files);
        }

        private void write(RegistryFriendlyByteBuf buffer) {
            buffer.writeUUID(id);
            buffer.writeEnum(provider);
            buffer.writeVarInt(files.size());
            for (ModCatalog.Pin file : files) {
                buffer.writeUtf(file.project(), 128);
                buffer.writeUtf(file.version(), 128);
                buffer.writeUtf(file.hash(), 128);
            }
        }

        @Override public Type<Offer> type() { return TYPE; }
    }

    public record Ack(UUID id, boolean staged, boolean canRestart) implements CustomPacketPayload {
        public static final Type<Ack> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("modreloader", "catalog_ack_v2"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Ack> CODEC = StreamCodec.ofMember(
                (ack, buffer) -> {
                    buffer.writeUUID(ack.id());
                    buffer.writeBoolean(ack.staged());
                    buffer.writeBoolean(ack.canRestart());
                }, buffer -> new Ack(buffer.readUUID(), buffer.readBoolean(), buffer.readBoolean()));

        @Override public Type<Ack> type() { return TYPE; }
    }

    public record Commit(UUID id) implements CustomPacketPayload {
        public static final Type<Commit> TYPE = new Type<>(
                ResourceLocation.fromNamespaceAndPath("modreloader", "catalog_commit"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Commit> CODEC = StreamCodec.ofMember(
                (commit, buffer) -> buffer.writeUUID(commit.id()), buffer -> new Commit(buffer.readUUID()));

        @Override public Type<Commit> type() { return TYPE; }
    }

    enum State {
        WAITING("waiting for consent"), UNAVAILABLE("catalog sync unavailable"),
        STAGED("ready to restart"), STAGED_MANUALLY("staged, manual restart"), FAILED("failed or declined");

        final String label;

        State(String label) {
            this.label = label;
        }
    }

    private record Peer(String name, Object connection, State state) {}
    public record PlayerProgress(UUID id, String name, String state, boolean ready, boolean blocked) {}
    private static BiConsumer<Offer, Connection> receiver = (offer, connection) -> {};
    private static BiConsumer<Commit, Connection> commitReceiver = (commit, connection) -> {};
    private static Offer activeOffer;
    private static MinecraftServer activeServer;
    private static boolean committed;
    private static final Map<UUID, Peer> PEERS = new LinkedHashMap<>();

    private CatalogSync() {}

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").optional()
                .playToClient(Offer.TYPE, Offer.CODEC, (offer, context) ->
                        context.enqueueWork(() -> receiver.accept(offer, context.connection())))
                .playToClient(Commit.TYPE, Commit.CODEC, (commit, context) ->
                        context.enqueueWork(() -> commitReceiver.accept(commit, context.connection())))
                .playToServer(Ack.TYPE, Ack.CODEC, (ack, context) ->
                        context.enqueueWork(() -> {
                            if (context.player() instanceof ServerPlayer player) acknowledge(player, ack);
                        }));
    }

    public static void setReceiver(BiConsumer<Offer, Connection> onOffer, BiConsumer<Commit, Connection> onCommit) {
        receiver = onOffer;
        commitReceiver = onCommit;
    }

    public static synchronized void offer(MinecraftServer server, Offer offer, List<ServerPlayer> players) {
        activeOffer = offer;
        activeServer = server;
        committed = false;
        PEERS.clear();
        sendMissingOffers(players);
    }

    private static void sendMissingOffers(List<ServerPlayer> players) {
        for (ServerPlayer player : players) {
            if (player.connection.getConnection().isMemoryConnection()) continue;
            Peer existing = PEERS.get(player.getUUID());
            if (existing != null && existing.connection() == player.connection) continue;
            boolean available = player.connection.hasChannel(Offer.TYPE) && player.connection.hasChannel(Ack.TYPE)
                    && player.connection.hasChannel(Commit.TYPE);
            PEERS.put(player.getUUID(), new Peer(player.getGameProfile().getName(), player.connection,
                    available ? State.WAITING : State.UNAVAILABLE));
            if (available) player.connection.send(activeOffer);
        }
    }

    private static synchronized void acknowledge(ServerPlayer player, Ack ack) {
        if (committed || activeOffer == null || !ack.id().equals(activeOffer.id())
                || player.getServer() != activeServer) return;
        PEERS.computeIfPresent(player.getUUID(), (id, peer) ->
                peer.connection() == player.connection && peer.state() == State.WAITING
                        ? new Peer(peer.name(), peer.connection(),
                                !ack.staged() ? State.FAILED : ack.canRestart() ? State.STAGED : State.STAGED_MANUALLY)
                        : peer);
    }

    public static synchronized List<String> status(MinecraftServer server) {
        return playerProgress(server).stream().map(peer -> peer.name() + " — " + peer.state()).toList();
    }

    public static synchronized List<PlayerProgress> playerProgress(MinecraftServer server) {
        if (server == null || server != activeServer) return List.of();
        return PEERS.entrySet().stream().map(entry -> {
            Peer peer = entry.getValue();
            State state = peer.state();
            return new PlayerProgress(entry.getKey(), peer.name(), state.label,
                    state == State.STAGED || state == State.STAGED_MANUALLY,
                    state == State.UNAVAILABLE || state == State.FAILED);
        }).toList();
    }

    public static synchronized void clear(MinecraftServer server) {
        if (server != activeServer) return;
        activeOffer = null;
        activeServer = null;
        PEERS.clear();
        committed = false;
    }

    public static synchronized boolean readyToRestart(MinecraftServer server, List<ServerPlayer> players) {
        if (server == null || server != activeServer) return false;
        return players.stream().filter(player -> !player.connection.getConnection().isMemoryConnection())
                .allMatch(player -> {
                    Peer peer = PEERS.get(player.getUUID());
                    return peer != null && peer.connection() == player.connection
                            && (peer.state() == State.STAGED || peer.state() == State.STAGED_MANUALLY);
                });
    }

    public static synchronized boolean advance(MinecraftServer server, List<ServerPlayer> players) {
        if (server == null || server != activeServer || committed) return false;
        sendMissingOffers(players);
        if (!mayCommit(PEERS.values().stream().map(Peer::state).toList())) return false;
        return commitStaged(server, players);
    }

    public static synchronized boolean commitStaged(MinecraftServer server, List<ServerPlayer> players) {
        if (committed || !readyToRestart(server, players)) return false;
        committed = true;
        for (ServerPlayer player : players) {
            Peer peer = PEERS.get(player.getUUID());
            if (peer != null && peer.state() == State.STAGED && peer.connection() == player.connection) {
                player.connection.send(new Commit(activeOffer.id()));
            }
        }
        return true;
    }

    static boolean mayCommit(List<State> states) {
        return states.stream().allMatch(state -> state == State.STAGED);
    }
}
