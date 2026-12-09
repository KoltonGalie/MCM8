package dev.modreloader.server;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.io.IOException;
import java.util.Locale;

final class MapCommands {
    private MapCommands() {}

    static void register(RegisterCommandsEvent event) {
        var root = Commands.literal("mcm8map");
        var visibility = Commands.literal("visibility").requires(source -> source.getEntity() instanceof net.minecraft.server.level.ServerPlayer);
        visibility.then(Commands.literal("on").executes(context -> visibility(context, true)));
        visibility.then(Commands.literal("off").executes(context -> visibility(context, false)));
        root.then(visibility);
        var landmarks = Commands.literal("landmark").requires(source -> source.hasPermission(2));
        landmarks.then(Commands.literal("add").then(Commands.argument("id", StringArgumentType.word())
                .then(Commands.argument("icon", StringArgumentType.word())
                        .then(Commands.argument("text", StringArgumentType.greedyString()).executes(context -> {
                            var source = context.getSource();
                            var position = source.getPosition();
                            var pin = new MapLandmarks.Pin(arg(context, "id"), source.getLevel().dimension().location().toString(),
                                    position.x, position.z, arg(context, "icon").toLowerCase(Locale.ROOT),
                                    arg(context, "text"), "");
                            return change(source, pins -> pins.add(pin), "Landmark added.");
                        })))));
        for (String verb : new String[]{"rename", "describe", "icon"}) {
            landmarks.then(Commands.literal(verb).then(Commands.argument("id", StringArgumentType.word())
                    .then(Commands.argument("text", StringArgumentType.greedyString()).executes(context -> {
                        String text = arg(context, "text");
                        return change(context.getSource(), pins -> pins.edit(arg(context, "id"), pin -> new MapLandmarks.Pin(
                                pin.id(), pin.dimension(), pin.x(), pin.z(), verb.equals("icon") ? text : pin.icon(),
                                verb.equals("rename") ? text : pin.name(), verb.equals("describe") ? text : pin.description())),
                                "Landmark updated.");
                    }))));
        }
        for (String verb : new String[]{"move", "remove", "clear-description"}) {
            landmarks.then(Commands.literal(verb).then(Commands.argument("id", StringArgumentType.word()).executes(context -> {
                var source = context.getSource();
                var position = source.getPosition();
                String dimension = source.getLevel().dimension().location().toString();
                String id = arg(context, "id");
                return change(source, pins -> pins.edit(id, pin -> switch (verb) {
                    case "move" -> new MapLandmarks.Pin(id, dimension,
                            position.x, position.z, pin.icon(), pin.name(), pin.description());
                    case "clear-description" -> new MapLandmarks.Pin(id, pin.dimension(), pin.x(), pin.z(), pin.icon(), pin.name(), "");
                    default -> null;
                }), verb.equals("remove") ? "Landmark removed." : "Landmark updated.");
            })));
        }
        root.then(landmarks);
        event.getDispatcher().register(root);
    }

    private static int visibility(CommandContext<CommandSourceStack> context, boolean visible)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        var source = context.getSource();
        var id = source.getPlayerOrException().getUUID();
        var map = ServerWeb.map();
        if (map == null || map.landmarks() == null) { source.sendFailure(Component.literal("The MCM8 map is unavailable.")); return 0; }
        var token = map.landmarks().pendingVisibility(id);
        return change(source, pins -> pins.visibility(id, visible, token),
                visible ? "Your position is visible on maps where the server enables player locations." : "Your map position is hidden.");
    }

    private static String arg(CommandContext<CommandSourceStack> context, String name) {
        return StringArgumentType.getString(context, name);
    }

    private interface Edit { void run(MapLandmarks landmarks) throws IOException; }

    private static int change(CommandSourceStack source, Edit edit, String success) {
        var map = ServerWeb.map();
        if (map == null || map.landmarks() == null) { source.sendFailure(Component.literal("The MCM8 map is unavailable.")); return 0; }
        if (!map.submit(() -> {
            try {
                edit.run(map.landmarks());
                source.getServer().execute(() -> source.sendSuccess(() -> Component.literal(success), false));
            } catch (IOException | RuntimeException failure) {
                source.getServer().execute(() -> source.sendFailure(Component.literal("MCM8 map: " + failure.getMessage())));
            }
        })) {
            source.sendFailure(Component.literal("The MCM8 map is busy. Try again shortly."));
            return 0;
        }
        return 1;
    }
}
