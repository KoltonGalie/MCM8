package dev.modreloader.server;

import dev.modreloader.ModReloader;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModList;

/** Bounded live-only samples of one 16x16 chunk area; web threads never access game objects. */
final class MapLayers {
    record Marker(String type,String label,double x,double y,double z,int color) {}
    record Tile(List<MapClaims.Claim> claims,List<Marker> mobs,List<MapCraft.Craft> craft) {
        static final Tile EMPTY=new Tile(List.of(),List.of(),List.of());
    }
    record Request(ResourceKey<Level> dimension,int x,int z,int mask,CompletableFuture<Tile> result) {}
    private final ArrayBlockingQueue<Request> pending=new ArrayBlockingQueue<>(4);
    private final boolean mobs;
    private volatile MapClaims claims;
    private volatile MapOpacClaims opac;
    private volatile MapCraft.AeroClaims aero;
    private volatile MapCraft.Sable sable;
    private volatile MapCraft.Create create;

    MapLayers(Properties options) {
        mobs=enabled(options,"mobs");
        if(enabled(options,"claims") && installed("ftbchunks")) {
            try { claims=new MapClaims(); } catch(ReflectiveOperationException | LinkageError e){ failed("FTB Chunks",e); }
        }
        var owners=new HashSet<UUID>();
        if (enabled(options,"claims")) {
            for (String entry:options.getProperty("map.layers.opac-public-owners","").split(",")) {
                if (entry.isBlank()) continue;
                try {owners.add(UUID.fromString(entry.strip()));}
                catch(IllegalArgumentException e){ModReloader.LOGGER.warn("Ignoring invalid map claim owner UUID");}
            }
            if (installed("openpartiesandclaims")) {
                try {opac=new MapOpacClaims(owners,enabled(options,"opac-public-server-claims"));}
                catch(ReflectiveOperationException | LinkageError e){failed("Open Parties and Claims",e);}
            }
            if (enabled(options,"craft") && installed("sable") && installed("aeroclaims") && !owners.isEmpty()) {
                try {aero=new MapCraft.AeroClaims(Set.copyOf(owners));}
                catch(ReflectiveOperationException | LinkageError e){failed("AeroClaims",e);}
            }
        }
        if(enabled(options,"craft")) {
            if(installed("sable")) try { sable=new MapCraft.Sable(); } catch(ReflectiveOperationException | LinkageError e){ failed("Sable",e); }
            if(installed("create")) try { create=new MapCraft.Create(); } catch(ReflectiveOperationException | LinkageError e){ failed("Create",e); }
        }
    }
    private static boolean enabled(Properties options,String key) {
        return Boolean.parseBoolean(options.getProperty("map.layers."+key,"false"));
    }
    private static boolean installed(String id) {return ModList.get().isLoaded(id);}
    private static void failed(String provider,Throwable error) {
        ModReloader.LOGGER.warn("MCM8 map layer unavailable for {}",provider,error);
    }
    Map<String,Boolean> capabilities() {return Map.of("claims",claims!=null||opac!=null||aero!=null,"mobs",mobs,"craft",sable!=null||create!=null);}
    Tile request(ResourceKey<Level> dimension,int x,int z,int mask) throws java.io.IOException {
        if (Math.abs((long)x)>117188 || Math.abs((long)z)>117188 || mask<1 || mask>7)
            throw new IllegalArgumentException("Invalid overlay tile");
        int enabledMask=(claims!=null||opac!=null||aero!=null?1:0)|(mobs?2:0)|(sable!=null||create!=null?4:0);
        if ((mask&enabledMask)==0) return Tile.EMPTY;
        var result=new CompletableFuture<Tile>();
        var request=new Request(dimension,x,z,mask&enabledMask,result);
        if(!pending.offer(request)) throw new java.io.IOException("Map layers are busy");
        try { return result.get(1500,TimeUnit.MILLISECONDS); }
        catch(InterruptedException e){Thread.currentThread().interrupt();throw new java.io.IOException(e);}
        catch(ExecutionException | TimeoutException e){throw new java.io.IOException(e);}
        finally {pending.remove(request);}
    }
    void tick(MinecraftServer server) {
        Request r=pending.poll();
        if(r==null) return;
        try {r.result.complete(sample(server,r));} catch(Exception e){r.result.completeExceptionally(e);}
    }
    private Tile sample(MinecraftServer server,Request r) {
        var level=server.getLevel(r.dimension);
        if(level==null)return Tile.EMPTY;
        int cx=r.x*16,cz=r.z*16;
        var area=new AABB(cx*16,level.getMinBuildHeight(),cz*16,(cx+16)*16,level.getMaxBuildHeight(),(cz+16)*16);
        var land=new LinkedHashMap<Long,MapClaims.Claim>();
        if ((r.mask&1)!=0) {
            if (claims!=null) try {
                for (var claim:claims.read(level,cx,cz))
                    land.put(net.minecraft.world.level.ChunkPos.asLong(claim.x(),claim.z()),claim);
            } catch(Throwable e){rethrowFatal(e);claims=null;failed("FTB Chunks",e);}
            if (opac!=null) try {opac.read(level,cx,cz,land);}
            catch(Throwable e){rethrowFatal(e);opac=null;failed("Open Parties and Claims",e);}
        }
        var liveMobs=new ArrayList<Marker>();
        var craft=new ArrayList<MapCraft.Craft>();
        boolean wantCraft=(r.mask&4)!=0;
        if(wantCraft && sable!=null) try {craft.addAll(sable.read(level,area,(r.mask&1)!=0?aero:null));}
        catch(Throwable e){rethrowFatal(e);sable=null;failed("Sable",e);}
        if((r.mask&2)!=0 || (wantCraft && create!=null)) {
            var found=new ArrayList<Entity>();
            level.getEntities(EntityTypeTest.forClass(Entity.class),area,e->!e.isInvisible() && e.isAlive()
                    && area.contains(e.position()) && (((r.mask&2)!=0 && e instanceof Mob)
                    || (wantCraft && create!=null && create.entity.isInstance(e))),found,160);
            int detailed=0;
            for(var e:found) {
                if(e instanceof Mob) {
                    var type=e.getType();
                    liveMobs.add(new Marker(BuiltInRegistries.ENTITY_TYPE.getKey(type).toString(),
                            type.getDescription().getString(64),e.getX(),e.getY(),e.getZ(),type.getCategory().isFriendly()?0xa8db91:0xff9a83));
                } else if(create!=null && craft.size()<32) try {craft.add(create.read(level,e,detailed++<2));}
                catch(Throwable ex){rethrowFatal(ex);create=null;failed("Create",ex);}
            }
        }
        return new Tile(List.copyOf(land.values()),liveMobs,craft);
    }
    private static void rethrowFatal(Throwable t) {
        if(t instanceof VirtualMachineError e)throw e;
        if(t instanceof ThreadDeath e)throw e;
    }
}
