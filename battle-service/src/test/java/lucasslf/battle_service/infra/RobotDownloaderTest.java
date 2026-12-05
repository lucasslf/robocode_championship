package lucasslf.battle_service.infra;

import com.sun.net.httpserver.HttpServer;
import lucasslf.battle_service.domain.Robot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SSRF guards (security review #3): the event URL's host is never
 * fetched, redirects are not followed, and bodies are capped.
 */
class RobotDownloaderTest {

    private static Robot robotWithUrl(String url) {
        return new Robot(UUID.randomUUID(), "Bot", url);
    }

    @Test
    void buildsUriOnlyOnConfiguredOrigin() {
        assertEquals(
                "http://robot-service:8080/_uploads/robots/Bot_1.0.jar",
                RobotDownloader.downloadUri(
                        "http://robot-service:8080", "Bot_1.0.jar")
                        .toString());
        // A forged event URL contributes only its file name.
        assertEquals("Bot_1.0.jar", RobotDownloader.safeFileName(
                "http://169.254.169.254/latest/Bot_1.0.jar"));
        assertEquals("Bot_1.0.jar", RobotDownloader.safeFileName(
                "file:///etc/Bot_1.0.jar"));
    }

    @Test
    void rejectsUnsafeFileNamesAndOrigins() {
        for (String url : new String[]{
                "http://x/../../etc/passwd",
                "http://x/Bot_1.0.jar?x=1",
                "http://x/Bot%2e%2e.jar",
                "http://x/notajar.txt",
                "http://x/",
                null}) {
            assertThrows(UncheckedIOException.class,
                    () -> RobotDownloader.safeFileName(url),
                    String.valueOf(url));
        }
        for (String origin : new String[]{
                "file:///etc",
                "http://user@robot-service:8080",
                "http://robot-service:8080/some/path",
                "http://robot-service:8080?x=1",
                "not a url"}) {
            assertThrows(UncheckedIOException.class,
                    () -> RobotDownloader.downloadUri(origin, "Bot.jar"),
                    origin);
        }
    }

    private HttpServer server(
            com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private String origin(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void downloadsFromOriginIgnoringEventHost(@TempDir Path dir)
            throws Exception {
        byte[] jar = "fake-jar".getBytes(StandardCharsets.UTF_8);
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            requestedPath.set(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, jar.length);
            exchange.getResponseBody().write(jar);
            exchange.close();
        });
        try {
            RobotDownloader.download(
                    robotWithUrl(
                            "http://169.254.169.254/Bot_1.0-abc.jar"),
                    origin(server), dir, 1024, 1000, 1000);
        } finally {
            server.stop(0);
        }
        assertEquals("/_uploads/robots/Bot_1.0-abc.jar",
                requestedPath.get());
        assertArrayEquals(jar,
                Files.readAllBytes(dir.resolve("Bot_1.0-abc.jar")));
    }

    @Test
    void doesNotFollowRedirects(@TempDir Path dir) throws Exception {
        HttpServer server = server(exchange -> {
            exchange.getResponseHeaders().add(
                    "Location", "http://169.254.169.254/evil.jar");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        try {
            assertThrows(UncheckedIOException.class, () ->
                    RobotDownloader.download(
                            robotWithUrl("http://x/Bot_1.0.jar"),
                            origin(server), dir, 1024, 1000, 1000));
        } finally {
            server.stop(0);
        }
        assertFalse(Files.exists(dir.resolve("Bot_1.0.jar")));
    }

    @Test
    void enforcesSizeCapAndLeavesNoPartialJar(@TempDir Path dir)
            throws Exception {
        byte[] jar = new byte[4096];
        HttpServer server = server(exchange -> {
            // Chunked (no Content-Length): the streaming cap must
            // catch it, not just the header check.
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(jar);
            exchange.close();
        });
        try {
            assertThrows(UncheckedIOException.class, () ->
                    RobotDownloader.download(
                            robotWithUrl("http://x/Bot_1.0.jar"),
                            origin(server), dir, 1024, 1000, 1000));
        } finally {
            server.stop(0);
        }
        assertFalse(Files.exists(dir.resolve("Bot_1.0.jar")));
        try (var files = Files.list(dir)) {
            assertTrue(files.findAny().isEmpty(),
                    "temp download file must be cleaned up");
        }
    }

    /** #162: jar cache evicts oldest jars over the byte cap, but
     * never the just-downloaded or recently touched ones. */
    @Test
    void evictsOldestCachedJarsOverCap(@TempDir Path dir)
            throws Exception {
        Path old = dir.resolve("old_1.0.jar");
        Path recent = dir.resolve("recent_1.0.jar");
        Path keep = dir.resolve("keep_1.0.jar");
        for (Path jar : java.util.List.of(old, recent, keep)) {
            Files.write(jar, new byte[100]);
        }
        var longAgo = java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(
                        java.time.Duration.ofDays(2)));
        Files.setLastModifiedTime(old, longAgo);
        Files.setLastModifiedTime(keep, longAgo);

        RobotDownloader.evictOldestJars(dir, 250, keep);
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent));
        assertTrue(Files.exists(keep));
    }
}
