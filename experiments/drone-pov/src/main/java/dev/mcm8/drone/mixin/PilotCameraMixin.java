package dev.mcm8.drone.mixin;

import dev.mcm8.drone.DronePreview;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
abstract class PilotCameraMixin {
    @Shadow private boolean detached;
    @Shadow protected abstract void setPosition(double x,double y,double z);
    @Shadow protected abstract void setRotation(float yaw,float pitch,float roll);

    @Inject(method="setup",at=@At("RETURN"))
    private void mcm8SetLens(CallbackInfo ci) {
        var lens=DronePreview.pilotLens();
        if(lens==null || (Object)this!=Minecraft.getInstance().gameRenderer.getMainCamera())return;
        detached=true;
        setPosition(lens.x(),lens.y(),lens.z());
        setRotation(lens.yaw(),lens.pitch(),0);
        DronePreview.appliedLens=lens;
    }
}
