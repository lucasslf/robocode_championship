package lucasslf.battle_service.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_engine.BattleConfig;
import lucasslf.battle_service.infra.RecordingStore;

import static lucasslf.battle_service.core.SandboxConfig.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
 * deadline scaled by rounds (see SandboxConfig.effectiveDeadline)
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
 * <p>Slice 5 + issue #85: OS hardening. When the supervisor runs
 * as root and setpriv is available, each battle leases a distinct
 * unprivileged UID from a pool (base {@code BATTLE_SANDBOX_UID},
 * default 10001; {@code BATTLE_SANDBOX_UID_COUNT}, default 64;
 * {@code off} disables the drop) with no_new_privs and an empty
 * capability bounding set. The lease is held until the battle's
 * process group and UID-owned files are cleaned up, so concurrent
 * battles cannot read or write each other's temp dirs or jar
 * copies; the shared jar cache is supervisor-only. A separate
 * network namespace is attempted via unshare
 * ({@code BATTLE_SANDBOX_NETNS=auto|off|required}, default auto):
 * candidate wrapper chains are probed once at startup and only a
 * chain the probe verified (expected UID, different netns than
 * the supervisor, own process group when setsid is claimed) is
 * ever used — isolation that is not in effect is never claimed,
 * degradation is logged loudly, and {@code required} fails the
 * battle instead of running without a netns. prlimit adds
 * CPU/file-size/process/fd limits when available; the sandbox
 * runs in its own session/process group so timeout, output-cap,
 * and normal-exit cleanup reap descendants, not just the JVM.
 * Disk use is bounded by a per-battle temp-dir quota plus the
 * compose tmpfs cap on /tmp. Compose applies a custom seccomp
 * profile to the runner container
 * (battle-service/seccomp/battle-runner.json: Docker's default
 * allowlist trimmed of ptrace/process_vm_*, memfd/execveat,
 * SysV/POSIX IPC, exotic socket families, and every cap-gated
 * escape hatch except namespace creation), which sandbox JVMs
 * inherit. /proc only proves *a* filter is attached, so the
 * startup probe also runs the seccomp-probe helper, which
 * verifies syscalls the custom profile denies (but Docker's
 * default allows) actually fail with EPERM; filters are inherited
 * across fork/exec and cannot be removed, so a pass in the
 * supervisor proves the sandbox denials. With
 * {@code BATTLE_SANDBOX_ISOLATION=required} (compose/prod), any
 * missing required control — UID lease pool, process group,
 * prlimit, tmpfs cap, custom seccomp profile — fails
 * startup/battles closed instead of degrading. Still missing:
 * hidepid (sandbox can see process metadata in /proc, though not
 * other battles' files); the profile is container-wide, so
 * syscalls the supervisor needs (execve, socket/connect) remain
 * available to a sandbox escape (design doc residuals).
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

    private static final Logger log =
            LoggerFactory.getLogger(SandboxBattleRunner.class);

    // prlimit caps (slice 5), on top of heap + wall-clock deadline.
    // NPROC counts tasks of the leased sandbox UID (one battle),
    // and a JVM has many threads (GC/compiler/robots), so it is
    // generous; it still stops a fork bomb. NOFILE likewise.
    static final long LIMIT_NPROC = 1024;
    static final long LIMIT_NOFILE = 512;

    static final long MAX_STDOUT_BYTES = 16L * 1024 * 1024;
    static final long MAX_STDERR_BYTES = 16L * 1024 * 1024;
    static final long MAX_RECORDING_BYTES = 256L * 1024 * 1024;
    /**
     * Per-battle disk quota for the sandbox temp dir: recording +
     * stdout + stderr caps plus 32 MiB for jar copies and robot
     * scratch. Enforced while the battle runs and again at exit;
     * the compose tmpfs cap on /tmp bounds writes outside the
     * temp dir.
     */
    static final long MAX_BATTLE_DISK_BYTES = MAX_RECORDING_BYTES
            + MAX_STDOUT_BYTES + MAX_STDERR_BYTES + 32L * 1024 * 1024;
    static final int MAX_BATTLE_DISK_ENTRIES = 10_000;
    private static final int STDERR_LOG_CHARS = 8192;

    private static final ObjectMapper MAPPER = new ObjectMapper();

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

    /** Disk cap for the sandbox temp filesystem, if it is tmpfs. */
    record DiskQuota(boolean tmpfs, long capBytes, Path mountPoint) {
        boolean capped() {
            return tmpfs && capBytes > 0;
        }

        static DiskQuota none() {
            return new DiskQuota(false, 0, null);
        }
    }

    /**
     * The isolation actually in effect, as verified by the startup
     * probe — never merely the isolation that was requested.
     * {@code sandboxUidBase} is null when the sandbox runs as the
     * supervisor's own UID; otherwise each battle leases one UID
     * from {@code [base, base + count)}.
     * {@code missingRequiredControls} names the controls
     * {@code BATTLE_SANDBOX_ISOLATION=required} would fail on.
     */
    record IsolationPlan(Integer sandboxUidBase, int sandboxUidCount,
                         NetnsStrategy netnsStrategy,
                         boolean usePrlimit, boolean processGroup,
                         boolean seccompFilter,
                         boolean customSeccompProfile,
                         DiskQuota diskQuota,
                         Path setpriv, Path unshare, Path prlimit,
                         Path setsid, String summary,
                         List<String> missingRequiredControls) {
        boolean netns() {
            return netnsStrategy != NetnsStrategy.NONE;
        }
    }

    /** Result of probing one candidate wrapper chain. */
    record ProbeResult(boolean ok, Integer uid, String netns,
                       boolean processGroup) {
        static ProbeResult failed() {
            return new ProbeResult(false, null, null, false);
        }
    }

    private final Path engineJar;
    private final Duration baseDeadline;
    private final Duration deadlinePerRound;
    private final String xmx;
    private final RecordingStore recordingStore;
    private final Integer sandboxUid;
    private final int sandboxUidCount;
    private final NetnsMode netnsMode;
    private final IsolationMode isolationMode;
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
        this(engineJar, baseDeadline, deadlinePerRound, xmx,
                recordingStore, sandboxUid,
                DEFAULT_SANDBOX_UID_COUNT, netnsMode,
                IsolationMode.AUTO, jvmFlags);
    }

    SandboxBattleRunner(Path engineJar, Duration baseDeadline,
                        Duration deadlinePerRound, String xmx,
                        RecordingStore recordingStore,
                        Integer sandboxUid, int sandboxUidCount,
                        NetnsMode netnsMode, IsolationMode isolationMode,
                        List<String> jvmFlags) {
        this.engineJar = engineJar;
        this.baseDeadline = baseDeadline;
        this.deadlinePerRound = deadlinePerRound;
        this.xmx = xmx;
        this.recordingStore = recordingStore;
        this.sandboxUid = sandboxUid;
        this.sandboxUidCount = sandboxUidCount;
        this.netnsMode = netnsMode;
        this.isolationMode = isolationMode;
        this.jvmFlags = jvmFlags;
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
        // Security properties are hardcoded here, after the
        // tunable flags, so BATTLE_SANDBOX_JVM_FLAGS=off cannot
        // remove them (issue #148): common-pool parallelism 1
        // makes any missed ForkJoin door sequential-ish (the
        // scanner/loader denies are the primary guard — one
        // common-pool worker still runs uncharged), and headless
        // keeps AWT from reaching a display. Neither is a tuning
        // knob. Non-heap memory caps are hardcoded the same way
        // (issue #156): -Xmx alone left metaspace, direct buffers
        // (allowlisted java.nio), code cache and thread stacks
        // bounded only by the container cap shared with the
        // supervisor and the other concurrent battle.
        command.addAll(List.of(
                "-XX:MaxMetaspaceSize=128m",
                "-XX:MaxDirectMemorySize=64m",
                "-XX:ReservedCodeCacheSize=64m",
                "-Xss1m",
                "-Djava.util.concurrent.ForkJoinPool.common.parallelism=1",
                "-Djava.awt.headless=true",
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
     * probe verified: own session/process group via setsid
     * (outermost, so descendant kill can signal the whole group),
     * leased-UID drop via setpriv (no_new_privs, empty capability
     * bounding set), network namespace via unshare, and prlimit
     * resource caps, in the order the strategy names.
     * {@code leasedUid} is this battle's UID from the pool (the
     * pool base during the startup probe); null means no drop.
     */
    static List<String> wrapCommand(List<String> command, IsolationPlan plan,
                                    Duration deadline, Integer leasedUid) {
        List<String> wrapped = new ArrayList<>();
        if (plan.processGroup()) {
            wrapped.add(plan.setsid().toString());
        }
        switch (plan.netnsStrategy()) {
            case DROP_THEN_USERNS -> {
                wrapped.addAll(setprivDrop(plan.setpriv(), leasedUid));
                wrapped.addAll(List.of(plan.unshare().toString(),
                        "--user", "--map-root-user", "--net"));
            }
            case NETNS_THEN_DROP -> {
                wrapped.addAll(List.of(plan.unshare().toString(), "--net"));
                wrapped.addAll(setprivDrop(plan.setpriv(), leasedUid));
            }
            case USERNS_NO_DROP -> wrapped.addAll(List.of(
                    plan.unshare().toString(),
                    "--user", "--map-root-user", "--net"));
            case NETNS_NO_DROP -> wrapped.addAll(List.of(
                    plan.unshare().toString(), "--net"));
            case NONE -> {
                if (leasedUid != null) {
                    wrapped.addAll(setprivDrop(plan.setpriv(), leasedUid));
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
                                                    int sandboxUidCount,
                                                    NetnsMode netnsMode,
                                                    Duration deadline) {
        // The plan itself does not depend on the deadline (only the
        // prlimit CPU cap in wrapCommand does, computed per battle
        // from the effective deadline), so cache per uid/mode only:
        // rounds-scaled deadlines must not re-probe per battle size.
        String key = sandboxUid + "/" + sandboxUidCount + "/" + netnsMode;
        if (cachedPlan == null || !key.equals(cachedPlanKey)) {
            cachedPlan = resolveIsolation(sandboxUid, sandboxUidCount,
                    netnsMode, deadline,
                    supervisorUid(),
                    findExecutable("setpriv"), findExecutable("unshare"),
                    findExecutable("prlimit"), findExecutable("setsid"),
                    supervisorNetns(), seccompFilterEnabled(),
                    customSeccompProfileVerified(),
                    diskQuotaFor(sandboxTempRoot()),
                    SandboxBattleRunner::probeCommand);
            cachedPlanKey = key;
            log.warn("SANDBOX ISOLATION: " + cachedPlan.summary());
        }
        return cachedPlan;
    }

    private static Path sandboxTempRoot() {
        return Path.of(System.getProperty("java.io.tmpdir", "/tmp"));
    }

    /**
     * Picks the strongest isolation chain the probe verifies on
     * this platform. Degradation is recorded in the plan summary
     * (logged loudly at startup) and in
     * {@code missingRequiredControls}; a chain that was not
     * verified is never selected.
     */
    static IsolationPlan resolveIsolation(Integer requestedUid,
                                          int requestedUidCount,
                                          NetnsMode netnsMode,
                                          Duration deadline,
                                          int supervisorUid,
                                          Path setpriv, Path unshare,
                                          Path prlimit, Path setsid,
                                          String supervisorNetns,
                                          boolean seccompFilter,
                                          boolean customSeccompProfile,
                                          DiskQuota diskQuota,
                                          Function<List<String>, ProbeResult> probe) {
        List<String> notes = new ArrayList<>();
        int uidCount = effectiveSandboxUidCount(
                requestedUid, requestedUidCount);
        if (requestedUid != null && uidCount < requestedUidCount) {
            notes.add("uid pool clamped to " + uidCount + " so the "
                    + "range stays within " + MAX_SANDBOX_UID);
        }
        boolean canDrop = requestedUid != null && uidCount >= 1
                && supervisorUid == 0 && setpriv != null;
        if (requestedUid == null) {
            notes.add("uid drop DISABLED by " + UID_ENV
                    + " (sandbox runs as supervisor uid " + supervisorUid + ")");
        } else if (uidCount < 1) {
            notes.add("uid drop unavailable: pool range starting at "
                    + requestedUid + " exceeds " + MAX_SANDBOX_UID
                    + ", sandbox runs as supervisor uid");
        } else if (supervisorUid != 0) {
            notes.add("uid drop unavailable: supervisor is not root (uid "
                    + supervisorUid + "), sandbox runs as supervisor uid");
        } else if (setpriv == null) {
            notes.add("uid drop unavailable: setpriv not found, "
                    + "sandbox runs as ROOT");
        }
        if (canDrop && uidCount < 2) {
            notes.add("uid pool size 1: concurrent battles SHARE uid "
                    + requestedUid + " (set " + UID_COUNT_ENV
                    + " >= 2 for per-battle UIDs)");
        }
        if (setsid == null) {
            notes.add("process-group kill unavailable: setsid not found");
        }
        if (!seccompFilter) {
            notes.add("seccomp filter NOT detected on supervisor "
                    + "(/proc/self/status); sandbox inherits none");
        } else if (!customSeccompProfile) {
            notes.add("custom seccomp profile NOT verified "
                    + "(seccomp-probe: ptrace/process_vm_readv/"
                    + "memfd_create/execveat not all denied); "
                    + "running under a broader profile, e.g. "
                    + "Docker's default");
        }
        if (!diskQuota.capped()) {
            notes.add("no tmpfs cap on sandbox temp filesystem; "
                    + "only the per-battle temp-dir quota bounds disk");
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

        // Chain variants in preference order: prlimit caps and the
        // setsid process group are independent wrappers; losing
        // one must not cost the other (or the netns).
        record Chain(boolean prlimit, boolean processGroup) {
        }
        List<Chain> chains = new ArrayList<>();
        for (boolean withPrlimit : prlimit != null
                ? List.of(true, false) : List.of(false)) {
            for (boolean withGroup : setsid != null
                    ? List.of(true, false) : List.of(false)) {
                chains.add(new Chain(withPrlimit, withGroup));
            }
        }
        chains.sort(Comparator
                .comparingInt((Chain chain) -> (chain.prlimit() ? 0 : 1)
                        + (chain.processGroup() ? 0 : 1)));

        for (NetnsStrategy strategy : candidates) {
            Integer uid = canDrop ? requestedUid : null;
            for (Chain chain : chains) {
                IsolationPlan plan = new IsolationPlan(uid, uidCount,
                        strategy, chain.prlimit(), chain.processGroup(),
                        seccompFilter, customSeccompProfile,
                        diskQuota, setpriv, unshare,
                        prlimit, setsid, "", List.of());
                ProbeResult result = probe.apply(wrapCommand(
                        probeShellCommand(), plan, deadline, uid));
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
                if (chain.processGroup() && !result.processGroup()) {
                    continue; // setsid did not create its own group
                }
                if (strategy == NetnsStrategy.NONE
                        && netnsMode != NetnsMode.OFF) {
                    notes.add("netns UNAVAILABLE on this platform"
                            + (netnsMode == NetnsMode.REQUIRED
                                    ? " (required: battles will fail)"
                                    : " (auto: battles run with network; "
                                            + "firewall is the control)"));
                }
                if (!chain.prlimit() && prlimit != null) {
                    notes.add("prlimit chain failed probe; running "
                            + "without prlimit caps");
                }
                if (!chain.processGroup() && setsid != null) {
                    notes.add("setsid chain failed probe; descendant "
                            + "kill falls back to process-tree snapshot");
                }
                return finishPlan(plan, supervisorUid, notes);
            }
            if (strategy != NetnsStrategy.NONE) {
                notes.add("netns strategy " + strategy + " probe failed");
            }
        }
        // Even the bare command failed to probe (no /bin/sh?): run
        // unwrapped rather than no battles at all, loudly. Required
        // isolation turns this plan into a startup/battle failure.
        notes.add("isolation probe could not run at all; "
                + "sandbox runs UNWRAPPED as supervisor uid " + supervisorUid);
        IsolationPlan plan = new IsolationPlan(null, 0,
                NetnsStrategy.NONE, false, false, seccompFilter,
                customSeccompProfile, diskQuota, setpriv, unshare,
                prlimit, setsid, "",
                List.of());
        return finishPlan(plan, supervisorUid, notes);
    }

    /** Computes missing required controls and the summary line. */
    private static IsolationPlan finishPlan(IsolationPlan plan,
                                            int supervisorUid,
                                            List<String> notes) {
        List<String> missing = new ArrayList<>();
        if (plan.sandboxUidBase() == null || plan.sandboxUidCount() < 2) {
            missing.add("per-battle UID lease pool");
        }
        if (!plan.processGroup()) {
            missing.add("process-group descendant kill");
        }
        if (!plan.usePrlimit()) {
            missing.add("prlimit caps");
        }
        if (!plan.diskQuota().capped()) {
            missing.add("tmpfs disk cap");
        }
        if (!plan.customSeccompProfile()) {
            missing.add("custom seccomp profile");
        }
        String summary = describe(plan, supervisorUid, missing, notes);
        return new IsolationPlan(plan.sandboxUidBase(),
                plan.sandboxUidCount(), plan.netnsStrategy(),
                plan.usePrlimit(), plan.processGroup(),
                plan.seccompFilter(), plan.customSeccompProfile(),
                plan.diskQuota(), plan.setpriv(),
                plan.unshare(), plan.prlimit(), plan.setsid(), summary,
                List.copyOf(missing));
    }

    private static String describe(IsolationPlan plan, int supervisorUid,
                                   List<String> missing,
                                   List<String> notes) {
        StringBuilder summary = new StringBuilder();
        if (plan.sandboxUidBase() != null) {
            int base = plan.sandboxUidBase();
            summary.append("uid=").append(base);
            if (plan.sandboxUidCount() > 1) {
                summary.append("-")
                        .append(base + plan.sandboxUidCount() - 1)
                        .append(" (per-battle lease pool of ")
                        .append(plan.sandboxUidCount())
                        .append(", dropped from root via setpriv, "
                                + "no_new_privs, caps cleared)");
            } else {
                summary.append(" (single shared UID, dropped from "
                        + "root via setpriv, no_new_privs, caps cleared)");
            }
        } else {
            summary.append("uid=").append(supervisorUid)
                    .append(" (NOT dropped)");
        }
        summary.append(plan.netns()
                ? " netns=on (" + plan.netnsStrategy() + ")"
                : " netns=off");
        summary.append(plan.processGroup()
                ? " process-group=on (setsid, descendant kill)"
                : " process-group=off");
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
        summary.append(" disk=per-battle-quota-")
                .append(MAX_BATTLE_DISK_BYTES / (1024 * 1024)).append("MiB");
        if (plan.diskQuota().capped()) {
            summary.append("+tmpfs-cap-")
                    .append(plan.diskQuota().capBytes() / (1024 * 1024))
                    .append("MiB");
        } else {
            summary.append(" (no tmpfs cap)");
        }
        summary.append(plan.customSeccompProfile()
                ? " seccomp=custom-profile (probe-verified denials: "
                        + "ptrace, process_vm_readv, memfd_create, "
                        + "execveat)"
                : plan.seccompFilter()
                        ? " seccomp=filter (inherited container "
                                + "profile, custom profile NOT "
                                + "verified)"
                        : " seccomp=off");
        summary.append(missing.isEmpty()
                ? " required-controls=ok"
                : " required-controls=MISSING" + missing);
        for (String note : notes) {
            summary.append("; WARNING: ").append(note);
        }
        return summary.toString();
    }

    private static List<String> probeShellCommand() {
        // pgid from /proc/self/stat field 5 (comm has no spaces
        // for sh, but strip through the last ')' to be safe).
        return List.of("/bin/sh", "-c",
                "echo uid=$(id -u); "
                        + "echo netns=$(readlink /proc/self/ns/net); "
                        + "stat=$(cat /proc/self/stat); "
                        + "rest=${stat##*) }; set -- $rest; echo pgid=$3");
    }

    /** Runs a probe chain and parses its uid/netns/pgid report. */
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
            Long pgid = null;
            for (String line : output.split("\\R")) {
                if (line.startsWith("uid=")) {
                    uid = Integer.valueOf(line.substring(4).trim());
                } else if (line.startsWith("netns=")) {
                    netns = line.substring(6).trim();
                } else if (line.startsWith("pgid=")) {
                    pgid = Long.valueOf(line.substring(5).trim());
                }
            }
            // Own process group iff the probe shell leads the group
            // the supervisor spawned (setsid exec'd, not forked) and
            // that group is not the supervisor's own.
            boolean processGroup = pgid != null
                    && pgid == process.pid()
                    && pgid != supervisorPgid();
            return uid == null ? ProbeResult.failed()
                    : new ProbeResult(true, uid, netns, processGroup);
        } catch (Exception e) {
            return ProbeResult.failed();
        }
    }

    /**
     * Whether the supervisor runs under a seccomp filter (the
     * container profile), which sandbox children inherit. Read
     * from /proc/self/status: Seccomp 0=disabled, 1=strict,
     * 2=filter.
     */
    static boolean seccompFilterEnabled() {
        try {
            return parseSeccompFilter(
                    Files.readString(Path.of("/proc/self/status")));
        } catch (Exception e) {
            return false;
        }
    }

    static boolean parseSeccompFilter(String procStatus) {
        for (String line : procStatus.split("\\R")) {
            if (line.startsWith("Seccomp:")) {
                try {
                    return Integer.parseInt(line.substring(8).trim()) >= 1;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Whether the custom seccomp profile is verified in effect:
     * runs the seccomp-probe helper, which exits 0 only if
     * ptrace, process_vm_readv, memfd_create, and execveat all
     * fail with EPERM (denied by the custom profile, allowed by
     * Docker's default). The helper runs in the supervisor's
     * context; seccomp filters are inherited across fork/exec and
     * UID drops and cannot be removed, so this proves the sandbox
     * JVM children run under the same denials. A missing helper
     * or any probe failure means NOT verified, never assumed.
     */
    static boolean customSeccompProfileVerified() {
        return customSeccompProfileVerified(
                seccompProbeFromEnv(System.getenv()));
    }

    static boolean customSeccompProfileVerified(Path probe) {
        if (probe == null || !Files.isExecutable(probe)) {
            return false;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder(
                    probe.toString());
            builder.environment().clear();
            builder.environment().putAll(
                    scrubbedEnvironment(Path.of("/tmp")));
            builder.redirectErrorStream(true);
            Process process = builder.start();
            process.getOutputStream().close();
            String output = new String(
                    process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            boolean verified = process.exitValue() == 0
                    && output.contains(
                            "custom-profile=verified");
            if (!verified) {
                log.warn("WARNING: seccomp-probe did "
                        + "not verify the custom profile: "
                        + output.strip());
            }
            return verified;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Disk quota for the sandbox temp filesystem: capped only
     * when the temp root lives on a tmpfs mount (compose mounts
     * /tmp as size-capped tmpfs for the runner), whose total size
     * is the cap.
     */
    static DiskQuota diskQuotaFor(Path tempRoot) {
        try {
            Path absolute = tempRoot.toAbsolutePath().normalize();
            FileStore store = Files.getFileStore(absolute);
            String mounts = Files.readString(Path.of("/proc/mounts"));
            return parseDiskQuota(mounts, absolute, store.getTotalSpace());
        } catch (Exception e) {
            return DiskQuota.none();
        }
    }

    static DiskQuota parseDiskQuota(String procMounts, Path tempRoot,
                                    long totalBytes) {
        Path bestMount = null;
        String bestType = null;
        for (String line : procMounts.split("\\R")) {
            String[] fields = line.split(" ");
            if (fields.length < 3) {
                continue;
            }
            Path mountPoint = Path.of(unescapeMountField(fields[1]));
            if (tempRoot.startsWith(mountPoint)
                    && (bestMount == null
                            || mountPoint.getNameCount()
                                    > bestMount.getNameCount())) {
                bestMount = mountPoint;
                bestType = fields[2];
            }
        }
        if ("tmpfs".equals(bestType) && totalBytes > 0) {
            return new DiskQuota(true, totalBytes, bestMount);
        }
        return new DiskQuota(false, 0, bestMount);
    }

    private static String unescapeMountField(String field) {
        // /proc/mounts octal-escapes space, tab, newline, backslash.
        return field.replace("\\040", " ").replace("\\011", "\t")
                .replace("\\012", "\n").replace("\\134", "\\");
    }

    /** Supervisor's own process group id, or -1 if unreadable. */
    static long supervisorPgid() {
        try {
            Long pgid = parseProcStatPgid(
                    Files.readString(Path.of("/proc/self/stat")));
            return pgid != null ? pgid : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Process group id from /proc/&lt;pid&gt;/stat content. The comm
     * field (in parentheses) may contain spaces/parens, so fields
     * are counted from the last ')': state, ppid, pgrp.
     */
    static Long parseProcStatPgid(String stat) {
        int close = stat.lastIndexOf(')');
        if (close < 0) {
            return null;
        }
        String[] fields = stat.substring(close + 1).trim().split("\\s+");
        if (fields.length < 3) {
            return null;
        }
        try {
            return Long.parseLong(fields[2]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static String parseProcStatState(String stat) {
        int close = stat.lastIndexOf(')');
        if (close < 0) {
            return null;
        }
        String[] fields = stat.substring(close + 1).trim().split("\\s+");
        return fields.length >= 1 ? fields[0] : null;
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
        if (found.length() > 128) {
            throw new IOException("robot.classname over 128 chars in "
                    + jarPath);
        }
        return found;
    }

    /**
     * Per-battle UID lease pool. A UID is leased to at most one
     * battle at a time and released only after that battle's
     * processes and UID-owned files are cleaned up, so a later
     * battle reusing the UID cannot read a predecessor's leftovers
     * and concurrent battles never share a UID. Battles beyond
     * the pool size wait for a lease instead of sharing.
     */
    static final class UidPool {
        private final int base;
        private final boolean[] leased;
        // UIDs whose processes could not be confirmed dead (#162):
        // never leased again in this process, so a survivor cannot
        // interfere with the next battle on the same UID.
        private final boolean[] quarantined;

        UidPool(int base, int count) {
            this.base = base;
            this.leased = new boolean[count];
            this.quarantined = new boolean[count];
        }

        synchronized UidLease lease() throws InterruptedException {
            while (true) {
                for (int i = 0; i < leased.length; i++) {
                    if (!leased[i] && !quarantined[i]) {
                        leased[i] = true;
                        return new UidLease(this, base + i);
                    }
                }
                wait();
            }
        }

        synchronized void release(int uid) {
            int index = uid - base;
            if (index >= 0 && index < leased.length && leased[index]) {
                leased[index] = false;
                notifyAll();
            }
        }

        synchronized void quarantine(int uid) {
            int index = uid - base;
            if (index >= 0 && index < leased.length) {
                leased[index] = false;
                quarantined[index] = true;
                System.err.println("WARNING: sandbox uid " + uid
                        + " quarantined; it will not be leased again"
                        + " by this runner");
                notifyAll();
            }
        }

        synchronized boolean isQuarantined(int uid) {
            int index = uid - base;
            return index >= 0 && index < quarantined.length
                    && quarantined[index];
        }

        synchronized int leasedCount() {
            int count = 0;
            for (boolean value : leased) {
                if (value) {
                    count++;
                }
            }
            return count;
        }
    }

    static final class UidLease implements AutoCloseable {
        private final UidPool pool;
        final int uid;
        private boolean closed;

        UidLease(UidPool pool, int uid) {
            this.pool = pool;
            this.uid = uid;
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                pool.release(uid);
            }
        }

        /** Release into quarantine instead of back to the pool. */
        synchronized void quarantine() {
            if (!closed) {
                closed = true;
                pool.quarantine(uid);
            }
        }
    }

    // Pools are process-wide: BattleManager creates a runner per
    // battle, but leases must exclude across all of them.
    private static final Map<String, UidPool> UID_POOLS = new HashMap<>();

    static UidPool uidPool(int base, int count) {
        synchronized (UID_POOLS) {
            return UID_POOLS.computeIfAbsent(base + "/" + count,
                    key -> new UidPool(base, count));
        }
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
        IsolationPlan plan = isolationPlan(sandboxUid, sandboxUidCount,
                netnsMode, deadline);
        if (netnsMode == NetnsMode.REQUIRED && !plan.netns()) {
            throw BattleFailureException.infra(
                    "BATTLE_SANDBOX_NETNS=required but no "
                    + "network namespace is available on this platform ("
                    + plan.summary() + "); refusing to run battle "
                    + "with network access");
        }
        if (isolationMode == IsolationMode.REQUIRED
                && !plan.missingRequiredControls().isEmpty()) {
            // Infra before start, like netns=required above: no
            // robot code ran, so retryable with no result.
            throw BattleFailureException.infra(ISOLATION_ENV
                    + "=required but missing required controls "
                    + plan.missingRequiredControls() + " ("
                    + plan.summary() + "); refusing to run battle "
                    + "with degraded sandbox isolation");
        }
        UidLease lease = null;
        Path tempDir = null;
        try {
            Integer leasedUid;
            Path sandboxJar1;
            Path sandboxJar2;
            try {
                if (plan.sandboxUidBase() != null) {
                    lease = uidPool(plan.sandboxUidBase(),
                            plan.sandboxUidCount()).lease();
                }
                leasedUid = lease != null ? lease.uid : null;
                tempDir = Files.createTempDirectory(
                        "battle-sandbox-" + battleId + "-");
                prepareTempDir(tempDir, leasedUid);
                // The shared jar cache stays supervisor-only; each
                // battle gets private copies inside its 0700 temp
                // dir, so a robot cannot read another battle's
                // jars (its own battle's jars are necessarily
                // readable by the engine process it shares).
                tightenJarCache(robotJar1);
                tightenJarCache(robotJar2);
                sandboxJar1 = copyJarIntoSandbox(
                        robotJar1, tempDir, "robot1.jar", leasedUid);
                sandboxJar2 = copyJarIntoSandbox(
                        robotJar2, tempDir, "robot2.jar", leasedUid);
            } catch (IOException e) {
                // Lease/temp-dir/jar-copy setup is all before the
                // sandbox starts: infra, retryable, no result.
                // (finally below still releases any lease taken.)
                throw BattleFailureException.infra(
                        "cannot prepare sandbox: " + e.getMessage(), e);
            }
            Path stdoutFile = tempDir.resolve("stdout.log");
            Path stderrFile = tempDir.resolve("stderr.log");
            // Always recorded: slice 2 validation needs the
            // recording even when no store is wired in.
            Path recordingFile = tempDir.resolve("recording.jsonl");
            Path javaBinary = Path.of(System.getProperty("java.home"), "bin", "java");
            List<String> command = wrapCommand(
                    buildCommand(javaBinary, xmx, jvmFlags, engineJar,
                            tempDir, battleId, sandboxJar1, sandboxJar2,
                            config, recordingFile),
                    plan, deadline, leasedUid);
            // Secret seed line for the child's stdin pipe (never
            // argv/env); execute() writes it, closes the pipe, and
            // zeroes this array.
            byte[] seedLine = (config.seed() + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            ProcessOutcome outcome;
            try {
                outcome = execute(command, tempDir,
                        scrubbedEnvironment(tempDir), deadline,
                        stdoutFile, stderrFile, recordingFile, seedLine,
                        plan.processGroup(), leasedUid,
                        MAX_BATTLE_DISK_BYTES);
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
            if (outcome.diskQuotaExceeded()) {
                throw afterStartFailure("disk_quota_exceeded",
                        "sandbox exceeded per-battle disk quota of "
                        + MAX_BATTLE_DISK_BYTES + " bytes and was killed"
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
                        readStdoutLines(stdoutFile), battleId);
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
                log.warn("BATTLE " + battleId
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
            // Heap exhaustion that the battle survived (F2 /
            // GHSA-569m-fg9g-3mh7): a robot_error
            // OutOfMemoryError in an otherwise valid recording
            // means one robot's thread died of heap exhaustion
            // in the shared sandbox heap — possibly the victim
            // of the opponent's hoard, with the hoarder's result
            // counting. The supervisor cannot sample per-robot
            // allocation inside the child JVM (that attribution
            // belongs in the engine; Phase 2 per-robot processes
            // are the structural fix), so the fought result is
            // not accepted: the battle finishes as a
            // heap_exhaustion forfeit, charged to the robot
            // behind on score-so-far when the OOM hit (double
            // forfeit when tied/unknown), which removes the
            // erase-a-loss / starve-the-opponent payoff.
            HeapEvidence heap = heapEvidence(
                    stderrFile, recordingFile, expectedParticipants);
            if (heap.oom()) {
                quarantineRecording(battleId, recordingFile);
                throw heapFailure(heap,
                        "heap exhaustion during battle "
                        + "(OutOfMemoryError in sandbox); fought "
                        + "result not accepted");
            }
            storeRecording(battleId, recordingFile);
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for sandbox", e);
        } finally {
            // Cleanup order matters: reap any process still holding
            // the leased UID, remove UID-owned leftovers outside
            // the temp dir, delete the temp dir, and only then
            // release the UID for reuse. The UID sweep is safe
            // only with a unique lease (pool size >= 2); with a
            // single shared UID it could kill another battle, so
            // degraded mode relies on process-group cleanup alone.
            int survivors = 0;
            if (lease != null && plan.sandboxUidCount() >= 2) {
                survivors = killProcessesWithUid(lease.uid);
                cleanupSandboxOwnedFiles(lease.uid);
            }
            if (tempDir != null) {
                deleteRecursively(tempDir);
            }
            if (lease != null) {
                // Survivors could not be confirmed dead (#162):
                // never hand this UID to another battle.
                if (survivors > 0) {
                    lease.quarantine();
                } else {
                    lease.close();
                }
            }
        }
    }


    /**
     * Classifies a failure after the sandbox started. Attribution
     * is best-effort from supervisor-visible evidence (see
     * {@link #faultRobotIndex}): the engine's structured fault /
     * robot-context markers on stderr, an instantiate failure
     * naming a robot, or a trailing robot_error recording event.
     * Attributed failures forfeit that robot only; the rest are
     * double forfeits. Either way the battle finishes with a
     * result — never void/reroll.
     */
    static BattleFailureException afterStartFailure(
            String reason, String message, Path stderrFile,
            Path recordingFile, List<String> expectedParticipants) {
        int fault = faultRobotIndex(stderrFile, recordingFile,
                expectedParticipants);
        if (fault >= 0) {
            return BattleFailureException.robotFault(fault, reason, message);
        }
        // Heap exhaustion with no culprit evidence (F2 /
        // GHSA-569m-fg9g-3mh7): name it heap_exhaustion (so the
        // rate is trackable per robot version downstream)
        // instead of a generic crash, and charge the loss to
        // the robot behind on score-so-far in the partial
        // recording instead of double-forfeiting 0-0 — a robot
        // behind can no longer allocate its way out of a loss.
        // An invalid recording's snapshots are not trusted for
        // score-so-far (the validator just proved it
        // inconsistent), so that path stays a double forfeit.
        HeapEvidence heap = heapEvidence(
                stderrFile, recordingFile, expectedParticipants);
        if (heap.oom()) {
            if ("invalid_recording".equals(reason)) {
                return BattleFailureException.unattributable(
                        HEAP_EXHAUSTION_REASON, message);
            }
            return heapFailure(heap, message);
        }
        return BattleFailureException.unattributable(reason, message);
    }

    /** Forfeit reason for shared-heap exhaustion (F2). */
    static final String HEAP_EXHAUSTION_REASON = "heap_exhaustion";

    /**
     * Supervisor-visible heap-exhaustion evidence: whether an
     * OutOfMemoryError surfaced (engine stderr or a robot_error
     * recording event), and which robot was behind on
     * score-so-far at that point (-1 when tied or no turn
     * snapshot precedes it). Scores are the last turn snapshot
     * before the first OOM event, or the last snapshot overall
     * when the OOM is only on stderr (engine thread died).
     */
    record HeapEvidence(boolean oom, int behindIndex,
                        double score0, double score1) {
        static HeapEvidence none() {
            return new HeapEvidence(false, -1, 0, 0);
        }
    }

    private static BattleFailureException heapFailure(
            HeapEvidence heap, String message) {
        if (heap.behindIndex() >= 0) {
            return BattleFailureException.robotFault(
                    heap.behindIndex(), HEAP_EXHAUSTION_REASON,
                    message + " (heap exhaustion; robot behind on "
                    + "score-so-far " + heap.score0() + "-"
                    + heap.score1() + " forfeits)");
        }
        return BattleFailureException.unattributable(
                HEAP_EXHAUSTION_REASON, message
                + " (heap exhaustion; score-so-far tied or "
                + "unknown, double forfeit)");
    }

    /**
     * Scans stderr/recording for OutOfMemoryError evidence.
     * First pass is a cheap substring scan (this runs on every
     * battle, including the success path); turn snapshots are
     * parsed only when an OOM is actually present. The named
     * robot in a robot_error OOM is never taken as the culprit
     * — it may be the victim of the opponent's allocation.
     * Per-robot allocation sampling
     * (ThreadMXBean.getThreadAllocatedBytes per robot
     * ThreadGroup) cannot be done from here: the robots run in
     * the child sandbox JVM, so that attribution must live in
     * the engine (follow-up there); this is the Phase 1
     * championship-side mitigation.
     */
    static HeapEvidence heapEvidence(Path stderrFile,
                                     Path recordingFile,
                                     List<String> expectedParticipants) {
        boolean stderrOom = readTail(stderrFile, 64 * 1024)
                .contains("OutOfMemoryError");
        long size = recordingFile == null ? -1
                : sizeNoFollow(recordingFile);
        if (size < 0 || size > MAX_RECORDING_BYTES) {
            return stderrOom
                    ? new HeapEvidence(true, -1, 0, 0)
                    : HeapEvidence.none();
        }
        long firstOomLine = -1;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(openNoFollow(recordingFile),
                        StandardCharsets.UTF_8))) {
            String line;
            long index = 0;
            while ((line = reader.readLine()) != null) {
                if (line.contains("\"robot_error\"")
                        && line.contains("OutOfMemoryError")) {
                    firstOomLine = index;
                    break;
                }
                index++;
            }
        } catch (IOException e) {
            return stderrOom
                    ? new HeapEvidence(true, -1, 0, 0)
                    : HeapEvidence.none();
        }
        if (!stderrOom && firstOomLine < 0) {
            return HeapEvidence.none();
        }
        double[] scores = scoreSoFar(recordingFile,
                expectedParticipants,
                firstOomLine >= 0 ? firstOomLine : Long.MAX_VALUE);
        if (scores == null
                || Math.abs(scores[0] - scores[1]) <= 0.01) {
            return new HeapEvidence(true, -1,
                    scores == null ? 0 : scores[0],
                    scores == null ? 0 : scores[1]);
        }
        return new HeapEvidence(true,
                scores[0] < scores[1] ? 0 : 1, scores[0], scores[1]);
    }

    /**
     * Running scores from the last turn snapshot before
     * {@code beforeLine} whose robots match the expected
     * participants in order, or null when there is none.
     * Malformed snapshots (partial recording tail) are skipped.
     */
    private static double[] scoreSoFar(Path recordingFile,
                                       List<String> expectedParticipants,
                                       long beforeLine) {
        if (expectedParticipants.size() != 2) {
            return null;
        }
        double[] scores = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(openNoFollow(recordingFile),
                        StandardCharsets.UTF_8))) {
            String line;
            long index = 0;
            while (index < beforeLine
                    && (line = reader.readLine()) != null) {
                index++;
                if (!line.contains("\"type\":\"turn\"")) {
                    continue;
                }
                try {
                    JsonNode robots = MAPPER.readTree(line)
                            .path("robots");
                    if (!robots.isArray() || robots.size() != 2) {
                        continue;
                    }
                    double[] snapshot = new double[2];
                    boolean valid = true;
                    for (int i = 0; i < 2; i++) {
                        JsonNode robot = robots.get(i);
                        JsonNode score = robot.path("score");
                        if (!expectedParticipants.get(i).equals(
                                robot.path("name").asText())
                                || !score.isNumber()
                                || !Double.isFinite(score.asDouble())
                                || score.asDouble() < 0) {
                            valid = false;
                            break;
                        }
                        snapshot[i] = score.asDouble();
                    }
                    if (valid) {
                        scores = snapshot;
                    }
                } catch (IOException ignored) {
                    // Partial/malformed snapshot: keep the last
                    // well-formed one.
                }
            }
        } catch (IOException e) {
            return scores;
        }
        return scores;
    }

    /**
     * Attributes an after-start failure to one participant, or -1
     * when the evidence cannot name a culprit (double forfeit).
     * Evidence, strongest first (issue #149):
     *
     * <ol>
     *   <li>{@code ROBOT_FAULT index=<i>} — the engine's structured
     *       marker for a load/re-instantiation failure. Index-based,
     *       so mirror pairings (same classname both sides) attribute
     *       correctly where a name match cannot.</li>
     *   <li>Last {@code ROBOT_CONTEXT index=<i>} with no clear
     *       marker after it — the sandbox died (timeout, OOM,
     *       crash) while the engine thread was inside that robot's
     *       static initializer or constructor.</li>
     *   <li>Legacy instantiate/re-instantiate messages naming a
     *       participant identity, an unambiguous classname, or the
     *       private jar copy ({@code robot1.jar}/{@code robot2.jar}).</li>
     *   <li>Trailing {@code robot_error} recording event naming a
     *       participant — except {@code OutOfMemoryError}, where the
     *       named robot may be the victim of the opponent's
     *       allocation, not the culprit.</li>
     * </ol>
     *
     * <p>Stderr evidence is trustworthy because the engine routes
     * robot-written stdout/stderr to the robot's console capture
     * (RobotOutputGuard): a robot cannot forge a marker or an
     * instantiate line onto the real stderr, print a fake
     * BattleResult onto stdout, close the engine's streams, or
     * flood them — those sabotage paths no longer reach the
     * supervisor at all. What remains unattributable here is a
     * failure with no culprit evidence; heap exhaustion among
     * those is handled by {@link #heapEvidence} (score-so-far
     * loss / tracked double forfeit, F2), the rest double
     * forfeit — documented Phase-1 residual of the shared-JVM
     * design.
     */
    static int faultRobotIndex(Path stderrFile, Path recordingFile,
                               List<String> expectedParticipants) {
        String stderr = readTail(stderrFile, 64 * 1024);
        int fault = markerIndex(stderr, "ROBOT_FAULT index=",
                expectedParticipants.size());
        if (fault >= 0) {
            return fault;
        }
        int context = lastContextIndex(stderr,
                expectedParticipants.size());
        if (context >= 0) {
            return context;
        }
        int legacy = legacyInstantiateIndex(stderr,
                expectedParticipants);
        if (legacy >= 0) {
            return legacy;
        }
        // Trailing robot_error: the last recording event names the
        // robot whose thread died at the end of the battle.
        String lastLine = lastLine(recordingFile);
        if (lastLine != null && lastLine.contains("\"robot_error\"")) {
            try {
                JsonNode event = MAPPER.readTree(lastLine);
                String error = event.path("error").asText();
                if (error.contains("OutOfMemoryError")) {
                    // The allocator is unknown; the named robot may
                    // be the victim. Do not forfeit it alone.
                    return -1;
                }
                int index = expectedParticipants.indexOf(
                        event.path("robot").asText());
                if (index >= 0) {
                    return index;
                }
            } catch (IOException ignored) {
                // Unparseable recording tail: unattributable.
            }
        }
        return -1;
    }

    /**
     * Last {@code <prefix><index>} marker in stderr naming a valid
     * participant, or -1. Markers appear at line starts (engine
     * diagnostics) or after the {@code battle failed: } prefix.
     */
    private static int markerIndex(String stderr, String prefix,
                                   int participants) {
        int found = -1;
        int from = 0;
        while (true) {
            int at = stderr.indexOf(prefix, from);
            if (at < 0) {
                return found;
            }
            int index = parseMarkerIndex(stderr, at + prefix.length());
            if (index >= 0 && index < participants) {
                found = index;
            }
            from = at + prefix.length();
        }
    }

    /**
     * The robot context the sandbox died in: the last
     * {@code ROBOT_CONTEXT} marker's index, where -1 (cleared,
     * engine code) and out-of-range values mean no culprit.
     */
    private static int lastContextIndex(String stderr, int participants) {
        String prefix = "ROBOT_CONTEXT index=";
        int at = stderr.lastIndexOf(prefix);
        if (at < 0) {
            return -1;
        }
        int index = parseMarkerIndex(stderr, at + prefix.length());
        return index >= 0 && index < participants ? index : -1;
    }

    /** Parses an optionally negative integer at {@code from}. */
    private static int parseMarkerIndex(String text, int from) {
        int i = from;
        boolean negative = i < text.length() && text.charAt(i) == '-';
        if (negative) {
            i++;
        }
        int value = 0;
        boolean digits = false;
        while (i < text.length() && Character.isDigit(text.charAt(i))) {
            value = value * 10 + (text.charAt(i) - '0');
            digits = true;
            i++;
            if (value > 1000) {
                return -1;
            }
        }
        return digits ? (negative ? -value : value) : -1;
    }

    /**
     * Pre-marker instantiate evidence: "cannot instantiate robot
     * X" / "cannot re-instantiate robot X" where X is a participant
     * identity ({@code test.Mirror#2}), an unambiguous classname
     * (not shared by both participants), or the message names the
     * private jar copy the supervisor made ({@code robot1.jar} is
     * participant 0). A shared classname alone names nobody.
     */
    private static int legacyInstantiateIndex(
            String stderr, List<String> expectedParticipants) {
        for (String verb : List.of("cannot instantiate robot ",
                "cannot re-instantiate robot ")) {
            int from = 0;
            while (true) {
                int at = stderr.indexOf(verb, from);
                if (at < 0) {
                    break;
                }
                String rest = stderr.substring(at + verb.length());
                int index = instantiateNameIndex(rest,
                        expectedParticipants);
                if (index >= 0) {
                    return index;
                }
                from = at + verb.length();
            }
        }
        return -1;
    }

    private static int instantiateNameIndex(
            String rest, List<String> expectedParticipants) {
        for (int i = 0; i < expectedParticipants.size(); i++) {
            String identity = expectedParticipants.get(i);
            if (rest.startsWith(identity)
                    && isNameBoundary(rest, identity.length())) {
                return i;
            }
        }
        // Classname without the mirror suffix: only when it names
        // exactly one participant.
        int match = -1;
        for (int i = 0; i < expectedParticipants.size(); i++) {
            String className = classNameOf(
                    expectedParticipants.get(i), i);
            if (rest.startsWith(className)
                    && isNameBoundary(rest, className.length())) {
                if (match >= 0) {
                    match = -1;
                    break;
                }
                match = i;
            }
        }
        if (match >= 0) {
            return match;
        }
        // "cannot instantiate robot <class> from .../robot2.jar":
        // the supervisor's private jar copies are per-participant.
        for (int i = 0; i < expectedParticipants.size(); i++) {
            if (rest.contains("robot" + (i + 1) + ".jar")) {
                return i;
            }
        }
        return -1;
    }

    /** Strips the {@code #<index+1>} mirror suffix, if present. */
    private static String classNameOf(String identity, int index) {
        String suffix = "#" + (index + 1);
        return identity.endsWith(suffix)
                ? identity.substring(0, identity.length() - suffix.length())
                : identity;
    }

    private static boolean isNameBoundary(String text, int length) {
        return length >= text.length()
                || !Character.isJavaIdentifierPart(text.charAt(length))
                        && text.charAt(length) != '.'
                        && text.charAt(length) != '#';
    }

    /**
     * Supervisor reads of sandbox-writable files (issue #156):
     * stdout/stderr/recording live in the temp dir a waived robot
     * can write, so every read is NOFOLLOW (a symlink swap must
     * not turn the root supervisor into a read-as-root oracle)
     * and bounded (whole-file reads of a 256 MiB output into
     * supervisor memory are not acceptable in the failure path).
     */
    static boolean isRegularNoFollow(Path file) {
        return file != null && Files.isRegularFile(
                file, LinkOption.NOFOLLOW_LINKS);
    }

    static long sizeNoFollow(Path file) {
        try {
            if (!isRegularNoFollow(file)) {
                return -1;
            }
            return Files.readAttributes(file,
                    BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).size();
        } catch (IOException e) {
            return -1;
        }
    }

    static InputStream openNoFollow(Path file) throws IOException {
        if (!isRegularNoFollow(file)) {
            throw new IOException(file + " is not a regular file");
        }
        return Channels.newInputStream(FileChannel.open(file,
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
    }

    /** Bounded stdout read for result parsing. */
    static List<String> readStdoutLines(Path stdoutFile)
            throws IOException {
        long size = sizeNoFollow(stdoutFile);
        if (size < 0) {
            throw new IOException("sandbox stdout is not a regular file");
        }
        if (size > MAX_STDOUT_BYTES) {
            throw new IOException("sandbox stdout of " + size
                    + " bytes exceeds cap " + MAX_STDOUT_BYTES);
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(openNoFollow(stdoutFile),
                        StandardCharsets.UTF_8))) {
            return reader.lines().toList();
        }
    }

    /**
     * Last {@code maxBytes} of a file, seek-read (#162): poll caps
     * are 16 MiB but prlimit fsize is 256 MiB, so a flood between
     * polls must not land whole in supervisor heap.
     */
    static String readTail(Path file, int maxBytes) {
        try {
            long size = sizeNoFollow(file);
            if (size < 0) {
                return "";
            }
            int length = (int) Math.min(size, maxBytes);
            ByteBuffer buffer = ByteBuffer.allocate(length);
            try (FileChannel channel = FileChannel.open(file,
                    StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS)) {
                channel.position(size - length);
                while (buffer.hasRemaining()
                        && channel.read(buffer) >= 0) {
                    // Read the tail window only.
                }
            }
            return new String(buffer.array(), 0, buffer.position(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /** Lines of a file at most {@code maxBytes}, else IOException.
     * NOFOLLOW (#156): sandbox-writable files are never read
     * through a symlink. */
    static List<String> readLinesCapped(Path file, long maxBytes)
            throws IOException {
        long size = sizeNoFollow(file);
        if (size < 0) {
            throw new IOException(file + " is not a regular file");
        }
        if (size > maxBytes) {
            throw new IOException(file.getFileName() + " is " + size
                    + " bytes, over the " + maxBytes + " byte cap");
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(openNoFollow(file),
                        StandardCharsets.UTF_8))) {
            return reader.lines().toList();
        }
    }

    private static String lastLine(Path file) {
        long size = sizeNoFollow(file);
        if (size < 0) {
            return null;
        }
        // A recording line is capped at 1 MiB by the validator;
        // the tail window covers a whole final line.
        String tail = readTail(file, 1024 * 1024 + 64 * 1024);
        String last = null;
        boolean truncatedFirst = size > tail.length();
        String[] lines = tail.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i == 0 && truncatedFirst) {
                continue;
            }
            if (!lines[i].isBlank()) {
                last = lines[i];
            }
        }
        return last;
    }

    /**
     * The per-battle temp dir is the sandbox's HOME/TMPDIR and
     * holds the recording it writes. When the sandbox drops to
     * its leased UID the dir is chowned to that UID and kept
     * 0700: writable by the sandbox, by nobody else except the
     * root supervisor that reads the recording back and deletes
     * it. Without a drop it stays supervisor-owned 0700 (the
     * default createTempDirectory mode).
     */
    private static void prepareTempDir(Path tempDir, Integer leasedUid)
            throws IOException {
        Files.setPosixFilePermissions(tempDir, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE));
        if (leasedUid == null) {
            return;
        }
        Files.setAttribute(tempDir, "unix:uid", leasedUid);
        try {
            Files.setAttribute(tempDir, "unix:gid", leasedUid);
        } catch (Exception e) {
            // Group ownership is cosmetic next to the 0700 mode.
            log.warn("WARNING: could not chgrp sandbox temp dir "
                    + tempDir + ": " + e);
        }
    }

    /**
     * Copies a robot jar into the battle's private temp dir,
     * owned by the leased UID and read-only (0400). The sandbox
     * never gets a path into the shared jar cache.
     */
    static Path copyJarIntoSandbox(Path sourceJar, Path tempDir,
                                   String fileName, Integer leasedUid)
            throws IOException {
        Path copy = tempDir.resolve(fileName);
        Files.copy(sourceJar, copy, StandardCopyOption.COPY_ATTRIBUTES);
        Files.setPosixFilePermissions(copy,
                EnumSet.of(PosixFilePermission.OWNER_READ));
        if (leasedUid != null) {
            Files.setAttribute(copy, "unix:uid", leasedUid);
            try {
                Files.setAttribute(copy, "unix:gid", leasedUid);
            } catch (Exception e) {
                log.warn("WARNING: could not chgrp sandbox jar "
                        + copy + ": " + e);
            }
        }
        return copy;
    }

    /**
     * The shared jar cache is supervisor-only: cached jars 0600
     * and the cache directory (robots/) 0700, so a sandbox UID
     * cannot list or read other battles' jars. Best-effort for
     * jars outside the cache (dev/tests); the private copy is
     * what the sandbox actually reads.
     */
    private static void tightenJarCache(Path jar) {
        try {
            Files.setPosixFilePermissions(jar, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (Exception e) {
            log.warn("WARNING: could not tighten robot jar "
                    + jar + " permissions: " + e);
        }
        Path parent = jar.toAbsolutePath().getParent();
        if (parent != null && parent.getFileName() != null
                && parent.getFileName().toString().equals("robots")) {
            try {
                Files.setPosixFilePermissions(parent, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE));
            } catch (Exception e) {
                log.warn("WARNING: could not tighten jar "
                        + "cache dir " + parent + ": " + e);
            }
        }
    }

    private void storeRecording(UUID battleId, Path recordingFile) {
        if (recordingStore == null || recordingFile == null) {
            return;
        }
        // Best-effort, as before: a recording failure must never
        // lose the BattleFinished event.
        try {
            if (!isRegularNoFollow(recordingFile)) {
                log.warn("BATTLE " + battleId
                        + ": sandbox wrote no recording");
                return;
            }
            long size = sizeNoFollow(recordingFile);
            if (size > MAX_RECORDING_BYTES) {
                log.warn("BATTLE " + battleId + ": recording of "
                        + size + " bytes exceeds cap " + MAX_RECORDING_BYTES
                        + "; not stored");
                return;
            }
            // Gzip-streamed to object storage by the store; the
            // recording is never loaded into memory here.
            recordingStore.writeFile(battleId, recordingFile);
        } catch (Exception e) {
            log.warn("BATTLE " + battleId
                    + ": failed to store recording: " + e);
        }
    }

    private void quarantineRecording(UUID battleId, Path recordingFile) {
        if (recordingStore == null
                || !isRegularNoFollow(recordingFile)
                || sizeNoFollow(recordingFile) > MAX_RECORDING_BYTES) {
            return;
        }
        try {
            recordingStore.quarantine(battleId, recordingFile);
        } catch (Exception e) {
            log.warn("BATTLE " + battleId
                    + ": failed to quarantine recording: " + e);
        }
    }

    record ProcessOutcome(int exitCode, boolean timedOut,
                          boolean outputTooLarge,
                          boolean diskQuotaExceeded) {
    }

    /**
     * Runs a process with a scrubbed environment, output redirected
     * to files, a wall-clock deadline, output size caps, and a
     * per-battle disk quota on the work dir — all checked while it
     * runs (a robot printing or writing forever must not fill the
     * disk before the deadline). Timeout or cap breach kills the
     * whole process tree/group, and descendants left behind after
     * a normal exit are reaped before returning. {@code seedLine}
     * (the secret seed line, or null) is written to the child's
     * stdin pipe, the pipe is closed, and the array is zeroed —
     * in all paths, including a failed start.
     */
    static ProcessOutcome execute(List<String> command, Path workDir,
                                  Map<String, String> environment,
                                  Duration deadline,
                                  Path stdoutFile, Path stderrFile,
                                  Path recordingFile, byte[] seedLine)
            throws IOException, InterruptedException {
        return execute(command, workDir, environment, deadline,
                stdoutFile, stderrFile, recordingFile, seedLine,
                false, null, MAX_BATTLE_DISK_BYTES);
    }

    static ProcessOutcome execute(List<String> command, Path workDir,
                                  Map<String, String> environment,
                                  Duration deadline,
                                  Path stdoutFile, Path stderrFile,
                                  Path recordingFile, byte[] seedLine,
                                  boolean processGroup,
                                  Integer sandboxUid, long maxDiskBytes)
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
        boolean diskQuotaExceeded = false;
        int tick = 0;
        try {
            while (true) {
                if (process.waitFor(250, TimeUnit.MILLISECONDS)) {
                    break;
                }
                if (sizeOf(stdoutFile) > MAX_STDOUT_BYTES
                        || sizeOf(stderrFile) > MAX_STDERR_BYTES
                        || (recordingFile != null
                                && sizeOf(recordingFile) > MAX_RECORDING_BYTES)) {
                    outputTooLarge = true;
                    killProcessTree(process, processGroup, sandboxUid);
                    break;
                }
                // Disk quota walk is heavier than stat-ing three
                // files; once a second is plenty next to the tmpfs
                // cap that bounds total writes between checks.
                if (++tick % 4 == 0
                        && diskUsageExceeded(workDir, maxDiskBytes,
                                sandboxUid)) {
                    diskQuotaExceeded = true;
                    killProcessTree(process, processGroup, sandboxUid);
                    break;
                }
                if (System.nanoTime() >= deadlineNanos) {
                    timedOut = true;
                    killProcessTree(process, processGroup, sandboxUid);
                    break;
                }
            }
        } catch (InterruptedException e) {
            // Never leave a sandbox running behind an interrupt.
            try {
                killProcessTree(process, processGroup, sandboxUid);
            } catch (InterruptedException killInterrupted) {
                Thread.currentThread().interrupt();
            }
            throw e;
        }
        // A forking robot can leave descendants behind after the
        // JVM exits normally; reap them before the UID lease and
        // temp dir are released.
        cleanupRemainingDescendants(process, processGroup, sandboxUid);
        // Output caps again after exit (issue #156): a
        // fast-exiting sandbox skips the 250 ms poll entirely.
        if (!outputTooLarge
                && (sizeOf(stdoutFile) > MAX_STDOUT_BYTES
                        || sizeOf(stderrFile) > MAX_STDERR_BYTES
                        || (recordingFile != null
                                && sizeOf(recordingFile)
                                        > MAX_RECORDING_BYTES))) {
            outputTooLarge = true;
        }
        if (!diskQuotaExceeded
                && diskUsageExceeded(workDir, maxDiskBytes, sandboxUid)) {
            diskQuotaExceeded = true;
        }
        return new ProcessOutcome(process.exitValue(), timedOut,
                outputTooLarge, diskQuotaExceeded);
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

    /**
     * Kills the sandbox process and every descendant: SIGTERM to
     * the process group (when setsid gave it one) plus the
     * descendant snapshot, grace period, then SIGKILL to whatever
     * remains. A double-forked daemon escapes the descendant
     * snapshot but not the process group (unless it setsids
     * itself, which the scanner's process/thread bans and the
     * UID sweep in run() backstop).
     */
    private static void killProcessTree(Process process,
                                        boolean processGroup,
                                        Integer sandboxUid)
            throws InterruptedException {
        List<ProcessHandle> descendants =
                process.toHandle().descendants().toList();
        signalTree(process, descendants, processGroup, sandboxUid, false);
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            signalTree(process, descendants, processGroup, sandboxUid, true);
            process.waitFor(10, TimeUnit.SECONDS);
        }
        cleanupRemainingDescendants(process, processGroup, sandboxUid);
    }

    private static void signalTree(Process process,
                                   List<ProcessHandle> descendants,
                                   boolean processGroup,
                                   Integer sandboxUid, boolean forcibly) {
        for (ProcessHandle handle : treeHandles(
                process, descendants, processGroup, sandboxUid)) {
            if (forcibly) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        }
    }

    /**
     * Handles to signal: the root, its descendant snapshot, and —
     * with a verified process group — every current group member
     * (filtered to the leased UID when known). Never includes
     * the supervisor itself or its process group.
     */
    private static List<ProcessHandle> treeHandles(
            Process process, List<ProcessHandle> descendants,
            boolean processGroup, Integer sandboxUid) {
        Map<Long, ProcessHandle> handles = new LinkedHashMap<>();
        handles.put(process.pid(), process.toHandle());
        for (ProcessHandle descendant : descendants) {
            handles.put(descendant.pid(), descendant);
        }
        if (processGroup) {
            for (ProcessHandle member : processGroupMembers(
                    process.pid(), sandboxUid)) {
                handles.put(member.pid(), member);
            }
        }
        handles.remove(ProcessHandle.current().pid());
        return List.copyOf(handles.values());
    }

    /**
     * Reaps descendants/group members still alive after the root
     * process exited: SIGTERM, brief grace, SIGKILL.
     */
    private static void cleanupRemainingDescendants(
            Process process, boolean processGroup, Integer sandboxUid)
            throws InterruptedException {
        List<ProcessHandle> remaining = remainingDescendants(
                process, processGroup, sandboxUid);
        if (remaining.isEmpty()) {
            return;
        }
        log.warn("WARNING: sandbox left " + remaining.size()
                + " descendant process(es) behind; killing them");
        for (ProcessHandle handle : remaining) {
            handle.destroy();
        }
        if (!waitForAllDead(remaining, process, processGroup,
                sandboxUid, 2_000)) {
            for (ProcessHandle handle : remainingDescendants(
                    process, processGroup, sandboxUid)) {
                handle.destroyForcibly();
            }
            waitForAllDead(remaining, process, processGroup,
                    sandboxUid, 5_000);
        }
    }

    private static List<ProcessHandle> remainingDescendants(
            Process process, boolean processGroup, Integer sandboxUid) {
        Map<Long, ProcessHandle> handles = new LinkedHashMap<>();
        if (process.isAlive()) {
            process.toHandle().descendants()
                    .forEach(handle -> handles.put(handle.pid(), handle));
        }
        if (processGroup) {
            for (ProcessHandle member : processGroupMembers(
                    process.pid(), sandboxUid)) {
                handles.put(member.pid(), member);
            }
        }
        handles.remove(process.pid());
        handles.remove(ProcessHandle.current().pid());
        return handles.values().stream()
                .filter(SandboxBattleRunner::isProcessAlive)
                .toList();
    }

    private static boolean waitForAllDead(
            List<ProcessHandle> handles, Process process,
            boolean processGroup, Integer sandboxUid, long timeoutMillis)
            throws InterruptedException {
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadlineNanos) {
            boolean anyAlive = handles.stream()
                    .anyMatch(SandboxBattleRunner::isProcessAlive)
                    || !remainingDescendants(
                            process, processGroup, sandboxUid).isEmpty();
            if (!anyAlive) {
                return true;
            }
            Thread.sleep(50);
        }
        return handles.stream()
                .noneMatch(SandboxBattleRunner::isProcessAlive);
    }

    /** Alive and not a zombie (zombies hold no resources). */
    static boolean isProcessAlive(ProcessHandle handle) {
        if (!handle.isAlive()) {
            return false;
        }
        try {
            String state = parseProcStatState(Files.readString(
                    Path.of("/proc", Long.toString(handle.pid()), "stat")));
            return !"Z".equals(state) && !"X".equals(state);
        } catch (Exception e) {
            return handle.isAlive();
        }
    }

    /**
     * Current members of a process group, found by scanning
     * /proc. Refuses the supervisor's own group and pid <= 1.
     * When {@code sandboxUid} is known, only members running as
     * that UID are returned (guards against pid/pgid reuse).
     */
    static List<ProcessHandle> processGroupMembers(long pgid,
                                                   Integer sandboxUid) {
        if (pgid <= 1 || pgid == supervisorPgid()) {
            return List.of();
        }
        List<ProcessHandle> members = new ArrayList<>();
        for (long pid : procPids()) {
            try {
                Long memberPgid = parseProcStatPgid(Files.readString(
                        Path.of("/proc", Long.toString(pid), "stat")));
                if (memberPgid == null || memberPgid != pgid) {
                    continue;
                }
                if (sandboxUid != null
                        && !Integer.valueOf(sandboxUid).equals(
                                effectiveUidOf(pid))) {
                    continue;
                }
                ProcessHandle.of(pid).ifPresent(members::add);
            } catch (Exception ignored) {
                // Process exited mid-scan.
            }
        }
        return members;
    }

    /**
     * Final UID sweep before a lease is released: kill anything
     * still running as the leased UID (e.g. a daemon that
     * setsid'd out of the battle's process group), looping until
     * none are alive (#162): a process forking during one sweep
     * could survive it and live into the next lease of the UID.
     * Returns how many processes are still alive after bounded
     * rounds; the caller quarantines the lease when that is
     * non-zero. Only safe with a unique lease; run() gates on
     * pool size >= 2.
     */
    static int killProcessesWithUid(int uid) {
        int initial = processesWithUid(uid).size();
        if (initial == 0) {
            return 0;
        }
        log.warn("WARNING: " + initial
                + " process(es) still running as sandbox uid " + uid
                + " after battle; killing them");
        for (int round = 0; round < 3; round++) {
            List<ProcessHandle> handles = processesWithUid(uid);
            if (handles.isEmpty()) {
                return 0;
            }
            for (ProcessHandle handle : handles) {
                if (round == 0) {
                    handle.destroy();
                } else {
                    handle.destroyForcibly();
                }
            }
            long deadlineNanos = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < deadlineNanos
                    && !processesWithUid(uid).isEmpty()) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return processesWithUid(uid).size();
                }
            }
        }
        return processesWithUid(uid).size();
    }

    private static List<ProcessHandle> processesWithUid(int uid) {
        List<ProcessHandle> handles = new ArrayList<>();
        for (long pid : procPids()) {
            if (pid == ProcessHandle.current().pid()) {
                continue;
            }
            if (Integer.valueOf(uid).equals(effectiveUidOf(pid))) {
                ProcessHandle.of(pid)
                        .filter(SandboxBattleRunner::isProcessAlive)
                        .ifPresent(handles::add);
            }
        }
        return handles;
    }

    private static List<Long> procPids() {
        try (Stream<Path> entries = Files.list(Path.of("/proc"))) {
            return entries
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.chars().allMatch(Character::isDigit))
                    .map(Long::parseLong)
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Effective UID from /proc/&lt;pid&gt;/status, or null. */
    static Integer effectiveUidOf(long pid) {
        try {
            for (String line : Files.readAllLines(
                    Path.of("/proc", Long.toString(pid), "status"))) {
                if (line.startsWith("Uid:")) {
                    // real, effective, saved, fs
                    return Integer.parseInt(line.split("\\s+")[2]);
                }
            }
        } catch (Exception ignored) {
            // Process exited or /proc unavailable.
        }
        return null;
    }

    /**
     * Removes files the sandbox left outside its temp dir in the
     * world-writable scratch areas (/tmp, /dev/shm), identified
     * by leased-UID ownership, before the UID is reused. The
     * container rootfs is read-only and the jar cache/recordings
     * are supervisor-only, so these are the only other places a
     * sandbox UID can write.
     */
    static void cleanupSandboxOwnedFiles(int uid) {
        for (Path scratch : List.of(Path.of("/tmp"), Path.of("/dev/shm"))) {
            try (Stream<Path> entries = Files.list(scratch)) {
                for (Path entry : entries.toList()) {
                    try {
                        Object owner = Files.getAttribute(entry,
                                "unix:uid", LinkOption.NOFOLLOW_LINKS);
                        if (Integer.valueOf(uid).equals(owner)) {
                            deleteRecursively(entry);
                        }
                    } catch (Exception ignored) {
                        // Entry vanished or cannot be stat'ed.
                    }
                }
            } catch (Exception ignored) {
                // Scratch dir unavailable.
            }
        }
    }

    /**
     * Whether the battle temp dir exceeds its disk quota (total
     * regular-file bytes or entry count). Symlinks are not
     * followed; files vanishing mid-walk are ignored.
     */
    static boolean diskUsageExceeded(Path dir, long maxBytes) {
        return diskUsageExceeded(dir, maxBytes, null);
    }

    /**
     * Temp-dir quota plus, when a UID is leased, bytes the sandbox
     * wrote outside its temp dir into the shared scratch areas
     * (/tmp, /dev/shm) (#162): the quota walk alone never saw
     * those, so a file-capable robot could fill the shared tmpfs
     * uncounted. Scratch entries inside the temp dir are already
     * counted by the walk and skipped here.
     */
    static boolean diskUsageExceeded(Path dir, long maxBytes,
                                     Integer sandboxUid) {
        long total = 0;
        int entries = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            // Bounded iteration: a robot creating millions of
            // files must not make the supervisor materialize them.
            var iterator = walk.limit(MAX_BATTLE_DISK_ENTRIES + 1L)
                    .iterator();
            while (iterator.hasNext()) {
                Path path = iterator.next();
                if (++entries > MAX_BATTLE_DISK_ENTRIES) {
                    return true;
                }
                try {
                    BasicFileAttributes attributes = Files.readAttributes(
                            path, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isRegularFile()) {
                        total += attributes.size();
                        if (total > maxBytes) {
                            return true;
                        }
                    }
                } catch (IOException ignored) {
                    // Vanished mid-walk.
                }
            }
        } catch (Exception e) {
            return false;
        }
        if (sandboxUid != null) {
            total += scratchBytesOwnedBy(sandboxUid, dir,
                    maxBytes - total);
            if (total > maxBytes) {
                return true;
            }
        }
        return total > maxBytes;
    }

    /**
     * Regular-file bytes owned by {@code uid} under /tmp and
     * /dev/shm, excluding {@code excludeDir} (the battle temp dir,
     * counted by the quota walk). Stops early past {@code budget}.
     */
    static long scratchBytesOwnedBy(int uid, Path excludeDir,
                                    long budget) {
        long total = 0;
        Path excluded = excludeDir == null ? null
                : excludeDir.toAbsolutePath().normalize();
        for (Path scratch : List.of(Path.of("/tmp"), Path.of("/dev/shm"))) {
            List<Path> topLevel;
            try (Stream<Path> entries = Files.list(scratch)) {
                topLevel = entries.toList();
            } catch (Exception e) {
                continue;
            }
            for (Path entry : topLevel) {
                Path absolute = entry.toAbsolutePath().normalize();
                if (excluded != null && absolute.equals(excluded)) {
                    continue;
                }
                try {
                    Object owner = Files.getAttribute(entry,
                            "unix:uid", LinkOption.NOFOLLOW_LINKS);
                    if (!Integer.valueOf(uid).equals(owner)) {
                        continue;
                    }
                } catch (Exception ignored) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(entry)) {
                    var iterator = walk
                            .limit(MAX_BATTLE_DISK_ENTRIES + 1L)
                            .iterator();
                    while (iterator.hasNext()) {
                        Path path = iterator.next();
                        if (excluded != null && path.toAbsolutePath()
                                .normalize().startsWith(excluded)) {
                            continue;
                        }
                        try {
                            BasicFileAttributes attributes =
                                    Files.readAttributes(path,
                                            BasicFileAttributes.class,
                                            LinkOption.NOFOLLOW_LINKS);
                            if (attributes.isRegularFile()) {
                                total += attributes.size();
                                if (total > budget) {
                                    return total;
                                }
                            }
                        } catch (IOException ignored) {
                            // Vanished mid-walk.
                        }
                    }
                } catch (Exception ignored) {
                    // Entry vanished or unreadable.
                }
            }
        }
        return total;
    }

    private static long sizeOf(Path file) {
        return Math.max(0, sizeNoFollow(file));
    }

    private static String stderrSuffix(Path stderrFile) {
        String stderr = readTail(stderrFile, STDERR_LOG_CHARS * 4);
        if (stderr.isBlank()) {
            return "";
        }
        if (stderr.length() > STDERR_LOG_CHARS) {
            stderr = stderr.substring(stderr.length() - STDERR_LOG_CHARS);
        }
        return "; sandbox stderr (tail): " + stderr.strip();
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
