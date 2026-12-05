package lucasslf.battle_service.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_service.infra.RecordingStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Battle-runner slice 1 (docs/battle-runner-service.md): robot code
 * no longer runs in the battle-service JVM. Each battle spawns a
 * fresh sandbox JVM running the engine jar's DemoBattle main, with
 * a scrubbed environment (no inherited env, so no Kafka/Mongo
 * credentials, no JAVA_TOOL_OPTIONS), a heap cap, and a wall-clock
 * deadline scaled by rounds (see {@link #effectiveDeadline})
 * enforced with destroyForcibly. Stdout/stderr/recording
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
 * <p>Slice 5: OS hardening. When the supervisor runs as root and
 * setpriv is available, the sandbox JVM drops to a distinct
 * unprivileged UID (default 10001, {@code BATTLE_SANDBOX_UID},
 * {@code off} disables) with no_new_privs and an empty capability
 * bounding set. A separate network namespace is attempted via
 * unshare ({@code BATTLE_SANDBOX_NETNS=auto|off|required}, default
 * auto): candidate wrapper chains are probed once at startup and
 * only a chain the probe verified (expected UID, different netns
 * than the supervisor) is ever used — isolation that is not in
 * effect is never claimed, degradation is logged loudly, and
 * {@code required} fails the battle instead of running without a
 * netns. prlimit adds CPU/file-size/process/fd limits when
 * available. Still missing: seccomp, hidepid, read-only rootfs
 * (design doc residuals).
 *
 * <p>Containment, not trust: engine and robots still share the
 * sandbox JVM, so a tampering robot could fabricate a result
 * (design doc hard gate). What this slice removes is robot code's
 * access to battle-service credentials, heap, and lifetime.
 *
 * <p>The per-battle seed is secret: it never appears in argv
 * (robot-readable via {@code /proc/self/cmdline}) or the scrubbed
 * environment. The command carries only {@code --seed-stdin}; the
 * seed line is written to the child's stdin pipe and the pipe
 * closed before the battle runs (DemoBattle reads it, then closes
 * stdin and replaces {@code System.in} before loading robots),
 * and the supervisor's byte copy is zeroed after delivery.
 */
final class SandboxBattleRunner {

    static final String ENGINE_JAR_ENV = "BATTLE_ENGINE_JAR";
    static final String DEADLINE_ENV = "BATTLE_DEADLINE_SECONDS";
    static final String DEADLINE_PER_ROUND_ENV =
            "BATTLE_DEADLINE_PER_ROUND_SECONDS";
    static final String XMX_ENV = "BATTLE_SANDBOX_XMX";
    static final String UID_ENV = "BATTLE_SANDBOX_UID";
    static final String NETNS_ENV = "BATTLE_SANDBOX_NETNS";
    static final String JVM_FLAGS_ENV = "BATTLE_SANDBOX_JVM_FLAGS";

    static final String DEFAULT_ENGINE_JAR = "/battle-engine.jar";
    static final long DEFAULT_DEADLINE_SECONDS = 180;
    // A 35-round main-division battle between top robots took
    // ~9s/round on shared CPU (~320s total), so a flat 180s cap
    // killed every main battle. 25s/round gives 875s for 35
    // rounds: generous headroom over observed pace, still bounded.
    static final long DEFAULT_DEADLINE_PER_ROUND_SECONDS = 25;
    static final String DEFAULT_XMX = "512m";
    /**
     * C1-only compilation: the sandbox JVM is short-lived and
     * CPU-capped, so C2 compiler threads compete with the robots
     * for the same cores and the optimized code arrives too late
     * to pay for itself. Benchmarked 2026-12-04 (5-round elite
     * battle, 1.5 shared CPUs): default tiered ~39s, C1-only
     * ~31s consistently. Trade-off: robot code runs less
     * optimized, so within the per-turn CPU budget robots do
     * somewhat less work than in a long-lived JVM — the budget,
     * not the JIT, is the throughput lever (design doc).
     */
    static final List<String> DEFAULT_JVM_FLAGS =
            List.of("-XX:TieredStopAtLevel=1");
    /** Matches the sandbox user created in battle-service/Dockerfile. */
    static final int DEFAULT_SANDBOX_UID = 10001;

    // prlimit caps (slice 5), on top of heap + wall-clock deadline.
    // NPROC counts tasks of the sandbox UID across concurrent
    // battles, and a JVM has many threads (GC/compiler/robots), so
    // it is generous; it still stops a fork bomb. NOFILE likewise.
    static final long LIMIT_NPROC = 1024;
    static final long LIMIT_NOFILE = 512;

    static final long MAX_STDOUT_BYTES = 16L * 1024 * 1024;
    static final long MAX_STDERR_BYTES = 16L * 1024 * 1024;
    static final long MAX_RECORDING_BYTES = 256L * 1024 * 1024;
    private static final int STDERR_LOG_CHARS = 8192;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    enum NetnsMode { AUTO, OFF, REQUIRED }

    /**
     * How the sandbox gets its network namespace, if at all. The
     * two drop strategies exist because platforms differ: dropping
     * to the sandbox UID first and then creating a user+net
     * namespace (inside UID 0 maps to the sandbox UID outside)
     * needs unprivileged user namespaces, which Docker's default
     * seccomp/AppArmor and some hosts block; creating the netns
     * as root first needs CAP_SYS_ADMIN, which Docker's default
     * capability set excludes. The startup probe tries both and
     * only a verified chain is used.
     */
    enum NetnsStrategy {
        NONE,
        DROP_THEN_USERNS,
        NETNS_THEN_DROP,
        USERNS_NO_DROP,
        NETNS_NO_DROP
    }

    /**
     * The isolation actually in effect, as verified by the startup
     * probe — never merely the isolation that was requested.
     * {@code sandboxUid} is null when the sandbox runs as the
     * supervisor's own UID.
     */
    record IsolationPlan(Integer sandboxUid, NetnsStrategy netnsStrategy,
                         boolean usePrlimit, Path setpriv, Path unshare,
                         Path prlimit, String summary) {
        boolean netns() {
            return netnsStrategy != NetnsStrategy.NONE;
        }
    }

    /** Result of probing one candidate wrapper chain. */
    record ProbeResult(boolean ok, Integer uid, String netns) {
        static ProbeResult failed() {
            return new ProbeResult(false, null, null);
        }
    }

    private final Path engineJar;
    private final Duration baseDeadline;
    private final Duration deadlinePerRound;
    private final String xmx;
    private final RecordingStore recordingStore;
    private final Integer sandboxUid;
    private final NetnsMode netnsMode;
    private final List<String> jvmFlags;

    SandboxBattleRunner(Path engineJar, Duration baseDeadline,
                        Duration deadlinePerRound, String xmx,
                        RecordingStore recordingStore) {
        this(engineJar, baseDeadline, deadlinePerRound, xmx, recordingStore,
                DEFAULT_SANDBOX_UID, NetnsMode.AUTO);
    }

    SandboxBattleRunner(Path engineJar, Duration baseDeadline,
                        Duration deadlinePerRound, String xmx,
                        RecordingStore recordingStore,
                        Integer sandboxUid, NetnsMode netnsMode) {
        this(engineJar, baseDeadline, deadlinePerRound, xmx,
                recordingStore, sandboxUid, netnsMode,
                DEFAULT_JVM_FLAGS);
    }

    SandboxBattleRunner(Path engineJar, Duration baseDeadline,
                        Duration deadlinePerRound, String xmx,
                        RecordingStore recordingStore,
                        Integer sandboxUid, NetnsMode netnsMode,
                        List<String> jvmFlags) {
        this.engineJar = engineJar;
        this.baseDeadline = baseDeadline;
        this.deadlinePerRound = deadlinePerRound;
        this.xmx = xmx;
        this.recordingStore = recordingStore;
        this.sandboxUid = sandboxUid;
        this.netnsMode = netnsMode;
        this.jvmFlags = jvmFlags;
    }

    static Path engineJarFromEnv(Map<String, String> env) {
        return Path.of(env.getOrDefault(ENGINE_JAR_ENV, DEFAULT_ENGINE_JAR));
    }

    /** Base (floor) wall-clock deadline: {@code BATTLE_DEADLINE_SECONDS}. */
    static Duration deadlineFromEnv(Map<String, String> env) {
        return positiveSecondsFromEnv(env, DEADLINE_ENV,
                DEFAULT_DEADLINE_SECONDS);
    }

    /** Per-round deadline allowance: {@code BATTLE_DEADLINE_PER_ROUND_SECONDS}. */
    static Duration deadlinePerRoundFromEnv(Map<String, String> env) {
        return positiveSecondsFromEnv(env, DEADLINE_PER_ROUND_ENV,
                DEFAULT_DEADLINE_PER_ROUND_SECONDS);
    }

    private static Duration positiveSecondsFromEnv(
            Map<String, String> env, String name, long defaultSeconds) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            return Duration.ofSeconds(defaultSeconds);
        }
        try {
            long seconds = Long.parseLong(value.trim());
            if (seconds > 0) {
                return Duration.ofSeconds(seconds);
            }
        } catch (NumberFormatException ignored) {
            // fall through to the default
        }
        System.err.println("WARNING: ignoring invalid " + name
                + "=" + value + ", using " + defaultSeconds + "s");
        return Duration.ofSeconds(defaultSeconds);
    }

    /**
     * Effective wall-clock deadline for one battle:
     * {@code max(base, rounds * perRound)}. The base is a floor for
     * short battles (JVM startup + JIT dominate); the per-round
     * term keeps long main-division battles (35 rounds, ~320s
     * observed for top robots on shared CPU) from being killed by
     * a cap sized for 10-round access battles. Defaults: 10 rounds
     * -&gt; 250s, 35 rounds -&gt; 875s, 50 rounds -&gt; 1250s.
     */
    static Duration effectiveDeadline(Duration base, Duration perRound,
                                      int rounds) {
        Duration scaled;
        try {
            scaled = perRound.multipliedBy(Math.max(1, rounds));
        } catch (ArithmeticException overflow) {
            scaled = Duration.ofSeconds(Long.MAX_VALUE);
        }
        return scaled.compareTo(base) > 0 ? scaled : base;
    }

    /** prlimit CPU-seconds cap derived from the effective deadline. */
    static long cpuLimitSeconds(Duration deadline) {
        long seconds = deadline.toSeconds();
        // Saturate instead of overflowing on absurd env values.
        return seconds > (Long.MAX_VALUE - 30) / 2
                ? Long.MAX_VALUE : seconds * 2 + 30;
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
     * Extra sandbox JVM flags: unset means {@link #DEFAULT_JVM_FLAGS},
     * {@code off} means none, otherwise a whitespace-separated list.
     * Only tuning flags are accepted ({@code -XX:...}, {@code -Xss},
     * {@code -Xms}); anything that could change what code runs
     * ({@code -jar}, {@code -cp}, agents, {@code -D} properties)
     * invalidates the whole value and falls back to the default.
     * Note {@code -Xverify:none} is deliberately not accepted:
     * bytecode verification is part of the sandbox's defense
     * against malformed robot jars, and it measured no faster.
     */
    static List<String> jvmFlagsFromEnv(Map<String, String> env) {
        String value = env.get(JVM_FLAGS_ENV);
        if (value == null || value.isBlank()) {
            return DEFAULT_JVM_FLAGS;
        }
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("none")) {
            return List.of();
        }
        List<String> flags = List.of(trimmed.split("\\s+"));
        for (String flag : flags) {
            if (!flag.matches("-XX:[+-]?[A-Za-z][A-Za-z0-9]*"
                    + "(=[A-Za-z0-9_.,%+-]+)?")
                    && !flag.matches("-X(ss|ms)[0-9]+[kKmMgG]")) {
                System.err.println("WARNING: ignoring invalid "
                        + JVM_FLAGS_ENV + "=" + value
                        + ", using " + DEFAULT_JVM_FLAGS);
                return DEFAULT_JVM_FLAGS;
            }
        }
        return flags;
    }

    /**
     * Sandbox UID from the environment: unset means the default
     * unprivileged UID, {@code off} disables the drop (sandbox
     * runs as the supervisor's UID — loud warning at startup),
     * a positive number selects that UID (and GID). Invalid values
     * fall back to the default rather than silently disabling
     * isolation.
     */
    static Integer sandboxUidFromEnv(Map<String, String> env) {
        String value = env.get(UID_ENV);
        if (value == null || value.isBlank()) {
            return DEFAULT_SANDBOX_UID;
        }
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("none")
                || trimmed.equalsIgnoreCase("disabled")) {
            return null;
        }
        try {
            int uid = Integer.parseInt(trimmed);
            if (uid > 0) {
                return uid;
            }
        } catch (NumberFormatException ignored) {
            // fall through to the warning + default
        }
        System.err.println("WARNING: ignoring invalid " + UID_ENV
                + "=" + value + ", using " + DEFAULT_SANDBOX_UID);
        return DEFAULT_SANDBOX_UID;
    }

    static NetnsMode netnsModeFromEnv(Map<String, String> env) {
        String value = env.get(NETNS_ENV);
        if (value == null || value.isBlank()) {
            return NetnsMode.AUTO;
        }
        switch (value.trim().toLowerCase()) {
            case "auto":
                return NetnsMode.AUTO;
            case "off":
            case "none":
            case "disabled":
                return NetnsMode.OFF;
            case "required":
                return NetnsMode.REQUIRED;
            default:
                System.err.println("WARNING: ignoring invalid " + NETNS_ENV
                        + "=" + value + ", using auto");
                return NetnsMode.AUTO;
        }
    }

    /**
     * The sandbox environment: built from scratch, never inherited.
     * No credentials, no platform URLs, no battle seed, no
     * JAVA_TOOL_OPTIONS (the supervisor's heap settings must not
     * leak into the sandbox).
     */
    static Map<String, String> scrubbedEnvironment(Path tempDir) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("HOME", tempDir.toString());
        env.put("TMPDIR", tempDir.toString());
        env.put("LANG", "C.UTF-8");
        return env;
    }

    static List<String> buildCommand(Path javaBinary, String xmx,
                                     List<String> jvmFlags, Path engineJar,
                                     Path tempDir, UUID battleId,
                                     Path robotJar1, Path robotJar2,
                                     BattleConfig config, Path recordingFile) {
        List<String> command = new ArrayList<>(List.of(
                javaBinary.toString(),
                "-Xmx" + xmx));
        command.addAll(jvmFlags);
        command.addAll(List.of(
                "-Djava.io.tmpdir=" + tempDir,
                "-jar", engineJar.toAbsolutePath().toString(),
                battleId.toString(),
                robotJar1.toAbsolutePath().toString(),
                robotJar2.toAbsolutePath().toString(),
                // Seed via stdin pipe only — never argv (see class doc).
                "--seed-stdin",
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
     * Wraps the sandbox command in the isolation chain the startup
     * probe verified: UID drop via setpriv (no_new_privs, empty
     * capability bounding set), network namespace via unshare,
     * and prlimit resource caps, in the order the strategy names.
     */
    static List<String> wrapCommand(List<String> command, IsolationPlan plan,
                                    Duration deadline) {
        List<String> wrapped = new ArrayList<>();
        Integer uid = plan.sandboxUid();
        switch (plan.netnsStrategy()) {
            case DROP_THEN_USERNS -> {
                wrapped.addAll(setprivDrop(plan.setpriv(), uid));
                wrapped.addAll(List.of(plan.unshare().toString(),
                        "--user", "--map-root-user", "--net"));
            }
            case NETNS_THEN_DROP -> {
                wrapped.addAll(List.of(plan.unshare().toString(), "--net"));
                wrapped.addAll(setprivDrop(plan.setpriv(), uid));
            }
            case USERNS_NO_DROP -> wrapped.addAll(List.of(
                    plan.unshare().toString(),
                    "--user", "--map-root-user", "--net"));
            case NETNS_NO_DROP -> wrapped.addAll(List.of(
                    plan.unshare().toString(), "--net"));
            case NONE -> {
                if (uid != null) {
                    wrapped.addAll(setprivDrop(plan.setpriv(), uid));
                }
            }
        }
        if (plan.usePrlimit()) {
            // CPU seconds across all JVM threads: the container CPU
            // cap (1.5) bounds the rate, so 2x the effective
            // (rounds-scaled) wall deadline plus slack never fires
            // on a legit battle but stops a CPU burn that somehow
            // evades the deadline kill.
            long cpuSeconds = cpuLimitSeconds(deadline);
            wrapped.addAll(List.of(plan.prlimit().toString(),
                    "--cpu=" + cpuSeconds,
                    "--fsize=" + MAX_RECORDING_BYTES,
                    "--nproc=" + LIMIT_NPROC,
                    "--nofile=" + LIMIT_NOFILE,
                    "--core=0"));
        }
        wrapped.addAll(command);
        return wrapped;
    }

    private static List<String> setprivDrop(Path setpriv, int uid) {
        return List.of(setpriv.toString(),
                "--reuid=" + uid,
                "--regid=" + uid,
                "--clear-groups",
                "--no-new-privs",
                "--inh-caps=-all",
                "--ambient-caps=-all",
                "--bounding-set=-all");
    }

    // Isolation is resolved (probed) once per process and logged
    // once; every battle reuses the verified plan.
    private static IsolationPlan cachedPlan;
    private static String cachedPlanKey;

    static synchronized IsolationPlan isolationPlan(Integer sandboxUid,
                                                    NetnsMode netnsMode,
                                                    Duration deadline) {
        // The plan itself does not depend on the deadline (only the
        // prlimit CPU cap in wrapCommand does, computed per battle
        // from the effective deadline), so cache per uid/mode only:
        // rounds-scaled deadlines must not re-probe per battle size.
        String key = sandboxUid + "/" + netnsMode;
        if (cachedPlan == null || !key.equals(cachedPlanKey)) {
            cachedPlan = resolveIsolation(sandboxUid, netnsMode, deadline,
                    supervisorUid(),
                    findExecutable("setpriv"), findExecutable("unshare"),
                    findExecutable("prlimit"), supervisorNetns(),
                    SandboxBattleRunner::probeCommand);
            cachedPlanKey = key;
            System.err.println("SANDBOX ISOLATION: " + cachedPlan.summary());
        }
        return cachedPlan;
    }

    /**
     * Picks the strongest isolation chain the probe verifies on
     * this platform. Degradation is recorded in the plan summary
     * (logged loudly at startup); a chain that was not verified
     * is never selected.
     */
    static IsolationPlan resolveIsolation(Integer requestedUid,
                                          NetnsMode netnsMode,
                                          Duration deadline,
                                          int supervisorUid,
                                          Path setpriv, Path unshare,
                                          Path prlimit,
                                          String supervisorNetns,
                                          Function<List<String>, ProbeResult> probe) {
        List<String> notes = new ArrayList<>();
        boolean canDrop = requestedUid != null
                && supervisorUid == 0 && setpriv != null;
        if (requestedUid == null) {
            notes.add("uid drop DISABLED by " + UID_ENV
                    + " (sandbox runs as supervisor uid " + supervisorUid + ")");
        } else if (supervisorUid != 0) {
            notes.add("uid drop unavailable: supervisor is not root (uid "
                    + supervisorUid + "), sandbox runs as supervisor uid");
        } else if (setpriv == null) {
            notes.add("uid drop unavailable: setpriv not found, "
                    + "sandbox runs as ROOT");
        }

        List<NetnsStrategy> candidates = new ArrayList<>();
        if (netnsMode != NetnsMode.OFF && unshare != null) {
            if (canDrop) {
                candidates.add(NetnsStrategy.DROP_THEN_USERNS);
                candidates.add(NetnsStrategy.NETNS_THEN_DROP);
            } else if (supervisorUid == 0) {
                // No UID drop: a user namespace would map sandbox
                // root to real root, so only a plain netns (needs
                // CAP_SYS_ADMIN) is attempted.
                candidates.add(NetnsStrategy.NETNS_NO_DROP);
            } else {
                candidates.add(NetnsStrategy.USERNS_NO_DROP);
            }
        } else if (netnsMode != NetnsMode.OFF) {
            notes.add("netns unavailable: unshare not found");
        }
        candidates.add(NetnsStrategy.NONE);

        for (NetnsStrategy strategy : candidates) {
            Integer uid = canDrop ? requestedUid : null;
            // Try with prlimit first; if the chain fails and
            // prlimit was in it, retry without before giving up
            // on the strategy (limits must not cost the netns).
            for (boolean withPrlimit : prlimit != null
                    ? List.of(true, false) : List.of(false)) {
                IsolationPlan plan = new IsolationPlan(uid, strategy,
                        withPrlimit, setpriv, unshare, prlimit, "");
                ProbeResult result = probe.apply(wrapCommand(
                        probeShellCommand(), plan, deadline));
                if (!result.ok()) {
                    continue;
                }
                if (strategy != NetnsStrategy.NONE
                        && (result.netns() == null
                                || result.netns().equals(supervisorNetns))) {
                    continue; // ran, but not actually isolated
                }
                Integer expectedUid = switch (strategy) {
                    // Inside the user namespace the sandbox is UID 0,
                    // mapped to the sandbox/supervisor UID outside.
                    case DROP_THEN_USERNS, USERNS_NO_DROP -> 0;
                    case NETNS_THEN_DROP, NONE -> uid != null
                            ? uid : supervisorUid;
                    case NETNS_NO_DROP -> supervisorUid;
                };
                if (!expectedUid.equals(result.uid())) {
                    continue;
                }
                if (strategy == NetnsStrategy.NONE
                        && netnsMode != NetnsMode.OFF) {
                    notes.add("netns UNAVAILABLE on this platform"
                            + (netnsMode == NetnsMode.REQUIRED
                                    ? " (required: battles will fail)"
                                    : " (auto: battles run with network)"));
                }
                if (!withPrlimit && prlimit != null) {
                    notes.add("prlimit chain failed probe; running "
                            + "without prlimit caps");
                }
                String summary = describe(plan, supervisorUid, notes);
                return new IsolationPlan(uid, strategy, withPrlimit,
                        setpriv, unshare, prlimit, summary);
            }
            if (strategy != NetnsStrategy.NONE) {
                notes.add("netns strategy " + strategy + " probe failed");
            }
        }
        // Even the bare command failed to probe (no /bin/sh?): run
        // unwrapped rather than no battles at all, loudly.
        notes.add("isolation probe could not run at all; "
                + "sandbox runs UNWRAPPED as supervisor uid " + supervisorUid);
        IsolationPlan plan = new IsolationPlan(null, NetnsStrategy.NONE,
                false, setpriv, unshare, prlimit, "");
        return new IsolationPlan(null, NetnsStrategy.NONE, false,
                setpriv, unshare, prlimit,
                describe(plan, supervisorUid, notes));
    }

    private static String describe(IsolationPlan plan, int supervisorUid,
                                   List<String> notes) {
        StringBuilder summary = new StringBuilder();
        if (plan.sandboxUid() != null) {
            summary.append("uid=").append(plan.sandboxUid())
                    .append(" (dropped from root via setpriv, "
                            + "no_new_privs, caps cleared)");
        } else {
            summary.append("uid=").append(supervisorUid)
                    .append(" (NOT dropped)");
        }
        summary.append(plan.netns()
                ? " netns=on (" + plan.netnsStrategy() + ")"
                : " netns=off");
        if (plan.usePrlimit()) {
            // CPU cap is per battle: 2x its effective
            // (rounds-scaled) deadline + 30s (cpuLimitSeconds).
            summary.append(" prlimit=cpu(2*deadline+30s),fsize")
                    .append(MAX_RECORDING_BYTES / (1024 * 1024))
                    .append("MiB,nproc").append(LIMIT_NPROC)
                    .append(",nofile").append(LIMIT_NOFILE).append(",core0");
        } else {
            summary.append(" prlimit=off");
        }
        for (String note : notes) {
            summary.append("; WARNING: ").append(note);
        }
        return summary.toString();
    }

    private static List<String> probeShellCommand() {
        return List.of("/bin/sh", "-c",
                "echo uid=$(id -u); echo netns=$(readlink /proc/self/ns/net)");
    }

    /** Runs a probe chain and parses its uid/netns report. */
    private static ProbeResult probeCommand(List<String> command) {
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.environment().clear();
            builder.environment().putAll(scrubbedEnvironment(Path.of("/tmp")));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return ProbeResult.failed();
            }
            if (process.exitValue() != 0) {
                return ProbeResult.failed();
            }
            Integer uid = null;
            String netns = null;
            for (String line : output.split("\\R")) {
                if (line.startsWith("uid=")) {
                    uid = Integer.valueOf(line.substring(4).trim());
                } else if (line.startsWith("netns=")) {
                    netns = line.substring(6).trim();
                }
            }
            return uid == null ? ProbeResult.failed()
                    : new ProbeResult(true, uid, netns);
        } catch (Exception e) {
            return ProbeResult.failed();
        }
    }

    private static int supervisorUid() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("Uid:")) {
                    // real, effective, saved, fs
                    return Integer.parseInt(line.split("\\s+")[2]);
                }
            }
        } catch (Exception ignored) {
            // fall through to user.name
        }
        return "root".equals(System.getProperty("user.name")) ? 0 : -1;
    }

    private static String supervisorNetns() {
        try {
            return Files.readSymbolicLink(Path.of("/proc/self/ns/net"))
                    .toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static Path findExecutable(String name) {
        List<Path> dirs = new ArrayList<>(List.of(
                Path.of("/usr/bin"), Path.of("/bin"),
                Path.of("/usr/local/bin")));
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(":")) {
                if (!dir.isBlank()) {
                    dirs.add(Path.of(dir));
                }
            }
        }
        for (Path dir : dirs) {
            Path candidate = dir.resolve(name);
            if (Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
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
     * Expected participants for recording validation, derived
     * supervisor-side from the hash-verified jars'
     * {@code robot.classname} before any robot code runs, mirroring
     * the engine RobotLoader's properties lookup (exactly one
     * {@code .properties} entry declaring a classname, parsed with
     * {@link Properties} semantics). Binding the recording to these
     * names stops a fabricated recording from swapping the two
     * robots' scores.
     */
    static List<String> expectedParticipants(Path robotJar1,
                                             Path robotJar2)
            throws IOException {
        String name1;
        String name2;
        try {
            name1 = robotClassName(robotJar1);
        } catch (IOException e) {
            // The jar itself is unloadable: that robot forfeits,
            // the battle is not voided (forfeit semantics).
            throw BattleFailureException.robotFault(0, "unloadable_jar",
                    e.getMessage());
        }
        try {
            name2 = robotClassName(robotJar2);
        } catch (IOException e) {
            throw BattleFailureException.robotFault(1, "unloadable_jar",
                    e.getMessage());
        }
        if (name1.equals(name2)) {
            // Mirror pairing / two versions of one robot: the
            // engine gives each participant a unique identity by
            // suffixing the shared classname with #<index+1>;
            // derive the same identities here so the recording
            // binds to the right side (issue #87).
            return List.of(name1 + "#1", name2 + "#2");
        }
        return List.of(name1, name2);
    }

    private static String robotClassName(Path jarPath) throws IOException {
        String found = null;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".properties")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = jar.getInputStream(entry)) {
                    bytes = in.readNBytes(1024 * 1024 + 1);
                }
                if (bytes.length > 1024 * 1024) {
                    throw new IOException("robot properties entry "
                            + entry.getName() + " in " + jarPath
                            + " exceeds 1 MiB");
                }
                Properties props = new Properties();
                try {
                    props.load(new ByteArrayInputStream(bytes));
                } catch (IllegalArgumentException e) {
                    throw new IOException("invalid .properties file "
                            + entry.getName() + " in " + jarPath, e);
                }
                String className = props.getProperty("robot.classname");
                if (className != null && !className.isBlank()) {
                    if (found != null) {
                        throw new IOException("multiple .properties "
                                + "files declare robot.classname in "
                                + jarPath);
                    }
                    found = className.trim();
                }
            }
        }
        if (found == null) {
            throw new IOException("no robot.classname found in " + jarPath);
        }
        return found;
    }

    /**
     * Runs one battle in a sandbox JVM. Returns the two results, or
     * throws {@link BattleFailureException} classifying the failure
     * for forfeit semantics: infra before sandbox start is
     * retryable with no result; anything after start forfeits
     * (attributed to one robot where determinable, double forfeit
     * otherwise) and is never voided/rerolled.
     */
    List<BattleResult> run(UUID battleId, Path robotJar1, Path robotJar2,
                           BattleConfig config) throws IOException {
        // Bound before the sandbox starts: the recording must name
        // exactly these robots, in this order.
        List<String> expectedParticipants =
                expectedParticipants(robotJar1, robotJar2);
        Duration deadline = effectiveDeadline(
                baseDeadline, deadlinePerRound, config.rounds());
        IsolationPlan plan = isolationPlan(sandboxUid, netnsMode, deadline);
        if (netnsMode == NetnsMode.REQUIRED && !plan.netns()) {
            throw BattleFailureException.infra(
                    "BATTLE_SANDBOX_NETNS=required but no "
                    + "network namespace is available on this platform ("
                    + plan.summary() + "); refusing to run battle "
                    + "with network access");
        }
        Path tempDir;
        try {
            tempDir = Files.createTempDirectory("battle-sandbox-" + battleId + "-");
        } catch (IOException e) {
            throw BattleFailureException.infra(
                    "cannot create sandbox temp dir: " + e.getMessage(), e);
        }
        try {
            try {
                prepareTempDir(tempDir, plan);
            } catch (IOException e) {
                throw BattleFailureException.infra(
                        "cannot prepare sandbox temp dir: "
                        + e.getMessage(), e);
            }
            ensureJarReadable(robotJar1);
            ensureJarReadable(robotJar2);
            Path stdoutFile = tempDir.resolve("stdout.log");
            Path stderrFile = tempDir.resolve("stderr.log");
            // Always recorded: slice 2 validation needs the
            // recording even when no store is wired in.
            Path recordingFile = tempDir.resolve("recording.jsonl");
            Path javaBinary = Path.of(System.getProperty("java.home"), "bin", "java");
            List<String> command = wrapCommand(
                    buildCommand(javaBinary, xmx, jvmFlags, engineJar,
                            tempDir, battleId, robotJar1, robotJar2, config,
                            recordingFile),
                    plan, deadline);
            // Secret seed line for the child's stdin pipe (never
            // argv/env); execute() writes it, closes the pipe, and
            // zeroes this array.
            byte[] seedLine = (config.seed() + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            ProcessOutcome outcome;
            try {
                outcome = execute(command, tempDir,
                        scrubbedEnvironment(tempDir), deadline,
                        stdoutFile, stderrFile, recordingFile, seedLine);
            } catch (IOException e) {
                // execute() only throws before/at spawn (after start
                // it reports via ProcessOutcome): infra, retryable,
                // no robot code ran to completion.
                throw BattleFailureException.infra(
                        "sandbox failed to start: " + e.getMessage(), e);
            }
            if (outcome.timedOut()) {
                throw afterStartFailure("timeout",
                        "sandbox timed out after "
                        + deadline.toSeconds() + "s (" + config.rounds()
                        + " rounds, base " + baseDeadline.toSeconds()
                        + "s, " + deadlinePerRound.toSeconds()
                        + "s/round) and was killed"
                        + stderrSuffix(stderrFile),
                        stderrFile, recordingFile, expectedParticipants);
            }
            if (outcome.outputTooLarge()) {
                throw afterStartFailure("output_too_large",
                        "sandbox output exceeded size caps and was killed"
                        + stderrSuffix(stderrFile),
                        stderrFile, recordingFile, expectedParticipants);
            }
            if (outcome.exitCode() != 0) {
                throw afterStartFailure("sandbox_crash",
                        "sandbox exited with code "
                        + outcome.exitCode() + stderrSuffix(stderrFile),
                        stderrFile, recordingFile, expectedParticipants);
            }
            List<BattleResult> stdoutResults;
            try {
                stdoutResults = parseResults(
                        Files.readAllLines(stdoutFile, StandardCharsets.UTF_8),
                        battleId);
            } catch (IOException e) {
                // Extra/missing/garbled result lines after start:
                // a losing robot printing a fake line must not void
                // the battle.
                throw afterStartFailure("invalid_output", e.getMessage(),
                        stderrFile, recordingFile, expectedParticipants);
            }
            List<BattleResult> results;
            try {
                results = RecordingValidator.validate(
                        recordingFile, battleId, config,
                        expectedParticipants, stdoutResults);
            } catch (IOException e) {
                System.err.println("BATTLE " + battleId
                        + " INVALID RECORDING: " + e.getMessage());
                // Slice 6: keep the rejected recording under
                // quarantine/ for anti-cheat review instead of
                // deleting it with the temp dir. Best-effort —
                // never blocks the battle-failure path.
                quarantineRecording(battleId, recordingFile);
                throw afterStartFailure("invalid_recording",
                        "invalid recording: " + e.getMessage(),
                        stderrFile, recordingFile, expectedParticipants);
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


    /**
     * Classifies a failure after the sandbox started. Attribution
     * is best-effort from supervisor-visible evidence: an
     * instantiate failure naming a robot in stderr, or a trailing
     * robot_error recording event naming one. Attributed failures
     * forfeit that robot; the rest are double forfeits. Either way
     * the battle finishes with a result — never void/reroll.
     */
    static BattleFailureException afterStartFailure(
            String reason, String message, Path stderrFile,
            Path recordingFile, List<String> expectedParticipants) {
        int fault = faultRobotIndex(stderrFile, recordingFile,
                expectedParticipants);
        if (fault >= 0) {
            return BattleFailureException.robotFault(fault, reason, message);
        }
        return BattleFailureException.unattributable(reason, message);
    }

    static int faultRobotIndex(Path stderrFile, Path recordingFile,
                               List<String> expectedParticipants) {
        String stderr = readTail(stderrFile, 64 * 1024);
        for (int i = 0; i < expectedParticipants.size(); i++) {
            if (stderr.contains("cannot instantiate robot "
                    + expectedParticipants.get(i))) {
                return i;
            }
        }
        // Trailing robot_error: the last recording event names the
        // robot whose thread died at the end of the battle.
        String lastLine = lastLine(recordingFile);
        if (lastLine != null && lastLine.contains("\"robot_error\"")) {
            try {
                String robot = MAPPER.readTree(lastLine)
                        .path("robot").asText();
                int index = expectedParticipants.indexOf(robot);
                if (index >= 0) {
                    return index;
                }
            } catch (IOException ignored) {
                // Unparseable recording tail: unattributable.
            }
        }
        return -1;
    }

    private static String readTail(Path file, int maxBytes) {
        try {
            if (file == null || !Files.exists(file)) {
                return "";
            }
            byte[] bytes = Files.readAllBytes(file);
            int from = Math.max(0, bytes.length - maxBytes);
            return new String(bytes, from, bytes.length - from,
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static String lastLine(Path file) {
        if (file == null || !Files.exists(file)) {
            return null;
        }
        String last = null;
        try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (!line.isBlank()) {
                    last = line;
                }
            }
        } catch (IOException | RuntimeException e) {
            return last;
        }
        return last;
    }

    /**
     * The per-battle temp dir is the sandbox's HOME/TMPDIR and
     * holds the recording it writes. When the sandbox drops to
     * its own UID the dir is chowned to that UID and kept 0700:
     * writable by the sandbox, by nobody else except the root
     * supervisor that reads the recording back and deletes it.
     * Without a drop it stays supervisor-owned 0700 (the default
     * createTempDirectory mode).
     */
    private static void prepareTempDir(Path tempDir, IsolationPlan plan)
            throws IOException {
        if (plan.sandboxUid() == null) {
            return;
        }
        Files.setAttribute(tempDir, "unix:uid", plan.sandboxUid());
        try {
            Files.setAttribute(tempDir, "unix:gid", plan.sandboxUid());
        } catch (Exception e) {
            // Group ownership is cosmetic next to the 0700 mode.
            System.err.println("WARNING: could not chgrp sandbox temp dir "
                    + tempDir + ": " + e);
        }
        Files.setPosixFilePermissions(tempDir, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE));
    }

    /**
     * Robot jars are downloaded by the supervisor (root) but read
     * by the sandbox UID: make them world-readable, never
     * sandbox-writable. Best-effort: a jar already readable needs
     * nothing, and an unreadable one fails the battle loudly in
     * the sandbox either way.
     */
    private static void ensureJarReadable(Path jar) {
        try {
            Set<PosixFilePermission> permissions =
                    Files.getPosixFilePermissions(jar);
            if (permissions.add(PosixFilePermission.OTHERS_READ)) {
                Files.setPosixFilePermissions(jar, permissions);
            }
        } catch (Exception e) {
            System.err.println("WARNING: could not make robot jar "
                    + jar + " readable: " + e);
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
            // Gzip-streamed to object storage by the store; the
            // recording is never loaded into memory here.
            recordingStore.writeFile(battleId, recordingFile);
        } catch (Exception e) {
            System.err.println("BATTLE " + battleId
                    + ": failed to store recording: " + e);
        }
    }

    private void quarantineRecording(UUID battleId, Path recordingFile) {
        if (recordingStore == null || recordingFile == null
                || !Files.exists(recordingFile)) {
            return;
        }
        try {
            recordingStore.quarantine(battleId, recordingFile);
        } catch (Exception e) {
            System.err.println("BATTLE " + battleId
                    + ": failed to quarantine recording: " + e);
        }
    }

    record ProcessOutcome(int exitCode, boolean timedOut, boolean outputTooLarge) {
    }

    /**
     * Runs a process with a scrubbed environment, output redirected
     * to files, a wall-clock deadline, and output size caps checked
     * while it runs (a robot printing forever must not fill the
     * disk before the deadline). Timeout or cap breach destroys
     * the process forcibly. {@code seedLine} (the secret seed line,
     * or null) is written to the child's stdin pipe, the pipe is
     * closed, and the array is zeroed — in all paths, including a
     * failed start.
     */
    static ProcessOutcome execute(List<String> command, Path workDir,
                                  Map<String, String> environment,
                                  Duration deadline,
                                  Path stdoutFile, Path stderrFile,
                                  Path recordingFile, byte[] seedLine)
            throws IOException, InterruptedException {
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(workDir.toFile());
            builder.environment().clear();
            builder.environment().putAll(environment);
            builder.redirectOutput(stdoutFile.toFile());
            builder.redirectError(stderrFile.toFile());
            process = builder.start();
        } catch (IOException | RuntimeException e) {
            if (seedLine != null) {
                Arrays.fill(seedLine, (byte) 0);
            }
            throw e;
        }
        writeSeedLine(process, seedLine);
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

    /**
     * Writes the secret seed line to the child's stdin pipe, closes
     * the pipe, and zeroes the array. A write failure (child already
     * exited) is not thrown here: the exit-code path in run()
     * reports the failed battle with the child's stderr.
     */
    private static void writeSeedLine(Process process, byte[] seedLine) {
        try (OutputStream stdin = process.getOutputStream()) {
            if (seedLine != null) {
                stdin.write(seedLine);
                stdin.flush();
            }
        } catch (IOException ignored) {
            // Broken pipe: handled via the child's exit code.
        } finally {
            if (seedLine != null) {
                Arrays.fill(seedLine, (byte) 0);
            }
        }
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
