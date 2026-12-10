package dev.modreloader.server;

import java.lang.invoke.MethodHandle;
import java.util.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import static dev.modreloader.server.OptionalMapApi.*;

/** OPAC has no anonymous web visibility setting, so publish only explicitly approved owners. */
final class MapOpacClaims {
    private final MethodHandle api, manager, lookup, owner, name, color, force;
    private final Set<UUID> publicOwners;

    MapOpacClaims(Set<UUID> publicOwners, boolean publishServer) throws ReflectiveOperationException {
        String base="xaero.pac.common.";
        var serverApi=type(base+"server.api.OpenPACServerAPI");
        var claims=type(base+"server.claims.api.IServerClaimsManagerAPI");
        var claim=type(base+"claims.player.api.IPlayerChunkClaimAPI");
        api=factory(serverApi,"get",serverApi,MinecraftServer.class);
        manager=method(serverApi,"getServerClaimsManager",claims);
        lookup=method(claims,"get",claim,ResourceLocation.class,int.class,int.class);
        owner=method(claim,"getPlayerId",UUID.class);
        name=method(claims,"getFullName",Component.class,claim,ResourceLocation.class,boolean.class);
        color=method(claims,"getColor",int.class,claim,ResourceLocation.class);
        force=method(claim,"isForceloadable",boolean.class);
        var allowed=new HashSet<>(publicOwners);
        if (publishServer) allowed.add((UUID)type(base+"claims.api.SpecialClaimOwners").getField("SERVER").get(null));
        this.publicOwners=Set.copyOf(allowed);
    }

    void read(ServerLevel level,int cx,int cz,Map<Long,MapClaims.Claim> result) throws Throwable {
        if (publicOwners.isEmpty()) return;
        Object access=api.invoke(level.getServer());
        if (access==null) return;
        Object claims=manager.invoke(access);
        var dimension=level.dimension().location();
        for (int z=cz;z<cz+16;z++) for (int x=cx;x<cx+16;x++) {
            Object claim=lookup.invoke(claims,dimension,x,z);
            if (claim==null || !publicOwners.contains((UUID)owner.invoke(claim))) continue;
            var label=(Component)name.invoke(claims,claim,dimension,false);
            result.put(net.minecraft.world.level.ChunkPos.asLong(x,z),new MapClaims.Claim(
                    x,z,label.getString(64),(int)color.invoke(claims,claim,dimension)&0xffffff,(boolean)force.invoke(claim)));
        }
    }
}
