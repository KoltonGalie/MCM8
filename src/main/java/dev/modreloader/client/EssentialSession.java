package dev.modreloader.client;

import dev.modreloader.ModReloader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/** Optional Essential integration. A restored host still confirms sharing in Essential's own dialog. */
final class EssentialSession {
    private EssentialSession() {}

    static boolean isHosting() {
        try {
            Class<?> type = Class.forName("gg.essential.util.ServerType");
            Object companion = type.getField("Companion").get(null);
            Object current = companion.getClass().getMethod("current").invoke(companion);
            return current != null && current.getClass().getName().equals("gg.essential.util.ServerType$SPS$Host");
        } catch (ClassNotFoundException absent) {
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            ModReloader.LOGGER.debug("[MCM8] Essential hosting detection unavailable", failure);
            return false;
        }
    }

    static void openHostingDialog(Minecraft minecraft) {
        if (minecraft.getConnection() != null) {
            minecraft.gui.getChat().addMessage(Component.literal(
                    "Confirm hosting in Essential to let your friends rejoin."));
            minecraft.getConnection().sendCommand("esession open");
        }
    }
}
