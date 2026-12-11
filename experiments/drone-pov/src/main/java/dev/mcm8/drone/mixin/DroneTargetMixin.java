package dev.mcm8.drone.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.Minecraft;
import dev.mcm8.drone.CameraPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
abstract class DroneTargetMixin {
    @Inject(method="getMainRenderTarget",at=@At("HEAD"),cancellable=true)
    private void droneTarget(CallbackInfoReturnable<RenderTarget> result) {
        var target=CameraPass.output();
        if(target!=null) result.setReturnValue(target);
    }
}
