package dev.modreloader.server;

import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.modreloader.catalog.ModCatalog;
import dev.modreloader.inspect.ModInspector;
import dev.modreloader.pack.PackHttp;
import dev.modreloader.pack.PackManifest;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.UUID;

final class PackAdmin {
    private PackAdmin() {}

    static void register(RegisterCommandsEvent event) {
        var root = Commands.literal("mcm8pack").requires(source -> source.hasPermission(4));
        for (var provider : ModCatalog.Provider.values()) {
            root.then(Commands.literal(provider.name().toLowerCase(java.util.Locale.ROOT))
                    .then(Commands.argument("project", StringArgumentType.word()).executes(context -> {
                        var source = context.getSource();
                        String project = StringArgumentType.getString(context, "project");
                        source.sendSuccess(() -> Component.literal("MCM8 is resolving a pack draft."), false);
                        Thread.startVirtualThread(() -> {
                            try {
                                String draft = resolve(provider, project);
                                source.getServer().execute(() -> source.sendSuccess(
                                        () -> Component.literal("Review the pinned files in " + draft), false));
                            } catch (IOException | RuntimeException | InterruptedException failure) {
                                source.getServer().execute(() -> source.sendFailure(Component.literal(failure.getMessage() == null
                                        ? "MCM8 could not resolve that project." : failure.getMessage())));
                            }
                        });
                        return 1;
                    })));
        }
        event.getDispatcher().register(root);
    }

    private static String resolve(ModCatalog.Provider provider, String project) throws IOException, InterruptedException {
        var catalog = new ModCatalog(provider, System.getenv().getOrDefault("MCM8_CURSEFORGE_API_KEY", ""));
        var config = FMLPaths.CONFIGDIR.get();
        Path job = Files.createTempDirectory(config, ".mcm8-resolve-");
        var result = new ArrayList<PackManifest.Entry>();
        try {
            long size = 0;
            var resolved = catalog.resolve(project);
            for (var file : resolved) {
                if (file.size() <= 0 || file.size() > PackManifest.MAX_MOD_SIZE || (size += file.size()) > PackManifest.MAX_BATCH)
                    throw new IOException("The resolved pack exceeds the allowed size.");
                Path jar = job.resolve(file.name());
                catalog.download(file, jar);
                var inspection = ModInspector.inspect(jar);
                String id = inspection.ok() && !inspection.mods().isEmpty() ? inspection.mods().getFirst().modId()
                        : file.project().toLowerCase(java.util.Locale.ROOT);
                String version = inspection.ok() && !inspection.mods().isEmpty()
                        ? inspection.mods().getFirst().version() : file.version();
                result.add(new PackManifest.Entry(id, "required", "mods/" + file.name(), file.url().toString(),
                        PackHttp.hash(jar), file.size(), version));
            }
            var json = new GsonBuilder().setPrettyPrinting().create().toJson(
                    new PackManifest(1, UUID.randomUUID().toString(), result));
            PackManifest.parse(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Path draft = Files.createTempFile(config, "mcm8-pack-draft-", ".json");
            Files.writeString(draft, json);
            return draft.getFileName().toString();
        } finally {
            try (var children = Files.newDirectoryStream(job)) {
                for (Path child : children) Files.deleteIfExists(child);
            }
            Files.deleteIfExists(job);
        }
    }
}
