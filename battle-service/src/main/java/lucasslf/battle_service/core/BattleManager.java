package lucasslf.battle_service.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_engine.BattleEngine;
import lucasslf.battle_engine.RobotFaultException;
import lucasslf.battle_engine.RobotSpec;
import lucasslf.battle_engine.recording.RecordingWriter;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.BattleFailedEvent;
import lucasslf.battle_service.event.BattleFinishedEvent;
import lucasslf.battle_service.infra.BufferingRecordingWriter;
import lucasslf.battle_service.infra.KafkaSender;
import lucasslf.battle_service.infra.RecordingStore;
import lucasslf.battle_service.infra.RobotDownloader;
import lucasslf.battle_service.infra.StartedBattleStore;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Component
@lucasslf.battle_service.RunnerRole
public class BattleManager {

    private static final Logger log =
            LoggerFactory.getLogger(BattleManager.class);

    private final RobotRepository robotRepository;
    private final KafkaSender messageSender;
    private final RecordingStore recordingStore;
    private final StartedBattleStore startedBattleStore;

    public BattleManager(RobotRepository robotRepository,
                         KafkaSender messageSender,
                         RecordingStore recordingStore,
                         StartedBattleStore startedBattleStore) {
        this.robotRepository = robotRepository;
        this.messageSender = messageSender;
        this.recordingStore = recordingStore;
        this.startedBattleStore = startedBattleStore;
    }

    /**
     * Base battle config: 800x600, 50 rounds by default.
     * Package-visible so tests can run a short battle instead.
     * Never used as-is for a battle: {@link #configForBattle}
     * derives a per-battle copy with the battle's rounds and a
     * fresh secret seed, so this base seed is never reused.
     */
    BattleConfig battleConfig = BattleConfig.defaults();

    /** CSPRNG for per-battle secret seeds (thread-safe). */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * The config for one battle: the base config with the battle's
     * round count (when set) and a fresh secret seed drawn from
     * {@link SecureRandom} for this battle only. withRounds carries
     * the base seed over, so withSeed must follow it — every battle
     * (sandbox and in-process alike) gets its own seed, never
     * visible to a robot and never reused.
     */
    BattleConfig configForBattle(Battle battle) {
        BattleConfig config = battle.getRounds() != null && battle.getRounds() > 0
                ? battleConfig.withRounds(battle.getRounds())
                : battleConfig;
        return config.withSeed(SECURE_RANDOM.nextLong());
    }

    // Bounded pool + bounded queue (#155/#163): see
    // newBattleExecutor below; a full queue rejects loudly
    // instead of dropping silently or growing memory.

    static int concurrencyFromEnv(Map<String, String> env) {
        String value = env.get("BATTLE_CONCURRENCY");
        if (value == null || value.isBlank()) {
            return 2;
        }
        try {
            return Math.max(1, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            log.warn("Ignoring invalid BATTLE_CONCURRENCY=" + value
                    + ", using 2");
            return 2;
        }
    }

    /**
     * Battles run on a bounded pool with a bounded queue (#155):
     * the scheduler can emit many BattleCreated events at once, and
     * one thread per battle let dozens run concurrently on the
     * 2-vCPU host (load 22, GC thrashing, recording endpoint
     * starved). Extra battles queue up to BATTLE_QUEUE_CAPACITY
     * (default 512, matching championship-service's global pending
     * cap); beyond that the battle is rejected loudly instead of
     * queueing unboundedly in heap. BATTLE_CONCURRENCY overrides
     * the pool size default of 2.
     */
    private final ExecutorService battleExecutor = newBattleExecutor(
            concurrencyFromEnv(System.getenv()),
            envInt("BATTLE_QUEUE_CAPACITY", 512));

    static ExecutorService newBattleExecutor(
            int concurrency, int queueCapacity) {
        int threads = Math.max(1, concurrency);
        return new ThreadPoolExecutor(
                threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(1, queueCapacity)),
                runnable -> {
                    Thread thread = new Thread(runnable, "battle-worker");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static int envInt(String name, int fallback) {
        try {
            return Integer.parseInt(
                    System.getenv().getOrDefault(name, "")
                            .trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // Battles already accepted by this process, fenced by attempt
    // number (private-ladder battle retry): a duplicate
    // BattleCreated delivery must not run (and record) the same
    // battle twice, and a bounded retry (same battle id,
    // attempt+1) may only supersede an attempt that has not
    // started. Once an attempt starts, every later attempt is
    // rejected — no reroll after start. An infra failure before
    // start releases the fence (releaseForRetry) so the next
    // attempt can be accepted. Bounded (#155): entries older than
    // the TTL expire and the map is capped, so a long-lived
    // runner does not leak one entry per battle forever. The
    // championship recorder remains the durable dedupe, and
    // BattleCreated is keyed by battle id so attempts of one
    // battle reach the same runner replica.
    private static final class SeenBattle {
        int attempt;
        boolean started;
        long acceptedAt;

        SeenBattle(int attempt, long acceptedAt) {
            this.attempt = attempt;
            this.acceptedAt = acceptedAt;
        }
    }

    private final Map<UUID, SeenBattle> seenBattles =
            new ConcurrentHashMap<>();
    int maxSeenBattles = 10_000;
    long seenBattleTtlMillis = Duration.ofHours(24).toMillis();

    /**
     * True when this attempt is accepted: a new battle, or a
     * higher attempt superseding one that never started.
     * Duplicates, superseded attempts, and any attempt after the
     * battle started are rejected.
     */
    boolean markSeen(UUID battleId, int attempt) {
        long now = System.currentTimeMillis();
        boolean[] accepted = {false};
        seenBattles.compute(battleId, (id, seen) -> {
            if (seen == null) {
                accepted[0] = true;
                return new SeenBattle(attempt, now);
            }
            if (!seen.started && attempt > seen.attempt) {
                seen.attempt = attempt;
                seen.acceptedAt = now;
                accepted[0] = true;
            }
            return seen;
        });
        if (accepted[0] && seenBattles.size() > maxSeenBattles) {
            pruneSeenBattles(now);
        }
        return accepted[0];
    }

    /**
     * Execution fence: true only for the currently accepted
     * attempt, exactly once. A queued attempt superseded by a
     * retry fails here and never runs; the winning attempt marks
     * the battle started, after which markSeen rejects every
     * further attempt.
     */
    boolean tryMarkStarted(UUID battleId, int attempt) {
        boolean[] started = {false};
        seenBattles.compute(battleId, (id, seen) -> {
            if (seen == null) {
                SeenBattle created = new SeenBattle(
                        attempt, System.currentTimeMillis());
                created.started = true;
                started[0] = true;
                return created;
            }
            if (!seen.started && seen.attempt == attempt) {
                seen.started = true;
                started[0] = true;
            }
            return seen;
        });
        return started[0];
    }

    /**
     * Infra failure before start: the battle never ran, so clear
     * the started fence for this attempt. The attempt number
     * stays recorded, so a duplicate of the failed attempt is
     * still rejected and only attempt+1 (the bounded retry) is
     * accepted.
     */
    void releaseForRetry(UUID battleId, int attempt) {
        releaseSeenForRetry(battleId, attempt);
        try {
            startedBattleStore.release(battleId, attempt);
        } catch (RuntimeException e) {
            // Marker stays started: the retry will forfeit
            // instead of rerun. Conservative, never a reroll.
            log.error("ERROR: could not release started marker "
                    + "for battle " + battleId + ": " + e);
        }
    }

    private void releaseSeenForRetry(UUID battleId, int attempt) {
        seenBattles.computeIfPresent(battleId, (id, seen) -> {
            if (seen.attempt == attempt) {
                seen.started = false;
            }
            return seen;
        });
    }

    private void pruneSeenBattles(long now) {
        long cutoff = now - seenBattleTtlMillis;
        seenBattles.entrySet().removeIf(
                entry -> entry.getValue().acceptedAt < cutoff);
        while (seenBattles.size() > maxSeenBattles) {
            UUID oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<UUID, SeenBattle> entry
                    : seenBattles.entrySet()) {
                if (entry.getValue().acceptedAt < oldestAt) {
                    oldestAt = entry.getValue().acceptedAt;
                    oldest = entry.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            seenBattles.remove(oldest);
        }
    }

    int seenBattleCount() {
        return seenBattles.size();
    }

    /**
     * Robot lookup retries: a BattleCreated event can arrive before
     * the RobotCreated events for its robots have been consumed (the
     * two topics are consumed independently, with no ordering between
     * them), so a robot missing from the repository on the first
     * lookup may just not be there YET — it happened in CI run #58
     * on PR #31. 5 attempts, 2s apart: about 8s of waiting before
     * the battle is failed. Package-visible so tests can shrink
     * the wait; the production defaults must stay as set here.
     */
    int robotLookupMaxAttempts = 5;
    long robotLookupRetryDelayMillis = 2000;

    /**
     * Battle-runner slice 1: battles run in a sandbox JVM (see
     * SandboxBattleRunner), not in this process. Package-visible so
     * tests can point at a missing jar and exercise the fallback.
     */
    Path engineJar = SandboxConfig.engineJarFromEnv(System.getenv());

    /**
     * Fail-closed (#105): in-process battles (robot code sharing
     * this JVM) require explicit opt-in via
     * BATTLE_ALLOW_IN_PROCESS_BATTLES=true, for dev/tests only.
     * Default false: a missing engine jar fails the battle loudly
     * instead of silently downgrading isolation.
     */
    boolean allowInProcessBattles =
            allowInProcessFromEnv(System.getenv());

    static boolean allowInProcessFromEnv(Map<String, String> env) {
        return "true".equalsIgnoreCase(
                env.getOrDefault("BATTLE_ALLOW_IN_PROCESS_BATTLES", "")
                        .trim());
    }
    // Deadline scales with rounds: max(base, rounds * perRound).
    // A flat cap killed 35-round main-division battles (~320s
    // observed) at the 180s base sized for 10-round access battles.
    Duration battleDeadline = SandboxConfig.deadlineFromEnv(System.getenv());
    Duration battleDeadlinePerRound =
            SandboxConfig.deadlinePerRoundFromEnv(System.getenv());
    String sandboxXmx = SandboxConfig.xmxFromEnv(System.getenv());
    List<String> sandboxJvmFlags =
            SandboxConfig.jvmFlagsFromEnv(System.getenv());
    // Slice 5 + #85 OS hardening: per-battle leased UID pool,
    // network namespace, process-group descendant kill, disk
    // quota, seccomp verification (BATTLE_SANDBOX_UID /
    // BATTLE_SANDBOX_UID_COUNT / BATTLE_SANDBOX_NETNS /
    // BATTLE_SANDBOX_ISOLATION).
    Integer sandboxUid = SandboxConfig.sandboxUidFromEnv(System.getenv());
    int sandboxUidCount =
            SandboxConfig.sandboxUidCountFromEnv(System.getenv());
    SandboxConfig.NetnsMode sandboxNetnsMode =
            SandboxConfig.netnsModeFromEnv(System.getenv());
    SandboxConfig.IsolationMode sandboxIsolationMode =
            SandboxConfig.isolationModeFromEnv(System.getenv());

    /**
     * Startup self-test: probe the sandbox isolation chain once
     * and log what is actually in effect (UID lease pool, netns,
     * process group, prlimit, disk cap, seccomp), including loud
     * warnings for anything unavailable on this platform.
     * Battles reuse the verified plan. With
     * BATTLE_SANDBOX_ISOLATION=required, missing required
     * controls fail startup closed instead of degrading.
     */
    @jakarta.annotation.PostConstruct
    void logSandboxIsolation() {
        SandboxBattleRunner.IsolationPlan plan =
                SandboxBattleRunner.isolationPlan(sandboxUid,
                        sandboxUidCount, sandboxNetnsMode, battleDeadline);
        if (sandboxIsolationMode
                        == SandboxConfig.IsolationMode.REQUIRED
                && !plan.missingRequiredControls().isEmpty()) {
            throw new IllegalStateException(
                    SandboxConfig.ISOLATION_ENV
                            + "=required but missing required controls "
                            + plan.missingRequiredControls() + " ("
                            + plan.summary()
                            + "); refusing to start runner with "
                            + "degraded sandbox isolation");
        }
    }

    public void runBattle(Battle battle) {
        runBattle(battle, () -> { });
    }

    /**
     * Run one battle, invoking {@code onTerminalSignalSent} only
     * after its BattleFinished/BattleFailed event has been durably
     * sent (or the delivery is a duplicate/superseded attempt that
     * needs no signal). KafkaConsumer passes the record ack here:
     * acking on queue-submit lost queued battles whenever a deploy
     * recreated battle-runner, leaving phantom pending records
     * pinning the scheduler cap until stale expiry. Withholding
     * the ack makes Kafka redeliver the battle to the new runner.
     * If the terminal signal itself cannot be sent, the callback
     * is not invoked, so the battle is redelivered instead of lost.
     */
    public void runBattle(Battle battle,
                          Runnable onTerminalSignalSent) {
        if (!markSeen(battle.getId(), battle.getAttempt())) {
            log.info("Ignoring duplicate/superseded battle "
                    + battle.getId() + " attempt "
                    + battle.getAttempt());
            onTerminalSignalSent.run();
            return;
        }
        // Durable no-reroll fence: a redelivery after the battle
        // started (runner recreated mid-battle) must forfeit,
        // never re-run with a fresh seed. Checked before robot
        // lookup/jar verification so those infra paths cannot
        // turn a started battle into a retryable failure.
        try {
            if (startedBattleStore.isStarted(battle.getId())) {
                forfeitRedeliveredAfterStart(battle,
                        onTerminalSignalSent);
                return;
            }
        } catch (RuntimeException e) {
            // Claim at execution start fails closed, so a peek
            // failure here cannot let a reroll through.
            log.warn("Started-marker peek failed for battle "
                    + battle.getId() + ": " + e);
        }
        log.info("Preparing battle "+battle);
        List<UUID> robot_ids = new ArrayList<UUID>(){{
            add(battle.getRobot1()); add(battle.getRobot2());}};

        // A robot missing from the repository is retried a few times
        // before the battle is failed (see robotLookupMaxAttempts):
        // it may only be missing because its RobotCreated event has
        // not been consumed yet, and a battle failed for that reason
        // sends no BattleFinished event, leaving the championship
        // waiting forever for a result that never comes.
        Map<UUID, Robot> robotMap = new HashMap<UUID, Robot>();
        // Slice 5 entries: a specific version's jar URL travels with
        // the battle, so no repository lookup (which only knows each
        // robot's active version) is needed for those sides.
        if (battle.getRobot1Url() != null) {
            robotMap.put(battle.getRobot1(), new Robot(
                    battle.getRobot1(), battle.getRobot1Name(),
                    battle.getRobot1Url(), battle.getRobot1JarSha256()));
        }
        if (battle.getRobot2Url() != null) {
            robotMap.put(battle.getRobot2(), new Robot(
                    battle.getRobot2(), battle.getRobot2Name(),
                    battle.getRobot2Url(), battle.getRobot2JarSha256()));
        }
        for (int attempt = 1; attempt <= robotLookupMaxAttempts; attempt++) {
            if (robotMap.containsKey(battle.getRobot1())
                    && robotMap.containsKey(battle.getRobot2())) {
                break;
            }
            Iterable<Robot> robots = robotRepository.findAllById(robot_ids);
            for (Robot robot : robots) {
                robotMap.putIfAbsent(robot.getId(), robot);
            }
            if (robotMap.containsKey(battle.getRobot1())
                    && robotMap.containsKey(battle.getRobot2())) {
                break;
            }
            if (attempt < robotLookupMaxAttempts) {
                UUID missingId = robotMap.containsKey(battle.getRobot1())
                        ? battle.getRobot2() : battle.getRobot1();
                log.info("Robot " + missingId
                        + " not found in repository; retrying (attempt "
                        + attempt + "/" + robotLookupMaxAttempts + ")...");
                try {
                    Thread.sleep(robotLookupRetryDelayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.info("BATTLE " + battle
                            + " FAILED! Robot lookup interrupted; skipping battle.");
                    ackIfSent(notifyBattleFailed(battle, "robot_lookup_failed"),
                            onTerminalSignalSent);
                    return;
                }
            }
        }

        Robot robot1 = robotMap.get(battle.getRobot1());
        Robot robot2 = robotMap.get(battle.getRobot2());
        if (robot1 == null || robot2 == null) {
            // A robot missing from the repository after all retries
            // (e.g. its RobotCreated event was never seen) used to
            // throw a NullPointerException here, which the Kafka
            // consumer retried forever (CI run #38). Fail the battle
            // cleanly instead: log it, run nothing, send no
            // BattleFinished event.
            UUID missingId = robot1 == null ? battle.getRobot1() : battle.getRobot2();
            log.info("BATTLE " + battle + " FAILED! Robot " + missingId
                    + " not found in repository; skipping battle.");
            ackIfSent(notifyBattleFailed(battle, "robot_lookup_failed"),
                    onTerminalSignalSent);
            return;
        }

        // Battles run on their own thread, as before: the Kafka consumer
        // must not block for a whole battle. Each battle spawns a
        // sandbox JVM (battle-runner slice 1); robot code no longer
        // runs in this process.
        // Download entry jars that are not on disk yet (legacy robots
        // were downloaded on RobotCreated). Serialized so concurrent
        // battles sharing a version do not write the same file.
        try {
            // Slice 3: verify jar bytes against the recorded hash
            // before any execution path (sandbox or in-process).
            // The hash on BattleCreated wins (exact version); the
            // repository robot's hash (from RobotCreated) covers
            // legacy battles resolved by lookup.
            ensureJarVerified(robot1, battle.getRobot1JarSha256());
            ensureJarVerified(robot2, battle.getRobot2JarSha256());
        } catch (IOException | RuntimeException e) {
            // Jar download/hash verification failed before any
            // robot code ran: transient infra from the battle's
            // point of view, retryable (bounded upstream).
            log.info("BATTLE " + battle + " FAILED! " + e.getMessage());
            ackIfSent(notifyBattleFailed(battle, "jar_unavailable"),
                    onTerminalSignalSent);
            return;
        }
        try {
            battleExecutor.submit(() -> {
                try {
                    runBattleExecution(battle, robot1, robot2,
                            onTerminalSignalSent);
                } catch (RuntimeException e) {
                    // No ack: the terminal signal was not durably
                    // sent, so Kafka must redeliver this battle
                    // rather than leave it pending forever.
                    log.error("ERROR: battle " + battle.getId()
                            + " failed to report a terminal signal; "
                            + "leaving BattleCreated unacked for "
                            + "redelivery", e);
                }
            });
        } catch (RejectedExecutionException e) {
            // Queue full (#155): drop loudly and report the
            // infra-before-start failure; the bounded retry
            // (attempt+1, after backoff) is accepted by the fence
            // once the queue has had time to drain. The attempt
            // number stays recorded so a duplicate of this attempt
            // cannot queue twice.
            System.err.println("BATTLE " + battle
                    + " REJECTED: battle queue full; not queued");
            ackIfSent(notifyBattleFailed(battle, "queue_full"),
                    onTerminalSignalSent);
        }
    }

    /**
     * Runs one battle and sends the BattleFinished event. Normally
     * the battle runs in a sandbox JVM (SandboxBattleRunner). Only
     * when the engine jar is missing AND in-process mode was
     * explicitly allowed does it run in-process, loudly:
     * production images always carry the jar at BATTLE_ENGINE_JAR.
     */
    void runBattleExecution(Battle battle, Robot robot1, Robot robot2) {
        runBattleExecution(battle, robot1, robot2, () -> { });
    }

    void runBattleExecution(Battle battle, Robot robot1, Robot robot2,
                            Runnable onTerminalSignalSent) {
        if (!tryMarkStarted(battle.getId(), battle.getAttempt())) {
            // Superseded by a retry attempt while queued, or a
            // duplicate execution: never run the same battle twice.
            // This attempt needs no terminal signal of its own.
            log.info("Skipping superseded battle " + battle.getId()
                    + " attempt " + battle.getAttempt());
            onTerminalSignalSent.run();
            return;
        }
        boolean claimed;
        try {
            claimed = startedBattleStore.claim(
                    battle.getId(), battle.getAttempt());
        } catch (RuntimeException e) {
            // Fail closed: without a durable marker a crash
            // mid-battle could reroll on redelivery. Infra
            // before start, retryable, no result.
            log.error("ERROR: started marker unavailable for "
                    + "battle " + battle.getId() + ": " + e);
            releaseSeenForRetry(battle.getId(), battle.getAttempt());
            ackIfSent(notifyBattleFailed(
                    battle, "started_marker_unavailable"),
                    onTerminalSignalSent);
            return;
        }
        if (!claimed) {
            // Another runner/process already started this
            // battle: forfeit, never re-run.
            forfeitRedeliveredAfterStart(battle, robot1, robot2,
                    onTerminalSignalSent);
            return;
        }
        if (!Files.isRegularFile(engineJar)) {
            if (!allowInProcessBattles) {
                log.error("ERROR: engine jar " + engineJar
                        + " not found and in-process battles are not"
                        + " allowed (BATTLE_ALLOW_IN_PROCESS_BATTLES"
                        + " unset); battle " + battle.getId()
                        + " FAILED without running robot code");
                releaseForRetry(battle.getId(), battle.getAttempt());
                ackIfSent(notifyBattleFailed(
                        battle, "engine_unavailable"),
                        onTerminalSignalSent);
                return;
            }
            log.warn("WARNING: engine jar " + engineJar
                    + " not found; running battle " + battle.getId()
                    + " IN-PROCESS (explicitly allowed dev/test mode —"
                    + " robot code shares the battle-service JVM)");
            runBattleInProcess(battle, robot1, robot2,
                    onTerminalSignalSent);
            return;
        }
        BattleConfig config = configForBattle(battle);
        SandboxBattleRunner runner = new SandboxBattleRunner(
                engineJar, battleDeadline, battleDeadlinePerRound,
                sandboxXmx, recordingStore, sandboxUid, sandboxUidCount,
                sandboxNetnsMode, sandboxIsolationMode, sandboxJvmFlags);
        List<BattleResult> results;
        try {
            results = runner.run(battle.getId(),
                    Paths.get(RobotDownloader.BASE_DIR, robot1.getFileName()),
                    Paths.get(RobotDownloader.BASE_DIR, robot2.getFileName()),
                    config);
        } catch (BattleFailureException e) {
            handleBattleFailure(battle, robot1, robot2, config.rounds(), e,
                    onTerminalSignalSent);
            return;
        } catch (IOException e) {
            // Unclassified sandbox failure after acceptance: never
            // void the battle — double forfeit.
            handleBattleFailure(battle, robot1, robot2, config.rounds(),
                    BattleFailureException.unattributable(
                            "sandbox_failure", e.getMessage()),
                    onTerminalSignalSent);
            return;
        }
        sendBattleFinished(battle, results.get(0), results.get(1));
        onTerminalSignalSent.run();
    }


    /**
     * Redelivery after start: the battle already ran (or is
     * running) under a previous delivery and its outcome is
     * unknowable here, so it finishes as a double forfeit —
     * the no-reroll rule. Championship dedupe keeps whichever
     * terminal signal lands first.
     */
    private void forfeitRedeliveredAfterStart(
            Battle battle, Runnable onTerminalSignalSent) {
        forfeitRedeliveredAfterStart(battle,
                nameFor(battle.getRobot1Name(), battle.getRobot1()),
                nameFor(battle.getRobot2Name(), battle.getRobot2()),
                onTerminalSignalSent);
    }

    private void forfeitRedeliveredAfterStart(
            Battle battle, Robot robot1, Robot robot2,
            Runnable onTerminalSignalSent) {
        forfeitRedeliveredAfterStart(battle, displayName(robot1),
                displayName(robot2), onTerminalSignalSent);
    }

    private void forfeitRedeliveredAfterStart(
            Battle battle, String name1, String name2,
            Runnable onTerminalSignalSent) {
        int rounds = battle.getRounds() != null
                && battle.getRounds() > 0
                ? battle.getRounds() : battleConfig.rounds();
        String battleId = battle.getId().toString();
        log.info("BATTLE " + battle
                + " REDELIVERED AFTER START: double forfeit, "
                + "never re-run");
        sendBattleFinished(battle,
                BattleResult.forfeitLoser(battleId, name1, rounds,
                        "redelivered_after_start"),
                BattleResult.forfeitLoser(battleId, name2, rounds,
                        "redelivered_after_start"));
        onTerminalSignalSent.run();
    }

    private String nameFor(String eventName, UUID robotId) {
        if (eventName != null && !eventName.isBlank()) {
            return eventName;
        }
        try {
            return robotRepository.findById(robotId)
                    .map(BattleManager::displayName)
                    .orElseGet(robotId::toString);
        } catch (RuntimeException e) {
            return robotId.toString();
        }
    }

    /**
     * Forfeit semantics (adversarial review 2026-12-04): infra
     * failure before sandbox start records no result and stays
     * retryable — reported as BattleFailed so championship-service
     * can schedule a bounded private-ladder retry (public/agent
     * battles keep their expiry semantics). Robot-caused or
     * unattributable failure after start finishes the battle
     * with a forfeit result — a losing robot cannot crash, flood,
     * or garble its way to a void/reroll.
     */
    void handleBattleFailure(Battle battle, Robot robot1, Robot robot2,
                             int rounds, BattleFailureException failure) {
        handleBattleFailure(battle, robot1, robot2, rounds, failure,
                () -> { });
    }

    void handleBattleFailure(Battle battle, Robot robot1, Robot robot2,
                             int rounds, BattleFailureException failure,
                             Runnable onTerminalSignalSent) {
        if (failure.kind()
                == BattleFailureException.Kind.INFRA_BEFORE_START) {
            log.info("BATTLE " + battle
                    + " INFRA FAILURE BEFORE START (retryable, no result): "
                    + failure.getMessage());
            releaseForRetry(battle.getId(), battle.getAttempt());
            ackIfSent(notifyBattleFailed(battle, failure.reason()),
                    onTerminalSignalSent);
            return;
        }
        String battleId = battle.getId().toString();
        String name1 = displayName(robot1);
        String name2 = displayName(robot2);
        BattleResult result1;
        BattleResult result2;
        if (failure.faultRobotIndex() == 0) {
            result1 = BattleResult.forfeitLoser(
                    battleId, name1, rounds, failure.reason());
            result2 = BattleResult.forfeitWinner(battleId, name2, rounds);
        } else if (failure.faultRobotIndex() == 1) {
            result1 = BattleResult.forfeitWinner(battleId, name1, rounds);
            result2 = BattleResult.forfeitLoser(
                    battleId, name2, rounds, failure.reason());
        } else {
            result1 = BattleResult.forfeitLoser(
                    battleId, name1, rounds, failure.reason());
            result2 = BattleResult.forfeitLoser(
                    battleId, name2, rounds, failure.reason());
        }
        log.info("BATTLE " + battle + " FORFEIT ("
                + failure.kind() + ", fault="
                + failure.faultRobotIndex() + ", reason="
                + failure.reason() + "): " + failure.getMessage());
        sendBattleFinished(battle, result1, result2);
        onTerminalSignalSent.run();
    }

    /**
     * Name recorded on forfeit results. Normal results carry the
     * engine identity (full classname, e.g. lucasslf.Augur), so
     * forfeits must too — the short display name (Augur) made
     * failure-path records look like a different robot. Derive
     * the classname from the downloaded jar's properties (the
     * same source the engine/validator bind to); fall back to
     * the filename-derived name, then the display name.
     */
    static String displayName(Robot robot) {
        try {
            return SandboxBattleRunner.robotClassName(
                    Paths.get(RobotDownloader.BASE_DIR,
                            robot.getFileName()));
        } catch (Exception e) {
            // Jar missing/unreadable (e.g. unloadable_jar forfeit):
            // filename prefix is classname_version for legacy
            // uploads, display name otherwise.
            try {
                String fromFile = robot.getRobocodeName();
                if (fromFile != null && fromFile.contains(".")) {
                    return fromFile;
                }
            } catch (RuntimeException ignored) {
                // fall through to display name
            }
        }
        if (robot.getName() != null && !robot.getName().isBlank()) {
            return robot.getName();
        }
        return String.valueOf(robot.getId());
    }

    /**
     * Report an infra-before-start failure (no robot code ran, no
     * result) so championship-service can schedule a bounded
     * retry. Returns whether the signal was durably sent; the
     * caller acks BattleCreated only then, so an undeliverable
     * signal leaves the battle unacked for Kafka redelivery
     * instead of pending forever.
     */
    boolean notifyBattleFailed(Battle battle, String reason) {
        try {
            messageSender.sendBattleFailedEvent(new BattleFailedEvent(
                    battle.getChampionshipId(), battle.getId(),
                    battle.getRobot1(), battle.getRobot2(),
                    battle.getAttempt(), reason));
            return true;
        } catch (RuntimeException e) {
            log.error("ERROR: could not report BattleFailed for battle "
                    + battle.getId() + " (" + reason + "): " + e);
            return false;
        }
    }

    private static void ackIfSent(boolean sent,
                                  Runnable onTerminalSignalSent) {
        if (sent) {
            onTerminalSignalSent.run();
        }
    }

    private void sendBattleFinished(Battle battle, BattleResult result1,
                                    BattleResult result2) {
        BattleFinishedEvent event = new BattleFinishedEvent(
                battle.getChampionshipId(), battle.getRobot1(), battle.getRobot2(),
                result1, result2);
        messageSender.sendBattleFinishedEvent(event);
    }

    /**
     * Dev/test fallback: runs one battle in-process on the lean
     * engine. The two robots' jars (already downloaded into
     * {@code robots/} by RobotDownloader) load through the engine's
     * RobotLoader — existing jars run unchanged. The recording is
     * stored through {@link RecordingStore} when one is wired in;
     * without one (unit tests) it is discarded. Recording storage
     * is best-effort and runs after the results are computed, so a
     * recording failure can never lose the BattleFinished event.
     */
    private static final Object JAR_DOWNLOAD_LOCK = new Object();

    static void verifyJarHash(Robot robot, String battleJarSha256)
            throws IOException {
        String expected = battleJarSha256 != null
                ? battleJarSha256 : robot.getJarSha256();
        JarHashVerifier.verify(
                Paths.get(RobotDownloader.BASE_DIR, robot.getFileName()),
                expected,
                robot.getName() + " (" + robot.getId() + ")");
    }

    /**
     * Download (if needed) and hash-verify one jar. A cached jar
     * that fails verification is evicted and re-downloaded once
     * (#162): previously the poisoned cache entry failed every
     * battle for that version until the runner restarted.
     */
    static void ensureJarVerified(Robot robot, String battleJarSha256)
            throws IOException {
        ensureJarDownloaded(robot);
        try {
            verifyJarHash(robot, battleJarSha256);
        } catch (IOException mismatch) {
            Path cached = Paths.get(
                    RobotDownloader.BASE_DIR, robot.getFileName());
            System.err.println("WARNING: cached jar " + cached
                    + " failed verification (" + mismatch.getMessage()
                    + "); evicting and re-downloading once");
            synchronized (JAR_DOWNLOAD_LOCK) {
                Files.deleteIfExists(cached);
            }
            ensureJarDownloaded(robot);
            verifyJarHash(robot, battleJarSha256);
        }
    }

    static void ensureJarDownloaded(Robot robot) {
        Path cached = Paths.get(
                RobotDownloader.BASE_DIR, robot.getFileName());
        if (Files.exists(cached)) {
            RobotDownloader.touchCachedJar(cached);
            return;
        }
        synchronized (JAR_DOWNLOAD_LOCK) {
            if (!Files.exists(Paths.get(
                    RobotDownloader.BASE_DIR, robot.getFileName()))) {
                RobotDownloader.downloadRobot(robot);
            }
        }
    }

    void runBattleInProcess(Battle battle, Robot robot1, Robot robot2,
                            Runnable onTerminalSignalSent) {
        List<RobotSpec> specs = List.of(
                RobotSpec.fromJar(Paths.get(RobotDownloader.BASE_DIR, robot1.getFileName())),
                RobotSpec.fromJar(Paths.get(RobotDownloader.BASE_DIR, robot2.getFileName())));
        RecordingWriter recording = recordingStore == null
                ? discardingRecording()
                : new BufferingRecordingWriter(battle.getId(), recordingStore);
        List<lucasslf.battle_engine.BattleResult> results;
        try {
            BattleConfig config = configForBattle(battle);
            BattleEngine engine = new BattleEngine(battle.getId(), config, recording);
            results = engine.runBattle(specs);
        } catch (RobotFaultException e) {
            // Dev/test fallback only, but same forfeit semantics:
            // a load/re-instantiation failure forfeits the culprit
            // alone (named by index, mirror pairings included).
            handleBattleFailure(battle, robot1, robot2,
                    battleConfig.rounds(),
                    BattleFailureException.robotFault(
                            e.robotIndex(), e.reason(),
                            String.valueOf(e.getMessage())),
                    onTerminalSignalSent);
            return;
        } catch (OutOfMemoryError e) {
            // Shared-heap exhaustion (F2): no score-so-far is
            // known in-process, so a tracked double forfeit —
            // and the Error must not escape and kill the
            // battle-service thread.
            handleBattleFailure(battle, robot1, robot2,
                    battleConfig.rounds(),
                    BattleFailureException.unattributable(
                            SandboxBattleRunner.HEAP_EXHAUSTION_REASON,
                            String.valueOf(e.getMessage())),
                    onTerminalSignalSent);
            return;
        } catch (IOException | RuntimeException e) {
            // Anything else after start is a double forfeit.
            // Never void.
            handleBattleFailure(battle, robot1, robot2,
                    battleConfig.rounds(),
                    BattleFailureException.unattributable(
                            "sandbox_crash",
                            String.valueOf(e.getMessage())),
                    onTerminalSignalSent);
            return;
        } finally {
            try {
                recording.close();
            } catch (Exception e) {
                log.warn("BATTLE " + battle + ": failed to close recording: " + e);
            }
        }
        if (results.size() != 2) {
            handleBattleFailure(battle, robot1, robot2,
                    battleConfig.rounds(),
                    BattleFailureException.unattributable("invalid_output",
                            "engine returned " + results.size() + " results"),
                    onTerminalSignalSent);
            return;
        }
        // The engine returns results in spec order (robot1, robot2), so
        // map positionally — not by robot name, which the old code did
        // and which breaks when a jar's file name and its robot class
        // disagree.
        sendBattleFinished(battle,
                toBattleResult(results.get(0)), toBattleResult(results.get(1)));
        onTerminalSignalSent.run();
    }

    /** Maps an engine result onto the BattleFinished payload (same fields, same meaning). */
    static BattleResult toBattleResult(lucasslf.battle_engine.BattleResult engineResult) {
        return new BattleResult(
                engineResult.battleId().toString(),
                engineResult.robotName(),
                engineResult.score(),
                engineResult.survival(),
                engineResult.survivalBonus(),
                engineResult.bulletDamage(),
                engineResult.ramDamageTimes2(),
                engineResult.ramBonus(),
                engineResult.firsts(),
                engineResult.seconds());
    }

    /** A recording writer that throws the recording away (unit tests without a store). */
    private static RecordingWriter discardingRecording() {
        return new RecordingWriter() {
            @Override
            public void writeEvent(String json) {
            }

            @Override
            public void close() {
            }
        };
    }
}
