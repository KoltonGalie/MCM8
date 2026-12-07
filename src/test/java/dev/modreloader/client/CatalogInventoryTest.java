package dev.modreloader.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogInventoryTest {
    @Test
    void computesTheCurseForgeMurmurHashWithWhitespaceRemoved(@TempDir Path dir) throws IOException {
        Path plain = Files.writeString(dir.resolve("plain.jar"), "hello");
        Path padded = Files.writeString(dir.resolve("padded.jar"), " he\tll\r\no ");
        assertEquals(2_788_266_382L, CatalogInventory.curseForgeFingerprint(plain));
        assertEquals(CatalogInventory.curseForgeFingerprint(plain), CatalogInventory.curseForgeFingerprint(padded));
    }
}
