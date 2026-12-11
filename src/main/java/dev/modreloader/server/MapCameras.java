package dev.modreloader.server;

import java.util.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/** Short-lived, viewer-only display packets. No entities are added to a level. */
final class MapCameras {
    record View(ResourceKey<Level> dimension, int x, int z, int bearing, int pitch, Vec3 lens, long seen) {}
    private volatile View flight;
    private final SavedCameraChunks saved = new SavedCameraChunks();
    synchronized void requestFlight(String header, long now) {
        heartbeat(header, now);
        if (header == null || header.length() > 180) return;
        try {
            View v = views.get(UUID.fromString(header.split(",", 2)[0]));
            if (v != null && v.lens() != null && now - v.seen() < 2 * SECOND) flight = v;
        } catch (IllegalArgumentException ignored) {}
    }

    private void moveRenderer(MinecraftServer server, long now) {
        View v = flight;
        if (v == null || now - v.seen() > 3 * SECOND || CameraRoster.ID == null) return;
        var player = server.getPlayerList().getPlayer(CameraRoster.ID);
        var level = server.getLevel(v.dimension());
        if (player == null || !player.isSpectator() || level == null
            || level.getGameRules().getBoolean(net.minecraft.world.level.GameRules.RULE_SPECTATORSGENERATECHUNKS)) return;
        var lens = v.lens();
        var target = net.minecraft.core.BlockPos.containing(lens);
        if (!level.getWorldBorder().isWithinBounds(target) || Math.abs(lens.y)>2048) return;
        var lensChunk = new net.minecraft.world.level.ChunkPos(target);
        var aimChunk = new net.minecraft.world.level.ChunkPos(v.x() >> 4, v.z() >> 4);
        saved.request(level, lensChunk, now);
        if (!aimChunk.equals(lensChunk)) saved.request(level, aimChunk, now);
        if (level.getChunkSource().getChunkNow(target.getX() >> 4, target.getZ() >> 4) == null
            || level.getChunkSource().getChunkNow(v.x() >> 4,v.z() >> 4) == null) return;
        if (player.serverLevel() != level || player.distanceToSqr(lens) > 1)
            player.teleportTo(level,lens.x,lens.y,lens.z,135-v.bearing(),v.pitch());
    }

    private final Map<UUID,View> views = new HashMap<>();
    private final Map<UUID,Drone> drones = new HashMap<>();
    private static final long SECOND = 1_000_000_000L;

    synchronized void heartbeat(String header, long now) {
        if (header == null || header.length() > 180) return;
        var fields = header.split(",", -1);
        if (fields.length != 6 && fields.length != 9) return;
        try {
            var id = UUID.fromString(fields[0]);
            var key = ResourceLocation.tryParse(fields[1]);
            int x = Integer.parseInt(fields[2]), z = Integer.parseInt(fields[3]);
            int bearing = Integer.parseInt(fields[4]), pitch = Integer.parseInt(fields[5]);
            if (key == null || Math.abs((long)x)>29999984 || Math.abs((long)z)>29999984
                    || bearing<0 || bearing>360 || pitch<0 || pitch>90) return;
            Vec3 lens=null;
            if (fields.length==9) {
                lens=new Vec3(Double.parseDouble(fields[6]), Double.parseDouble(fields[7]), Double.parseDouble(fields[8]));
                if (!Double.isFinite(lens.x) || !Double.isFinite(lens.y) || !Double.isFinite(lens.z)
                        || Math.abs(lens.x)>29999984 || Math.abs(lens.z)>29999984 || Math.abs(lens.y)>8192) return;
            }
            var previous=views.get(id);
            if (previous==null && views.size()>=8 || previous!=null && now-previous.seen()<SECOND) return;
            views.put(id,new View(ResourceKey.create(Registries.DIMENSION,key),x,z,bearing,pitch,lens,now));
        } catch (IllegalArgumentException ignored) { }
    }

    synchronized Map<UUID,View> current(long now) {
        views.values().removeIf(view -> now-view.seen()>6*SECOND);
        return Map.copyOf(views);
    }

    record Part(String block,double x,double y,double z,double w,double h,double d) {}
    private static final List<Part> SHAPE = List.of(
        new Part("polished_deepslate",-.28,0,-.23,.56,.21,.46),
        new Part("sea_lantern",-.18,-.13,-.18,.36,.16,.36),
        new Part("iron_block",-.55,.08,-.05,1.1,.08,.1),
        new Part("iron_block",-.05,.08,-.55,.1,.08,1.1),
        new Part("blackstone",-.68,.19,-.25,.24,.035,.50),
        new Part("blackstone",.44,.19,-.25,.24,.035,.50),
        new Part("blackstone",-.25,.19,-.68,.50,.035,.24),
        new Part("blackstone",-.25,.19,.44,.50,.035,.24));

    private static final class Drone {
        final net.minecraft.server.level.ServerLevel level;
        final List<Display.BlockDisplay> parts = new ArrayList<>();
        final Set<ServerPlayer> audience = new HashSet<>();
        Vec3 location;
        Drone(net.minecraft.server.level.ServerLevel level) {
            this.level=level;
            for (var p:SHAPE) {
                var entity=new Display.BlockDisplay(EntityType.BLOCK_DISPLAY,level);
                String lamp=p.block().equals("sea_lantern")?"Glowing:1b,glow_color_override:8382207,brightness:{block:15,sky:15},":"";
                String tag="{"+lamp+"block_state:{Name:'minecraft:"+p.block()+"'},teleport_duration:8,transformation:{translation:[0f,0f,0f],scale:["
                    +p.w()+"f,"+p.h()+"f,"+p.d()+"f],left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f]}}";
                try { entity.load(TagParser.parseTag(tag)); }
                catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) { throw new IllegalStateException(e); }
                parts.add(entity);
            }
        }
        void remove(ServerPlayer p) {
            p.connection.send(new ClientboundRemoveEntitiesPacket(parts.stream().mapToInt(Display::getId).toArray()));
        }
        void clear() { audience.forEach(this::remove); audience.clear(); }
        void update(Vec3 next,Set<ServerPlayer> nearby) {
            audience.removeIf(p->{if(nearby.contains(p)) return false; remove(p); return true;});
            boolean moved=!next.equals(location);
            for(int i=0;i<parts.size();i++) {
                var e=parts.get(i); var part=SHAPE.get(i);
                e.setPos(next.x+part.x(),next.y+part.y(),next.z+part.z());
                for(var p:nearby) {
                    if(!audience.contains(p)) {
                        p.connection.send(new ClientboundAddEntityPacket(e.getId(),e.getUUID(),e.getX(),e.getY(),e.getZ(),
                            0,0,EntityType.BLOCK_DISPLAY,0,Vec3.ZERO,0));
                        var values=e.getEntityData().getNonDefaultValues();
                        if(values!=null) p.connection.send(new ClientboundSetEntityDataPacket(e.getId(),values));
                    } else if(moved) p.connection.send(new ClientboundTeleportEntityPacket(e));
                }
            }
            audience.addAll(nearby); location=next;
        }
    }

    // Keep one encounter per player even when several map viewers share a sightline.
    private final Map<UUID, Long> lastVisible = new HashMap<>();

    private final Map<UUID, Long> lastNotice = new HashMap<>();

    private static boolean canSeePlayer(View view, Vec3 lens, ServerPlayer player) {
        if (player.isSpectator()) return false;
        Vec3 eye = player.getEyePosition();
        Vec3 delta = eye.subtract(lens);
        if (delta.lengthSqr() > 64 * 64) return false;
        double angle = Math.toRadians(45 + view.bearing());
        double tilt = Math.toRadians(view.pitch());
        Vec3 forward = new Vec3(-Math.sin(angle)*Math.cos(tilt), -Math.sin(tilt), -Math.cos(angle)*Math.cos(tilt));
        if (forward.dot(delta.normalize()) < Math.cos(Math.toRadians(35))) return false;
        var level = player.serverLevel();
        var start = net.minecraft.core.BlockPos.containing(lens);
        var end = net.minecraft.core.BlockPos.containing(eye);
        if (!level.hasChunksAt(net.minecraft.core.BlockPos.min(start, end), net.minecraft.core.BlockPos.max(start, end))) {
            return false;
        }
        var ray = new net.minecraft.world.level.ClipContext(lens, eye,
            net.minecraft.world.level.ClipContext.Block.VISUAL,
            net.minecraft.world.level.ClipContext.Fluid.NONE, player);
        return level.clip(ray).getType() == net.minecraft.world.phys.HitResult.Type.MISS;
    }

    void tick(MinecraftServer server) {
        long now = System.nanoTime();
        lastVisible.values().removeIf(last -> now - last >= 30 * SECOND);
        moveRenderer(server, now);
        lastNotice.values().removeIf(last -> now - last >= 300 * SECOND);
        var active=current(now);
        var rendered=new HashSet<UUID>();
        for(var entry:active.entrySet()) {
            var v=entry.getValue();
            var level=server.getLevel(v.dimension());
            if(level==null || level.getChunkSource().getChunkNow(v.x()>>4,v.z()>>4)==null) continue;
            double angle=Math.toRadians(45+v.bearing()), tilt=Math.toRadians(v.pitch());
            int x=v.x()+(int)Math.round(5*Math.sin(angle)*Math.cos(tilt));
            int z=v.z()+(int)Math.round(5*Math.cos(angle)*Math.cos(tilt));
            var chunk=level.getChunkSource().getChunkNow(x>>4,z>>4);
            if(chunk==null && v.lens()==null) continue;
            double y=chunk==null?0:chunk.getHeight(Heightmap.Types.MOTION_BLOCKING,x&15,z&15)+3+4*Math.sin(tilt);
            var pos=v.lens()!=null?v.lens():new Vec3(x+.5,y,z+.5);
            if(level.getChunkSource().getChunkNow(net.minecraft.util.Mth.floor(pos.x)>>4,net.minecraft.util.Mth.floor(pos.z)>>4)==null) continue;
            var nearby=new HashSet<ServerPlayer>();
            for(var player:level.players()) if(player.distanceToSqr(pos)<64*64) nearby.add(player);
            if(nearby.isEmpty()) continue;
            for (var player : nearby) {
                if (canSeePlayer(v, pos, player) && lastVisible.put(player.getUUID(), now) == null
                    && lastNotice.putIfAbsent(player.getUUID(), now) == null) {
                    player.sendSystemMessage(net.minecraft.network.chat.Component.literal("You feel a presence...")
                        .withStyle(net.minecraft.ChatFormatting.GRAY, net.minecraft.ChatFormatting.ITALIC));
                }
            }
            var drone=drones.get(entry.getKey());
            if(drone==null || drone.level!=level) {
                if(drone!=null) drone.clear();
                drone=new Drone(level); drones.put(entry.getKey(),drone);
            }
            drone.update(pos,nearby); rendered.add(entry.getKey());
        }
        drones.entrySet().removeIf(e->{if(rendered.contains(e.getKey())) return false; e.getValue().clear(); return true;});
    }
}
