package dev.modreloader.client;

import dev.modreloader.catalog.ModCatalog;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

final class CatalogQueries {
    private CatalogQueries() {}

    static ModCatalog catalog(ModCatalog.Provider provider) {
        return new ModCatalog(provider, provider == ModCatalog.Provider.CURSEFORGE
                ? System.getenv("CURSEFORGE_API_KEY") : null);
    }

    static void search(ModCatalog.Provider provider, String query, Consumer<List<ModCatalog.Project>> success,
                       Consumer<String> failure) {
        Minecraft minecraft = Minecraft.getInstance();
        Thread.startVirtualThread(() -> {
            try {
                var result = catalog(provider).search(query);
                minecraft.execute(() -> success.accept(result));
            } catch (IOException | InterruptedException | RuntimeException | LinkageError e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                minecraft.execute(() -> failure.accept("Catalog search failed. " + e.getMessage()));
            }
        });
    }

    static void checkUpdate(Path file, Consumer<String> success, Consumer<String> failure) {
        Minecraft minecraft = Minecraft.getInstance();
        Thread.startVirtualThread(() -> {
            try {
                String hash = CatalogInventory.sha512(file);
                String version = catalog(ModCatalog.Provider.MODRINTH).latestModrinthRelease(hash);
                minecraft.execute(() -> success.accept(version));
            } catch (IOException | InterruptedException | RuntimeException | LinkageError e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                String message = "api.modrinth.com returned HTTP 404.".equals(e.getMessage())
                        ? "Modrinth does not recognize this installed JAR."
                        : "Update check failed. " + e.getMessage();
                minecraft.execute(() -> failure.accept(message));
            }
        });
    }
}
