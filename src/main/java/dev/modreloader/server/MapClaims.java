package dev.modreloader.server;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import static dev.modreloader.server.OptionalMapApi.*;

/** All FTB access is on the game thread, with the visibility of an anonymous web visitor. */
final class MapClaims {
    record Claim(int x,int z,String team,int color,boolean forced) {}
    private record Label(String name,int color) {}
    private final MethodHandle api,loaded,manager,pos,get,teamData,team,property,name,rgb,forced;
    private final Object visibility,color;

    MapClaims() throws ReflectiveOperationException {
        String chunks="dev.ftb.mods.ftbchunks.api.", teams="dev.ftb.mods.ftbteams.api.";
        var apiType=type(chunks+"FTBChunksAPI$API");
        var managerType=type(chunks+"ClaimedChunkManager");
        var claim=type(chunks+"ClaimedChunk");
        var teamDataType=type(chunks+"ChunkTeamData");
        var teamType=type(teams+"Team");
        var posType=type("dev.ftb.mods.ftblibrary.math.ChunkDimPos");
        api=factory(type(chunks+"FTBChunksAPI"),"api",apiType);
        loaded=method(apiType,"isManagerLoaded",boolean.class);
        manager=method(apiType,"getManager",managerType);
        pos=constructor(posType,ResourceKey.class,int.class,int.class);
        get=method(managerType,"getChunk",claim,posType);
        teamData=method(claim,"getTeamData",teamDataType);
        team=method(teamDataType,"getTeam",teamType);
        property=method(teamType,"getProperty",Object.class,type(teams+"property.TeamProperty"));
        visibility=type(chunks+"FTBChunksProperties").getField("CLAIM_VISIBILITY").get(null);
        color=type(teams+"property.TeamProperties").getField("COLOR").get(null);
        name=method(teamType,"getName",Component.class);
        rgb=method(type("dev.ftb.mods.ftblibrary.icon.Color4I"),"rgb",int.class);
        forced=method(claim,"isForceLoaded",boolean.class);
    }

    List<Claim> read(ServerLevel level,int cx,int cz) throws Throwable {
        var result=new ArrayList<Claim>();
        Object ftb=api.invoke();
        if (!(boolean)loaded.invoke(ftb)) return result;
        Object claims=manager.invoke(ftb);
        var labels=new IdentityHashMap<Object,Label>();
        for (int z=cz;z<cz+16;z++) for (int x=cx;x<cx+16;x++) {
            Object claim=get.invoke(claims,pos.invoke(level.dimension(),x,z));
            if (claim==null) continue;
            Object owner=team.invoke(teamData.invoke(claim));
            if (!labels.containsKey(owner)) {
                Object mode=property.invoke(owner,visibility);
                Label label=null;
                if (mode instanceof Enum<?> value && value.name().equals("PUBLIC")) {
                    Component title=(Component)name.invoke(owner);
                    label=new Label(title.getString(64), (int)rgb.invoke(property.invoke(owner,color)) & 0xffffff);
                }
                labels.put(owner,label);
            }
            Label label=labels.get(owner);
            if (label!=null) result.add(new Claim(x,z,label.name,label.color,(boolean)forced.invoke(claim)));
        }
        return result;
    }
}
