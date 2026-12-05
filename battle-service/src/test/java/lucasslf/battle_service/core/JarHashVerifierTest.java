package lucasslf.battle_service.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class JarHashVerifierTest {

    @TempDir
    Path dir;

    private Path jar() throws Exception {
        Path jar = dir.resolve("test.Bot_1.0.jar");
        Files.write(jar, "fake jar bytes".getBytes(StandardCharsets.UTF_8));
        return jar;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void matchingHashPasses() throws Exception {
        Path jar = jar();
        String expected = sha256(Files.readAllBytes(jar));
        assertDoesNotThrow(() -> JarHashVerifier.verify(jar, expected, "Bot"));
        // Recorded hashes are lowercase hex; be lenient on case.
        assertDoesNotThrow(() -> JarHashVerifier.verify(
                jar, expected.toUpperCase(), "Bot"));
    }

    @Test
    void mismatchingHashFails() throws Exception {
        Path jar = jar();
        IOException e = assertThrows(IOException.class, () ->
                JarHashVerifier.verify(jar, "0".repeat(64), "Bot"));
        assertTrue(e.getMessage().contains("JAR HASH MISMATCH"),
                e.getMessage());
    }

    @Test
    void malformedHashFails() throws Exception {
        Path jar = jar();
        assertThrows(IOException.class, () ->
                JarHashVerifier.verify(jar, "not-a-hash", "Bot"));
    }

    @Test
    void missingHashWarnsAndPasses() throws Exception {
        // Legacy robots/events without a recorded hash still run.
        Path jar = jar();
        assertDoesNotThrow(() -> JarHashVerifier.verify(jar, null, "Bot"));
        assertDoesNotThrow(() -> JarHashVerifier.verify(jar, " ", "Bot"));
    }
}
