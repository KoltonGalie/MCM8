package dev.modreloader.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.modreloader.catalog.CatalogSync;
import dev.modreloader.catalog.ModCatalog;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;

import java.util.Locale;

final class CatalogCommands {
    private CatalogCommands() {}

    static void attach(LiteralArgumentBuilder<CommandSourceStack> root) {
        var browse = Commands.literal("browse");
        var install = Commands.literal("install");
        var stage = Commands.literal("stage");
        var share = Commands.literal("share");
        for (ModCatalog.Provider provider : ModCatalog.Provider.values()) {
            String name = provider.name().toLowerCase(Locale.ROOT);
            browse.then(Commands.literal(name)
                    .then(Commands.argument("query", StringArgumentType.greedyString()).executes(context -> {
                        search(provider, StringArgumentType.getString(context, "query"), context.getSource());
                        return 1;
                    })));
            install.then(installNode(provider, name, false));
            stage.then(installNode(provider, name, true));
            share.then(Commands.literal(name)
                    .then(Commands.argument("project", StringArgumentType.word()).executes(context ->
                            SharedCatalog.share(provider, StringArgumentType.getString(context, "project")) ? 1 : 0)));
        }
        var sync = Commands.literal("sync").then(share)
                .then(syncResponse("accept", true))
                .then(syncResponse("decline", false))
                .then(Commands.literal("restart").executes(context -> SharedCatalog.restart() ? 1 : 0))
                .then(Commands.literal("status").executes(context -> {
                    var peers = CatalogSync.status(Minecraft.getInstance().getSingleplayerServer());
                    if (peers.isEmpty()) {
                        context.getSource().sendSuccess(() -> Component.literal("No peers in a shared catalog plan."), false);
                    }
                    for (String peer : peers) {
                        context.getSource().sendSuccess(() -> Component.literal(peer), false);
                    }
                    return 1;
                }));
        var restart = Commands.literal("restart").executes(context -> {
            if (!CatalogInstall.hasPendingRestart()) {
                context.getSource().sendFailure(Component.literal("No catalog installs are waiting for a restart."));
                return 0;
            }
            var minecraft = Minecraft.getInstance();
            CatalogInstall.promptRestart(minecraft, minecraft.gui.getChat()::addMessage,
                    minecraft.gui.getChat()::addMessage);
            return 1;
        });
        root.then(browse).then(install).then(stage).then(sync).then(restart);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> syncResponse(String label, boolean accept) {
        return Commands.literal(label).then(Commands.argument("plan", StringArgumentType.word()).executes(context ->
                SharedCatalog.respond(StringArgumentType.getString(context, "plan"), accept) ? 1 : 0));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> installNode(
            ModCatalog.Provider provider, String name, boolean stageOnly) {
        return Commands.literal(name).then(Commands.argument("project", StringArgumentType.word())
                .executes(context -> {
                    String project = StringArgumentType.getString(context, "project");
                    CommandSourceStack source = context.getSource();
                    var minecraft = Minecraft.getInstance();
                    boolean queued = CatalogInstall.start(CatalogQueries.catalog(provider), project, stageOnly,
                            message -> minecraft.gui.getChat().addMessage(message),
                            message -> minecraft.gui.getChat().addMessage(message.copy().withStyle(ChatFormatting.RED)));
                    if (queued) {
                        source.sendSuccess(() -> Component.literal("Resolving a compatible release and its dependencies…"), false);
                    } else {
                        source.sendFailure(Component.literal("A catalog install is already running."));
                    }
                    return queued ? 1 : 0;
                }));
    }

    private static void search(ModCatalog.Provider provider, String query, CommandSourceStack source) {
        Minecraft minecraft = Minecraft.getInstance();
        source.sendSuccess(() -> Component.literal("Searching compatible NeoForge releases…"), false);
        CatalogQueries.search(provider, query, projects -> {
            if (projects.isEmpty()) {
                minecraft.gui.getChat().addMessage(Component.literal("No matching projects."));
            }
            for (ModCatalog.Project project : projects) {
                if (!project.id().matches("[A-Za-z0-9_-]{1,128}")) continue;
                String command = "/modreloader install " + provider.name().toLowerCase(Locale.ROOT)
                        + " " + project.id();
                Component line = Component.literal(project.title()).append(" ")
                        .append(Component.literal("[Install]").withStyle(style -> style
                                .withColor(ChatFormatting.AQUA)
                                .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, command))));
                minecraft.gui.getChat().addMessage(line);
            }
        }, message -> minecraft.gui.getChat().addMessage(Component.literal(message).withStyle(ChatFormatting.RED)));
    }
}
