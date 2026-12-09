package dev.modreloader.launch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PrismJavaSettingsTest {
    @TempDir Path root;

    @Test void preservesInheritedArgumentsAndOtherSections() throws Exception {
        String globals = "[General]\r\nJvmArgs=\"-Dlabel=a,b -ea\"\r\n";
        String instance = "[General]\r\nname=My Pack\r\nOverrideJavaArgs=false\r\nJvmArgs=-Dstale\r\n[UI]\r\nJavaPath=leave alone\r\n";
        Path java = root.resolve("Java With Spaces/bin/java");
        String enabled = PrismJavaSettings.enable(instance, globals, java);
        assertTrue(enabled.contains("JvmArgs=\"-Dlabel=a,b -ea " + PrismJavaSettings.FLAG + "\"\r\n"));
        assertTrue(enabled.contains("[UI]\r\nJavaPath=leave alone\r\n"));
        assertEquals(enabled, PrismJavaSettings.enable(enabled, globals, java));
        String concurrent = enabled.replace("name=My Pack", "name=Renamed");
        assertEquals(instance.replace("name=My Pack", "name=Renamed"), PrismJavaSettings.restore(concurrent, instance, enabled));
    }

    @Test void honorsLocalArgumentsAndLaterUserEdits() throws Exception {
        String old = "[General]\nOverrideJavaArgs=true\nJvmArgs=-ea -XX:-AllowEnhancedClassRedefinition\n";
        String globals = "[General]\nJvmArgs=-Dglobal\n";
        String enabled = PrismJavaSettings.enable(old, globals, root.resolve("java"));
        assertTrue(enabled.contains("JvmArgs=-ea -XX:-AllowEnhancedClassRedefinition " + PrismJavaSettings.FLAG));
        String userEdited = enabled.replace("AutomaticJava=false", "AutomaticJava=true");
        assertEquals(userEdited, PrismJavaSettings.restore(userEdited, old, enabled));
    }

    @Test void restoresSettingsWhenReplacementNeverStarts() throws Exception {
        String previous = "[General]\nname=Keep\nPreLaunchCommand=private-local-command\n";
        Path instance = Files.writeString(root.resolve("instance.cfg"), previous);
        Path global = Files.writeString(root.resolve("prismlauncher.cfg"), "[General]\n");
        Path backup = root.resolve("backup");
        Path marker = root.resolve("resume");
        assertThrows(IOException.class, () -> PrismRuntimeSwitch.launchAndConfirm(instance, global,
                root.resolve("java"), root, backup, marker, java.util.List.of(root.resolve("missing").toString()), 1));
        assertEquals(previous, Files.readString(instance));
        assertFalse(Files.readString(backup).contains("private-local-command"));
        assertFalse(Files.exists(marker));
        assertFalse(Files.exists(root.resolve("prism-java-confirmation")));
    }

    @Test void refusesConcurrentChangesAndAmbiguousEncoding() throws Exception {
        Path config = Files.writeString(root.resolve("instance.cfg"), "updated by Prism");
        assertThrows(IOException.class, () -> PrismJavaSettings.write(config, "old", "replacement"));
        assertEquals("updated by Prism", Files.readString(config));
        assertThrows(IOException.class, () -> PrismJavaSettings.enable("[General]\nOverrideJavaArgs=true\nJvmArgs=@Variant(x)\n",
                "[General]\n", root.resolve("java")));
    }
}
