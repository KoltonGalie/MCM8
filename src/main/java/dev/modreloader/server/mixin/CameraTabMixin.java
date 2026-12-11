package dev.modreloader.server.mixin;

import java.util.UUID;
import dev.modreloader.server.CameraRoster;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ClientboundPlayerInfoUpdatePacket.Entry.class)
abstract class CameraTabMixin {
    @Shadow public abstract UUID profileId();
    @Inject(method="listed", at=@At("HEAD"), cancellable=true)
    private void hideCamera(CallbackInfoReturnable<Boolean> result) {
        if (profileId().equals(CameraRoster.ID)) result.setReturnValue(false);
    }
}
