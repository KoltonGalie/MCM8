package dev.modreloader.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.modreloader.ModReloader;
import dev.modreloader.command.ReloaderCommands;
import dev.modreloader.hotadd.LiveSwitch;
import dev.modreloader.ui.ModReloaderScreen;
import dev.modreloader.watch.ModsFolderWatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.fml.ModList;

import java.util.List;

/**
 * Client-only command node. Kept out of {@code ReloaderCommands} so the shared
 * command tree stays free of client types (the dependency is client → command,
 * never the other way round).
 */
public final class ClientCommands {
    private ClientCommands() {
    }

    /**
     * Registers the shared tree with the client's {@code gui} node on top, and
     * remembers the dispatcher for the dev harness.
     */
    public static void register(RegisterClientCommandsEvent event) {
        ReloaderCommands.remember(event.getDispatcher());
        var root = withGui(ReloaderCommands.tree()).then(switchCommand());
        root.then(Commands.literal("menu").executes(context -> {
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.setScreen(new CatalogScreen(minecraft.screen));
            return 1;
        }));
        CatalogCommands.attach(root);
        root.then(Commands.literal("updates").then(Commands.literal("manual").executes(context -> {
            try {
                PackJoin.revokeUpdates(Minecraft.getInstance());
                context.getSource().sendSuccess(() -> Component.literal("MCM8 will ask before updating."), false);
                return 1;
            } catch (java.io.IOException e) {
                context.getSource().sendFailure(Component.literal("Could not save update preference."));
                return 0;
            }
        })));
        root.then(Commands.literal("pack").then(Commands.literal("revoke").executes(context -> {
            if (!PackJoin.revoke(Minecraft.getInstance())) return 0;
            context.getSource().sendSuccess(() -> Component.literal("Revoked automatic server pack updates."), false);
            return 1;
        })));
        event.getDispatcher().register(root);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> switchCommand() {
        return Commands.literal("switch")
                .then(switchAction("preview", LiveSwitch.Action.PREVIEW))
                .then(switchAction("off", LiveSwitch.Action.OFF))
                .then(switchAction("on", LiveSwitch.Action.ON))
                .then(switchAction("status", LiveSwitch.Action.STATUS));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> switchAction(String name, LiveSwitch.Action action) {
        return Commands.literal(name)
                .then(Commands.argument("mod", StringArgumentType.word())
                        .suggests((context, suggestions) -> {
                            ModList.get().getMods().stream()
                                    .map(mod -> mod.getModId())
                                    .filter(id -> id.startsWith(suggestions.getRemaining()))
                                    .sorted()
                                    .forEach(suggestions::suggest);
                            return suggestions.buildFuture();
                        })
                        .executes(context -> {
                            String id = StringArgumentType.getString(context, "mod");
                            LiveSwitch.Result result = LiveSwitch.run(id, action);
                            Component message = Component.literal(result.message());
                            ModActivity.add("Installed", message, !result.ok());
                            if (!result.ok()) {
                                context.getSource().sendFailure(message);
                                return 0;
                            }
                            context.getSource().sendSuccess(() -> message, false);
                            return 1;
                        }));
    }

    public static LiteralArgumentBuilder<CommandSourceStack> withGui(
            LiteralArgumentBuilder<CommandSourceStack> root) {
        return root.then(Commands.literal("gui")
                .executes(ctx -> {
                    if (ModReloader.WATCHER == null) {
                        ctx.getSource().sendFailure(
                                net.minecraft.network.chat.Component.translatable(
                                        "modreloader.command.watcher_not_started"));
                        return 0;
                    }
                    List<ModsFolderWatcher.Candidate> candidates = ModReloader.WATCHER.scanNow();
                    if (candidates.isEmpty()) {
                        ctx.getSource().sendSuccess(
                                () -> net.minecraft.network.chat.Component.translatable(
                                        "modreloader.command.no_new_mods"), false);
                        return 0;
                    }
                    Minecraft.getInstance().setScreen(new ModReloaderScreen(candidates));
                    return 1;
                }));
    }
}
