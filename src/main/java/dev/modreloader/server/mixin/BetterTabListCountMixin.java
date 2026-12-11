package dev.modreloader.server.mixin;

import dev.modreloader.server.CameraRoster;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "com.sennecools.tablist.TabListVariables", remap = false)
abstract class BetterTabListCountMixin {
    @Inject(method = "getPlayerCount(Lnet/minecraft/server/MinecraftServer;)I",
            at = @At("RETURN"), cancellable = true, require = 0)
    private static void mcm8$countListedPlayers(MinecraftServer server, CallbackInfoReturnable<Integer> result) {
        if (CameraRoster.ID != null && server.getPlayerList().getPlayer(CameraRoster.ID) != null) {
            result.setReturnValue(result.getReturnValueI() - 1);
        }
    }
}
