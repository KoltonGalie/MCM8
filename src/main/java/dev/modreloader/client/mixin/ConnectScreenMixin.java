package dev.modreloader.client.mixin;

import dev.modreloader.client.PackJoin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ConnectScreen.class)
abstract class ConnectScreenMixin {
    @Inject(method = "startConnecting", at = @At("HEAD"), cancellable = true)
    private static void mcm8$preflight(Screen parent, Minecraft minecraft, ServerAddress address,
                                       ServerData data, boolean quickPlay, TransferState transfer, CallbackInfo ci) {
        if (transfer == null && PackJoin.begin(parent, minecraft, address, data, quickPlay)) ci.cancel();
    }
}
