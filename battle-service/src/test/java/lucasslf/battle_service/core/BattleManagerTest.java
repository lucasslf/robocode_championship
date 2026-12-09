package lucasslf.battle_service.core;

import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_engine.recording.RecordingReader;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.BattleFailedEvent;
import lucasslf.battle_service.event.BattleFinishedEvent;
import lucasslf.battle_service.infra.KafkaSender;
import lucasslf.battle_service.infra.RecordingStore;
import lucasslf.battle_service.infra.RobotDownloader;
import lucasslf.battle_service.infra.StartedBattleStore;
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

    @Test
    void forfeitNameIsFullClassnameNotDisplayName() {
        // Normal results carry lucasslf.Augur-style identities;
        // forfeits used the short display name (Augur/KurtBot).
        Robot legacy = new Robot(UUID.randomUUID(), "KurtBot",
                "/_uploads/robots/dev.kurtw.KurtBot_0.3-abc.jar");
        assertEquals("dev.kurtw.KurtBot",
                BattleManager.displayName(legacy));
    }


    @Mock
    RobotRepository robotRepository;

    @Mock
    KafkaSender messageSender;

    private BattleManager manager() {
        return manager(null);
    }

    /** Captures the BattleFailed event a failure path emitted. */
    private BattleFailedEvent captureBattleFailed() {
        org.mockito.ArgumentCaptor<BattleFailedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(
                        BattleFailedEvent.class);
        verify(messageSender).sendBattleFailedEvent(captor.capture());
        verify(messageSender, never()).sendBattleFinishedEvent(any());
        return captor.getValue();
    }

    /** In-memory started-marker fake with claim/release semantics. */
    static class FakeStartedBattleStore implements StartedBattleStore {
        final java.util.Map<UUID, Integer> started =
                new java.util.HashMap<>();
        final java.util.Map<UUID, Integer> released =
                new java.util.HashMap<>();
        boolean failClaim;

        public boolean isStarted(UUID battleId) {
            return started.containsKey(battleId);
        }

        public boolean claim(UUID battleId, int attempt) {
            if (failClaim) {
                throw new IllegalStateException("store down");
            }
            if (started.containsKey(battleId)) {
                return false;
            }
            Integer rel = released.get(battleId);
            if (rel != null && attempt <= rel) {
                return false;
            }
            released.remove(battleId);
            started.put(battleId, attempt);
            return true;
        }

        public void release(UUID battleId, int attempt) {
            if (Integer.valueOf(attempt).equals(started.get(battleId))) {
                started.remove(battleId);
                released.put(battleId, attempt);
            }
        }
    }

    final FakeStartedBattleStore startedStore =
            new FakeStartedBattleStore();

    private BattleManager manager(RecordingStore recordingStore) {
        BattleManager manager = new BattleManager(
                robotRepository, messageSender, recordingStore,
                startedStore);
        // Tests run without the sandbox engine jar: opt in to
        // in-process mode explicitly (#105 fail-closed default).
        manager.allowInProcessBattles = true;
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
        // No result, but the infra-before-start failure is
        // reported so the battle can be retried (bounded).
        assertTrue(captureBattleFailed().toJson()
                .contains("\"failure_reason\":\"robot_lookup_failed\""));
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

            BattleManager manager = manager(fakeStore);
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
            assertTrue(captureBattleFailed().toJson()
                    .contains("\"failure_reason\":\"jar_unavailable\""));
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

    /**
     * Forfeit semantics: an attributable robot fault finishes the
     * battle with that robot losing 0 and the opponent winning
     * every round — never a void/reroll.
     */
    @Test
    void robotFaultForfeitsBattle() throws Exception {
        BattleManager manager = manager();
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
        Robot robot1 = new Robot(battle.getRobot1(), "test.A",
                "http://x/test.A_1.0.jar");
        Robot robot2 = new Robot(battle.getRobot2(), "test.B",
                "http://x/test.B_1.0.jar");
        org.mockito.ArgumentCaptor<BattleFinishedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(BattleFinishedEvent.class);

        manager.handleBattleFailure(battle, robot1, robot2, 10,
                BattleFailureException.robotFault(
                        1, "sandbox_crash", "cannot instantiate robot test.B"));

        verify(messageSender).sendBattleFinishedEvent(captor.capture());
        verify(messageSender, never()).sendBattleFailedEvent(any());
        com.fasterxml.jackson.databind.JsonNode node =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(captor.getValue().toJson());
        com.fasterxml.jackson.databind.JsonNode r1 =
                node.path("battle_result_robot_1");
        com.fasterxml.jackson.databind.JsonNode r2 =
                node.path("battle_result_robot_2");
        assertEquals(600, r1.path("score").asInt());
        assertEquals(10, r1.path("firsts").asInt());
        assertFalse(r1.path("forfeit").asBoolean());
        assertEquals(0, r2.path("score").asInt());
        assertEquals(10, r2.path("seconds").asInt());
        assertTrue(r2.path("forfeit").asBoolean());
        assertEquals("sandbox_crash", r2.path("forfeit_reason").asText());
    }

    /** Unattributable after start: double forfeit, battle counts. */
    @Test
    void unattributableFailureDoubleForfeits() throws Exception {
        BattleManager manager = manager();
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
        Robot robot1 = new Robot(battle.getRobot1(), "test.A",
                "http://x/test.A_1.0.jar");
        Robot robot2 = new Robot(battle.getRobot2(), "test.B",
                "http://x/test.B_1.0.jar");
        org.mockito.ArgumentCaptor<BattleFinishedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(BattleFinishedEvent.class);

        manager.handleBattleFailure(battle, robot1, robot2, 35,
                BattleFailureException.unattributable(
                        "timeout", "sandbox timed out"));

        verify(messageSender).sendBattleFinishedEvent(captor.capture());
        verify(messageSender, never()).sendBattleFailedEvent(any());
        com.fasterxml.jackson.databind.JsonNode node =
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .readTree(captor.getValue().toJson());
        assertEquals(0, node.path("battle_result_robot_1")
                .path("score").asInt());
        assertEquals(0, node.path("battle_result_robot_2")
                .path("score").asInt());
        assertTrue(node.path("battle_result_robot_1")
                .path("forfeit").asBoolean());
        assertTrue(node.path("battle_result_robot_2")
                .path("forfeit").asBoolean());
    }

    /** Infra failure before start: no result, retryable, and
     * reported as BattleFailed for the bounded retry. */
    @Test
    void infraFailureBeforeStartSendsNoResult() {
        BattleManager manager = manager();
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
        Robot robot1 = new Robot(battle.getRobot1(), "test.A",
                "http://x/test.A_1.0.jar");
        Robot robot2 = new Robot(battle.getRobot2(), "test.B",
                "http://x/test.B_1.0.jar");

        manager.handleBattleFailure(battle, robot1, robot2, 10,
                BattleFailureException.infra("netns unavailable"));

        String json = captureBattleFailed().toJson();
        assertTrue(json.contains("\"event\":\"BattleFailed\""), json);
        assertTrue(json.contains(
                "\"failure_reason\":\"infra_before_start\""), json);
        assertTrue(json.contains("\"attempt\":1"), json);
    }


    /** #105: missing engine jar fails closed by default. */
    @Test
    void missingEngineJarFailsClosedByDefault() {
        BattleManager manager = manager();
        manager.engineJar = Path.of("/nonexistent/battle-engine.jar");
        manager.allowInProcessBattles = false;
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());
        Robot robot1 = new Robot(battle.getRobot1(), "test.A",
                "http://x/test.A_1.0.jar");
        Robot robot2 = new Robot(battle.getRobot2(), "test.B",
                "http://x/test.B_1.0.jar");

        manager.runBattleExecution(battle, robot1, robot2);

        assertTrue(captureBattleFailed().toJson()
                .contains("\"failure_reason\":\"engine_unavailable\""));
        assertFalse(BattleManager.allowInProcessFromEnv(java.util.Map.of()));
        assertFalse(BattleManager.allowInProcessFromEnv(
                java.util.Map.of("BATTLE_ALLOW_IN_PROCESS_BATTLES", "yes")));
        assertTrue(BattleManager.allowInProcessFromEnv(
                java.util.Map.of("BATTLE_ALLOW_IN_PROCESS_BATTLES", "true")));
    }


    /** Durable ack: callback fires after BattleFailed is sent. */
    @Test
    void terminalCallbackAfterBattleFailedSent() {
        when(robotRepository.findAllById(any()))
                .thenReturn(Collections.emptyList());
        BattleManager manager = manager();
        manager.robotLookupMaxAttempts = 1;
        java.util.concurrent.atomic.AtomicBoolean acked =
                new java.util.concurrent.atomic.AtomicBoolean();
        manager.runBattle(new Battle(UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()), () -> acked.set(true));
        assertTrue(acked.get());
        verify(messageSender).sendBattleFailedEvent(any());
    }

    /** Durable ack: no callback when the terminal signal fails. */
    @Test
    void noTerminalCallbackWhenBattleFailedSendFails() {
        when(robotRepository.findAllById(any()))
                .thenReturn(Collections.emptyList());
        doThrow(new RuntimeException("kafka down"))
                .when(messageSender).sendBattleFailedEvent(any());
        BattleManager manager = manager();
        manager.robotLookupMaxAttempts = 1;
        java.util.concurrent.atomic.AtomicBoolean acked =
                new java.util.concurrent.atomic.AtomicBoolean();
        manager.runBattle(new Battle(UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()), () -> acked.set(true));
        assertFalse(acked.get());
    }

    /** Duplicate delivery acks immediately (original still owns
     * the terminal signal). */
    @Test
    void duplicateBattleAcksImmediately() {
        BattleManager manager = manager();
        Battle battle = new Battle(UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID());
        assertTrue(manager.markSeen(battle.getId(), 1));
        java.util.concurrent.atomic.AtomicBoolean acked =
                new java.util.concurrent.atomic.AtomicBoolean();
        manager.runBattle(battle, () -> acked.set(true));
        assertTrue(acked.get());
        verifyNoInteractions(messageSender);
    }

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

    /** #155: the battle queue is bounded; excess work is rejected
     * instead of queueing unboundedly in heap. */
    @Test
    void battleExecutorQueueIsBounded() throws Exception {
        var executor = BattleManager.newBattleExecutor(1, 1);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                running.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(running.await(10, TimeUnit.SECONDS));
            executor.submit(() -> { });  // fills the 1-slot queue
            assertThrows(
                    java.util.concurrent.RejectedExecutionException.class,
                    () -> executor.submit(() -> { }));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    /** #155: seen-battle dedupe is capped, not a forever leak. */
    @Test
    void seenBattlesAreBoundedAndDeduped() {
        BattleManager manager = manager();
        manager.maxSeenBattles = 3;
        UUID first = UUID.randomUUID();
        assertTrue(manager.markSeen(first, 1));
        assertFalse(manager.markSeen(first, 1));
        for (int i = 0; i < 10; i++) {
            assertTrue(manager.markSeen(UUID.randomUUID(), 1));
        }
        assertTrue(manager.seenBattleCount() <= 3,
                "seen count " + manager.seenBattleCount());
    }

    /**
     * Attempt fencing (private-ladder battle retry): a retry
     * attempt supersedes a queued attempt, the superseded attempt
     * never starts, and once an attempt has started no later
     * attempt is accepted (no reroll after start). An
     * infra-before-start release lets exactly the next attempt in.
     */
    @Test
    void attemptFencingPreventsRerollAfterStart() {
        BattleManager manager = manager();
        UUID battleId = UUID.randomUUID();

        assertTrue(manager.markSeen(battleId, 1));
        assertFalse(manager.markSeen(battleId, 1));  // duplicate
        // Retry supersedes the still-queued first attempt.
        assertTrue(manager.markSeen(battleId, 2));
        assertFalse(manager.tryMarkStarted(battleId, 1));
        assertTrue(manager.tryMarkStarted(battleId, 2));
        assertFalse(manager.tryMarkStarted(battleId, 2));
        // Started: no later attempt may rerun this battle.
        assertFalse(manager.markSeen(battleId, 3));

        // Infra failure before start releases the fence for the
        // next attempt only; the failed attempt stays deduped.
        manager.releaseForRetry(battleId, 2);
        assertFalse(manager.markSeen(battleId, 2));
        assertTrue(manager.markSeen(battleId, 3));
        assertTrue(manager.tryMarkStarted(battleId, 3));
    }

    /**
     * No-reroll on redelivery: a battle whose durable started
     * marker exists (runner died mid-battle, Kafka redelivered)
     * forfeits instead of re-running with a fresh seed.
     */
    @Test
    void redeliveryAfterStartForfeitsInsteadOfRerunning() {
        Battle battle = new Battle(UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), null, null, "pkg.Alpha",
                "pkg.Beta", 10);
        startedStore.claim(battle.getId(), 1);
        java.util.concurrent.atomic.AtomicBoolean acked =
                new java.util.concurrent.atomic.AtomicBoolean();

        manager().runBattle(battle, () -> acked.set(true));

        org.mockito.ArgumentCaptor<BattleFinishedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(
                        BattleFinishedEvent.class);
        verify(messageSender).sendBattleFinishedEvent(captor.capture());
        verify(messageSender, never()).sendBattleFailedEvent(any());
        String json = captor.getValue().toJson();
        assertTrue(json.contains("redelivered_after_start"), json);
        assertTrue(json.contains("\"forfeit\":true"), json);
        assertTrue(acked.get());
    }

    /**
     * Marker store down at execution start: fail closed as
     * infra-before-start (retryable), never run unmarked.
     */
    @Test
    void startedMarkerFailureFailsClosedBeforeStart() {
        Battle battle = new Battle(UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), null, null, "pkg.Alpha",
                "pkg.Beta", 10);
        startedStore.failClaim = true;
        Robot robot1 = new Robot(battle.getRobot1(), "pkg.Alpha",
                "http://x/pkg.Alpha_1.0.jar");
        Robot robot2 = new Robot(battle.getRobot2(), "pkg.Beta",
                "http://x/pkg.Beta_1.0.jar");

        manager().runBattleExecution(battle, robot1, robot2);

        assertTrue(captureBattleFailed().toJson().contains(
                "started_marker_unavailable"));
    }
}
