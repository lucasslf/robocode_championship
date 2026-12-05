package lucasslf.battle_service.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Sandbox configuration: env names, defaults, and the parsers that
 * turn environment values into them (#163: extracted from
 * SandboxBattleRunner, which keeps process/isolation execution).
 * Every parser is fail-safe: an invalid value logs a warning and
 * falls back to the default rather than silently weakening
 * isolation or crashing startup.
 */
final class SandboxConfig {

    private static final Logger log =
            LoggerFactory.getLogger(SandboxConfig.class);

    private SandboxConfig() {
    }

    static final String ENGINE_JAR_ENV = "BATTLE_ENGINE_JAR";
    static final String DEADLINE_ENV = "BATTLE_DEADLINE_SECONDS";
    static final String DEADLINE_PER_ROUND_ENV =
            "BATTLE_DEADLINE_PER_ROUND_SECONDS";
    static final String XMX_ENV = "BATTLE_SANDBOX_XMX";
    static final String UID_ENV = "BATTLE_SANDBOX_UID";
    static final String UID_COUNT_ENV = "BATTLE_SANDBOX_UID_COUNT";
    static final String NETNS_ENV = "BATTLE_SANDBOX_NETNS";
    static final String ISOLATION_ENV = "BATTLE_SANDBOX_ISOLATION";
    static final String JVM_FLAGS_ENV = "BATTLE_SANDBOX_JVM_FLAGS";
    static final String SECCOMP_PROBE_ENV =
            "BATTLE_SANDBOX_SECCOMP_PROBE";
    /** Helper verifying the custom seccomp profile (Dockerfile). */
    static final String DEFAULT_SECCOMP_PROBE =
            "/usr/local/bin/seccomp-probe";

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
    /** Base of the per-battle UID lease pool (Dockerfile user). */
    static final int DEFAULT_SANDBOX_UID = 10001;
    /**
     * Leased UIDs per runner process. Battles beyond the pool size
     * wait for a lease instead of sharing a UID; the entrypoint
     * firewalls the whole range, so pool size and firewall range
     * must agree (both read the same env).
     */
    static final int DEFAULT_SANDBOX_UID_COUNT = 64;
    static final int MAX_SANDBOX_UID_COUNT = 256;
    /** Stay clear of nobody (65534) and systemd dynamic users. */
    static final int MAX_SANDBOX_UID = 60000;

    enum NetnsMode { AUTO, OFF, REQUIRED }

    /**
     * AUTO logs degraded isolation loudly and still runs battles
     * (dev); REQUIRED fails startup and battles closed when a
     * required control is missing (compose/prod).
     */
    enum IsolationMode { AUTO, REQUIRED }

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
        log.warn("Ignoring invalid " + name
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
            log.warn("Ignoring invalid " + XMX_ENV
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
                log.warn("Ignoring invalid "
                        + JVM_FLAGS_ENV + "=" + value
                        + ", using " + DEFAULT_JVM_FLAGS);
                return DEFAULT_JVM_FLAGS;
            }
        }
        return flags;
    }

    /**
     * Sandbox UID pool base from the environment: unset means the
     * default unprivileged UID, {@code off} disables the drop
     * (sandbox runs as the supervisor's UID — loud warning at
     * startup), a number in [1, {@link #MAX_SANDBOX_UID}] selects
     * the pool base (leased UIDs double as GIDs). Invalid values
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
            // Digits only, no sign/leading zeros: the entrypoint
            // firewall parses the same env in shell and must agree
            // on the range exactly.
            int uid = Integer.parseInt(trimmed);
            if (trimmed.matches("[1-9][0-9]*")
                    && uid <= MAX_SANDBOX_UID) {
                return uid;
            }
        } catch (NumberFormatException ignored) {
            // fall through to the warning + default
        }
        log.warn("Ignoring invalid " + UID_ENV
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
                log.warn("Ignoring invalid " + NETNS_ENV
                        + "=" + value + ", using auto");
                return NetnsMode.AUTO;
        }
    }

    /**
     * Per-battle UID pool size: unset means
     * {@link #DEFAULT_SANDBOX_UID_COUNT}; valid values are
     * 1..{@link #MAX_SANDBOX_UID_COUNT} (1 = legacy shared UID,
     * which required isolation rejects). Invalid values fall back
     * to the default.
     */
    static int sandboxUidCountFromEnv(Map<String, String> env) {
        String value = env.get(UID_COUNT_ENV);
        if (value == null || value.isBlank()) {
            return DEFAULT_SANDBOX_UID_COUNT;
        }
        try {
            String trimmed = value.trim();
            int count = Integer.parseInt(trimmed);
            if (trimmed.matches("[1-9][0-9]*")
                    && count <= MAX_SANDBOX_UID_COUNT) {
                return count;
            }
        } catch (NumberFormatException ignored) {
            // fall through to the warning + default
        }
        log.warn("Ignoring invalid " + UID_COUNT_ENV
                + "=" + value + ", using " + DEFAULT_SANDBOX_UID_COUNT);
        return DEFAULT_SANDBOX_UID_COUNT;
    }

    /**
     * Pool size clamped so the leased range stays within
     * [1, {@link #MAX_SANDBOX_UID}]. The entrypoint firewall
     * applies the same clamp to its owner-match range.
     */
    static int effectiveSandboxUidCount(Integer base, int count) {
        if (base == null) {
            return 0;
        }
        return Math.max(0, Math.min(count, MAX_SANDBOX_UID - base + 1));
    }

    static IsolationMode isolationModeFromEnv(Map<String, String> env) {
        String value = env.get(ISOLATION_ENV);
        if (value == null || value.isBlank()) {
            return IsolationMode.AUTO;
        }
        switch (value.trim().toLowerCase()) {
            case "auto":
                return IsolationMode.AUTO;
            case "required":
                return IsolationMode.REQUIRED;
            default:
                log.warn("Ignoring invalid "
                        + ISOLATION_ENV + "=" + value + ", using auto");
                return IsolationMode.AUTO;
        }
    }

    /**
     * Seccomp-probe helper path from the environment: unset means
     * {@link #DEFAULT_SECCOMP_PROBE} (installed by the Dockerfile),
     * {@code off} disables the check (custom profile then never
     * verifies, so required isolation fails closed).
     */
    static Path seccompProbeFromEnv(Map<String, String> env) {
        String value = env.get(SECCOMP_PROBE_ENV);
        if (value == null || value.isBlank()) {
            return Path.of(DEFAULT_SECCOMP_PROBE);
        }
        String trimmed = value.trim();
        if (trimmed.equalsIgnoreCase("off")
                || trimmed.equalsIgnoreCase("none")
                || trimmed.equalsIgnoreCase("disabled")) {
            return null;
        }
        return Path.of(trimmed);
    }

}
