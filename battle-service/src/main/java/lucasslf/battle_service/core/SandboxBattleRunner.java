package lucasslf.battle_service.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_service.infra.RecordingStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Battle-runner slice 1 (docs/battle-runner-service.md): robot code
 * no longer runs in the battle-service JVM. Each battle spawns a
 * fresh sandbox JVM running the engine jar's DemoBattle main, with
 * a scrubbed environment (no inherited env, so no Kafka/Mongo
 * credentials, no JAVA_TOOL_OPTIONS), a heap cap, and a wall-clock
 * deadline enforced with destroyForcibly. Stdout/stderr/recording
 * go to per-battle temp files with size caps; the supervisor
 * (this class) parses the BattleResult JSON lines, stores the
 * recording, and deletes the temp dir.
 *
 * <p>Slice 2: the supervisor validates the sandbox recording
 * ({@link RecordingValidator}) and recomputes the scores from its
 * events before accepting anything; sandbox stdout must match the
 * validated recording field for field, and the validated results
 * are what gets returned. An invalid recording fails the battle.
 *
 * <p>Containment, not trust: engine and robots still share the
 * sandbox JVM, so a tampering robot could fabricate a result
 * (design doc hard gate). What this slice removes is robot code's
 * access to battle-service credentials, heap, and lifetime.
 */
final class SandboxBattleRunner {

    static final String ENGINE_JAR_ENV = "BATTLE_ENGINE_JAR";
    static final String DEADLINE_ENV = "BATTLE_DEADLINE_SECONDS";
    static final String XMX_ENV = "BATTLE_SANDBOX_XMX";

    static final String DEFAULT_ENGINE_JAR = "/battle-engine.jar";
    static final long DEFAULT_DEADLINE_SECONDS = 180;
    static final String DEFAULT_XMX = "512m";

    static final long MAX_STDOUT_BYTES = 16L * 1024 * 1024;
    static final long MAX_STDERR_BYTES = 16L * 1024 * 1024;
    static final long MAX_RECORDING_BYTES = 256L * 1024 * 1024;
    private static final int STDERR_LOG_CHARS = 8192;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path engineJar;
    private final Duration deadline;
    private final String xmx;
    private final RecordingStore recordingStore;

    SandboxBattleRunner(Path engineJar, Duration deadline, String xmx,
                        RecordingStore recordingStore) {
        this.engineJar = engineJar;
        this.deadline = deadline;
        this.xmx = xmx;
        this.recordingStore = recordingStore;
    }

    static Path engineJarFromEnv(Map<String, String> env) {
        return Path.of(env.getOrDefault(ENGINE_JAR_ENV, DEFAULT_ENGINE_JAR));
    }

    static Duration deadlineFromEnv(Map<String, String> env) {
        String value = env.get(DEADLINE_ENV);
        if (value == null || value.isBlank()) {
            return Duration.ofSeconds(DEFAULT_DEADLINE_SECONDS);
        }
        try {
            long seconds = Long.parseLong(value.trim());
            if (seconds > 0) {
                return Duration.ofSeconds(seconds);
            }
        } catch (NumberFormatException ignored) {
            // fall through to the default
        }
        System.err.println("WARNING: ignoring invalid " + DEADLINE_ENV
                + "=" + value + ", using " + DEFAULT_DEADLINE_SECONDS + "s");
        return Duration.ofSeconds(DEFAULT_DEADLINE_SECONDS);
    }

    static String xmxFromEnv(Map<String, String> env) {
        String value = env.get(XMX_ENV);
        // Only a plain heap size (512m, 1g, ...) is accepted; anything
        // else could smuggle extra JVM flags into the sandbox.
        if (value != null && value.trim().matches("[0-9]+[kKmMgG]")) {
            return value.trim();
        }
        if (value != null && !value.isBlank()) {
            System.err.println("WARNING: ignoring invalid " + XMX_ENV
                    + "=" + value + ", using " + DEFAULT_XMX);
        }
        return DEFAULT_XMX;
    }

    /**
     * The sandbox environment: built from scratch, never inherited.
     * No credentials, no platform URLs, no JAVA_TOOL_OPTIONS (the
     * supervisor's heap settings must not leak into the sandbox).
     */
    static Map<String, String> scrubbedEnvironment(Path tempDir) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("HOME", tempDir.toString());
        env.put("TMPDIR", tempDir.toString());
        env.put("LANG", "C.UTF-8");
        return env;
    }

    static List<String> buildCommand(Path javaBinary, String xmx, Path engineJar,
                                     Path tempDir, UUID battleId,
                                     Path robotJar1, Path robotJar2,
                                     BattleConfig config, Path recordingFile) {
        List<String> command = new ArrayList<>(List.of(
                javaBinary.toString(),
                "-Xmx" + xmx,
                "-Djava.io.tmpdir=" + tempDir,
                "-jar", engineJar.toAbsolutePath().toString(),
                battleId.toString(),
                robotJar1.toAbsolutePath().toString(),
                robotJar2.toAbsolutePath().toString(),
                "--seed", Long.toString(config.seed()),
                "--rounds", Integer.toString(config.rounds()),
                "--width", Integer.toString(config.battlefieldWidth()),
                "--height", Integer.toString(config.battlefieldHeight())));
        if (recordingFile != null) {
            command.add("--recording");
            command.add(recordingFile.toAbsolutePath().toString());
        }
        return command;
    }

    /**
     * Parses BattleResult JSON lines from sandbox stdout. Robot
     * stdout noise is ignored; exactly two results matching the
     * battle id are required, in print order (robot1, robot2).
     */
    static List<BattleResult> parseResults(List<String> stdoutLines, UUID battleId)
            throws IOException {
        List<BattleResult> results = new ArrayList<>();
        for (String line : stdoutLines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("{\"BattleResult\"")) {
                continue;
            }
            JsonNode node = MAPPER.readTree(trimmed).path("BattleResult");
            String resultBattleId = node.path("battleId").asText();
            if (!battleId.toString().equals(resultBattleId)) {
                throw new IOException("sandbox result for wrong battle "
                        + resultBattleId + " (expected " + battleId + ")");
            }
            results.add(new BattleResult(
                    resultBattleId,
                    node.path("robotName").asText(),
                    parseIntField(node, "score"),
                    parseIntField(node, "survival"),
                    parseIntField(node, "survivalBonus"),
                    parseIntField(node, "bulletDamage"),
                    parseIntField(node, "ramDamageTimes2"),
                    parseIntField(node, "ramBonus"),
                    parseIntField(node, "firsts"),
                    parseIntField(node, "seconds")));
        }
        if (results.size() != 2) {
            throw new IOException("sandbox printed " + results.size()
                    + " BattleResult lines, expected exactly 2");
        }
        return results;
    }

    private static int parseIntField(JsonNode node, String field) throws IOException {
        String value = node.path(field).asText();
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IOException("sandbox result field " + field
                    + " is not an int: " + value);
        }
    }

    /**
     * Runs one battle in a sandbox JVM. Returns the two results, or
     * throws IOException on timeout/crash/bad output (the caller
     * fails the battle and sends no BattleFinished, as before).
     */
    List<BattleResult> run(UUID battleId, Path robotJar1, Path robotJar2,
                           BattleConfig config) throws IOException {
        Path tempDir = Files.createTempDirectory("battle-sandbox-" + battleId + "-");
        try {
            Path stdoutFile = tempDir.resolve("stdout.log");
            Path stderrFile = tempDir.resolve("stderr.log");
            // Always recorded: slice 2 validation needs the
            // recording even when no store is wired in.
            Path recordingFile = tempDir.resolve("recording.jsonl");
            Path javaBinary = Path.of(System.getProperty("java.home"), "bin", "java");
            List<String> command = buildCommand(javaBinary, xmx, engineJar,
                    tempDir, battleId, robotJar1, robotJar2, config, recordingFile);
            ProcessOutcome outcome = execute(command, tempDir,
                    scrubbedEnvironment(tempDir), deadline,
                    stdoutFile, stderrFile, recordingFile);
            if (outcome.timedOut()) {
                throw new IOException("sandbox timed out after "
                        + deadline.toSeconds() + "s and was killed"
                        + stderrSuffix(stderrFile));
            }
            if (outcome.outputTooLarge()) {
                throw new IOException("sandbox output exceeded size caps and was killed"
                        + stderrSuffix(stderrFile));
            }
            if (outcome.exitCode() != 0) {
                throw new IOException("sandbox exited with code "
                        + outcome.exitCode() + stderrSuffix(stderrFile));
            }
            List<BattleResult> stdoutResults = parseResults(
                    Files.readAllLines(stdoutFile, StandardCharsets.UTF_8), battleId);
            List<BattleResult> results;
            try {
                results = RecordingValidator.validate(
                        recordingFile, battleId, config, stdoutResults);
            } catch (IOException e) {
                System.err.println("BATTLE " + battleId
                        + " INVALID RECORDING: " + e.getMessage());
                throw new IOException("invalid recording: "
                        + e.getMessage(), e);
            }
            storeRecording(battleId, recordingFile);
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for sandbox", e);
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private void storeRecording(UUID battleId, Path recordingFile) {
        if (recordingStore == null || recordingFile == null) {
            return;
        }
        // Best-effort, as before: a recording failure must never
        // lose the BattleFinished event.
        try {
            if (!Files.exists(recordingFile)) {
                System.err.println("BATTLE " + battleId
                        + ": sandbox wrote no recording");
                return;
            }
            long size = Files.size(recordingFile);
            if (size > MAX_RECORDING_BYTES) {
                System.err.println("BATTLE " + battleId + ": recording of "
                        + size + " bytes exceeds cap " + MAX_RECORDING_BYTES
                        + "; not stored");
                return;
            }
            List<String> events;
            try (Stream<String> lines = Files.lines(recordingFile, StandardCharsets.UTF_8)) {
                events = lines.toList();
            }
            recordingStore.store(battleId, events);
        } catch (Exception e) {
            System.err.println("BATTLE " + battleId
                    + ": failed to store recording: " + e);
        }
    }

    record ProcessOutcome(int exitCode, boolean timedOut, boolean outputTooLarge) {
    }

    /**
     * Runs a process with a scrubbed environment, output redirected
     * to files, a wall-clock deadline, and output size caps checked
     * while it runs (a robot printing forever must not fill the
     * disk before the deadline). Timeout or cap breach destroys
     * the process forcibly.
     */
    static ProcessOutcome execute(List<String> command, Path workDir,
                                  Map<String, String> environment,
                                  Duration deadline,
                                  Path stdoutFile, Path stderrFile,
                                  Path recordingFile)
            throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workDir.toFile());
        builder.environment().clear();
        builder.environment().putAll(environment);
        builder.redirectOutput(stdoutFile.toFile());
        builder.redirectError(stderrFile.toFile());
        Process process = builder.start();
        process.getOutputStream().close();
        long deadlineNanos = System.nanoTime() + deadline.toNanos();
        boolean timedOut = false;
        boolean outputTooLarge = false;
        while (true) {
            if (process.waitFor(250, TimeUnit.MILLISECONDS)) {
                break;
            }
            if (sizeOf(stdoutFile) > MAX_STDOUT_BYTES
                    || sizeOf(stderrFile) > MAX_STDERR_BYTES
                    || (recordingFile != null
                            && sizeOf(recordingFile) > MAX_RECORDING_BYTES)) {
                outputTooLarge = true;
                kill(process);
                break;
            }
            if (System.nanoTime() >= deadlineNanos) {
                timedOut = true;
                kill(process);
                break;
            }
        }
        return new ProcessOutcome(process.exitValue(), timedOut, outputTooLarge);
    }

    private static void kill(Process process) throws InterruptedException {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(10, TimeUnit.SECONDS);
        }
    }

    private static long sizeOf(Path file) {
        try {
            return Files.exists(file) ? Files.size(file) : 0;
        } catch (IOException e) {
            return 0;
        }
    }

    private static String stderrSuffix(Path stderrFile) {
        try {
            if (!Files.exists(stderrFile)) {
                return "";
            }
            String stderr = Files.readString(stderrFile, StandardCharsets.UTF_8);
            if (stderr.isBlank()) {
                return "";
            }
            if (stderr.length() > STDERR_LOG_CHARS) {
                stderr = stderr.substring(stderr.length() - STDERR_LOG_CHARS);
            }
            return "; sandbox stderr (tail): " + stderr.strip();
        } catch (IOException e) {
            return "";
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best-effort cleanup of the per-battle temp dir
                }
            });
        } catch (IOException ignored) {
            // temp dir already gone
        }
    }
}
