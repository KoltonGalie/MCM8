package dev.mcm8.drone.mixin;

import dev.mcm8.drone.DronePreview;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
abstract class PilotCaptureMixin {
    @Inject(method="renderLevel",at=@At("RETURN"))
    private void mcm8CaptureWorld(CallbackInfo ci) {
        DronePreview.capturePilotFrame();
    }
}
