package dev.modreloader.server.mixin;

import dev.modreloader.server.ServerBootstrap;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SignBlockEntity.class)
abstract class SignBlockEntityMixin {
    @Inject(method = "markUpdated", at = @At("RETURN"), require = 1)
    private void mcm8QueueSavedSign(CallbackInfo ci) {
        ServerBootstrap.signUpdated((SignBlockEntity) (Object) this);
    }
}
