package dev.modreloader.client;

import dev.modreloader.catalog.InstallFiles;
import dev.modreloader.hotadd.JarInJar;
import dev.modreloader.hotadd.LiveSwitch;
import dev.modreloader.hotadd.WrapperJar;
import dev.modreloader.inspect.WrapperJars;
import dev.modreloader.launch.UninstallWorker;
import dev.modreloader.pack.PackTransaction;
import net.neoforged.fml.ModList;
import net.neoforged.neoforgespi.language.IModInfo;
import net.neoforged.neoforgespi.locating.IModFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.TreeSet;

final class ModUninstall {
    record Plan(String filename, String sha256, List<String> ids) {}

    private ModUninstall() {}

    private static Path owner(IModFile file) {
        while (file.getDiscoveryAttributes().parent() != null) file = file.getDiscoveryAttributes().parent();
        return file.getFilePath().toAbsolutePath().normalize();
    }

    static Path installedSource(Path game, String id) throws IOException {
        var loaded = ModList.get();
        var info = loaded.getModFileById(id);
        if (info == null || LiveSwitch.isRuntime(id)) throw new IOException("Choose a mod installed in the instance mods folder.");
        Path mods = game.resolve("mods").toRealPath();
        Path source = owner(info.getFile());
        Path extracted = source;
        if (!mods.equals(source.getParent())) {
            // Live wrapper installs expose the extracted child as their ModFile. Verify its archive identity.
            Path found = null;
            try (var files = Files.list(mods)) {
                for (Path jar : files.filter(p -> p.getFileName().toString().endsWith(".jar")).toList()) {
                    if (!WrapperJars.nestedModIds(jar).contains(id)) continue;
                    var nested = WrapperJar.resolve(jar);
                    if (nested == null || !Files.isSameFile(nested.effective(), extracted)) continue;
                    if (found != null) throw new IOException("More than one installed archive owns this mod.");
                    found = jar;
                }
            }
            if (found == null) throw new IOException("This mod belongs to another component or is outside mods/.");
            source = found;
        }
        if (!Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException("No regular installed mod JAR was found.");
        return source;
    }

    static Plan inspect(Path game, String id) throws IOException {
        var loaded = ModList.get();
        Path source = installedSource(game,id);
        Path extracted = owner(loaded.getModFileById(id).getFile());
        String name = source.getFileName().toString();
        var transaction = new PackTransaction(game);
        if (Files.exists(game.resolve("modreloader/pack/pending.json"))) throw new IOException("Finish the pending pack update first.");
        if (transaction.state().files().stream().anyMatch(f -> sourceMatches(game, f.target(), name))) {
            throw new IOException("This JAR is managed by the server pack. Remove it from the pack manifest first.");
        }
        TreeSet<String> ids = new TreeSet<>();
        for (var mod : loaded.getMods()) {
            Path file = owner(loaded.getModFileById(mod.getModId()).getFile());
            if (file.equals(source) || file.equals(extracted)) ids.add(mod.getModId());
        }
        if (ids.stream().anyMatch(LiveSwitch::isRuntime)) throw new IOException("This archive supplies a runtime component.");
        Set<String> implementations = new HashSet<>(InstallFiles.runtimeLanguageProviders(source, InstallFiles.launchEntries(source)));
        for (var embedded : JarInJar.extract(source).nested()) {
            implementations.addAll(InstallFiles.runtimeLanguageProviders(embedded.file(), InstallFiles.launchEntries(embedded.file())));
        }
        Set<String> providedLanguages = new HashSet<>();
        net.neoforged.fml.loading.FMLLoader.getLanguageLoadingProvider().forEach(provider -> {
            if (implementations.contains(provider.getClass().getName())) providedLanguages.add(provider.name());
        });
        var dependents = loaded.getMods().stream().filter(mod -> !ids.contains(mod.getModId()))
                .filter(mod -> mod.getDependencies().stream().anyMatch(dep -> ids.contains(dep.getModId())
                        && dep.getSide().isCorrectSide() && dep.getType() == IModInfo.DependencyType.REQUIRED)
                        || mod.getOwningFile().requiredLanguageLoaders().stream().anyMatch(spec -> providedLanguages.contains(spec.languageName())))
                .map(IModInfo::getModId).sorted().toList();
        if (!dependents.isEmpty()) throw new IOException("Required by " + String.join(", ", dependents) + ". Remove those mods first.");
        return new Plan(name, UninstallWorker.fingerprint(game, name), List.copyOf(ids));
    }

    private static boolean sourceMatches(Path game, String relative, String name) {
        return game.resolve(relative).normalize().equals(game.resolve("mods").resolve(name));
    }
}
