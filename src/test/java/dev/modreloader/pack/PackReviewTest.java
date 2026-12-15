package dev.modreloader.pack;

import java.nio.file.*;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PackReviewTest {
    @TempDir Path game;
    final URI origin = URI.create("https://example.org/pack.json");
    PackManifest.Entry file(String id, String kind, String path) {
        return new PackManifest.Entry(id,kind,path,"https://example.org/file","a".repeat(64),2048,"1.2");
    }

    @Test void recommendedToggleAndExistingDefaults() throws Exception {
        var tx = new PackTransaction(game);
        var mod = file("extra","recommended","mods/extra.jar");
        var preset = file("settings","default","config/spatial-gui.json5");
        var pack = new PackManifest(1,"v1",List.of(mod,preset));
        Files.createDirectories(game.resolve("config"));
        Files.writeString(game.resolve(preset.target()),"local");
        var required = PackReview.plan(tx, tx.state(), pack,tx.changes(pack,origin,false),false);
        assertTrue(required.changes().isEmpty());
        assertEquals(2,required.all().size());
        assertFalse(required.restart());
        assertEquals(0,required.bytes());
        var full = PackReview.plan(tx,tx.state(),pack,tx.changes(pack,origin,true),true);
        assertTrue(full.restart());
        assertEquals(1,full.adds());
        assertEquals(2048,full.bytes());
        assertTrue(full.changes().getFirst().description().contains("example.org"));
    }

    @Test void upgradesAndRemovalsOnlyListRealChanges() throws Exception {
        var tx = new PackTransaction(game);
        Files.createDirectories(game.resolve("mods"));
        List<PackTransaction.Owned> owned = new ArrayList<>();
        for (String name : List.of("prior","gone","edited","same")) {
            var path = Files.writeString(game.resolve("mods/"+name+".jar"),name);
            owned.add(new PackTransaction.Owned(name,"mods/"+name+".jar",PackHttp.hash(path)));
        }
        Files.writeString(game.resolve("mods/edited.jar"), "my copy");
        var state = new PackTransaction.State(origin.toString(),"v1",owned,false,false);
        tx.setState(state);
        var same = new PackManifest.Entry("same","client","mods/same.jar","https://example.org/file",owned.getLast().sha256(),4,"1");
        var update = file("prior","client","mods/new.jar");
        var pack = new PackManifest(1,"v2",List.of(same,update));
        var plan = PackReview.plan(tx,state,pack,tx.changes(pack,origin,false),false);
        assertEquals(1,plan.updates());
        assertEquals(1,plan.removals());
        assertTrue(plan.restart());
        assertEquals(List.of("Update","Remove","Unmanage"),plan.changes().stream().map(PackReview.Row::action).toList());
        assertTrue(plan.changes().getFirst().details().contains("prior.jar"));
        assertEquals(5,plan.all().size());
        assertTrue(PackReview.plan(tx,state,new PackManifest(1,"v2",List.of(same)),List.of(),false).restart());
        assertEquals("my copy", Files.readString(game.resolve("mods/edited.jar")));
    }
}
