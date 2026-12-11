package dev.modreloader.server.mixin;

import java.util.List;
import dev.modreloader.server.CameraRoster;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(MinecraftServer.class)
abstract class CameraStatusMixin {
    @Redirect(method="buildPlayerStatus", at=@At(value="INVOKE", target="Lnet/minecraft/server/players/PlayerList;getPlayers()Ljava/util/List;"))
    private List<ServerPlayer> publicStatus(PlayerList roster) { return CameraRoster.listed(roster.getPlayers()); }
}
