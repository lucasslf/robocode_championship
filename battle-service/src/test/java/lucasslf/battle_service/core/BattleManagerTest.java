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

        BattleManager manager = manager();
        // Shrink the retry wait for the test; the production defaults
        // (5 attempts, 2s apart) stay as set on BattleManager.
        manager.robotLookupMaxAttempts = 2;
        manager.robotLookupRetryDelayMillis = 10;

        assertDoesNotThrow(() -> manager.runBattle(battle));
        verifyNoInteractions(messageSender);
        // The lookup was retried before the battle was given up on.
        verify(robotRepository, times(2)).findAllById(any());
    }

    /**
     * Every battle gets a fresh secret seed: configForBattle (used
     * by both the sandbox and in-process paths) applies the
     * battle's rounds and then replaces the base config's seed with
     * a new SecureRandom value, so no two battles share a seed and
     * the base seed is never used.
     */
    @Test
    void configForBattleDrawsFreshSeedPerBattle() {
        BattleManager manager = manager();
        manager.battleConfig = BattleConfig.builder().seed(99).rounds(50).build();
        Battle tenRounds = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                null, null, null, null, 10);
        Battle defaultRounds = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());

        BattleConfig first = manager.configForBattle(tenRounds);
        BattleConfig second = manager.configForBattle(tenRounds);
        BattleConfig third = manager.configForBattle(defaultRounds);

        assertEquals(10, first.rounds());
        assertEquals(10, second.rounds());
        assertEquals(50, third.rounds());
        assertNotEquals(99, first.seed());
        assertNotEquals(99, second.seed());
        assertNotEquals(99, third.seed());
        assertNotEquals(first.seed(), second.seed());
        assertNotEquals(first.seed(), third.seed());
        assertNotEquals(second.seed(), third.seed());
        // The base config is untouched.
        assertEquals(99, manager.battleConfig.seed());
        assertEquals(50, manager.battleConfig.rounds());
    }

    /**
     * The race that bit CI run #58 on PR #31: a BattleCreated event
     * arrives before the RobotCreated events for its robots have
     * been consumed, so the first lookup misses. The retry finds
     * both robots and the battle runs and sends its event.
     */
    @Test
    void robotFoundOnRetryRunsBattle() throws Exception {
        Path robotsDir = Paths.get(RobotDownloader.BASE_DIR);
        Files.createDirectories(robotsDir);
        Path jarA = robotsDir.resolve("test.RetryBotA_1.0.jar");
        Path jarB = robotsDir.resolve("test.RetryBotB_1.0.jar");
        buildRobotJar("test.RetryBotA", jarA);
        buildRobotJar("test.RetryBotB", jarB);
        try {
            UUID robot1Id = UUID.randomUUID();
            UUID robot2Id = UUID.randomUUID();
            List<Robot> robots = List.of(
                    new Robot(robot1Id, "RetryBotA",
                            "http://localhost:8080/_uploads/robots/test.RetryBotA_1.0.jar"),
                    new Robot(robot2Id, "RetryBotB",
                            "http://localhost:8080/_uploads/robots/test.RetryBotB_1.0.jar"));
            // First lookup misses; the retry finds both robots.
            when(robotRepository.findAllById(any()))
                    .thenReturn(Collections.<Robot>emptyList(), robots);

            CountDownLatch sent = new CountDownLatch(1);
            doAnswer(invocation -> {
                sent.countDown();
                return null;
            }).when(messageSender).sendBattleFinishedEvent(any());

            BattleManager manager = manager();
            manager.robotLookupMaxAttempts = 3;
            manager.robotLookupRetryDelayMillis = 10;
            // Short battle: 2 rounds (seed refreshed per battle
            // by configForBattle; the pinned seed is never used).
            manager.battleConfig = BattleConfig.builder().seed(99).rounds(2).build();
            manager.runBattle(new Battle(UUID.randomUUID(), UUID.randomUUID(),
                    robot1Id, robot2Id));

            assertTrue(sent.await(120, TimeUnit.SECONDS), "BattleFinished event was not sent");
            verify(robotRepository, times(2)).findAllById(any());
        } finally {
            Files.deleteIfExists(jarA);
            Files.deleteIfExists(jarB);
        }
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
            RecordingStore fakeStore = new RecordingStore() {
                @Override
                public void write(UUID battleId, List<String> events) {
                    storedEvents.addAll(events);
                }

                @Override
                public java.util.stream.Stream<String> readLines(
                        UUID battleId) {
                    return storedEvents.stream();
                }

                @Override
                public boolean exists(UUID battleId) {
                    return !storedEvents.isEmpty();
                }

                @Override
                public void delete(UUID battleId) {
                    storedEvents.clear();
                }

                @Override
                public List<RecordingInfo> list() {
                    return List.of();
                }
            };
            CountDownLatch sent = new CountDownLatch(1);
            AtomicReference<BattleFinishedEvent> captured = new AtomicReference<>();
            doAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                sent.countDown();
                return null;
            }).when(messageSender).sendBattleFinishedEvent(any());

            BattleManager manager = manager();
            manager.recordingStore = fakeStore;
            // Short battle: 2 rounds (seed refreshed per battle
            // by configForBattle; the pinned seed is never used).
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
            // The secret per-battle seed never reaches the recording.
            assertTrue(storedEvents.stream()
                    .noneMatch(event -> event.contains("\"seed\"")),
                    storedEvents.toString());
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
     * Slice 3: a jar whose bytes do not match the recorded SHA-256
     * on BattleCreated fails the battle before execution — no
     * BattleFinished is sent.
     */
    @Test
    void jarHashMismatchFailsBattle() throws Exception {
        Path robotsDir = Paths.get(RobotDownloader.BASE_DIR);
        Files.createDirectories(robotsDir);
        Path jarA = robotsDir.resolve("test.HashBotA_1.0.jar");
        Path jarB = robotsDir.resolve("test.HashBotB_1.0.jar");
        Files.write(jarA, "jar a".getBytes(StandardCharsets.UTF_8));
        Files.write(jarB, "jar b".getBytes(StandardCharsets.UTF_8));
        try {
            Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), UUID.randomUUID(),
                    "http://localhost:8080/_uploads/robots/test.HashBotA_1.0.jar",
                    "http://localhost:8080/_uploads/robots/test.HashBotB_1.0.jar",
                    "HashBotA", "HashBotB", 2,
                    "0".repeat(64), null);
            assertDoesNotThrow(() -> manager().runBattle(battle));
            verifyNoInteractions(messageSender);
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
