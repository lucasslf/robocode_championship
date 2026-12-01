package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_engine.recording.RecordingReader;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.BattleFinishedEvent;
import lucasslf.battle_service.infra.KafkaSender;
import lucasslf.battle_service.infra.RecordingStore;
import lucasslf.battle_service.infra.RobotDownloader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BattleManagerTest {

    @Mock
    RobotRepository robotRepository;

    @Mock
    KafkaSender messageSender;

    private BattleManager manager() {
        BattleManager manager = new BattleManager();
        manager.robotRepository = robotRepository;
        manager.messageSender = messageSender;
        return manager;
    }

    @Test
    void missingRobotFailsCleanlyInsteadOfThrowing() {
        when(robotRepository.findAllById(any())).thenReturn(Collections.emptyList());
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());

        assertDoesNotThrow(() -> manager().runBattle(battle));
        verifyNoInteractions(messageSender);
    }

    /**
     * Slice 9: a real battle between two robot jars runs in-process on
     * the new engine (no runner process, no Robocode jar), sends a
     * BattleFinished event with both robots' results, and stores a
     * recording that replays to the same battle.
     */
    @Test
    void inProcessBattleSendsBattleFinishedEventAndRecording() throws Exception {
        Path robotsDir = Paths.get(RobotDownloader.BASE_DIR);
        Files.createDirectories(robotsDir);
        Path jarA = robotsDir.resolve("test.TestBotA_1.0.jar");
        Path jarB = robotsDir.resolve("test.TestBotB_1.0.jar");
        buildRobotJar("test.TestBotA", jarA);
        buildRobotJar("test.TestBotB", jarB);
        try {
            UUID robot1Id = UUID.randomUUID();
            UUID robot2Id = UUID.randomUUID();
            when(robotRepository.findAllById(any())).thenReturn(List.of(
                    new Robot(robot1Id, "TestBotA",
                            "http://localhost:8080/_uploads/robots/test.TestBotA_1.0.jar"),
                    new Robot(robot2Id, "TestBotB",
                            "http://localhost:8080/_uploads/robots/test.TestBotB_1.0.jar")));

            List<String> storedEvents = new ArrayList<>();
            RecordingStore fakeStore = (battleId, events) -> storedEvents.addAll(events);
            CountDownLatch sent = new CountDownLatch(1);
            AtomicReference<BattleFinishedEvent> captured = new AtomicReference<>();
            doAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                sent.countDown();
                return null;
            }).when(messageSender).sendBattleFinishedEvent(any());

            BattleManager manager = manager();
            manager.recordingStore = fakeStore;
            // Short fixed-seed battle: 2 rounds, deterministic.
            manager.battleConfig = BattleConfig.builder().seed(99).rounds(2).build();
            UUID battleId = UUID.randomUUID();
            manager.runBattle(new Battle(battleId, UUID.randomUUID(), robot1Id, robot2Id));

            assertTrue(sent.await(120, TimeUnit.SECONDS), "BattleFinished event was not sent");
            String eventJson = captured.get().toString();
            assertTrue(eventJson.contains("\"event\":\"BattleFinished\""), eventJson);
            assertTrue(eventJson.contains("test.TestBotA"), eventJson);
            assertTrue(eventJson.contains("test.TestBotB"), eventJson);

            // The recording replays to the same battle: same id,
            // same participants, completed, both results present.
            assertFalse(storedEvents.isEmpty());
            Path recordingFile = Files.createTempFile("battle-recording-", ".jsonl");
            Files.write(recordingFile, storedEvents, StandardCharsets.UTF_8);
            RecordingReader.Replay replay = RecordingReader.replay(recordingFile);
            assertEquals(battleId.toString(), replay.battleId);
            assertEquals(List.of("test.TestBotA", "test.TestBotB"), replay.participants);
            assertEquals(2, replay.rounds);
            assertEquals("completed", replay.endReason);
            assertEquals(2, replay.results.size());
        } finally {
            Files.deleteIfExists(jarA);
            Files.deleteIfExists(jarB);
        }
    }

    /**
     * Compiles one tiny test robot against the engine's robocode.*
     * API and jars it (class + .properties, the way the engine's
     * RobotLoader expects) at {@code jarPath}.
     */
    private static void buildRobotJar(String className, Path jarPath) throws Exception {
        String simpleName = className.substring(className.lastIndexOf('.') + 1);
        String source = "package test;\n"
                + "import robocode.Robot;\n"
                + "import robocode.ScannedRobotEvent;\n"
                + "public class " + simpleName + " extends Robot {\n"
                + "    public void run() {\n"
                + "        while (true) { ahead(100); turnGunRight(360); }\n"
                + "    }\n"
                + "    public void onScannedRobot(ScannedRobotEvent e) { fire(1); }\n"
                + "}\n";
        Path srcDir = Files.createTempDirectory("test-robot-src-");
        Path classDir = Files.createTempDirectory("test-robot-classes-");
        Path sourceFile = srcDir.resolve("test").resolve(simpleName + ".java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source, StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "a JDK (not just a JRE) is required to compile test robots");
        // The engine classes are the compile classpath: locate them
        // from a loaded engine class, not from java.class.path — under
        // the JUnit console launcher the JVM runs with -jar, so
        // java.class.path is only the console jar itself.
        Path engineClasses = Path.of(BattleConfig.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        ByteArrayOutputStream errOut = new ByteArrayOutputStream();
        int compiled = compiler.run(null, null, errOut,
                "-cp", engineClasses.toString(),
                "-d", classDir.toString(), sourceFile.toString());
        assertEquals(0, compiled,
                "test robot did not compile: " + errOut.toString(StandardCharsets.UTF_8));
        Path classFile = classDir.resolve("test").resolve(simpleName + ".class");
        String properties = "robot.classname=" + className + "\n"
                + "robot.version=1.0\n"
                + "robocode.version=1.9.3.9\n";
        try (OutputStream out = Files.newOutputStream(jarPath);
             JarOutputStream jar = new JarOutputStream(out)) {
            jar.putNextEntry(new JarEntry("test/" + simpleName + ".class"));
            jar.write(Files.readAllBytes(classFile));
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("test/" + simpleName + ".properties"));
            jar.write(properties.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
    }
}
