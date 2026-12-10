package dev.modreloader.server;

import java.lang.invoke.MethodHandle;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import static dev.modreloader.server.OptionalMapApi.*;

final class MapCraft {
    record Cell(int x,int y,int z,int rgb,String state) {}
    record Craft(String name,Vec3 center,List<Vec3> basis,List<Cell> cells) {}
    @FunctionalInterface interface Transform { Vec3 apply(Vec3 point) throws Throwable; }
    private static String stateKey(BlockState state) {
        String id=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if (state.getValues().isEmpty()) return id;
        var properties=new TreeMap<String,String>();
        state.getValues().forEach((p,v)->properties.put(p.getName(),valueName(p,v)));
        return id+"["+String.join(",",properties.entrySet().stream().map(e->e.getKey()+"="+e.getValue()).toList())+"]";
    }
    @SuppressWarnings({"rawtypes","unchecked"})
    private static String valueName(net.minecraft.world.level.block.state.properties.Property property,Comparable value) {
        return property.getName(value);
    }
    static final class Surface {
        private final List<Cell> cells=new ArrayList<>();
        private final Map<BlockState,String> stateKeys=new IdentityHashMap<>();
        private BlockPos origin;
        void add(ServerLevel level,BlockPos p,BlockState s) {
            if (s.isAir()) return;
            if (origin==null) origin=p.immutable();
            int rgb;
            try { rgb=s.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,BlockPos.ZERO).col; }
            catch(RuntimeException dynamicColor) { rgb=0; }
            cells.add(new Cell(p.getX()-origin.getX(),p.getY()-origin.getY(),p.getZ()-origin.getZ(),
                    rgb==0 ? 0x8a9994 : rgb,stateKeys.computeIfAbsent(s,MapCraft::stateKey)));
        }
        Craft finish(String name,Vec3 center,Transform transform) throws Throwable {
            if(name==null || name.isBlank()) name="Moving structure";
            if(name.length()>64) name=name.substring(0,64);
            if(origin==null) return new Craft(name,center,List.of(),List.of());
            Vec3 p=Vec3.atLowerCornerOf(origin), o=transform.apply(p);
            var basis=List.of(o,transform.apply(p.add(1,0,0)).subtract(o),
                    transform.apply(p.add(0,1,0)).subtract(o),transform.apply(p.add(0,0,1)).subtract(o));
            return new Craft(name,center,basis,cells);
        }
    }

    static final class AeroClaims {
        private final MethodHandle shipId, find, owner, active, forced;
        private final Set<UUID> publicOwners;
        private boolean failed;

        AeroClaims(Set<UUID> publicOwners) throws ReflectiveOperationException {
            this.publicOwners=publicOwners;
            String base="com.mapter.aeroclaims.";
            var claim=type(base+"claim.Claim");
            shipId=factory(type(base+"sublevel.SableShipUtils"),"getShipId",String.class,
                    type("dev.ryanhcode.sable.companion.SubLevelAccess"));
            find=factory(type(base+"claim.ClaimManager"),"getClaimByShipId",claim,ServerLevel.class,String.class);
            owner=method(claim,"getOwner",UUID.class);
            active=method(claim,"isActive",boolean.class);
            forced=method(claim,"isForceloadTicketHeld",boolean.class);
        }

        String label(ServerLevel level,Object sub,String name) {
            if (failed) return name;
            try {
                String id=(String)shipId.invoke(sub);
                if (id==null || id.isBlank()) return name;
                Object claim=find.invoke(level,id);
                if (claim==null || !(boolean)active.invoke(claim) || !publicOwners.contains((UUID)owner.invoke(claim))) return name;
                var title=name==null || name.isBlank()?"Moving structure":name;
                return title.substring(0,Math.min(title.length(),39))+
                        ((boolean)forced.invoke(claim)?" [Claimed, force-loaded]":" [Claimed]");
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError fatal) throw fatal;
                if (e instanceof ThreadDeath death) throw death;
                dev.modreloader.ModReloader.LOGGER.warn("MCM8 AeroClaims map labels unavailable",e);
                failed=true;
                return name;
            }
        }
    }

    static final class Sable {
        private final MethodHandle container,box,query,bounds,centerX,centerY,centerZ,maxX,maxY,maxZ,
                pose,transform,plot,holders,chunk,name;
        Sable() throws ReflectiveOperationException {
            String api="dev.ryanhcode.sable.",math=api+"companion.math.";
            var c=type(api+"api.sublevel.SubLevelContainer");
            var sub=type(api+"sublevel.SubLevel");
            var b=type(math+"BoundingBox3dc");
            var po=type(math+"Pose3dc");
            var pl=type(api+"sublevel.plot.LevelPlot");
            container=factory(c,"getContainer",type(api+"api.sublevel.ServerSubLevelContainer"),ServerLevel.class);
            box=constructor(type(math+"BoundingBox3d"),AABB.class);
            query=method(c,"queryIntersecting",Iterable.class,b);
            bounds=method(sub,"boundingBox",b);
            centerX=method(b,"minX",double.class); centerY=method(b,"minY",double.class); centerZ=method(b,"minZ",double.class);
            maxX=method(b,"maxX",double.class); maxY=method(b,"maxY",double.class); maxZ=method(b,"maxZ",double.class);
            pose=method(sub,"logicalPose",type(math+"Pose3d"));
            transform=method(po,"transformPosition",Vec3.class,Vec3.class);
            plot=method(sub,"getPlot",pl);
            holders=method(pl,"getLoadedChunks",Collection.class);
            chunk=method(type(api+"sublevel.plot.PlotChunkHolder"),"getChunk",LevelChunk.class);
            name=method(sub,"getName",String.class);
        }
        List<Craft> read(ServerLevel level,AABB area,AeroClaims claims) throws Throwable {
            var result=new ArrayList<Craft>();
            Object c=container.invoke(level);
            if(c==null) return result;
            int samples=0;
            for(Object sub:(Iterable<?>)query.invoke(c,box.invoke(area))) {
                Object b=bounds.invoke(sub);
                Vec3 center=new Vec3(((double)centerX.invoke(b)+(double)maxX.invoke(b))/2,
                        ((double)centerY.invoke(b)+(double)maxY.invoke(b))/2,((double)centerZ.invoke(b)+(double)maxZ.invoke(b))/2);
                if(!area.contains(center)) continue;
                Object logical=pose.invoke(sub);
                var mesh=new Surface();
                var loaded=(Collection<?>)holders.invoke(plot.invoke(sub));
                if(loaded.size()<=8 && samples+loaded.size()*256<=4096) for(Object holder:loaded) {
                    var column=(LevelChunk)chunk.invoke(holder);
                    samples+=256;
                    for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
                        int y=column.getHeight(Heightmap.Types.WORLD_SURFACE,x,z);
                        if(y<level.getMinBuildHeight()) continue;
                        var p=new BlockPos(column.getPos().getMinBlockX()+x,y,column.getPos().getMinBlockZ()+z);
                        mesh.add(level,p,column.getBlockState(p));
                    }
                }
                String title=(String)name.invoke(sub);
                if (claims!=null) title=claims.label(level,sub,title);
                result.add(mesh.finish(title,center,v->(Vec3)transform.invoke(logical,v)));
                if(result.size()==32) break;
            }
            return result;
        }
    }

    static final class Create {
        final Class<?> entity=type("com.simibubi.create.content.contraptions.AbstractContraptionEntity");
        private final Class<?> contraption=type("com.simibubi.create.content.contraptions.Contraption");
        private final MethodHandle get=method(entity,"getContraption",contraption);
        private final MethodHandle blocks=method(contraption,"getBlocks",Map.class);
        private final MethodHandle transform=method(entity,"toGlobalVector",Vec3.class,Vec3.class,float.class);
        Create() throws ReflectiveOperationException {}
        Craft read(ServerLevel level,Entity e,boolean detail) throws Throwable {
            var mesh=new Surface();
            Object c=get.invoke(e);
            if(c!=null && detail) {
                var all=(Map<?,?>)blocks.invoke(c);
                if(all.size()<=2048) {
                    var tops=new HashMap<Long,StructureBlockInfo>();
                    for(Object obj:all.values()) {
                        var block=(StructureBlockInfo)obj;
                        if(block.state().isAir()) continue;
                        long column=net.minecraft.world.level.ChunkPos.asLong(block.pos().getX(),block.pos().getZ());
                        var old=tops.get(column);
                        if(old==null || old.pos().getY()<block.pos().getY()) tops.put(column,block);
                    }
                    for(var block:tops.values()) mesh.add(level,block.pos(),block.state());
                }
            }
            return mesh.finish(e.getType().getDescription().getString(),e.position(),v->(Vec3)transform.invoke(e,v,1f));
        }
    }
}
