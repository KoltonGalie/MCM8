package dev.modreloader.catalog;

import java.util.UUID;
import java.util.function.BiConsumer;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import dev.modreloader.server.ServerUploads;

/** Optional play channel. A client waits for the server's next offset before sending each block. */
public final class ModUpload {
    public static final int BLOCK = 24 * 1024;
    public static final int MAX = 128 * 1024 * 1024;
    private static BiConsumer<Reply, Connection> receiver = (reply, connection) -> {};
    private ModUpload() {}

    public record Begin(UUID id, String name, int size, String hash) implements CustomPacketPayload {
        public static final Type<Begin> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("modreloader","upload_begin"));
        static final StreamCodec<RegistryFriendlyByteBuf, Begin> CODEC = StreamCodec.ofMember(
                (p,b) -> { b.writeUUID(p.id); b.writeUtf(p.name,180); b.writeVarInt(p.size); b.writeUtf(p.hash,64); },
                b -> new Begin(b.readUUID(), b.readUtf(180), b.readVarInt(), b.readUtf(64)));
        @Override public Type<Begin> type() { return TYPE; }
    }
    public record Block(UUID id, int offset, byte[] bytes) implements CustomPacketPayload {
        public static final Type<Block> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("modreloader","upload_block"));
        static final StreamCodec<RegistryFriendlyByteBuf, Block> CODEC = StreamCodec.ofMember(
                (p,b) -> { b.writeUUID(p.id); b.writeVarInt(p.offset); b.writeByteArray(p.bytes); },
                b -> new Block(b.readUUID(), b.readVarInt(), b.readByteArray(BLOCK)));
        @Override public Type<Block> type() { return TYPE; }
    }
    public record Reply(UUID id, int next, String message) implements CustomPacketPayload {
        public static final Type<Reply> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("modreloader","upload_reply"));
        static final StreamCodec<RegistryFriendlyByteBuf, Reply> CODEC = StreamCodec.ofMember(
                (p,b) -> { b.writeUUID(p.id); b.writeVarInt(p.next); b.writeUtf(p.message,384); },
                b -> new Reply(b.readUUID(), b.readVarInt(), b.readUtf(384)));
        @Override public Type<Reply> type() { return TYPE; }
    }
    public static void setReceiver(BiConsumer<Reply, Connection> listener) { receiver = listener; }

    public static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").optional()
                .playToServer(Begin.TYPE, Begin.CODEC, (p,c) -> {
                    if (c.player() instanceof ServerPlayer player) ServerUploads.begin(player,p);
                })
                .playToServer(Block.TYPE, Block.CODEC, (p,c) -> {
                    if (c.player() instanceof ServerPlayer player) ServerUploads.block(player,p);
                })
                .playToClient(Reply.TYPE, Reply.CODEC, (p,c) -> receiver.accept(p,c.connection()));
    }
}
