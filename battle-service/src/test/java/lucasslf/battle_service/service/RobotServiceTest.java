package lucasslf.battle_service.service;

import com.sun.net.httpserver.HttpServer;
import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.RobotCreatedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RobotServiceTest {

    @Mock
    RobotRepository repository;

    private Path downloadedFile;

    @AfterEach
    void cleanUpDownloadedRobot() throws Exception {
        if (downloadedFile != null) {
            Files.deleteIfExists(downloadedFile);
            try {
                Files.deleteIfExists(downloadedFile.getParent());
            } catch (DirectoryNotEmptyException ignored) {
                // Another file landed in robots/; leave the directory alone.
            }
            downloadedFile = null;
        }
    }

    @Test
    void handleInsertsRobotAndDownloadsJar() throws Exception {
        byte[] jarBytes = "fake jar bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_uploads/robots/smoke.TestBot_1.0.jar", exchange -> {
            exchange.sendResponseHeaders(200, jarBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(jarBytes);
            }
        });
        server.start();
        // Downloads only go to the configured robot-service
        // origin (SSRF guard), never the event URL's host.
        System.setProperty("ROBOT_SERVICE_ORIGIN",
                "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            // The downloader writes into robots/ relative to the working
            // directory and never creates it; in compose the directory
            // exists because it is a mounted volume. The test provides it.
            Files.createDirectories(Paths.get("robots"));
            RobotService service = new RobotService();
            service.repository = repository;
            UUID robotId = UUID.randomUUID();
            String url = "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/_uploads/robots/smoke.TestBot_1.0.jar";

            service.handle(new RobotCreatedEvent(
                    UUID.randomUUID(), robotId, "TestBot", url));

            ArgumentCaptor<Robot> captor = ArgumentCaptor.forClass(Robot.class);
            verify(repository).insert(captor.capture());
            assertEquals(robotId, captor.getValue().getId());
            assertEquals("TestBot", captor.getValue().getName());
            assertEquals(url, captor.getValue().getUrl());

            downloadedFile = Paths.get("robots", "smoke.TestBot_1.0.jar");
            assertTrue(Files.exists(downloadedFile));
            assertArrayEquals(jarBytes, Files.readAllBytes(downloadedFile));
        } finally {
            System.clearProperty("ROBOT_SERVICE_ORIGIN");
            server.stop(0);
        }
    }

    @Test
    void handleSurvivesFailedDownload() {
        // A robot whose jar cannot be fetched is still inserted, and the
        // handler returns normally: RobotDownloader throws
        // UncheckedIOException, and handle() catches it and logs it.
        // This test pins that behaviour.
        RobotService service = new RobotService();
        service.repository = repository;
        UUID robotId = UUID.randomUUID();

        assertDoesNotThrow(() -> service.handle(new RobotCreatedEvent(
                UUID.randomUUID(), robotId, "TestBot",
                "http://127.0.0.1:1/_uploads/robots/smoke.TestBot_1.0.jar")));

        verify(repository).insert(any(Robot.class));
        assertFalse(Files.exists(Paths.get("robots", "smoke.TestBot_1.0.jar")));
    }

    @Test
    void downloadCreatesRobotsDirectoryWhenMissing() throws Exception {
        byte[] jarBytes = "fake jar bytes".getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/_uploads/robots/smoke.TestBot_1.0.jar", exchange -> {
            exchange.sendResponseHeaders(200, jarBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(jarBytes);
            }
        });
        server.start();
        System.setProperty("ROBOT_SERVICE_ORIGIN",
                "http://127.0.0.1:" + server.getAddress().getPort());
        try {
            Files.deleteIfExists(Paths.get("robots", "smoke.TestBot_1.0.jar"));
            try {
                Files.deleteIfExists(Paths.get("robots"));
            } catch (DirectoryNotEmptyException ignored) {
                // Another file landed in robots/; the directory stays.
            }
            RobotService service = new RobotService();
            service.repository = repository;
            String url = "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/_uploads/robots/smoke.TestBot_1.0.jar";

            service.handle(new RobotCreatedEvent(
                    UUID.randomUUID(), UUID.randomUUID(), "TestBot", url));

            downloadedFile = Paths.get("robots", "smoke.TestBot_1.0.jar");
            assertTrue(Files.exists(downloadedFile));
        } finally {
            System.clearProperty("ROBOT_SERVICE_ORIGIN");
            server.stop(0);
        }
    }
}
