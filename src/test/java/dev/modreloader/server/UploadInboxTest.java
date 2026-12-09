package dev.modreloader.server;

import static org.junit.jupiter.api.Assertions.*;
import dev.modreloader.catalog.ModUpload;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadInboxTest {
    @TempDir Path root;
    @Test void stagesOnlyCompleteArchivesAndCleansInterruptedTransfers() throws Exception {
        var inbox = new UploadInbox(root);
        inbox.open();
        Path jar = root.resolve("local.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml")); out.write("[[mods]]".getBytes());
        }
        var offer = new ModUpload.Begin(UUID.randomUUID(),"example-1.0.jar",(int)Files.size(jar),UploadInbox.hash(jar));
        var temp = inbox.create(offer,0);
        assertTrue(inbox.ready().isEmpty());
        Files.copy(jar,temp,StandardCopyOption.REPLACE_EXISTING);
        UploadInbox.verifyJar(temp);
        inbox.publish(temp,offer);
        assertEquals(offer.hash(), UploadInbox.hash(inbox.find(offer.hash())));
        assertThrows(IOException.class,() -> inbox.create(offer,0));
        Path partial=Files.createTempFile(root,".upload-",".part");
        inbox.open(); assertFalse(Files.exists(partial));
    }

    @Test void rejectsUnsafeNamesOversizedOffersAndArchiveTraversal() throws Exception {
        var inbox = new UploadInbox(root); inbox.open();
        assertFalse(UploadInbox.validName("../other.jar"));
        assertFalse(UploadInbox.validName("aux.jar"));
        assertTrue(UploadInbox.validName("[NeoForge] Test Mod-1.0+2.jar"));
        var offer = new ModUpload.Begin(UUID.randomUUID(),"test.jar",ModUpload.MAX+1,"a".repeat(64));
        assertThrows(IOException.class,() -> inbox.create(offer,0));
        Path file=root.resolve("unsafe.jar");
        try (var out=new ZipOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry("META-INF/neoforge.mods.toml"));out.closeEntry();
            out.putNextEntry(new ZipEntry("../outside"));out.closeEntry();
        }
        assertThrows(IOException.class,() -> UploadInbox.verifyJar(file));
        assertTrue(inbox.ready().isEmpty());
    }
}
