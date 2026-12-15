package dev.modreloader.launch;

import static org.junit.jupiter.api.Assertions.*;
import dev.modreloader.pack.PackHttp;
import dev.modreloader.pack.PackManifest;
import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientReleaseTest {
    @Test void onlyShowNotesForTheSelectedStableRelease() {
        var stable = tag("0.3.40").replace("\"prerelease\"", "\"body\":\"# MCM8 0.3.40\\n**Pack changes** and [details](https://example.org) §aOK\",\"prerelease\"");
        var release = ClientRelease.select("[" + stable + "," + tag("0.3.41").replace("false","true") + "]");
        assertEquals("Pack changes and details OK", release.notes());
        assertEquals("", ClientRelease.select("[" + tag("0.3.40") + "]").notes());
        assertEquals(1500, ClientRelease.plainNotes("x".repeat(6000)).length());
    }

    String tag(String v) {
        String name = "mcm8-1.21.1-" + v + ".jar";
        return """
              {"tag_name":"v%s","prerelease":false,"draft":false,"assets":[{"name":"%s","browser_download_url":"https://github.com/KoltonGalie/MCM8/releases/download/v%s/%s","digest":"sha256:%s","size":123}]}
              """.formatted(v,name,v,name,"a".repeat(64));
    }

    @Test void stablePinnedChannelAndDeferPolicy() throws Exception {
        var release = ClientRelease.select("[" + String.join(",",tag("0.3.9"),tag("0.3.30"),
                tag("0.3.31").replace("KoltonGalie/MCM8","another/mod"),
                tag("0.3.32").replace("false","true"),tag("0.3.33").replace("1.21.1","1.21.3"),
                tag("0.3.34").replace("sha256:", "bad:")) + "]");
        assertEquals("0.3.30",release.version());
        assertTrue(release.shouldOffer("0.3.9",false,""));
        assertFalse(release.shouldOffer("0.3.29",false,"0.3.30"));
        assertTrue(release.shouldOffer("0.3.29",true,"0.3.30"));
        assertFalse(release.shouldOffer("0.3.30",false,""));
        assertFalse(release.shouldOffer("0.3.31",false,""));
        assertNull(PackManifest.minimumClient("{}".getBytes()));
        assertEquals("0.3.30",PackManifest.minimumClient("{\"minimumMcm8Version\":\"0.3.30\"}".getBytes()));
        assertThrows(IOException.class,()->PackManifest.minimumClient("{\"minimumMcm8Version\":\"https://other\"}".getBytes()));
    }

    @Test void checksHashModIdVersionAndDependencyBeforeInstall(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("release.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));
            zip.write("""
                    [[mods]]
                    modId="modreloader"
                    version="0.3.30"
                    [[dependencies.modreloader]]
                    modId="neoforge"
                    type="required"
                    versionRange="[21.1,)"
                    """.getBytes());
        }
        var release = new ClientRelease("0.3.30",null,(int)Files.size(file),PackHttp.hash(file));
        release.verify(file,Map.of("neoforge","21.1.265"));
        assertThrows(IOException.class,()->release.verify(file,Map.of("neoforge","20.1")));
        assertThrows(IOException.class,()->new ClientRelease("1.2.3",null,release.size(),release.sha256()).verify(file,Map.of()));
        Files.writeString(file,"corrupt");
        assertThrows(IOException.class,()->release.verify(file,Map.of()));
    }

    @Test void atomicallyReplacesOnlyTheExpectedJarAndKeepsBackup(@TempDir Path dir) throws Exception {
        Path game = dir.toRealPath();
        Path mods = Files.createDirectory(game.resolve("mods"));
        Path active = Files.writeString(mods.resolve("custom name.jar"),"old");
        Path other = Files.writeString(mods.resolve("other.jar"),"local");
        Path job = Files.createTempDirectory(SelfUpdateWorker.directory(game),"update-");
        Path stage = Files.writeString(job.resolve("release.jar"),"new");
        String before = PackHttp.hash(active), after = PackHttp.hash(stage);
        assertThrows(IOException.class,()->SelfUpdateWorker.replace(game,job,"other.jar",before,after));
        assertThrows(IOException.class,()->SelfUpdateWorker.replace(game,job,"../other.jar",before,after));
        assertThrows(IOException.class,()->SelfUpdateWorker.replace(game,job,"custom name.jar",before,before));
        assertEquals("old",Files.readString(active));
        Path backup = SelfUpdateWorker.replace(game,job,"custom name.jar",before,after);
        assertEquals("old",Files.readString(backup));
        assertEquals("new",Files.readString(active));
        assertEquals("local",Files.readString(other));
    }
}
