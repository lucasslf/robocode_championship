package lucasslf.battle_service.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Battle-runner slice 3: the supervisor verifies each robot jar's
 * SHA-256 against the hash robot-service recorded at upload before
 * the jar runs (sandbox or in-process fallback). A present-but-
 * mismatching (or malformed) hash fails the battle; a missing hash
 * (legacy robot/event from before slice 3) only warns — robot-
 * service backfills recorded hashes from stored jars on startup,
 * so the missing-hash path should drain to zero.
 */
final class JarHashVerifier {

    private static final Logger log =
            LoggerFactory.getLogger(JarHashVerifier.class);

    private JarHashVerifier() {
    }

    static String sha256(Path jar) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream in = Files.newInputStream(jar)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Throws IOException (battle fails, no BattleFinished) when an
     * expected hash is present but the jar bytes do not match it.
     * Returns quietly when it matches, and warns + returns when no
     * hash was recorded for this robot.
     */
    static void verify(Path jar, String expectedSha256, String label)
            throws IOException {
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            log.warn("WARNING: no recorded jar SHA-256 for "
                    + label + " (" + jar.getFileName()
                    + "); running unverified (legacy robot/event)");
            return;
        }
        String expected = expectedSha256.trim().toLowerCase(Locale.ROOT);
        if (!expected.matches("[0-9a-f]{64}")) {
            throw new IOException("JAR HASH MISMATCH for " + label
                    + ": recorded SHA-256 is malformed: " + expectedSha256);
        }
        String actual = sha256(jar);
        if (!MessageDigest.isEqual(
                actual.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new IOException("JAR HASH MISMATCH for " + label
                    + " (" + jar.getFileName() + "): recorded "
                    + expected + " but jar bytes hash to " + actual);
        }
    }
}
