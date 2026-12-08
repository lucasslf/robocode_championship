# Battle runner service — design

Status: proposal, 2026-12-04, adversarially reviewed same day.
Slices 1-6 implemented 2026-12-04 (sandbox process, recording
validator, jar hash verification, runner/API role split, sandbox
OS hardening, recordings to object storage — below); the rest is
still proposal.

**Hard gate**: strictly anti-cheating results are only achievable
when the engine runs on the trusted side and each robot is its own
sandbox process (Phase 2 protocol below). While engine + robots
share a JVM (Phase 1), the runner *contains* robot code but cannot
*guarantee* result integrity: in-JVM tampering can produce a fully
legal-looking recording of a battle that never happened, and neither
recording validation nor re-run audits can prove otherwise. Ranked
public results that matter must wait for Phase 2, or explicitly
accept that residual risk.

## Why

1. **Scale**: battles are the CPU bottleneck (host at ~78% steady,
   pool of 2). A stateless runner scales horizontally: queue +
   N workers (ECS/ASG), or Lambda per battle.
2. **Anti-cheat / sandboxing**: today untrusted robot bytecode runs
   in-process in battle-service, with its DB/Kafka credentials and
   filesystem. That is the biggest known gap before public launch.
   The runner isolates robot code so it cannot reach credentials,
   other battles, or — critically — the result.

## Threat model (strict)

Assume the robot author is adversarial, including an AI agent
optimizing win rate with code execution inside its robot and an API
account. The robot must not be able to:

- write, forge, or alter the battle result or recording;
- read credentials, environment, other robots' jars/data, or the
  filesystem outside its sandbox;
- reach the network (no exfiltration, no calling home, no hitting
  our APIs from inside a battle);
- affect other battles or the host (CPU/memory/disk/process DoS,
  fork bombs, native code);
- learn the seed or opponent identity beyond what the game API
  legitimately exposes, or adapt across battles via persisted state;
- substitute a different jar than the one that was scanned/registered.

Non-goals: preventing a robot from playing well, or from exploiting
*game rules* through legitimate API calls (that is gameplay; engine
bugs are fixed in the engine).

## Core principle: the result is never produced by untrusted code

There is no "result file" a robot could write. The result is computed
by trusted code from a recording that trusted code produced or
validated, and is accepted by the platform only over an authenticated
channel from the runner supervisor — never from the sandbox.

### Two trust zones

```
platform (championship/robot services)
   |  signed battle request (queue)
   v
+---------------- runner host / task ----------------+
| SUPERVISOR (trusted)                               |
|  - holds credentials (queue, object storage)       |
|  - verifies jar hashes, writes jars read-only      |
|  - spawns sandbox, enforces limits, kills on time  |
|  - receives recording over a pipe it owns          |
|  - validates recording, computes/signs result      |
|        | spawn, no creds, no network               |
|        v                                           |
| SANDBOX (untrusted): engine + robot jars           |
|  - read-only FS except small tmpfs scratch         |
|  - no network namespace, no env secrets            |
|  - CPU/memory/pids/wall-clock cgroup limits        |
|  - stdout/stderr captured, size-capped, untrusted  |
+----------------------------------------------------+
   |  signed result + recording (object storage)
   v
platform verifies signature + battleId + jar hashes
```

The supervisor is the only component with credentials. The sandbox
process gets: the two robot jars (read-only), the battle config, and
a pipe. It returns the recording stream on that pipe. Anything the
sandbox prints or writes elsewhere is discarded.

### The hard problem: engine and robots share a JVM

In Phase 1 the engine loads robot classes in-process (that is how
existing jars work). Untrusted bytecode in the same JVM as the engine
can, in principle, use reflection/threads to tamper with engine
state and fabricate a recording. A sandbox alone does not make the
*result* trustworthy; it only contains the blast radius. So result
integrity needs defense in depth:

1. **Recording validation (trusted)**: the supervisor replays the
   recording against engine rules — physics, energy accounting,
   bullet damage, scoring — and rejects impossible battles. The
   score is recomputed from validated events, never taken from the
   sandbox's claim. A fabricated recording must be a fully
   self-consistent legal battle to pass.
2. **Re-run audits — with a determinism caveat**: battles are *not*
   deterministic today. Robot-visible randomness (`Math.random`,
   unseeded `Utils.getRandom()`) and the per-turn CPU/wall-clock
   budget make outcomes host- and timing-dependent, so byte-for-byte
   recording hashes will not reproduce and must not be used as an
   audit criterion. Until determinism is real (seeded RNG for all
   robot-visible randomness — only enforceable out-of-process — and
   deterministic turn accounting instead of wall/CPU time), audits
   are statistical similarity checks only: they can flag anomalies,
   never prove tampering. Attackers can also hide inside expected
   nondeterminism.
3. **Structural fix (Phase 2 protocol)**: engine in the trusted
   supervisor process; each robot in its own sandbox process,
   communicating per-turn over a pipe (the language-agnostic robot
   protocol already planned). Then robot code physically cannot
   touch engine state, and the result is trustworthy by construction.
   The runner contract below is designed so this swap changes
   nothing outside the sandbox.

Until (3), results are *contained, not trustworthy* (see hard gate
above). Mitigations that raise the bar without closing it:
- **Allowlist classloading**, not denylist scanning (implemented,
  issue #86): `AllowlistClassLoader` resolves only the robot jar's
  own classes (jar-only, no engine-classpath fallback), the
  `robocode.*` API except the peer interfaces, and an enumerated
  JDK surface (collections, math, geometry, painting, in-memory
  streams, the waived legacy data-file classes) with dangerous
  classes inside allowed packages named and denied. Threads,
  network, reflection, scripting, management, `ServiceLoader`,
  XMLDecoder and JDK/engine internals fail to load even by
  runtime-assembled name; resources are jar-only; the robot
  thread's TCCL is pinned to the robot loader. Lambda/string-concat
  bootstrap classes and serialization accessors must load (the JVM
  resolves them through the robot loader) — the scanner's member
  rules keep them uncallable from robot code. Measured on the
  56-jar legacy corpus: 53 jars reference only allowlisted classes;
  the exceptions are ScalarR (not a robot), Toad (`Thread`, already
  scanner-rejected) and Garm (`javax.imageio.ImageIO`). Scanner
  pass rates unchanged: public 23/56, legacy-waiver 54/56. The
  upload scanner remains a constant-pool denylist — layer one
  only; the loader controls which classes load, not which methods
  are called on an allowed class.
- Strip/ignore jar manifest `Class-Path:` (never load unscanned
  code); reject duplicate jar entries at upload (scanner/loader
  parser differential); `robot.classname` must be in the robot's
  own package and extend a robot base class.
- Thread escapes (#148): scanner + allowlist deny
  `StreamSupport` (parallel-stream factory) and
  `java.awt.EventQueue`, scanner member-denies
  `ConcurrentHashMap` threshold bulk operations and declared
  `finalize()`, jar `META-INF/INDEX.LIST` is rejected at upload
  and load like `Class-Path`, and the sandbox JVM hardcodes
  `ForkJoinPool.common.parallelism=1` + `java.awt.headless=true`
  (not removable via the tuning-flags env).
- Engine invariant assertions each turn (energy deltas only from
  known causes, etc.) as detection speed bumps.
- Recording validation, statistical audits, anomaly monitoring,
  takedown.

## Contract

Request (platform -> queue -> supervisor), signed by platform:

```json
{
  "battleId": "uuid",
  "robots": [
    {"robotId": "uuid", "versionId": "uuid", "jarSha256": "hex"},
    {"robotId": "uuid", "versionId": "uuid", "jarSha256": "hex"}
  ],
  "config": {"rounds": 10, "width": 800, "height": 600,
             "gunCoolingRate": 0.1},
  "deadlineSeconds": 120
}
```

- Jars are fetched **by content hash only** from platform object
  storage (`jars/<sha256>`), never from arbitrary URLs (SSRF: the
  supervisor has network position + credentials). Size-capped
  streaming download, hash-while-streaming, abort on cap. Local jar
  cache is supervisor-writable only, files read-only, hash
  re-verified on cache hit.
- Seed: fresh high-entropy per battle, never reused, derived via
  CSPRNG/HMAC per-round sub-seeds so observing start positions
  reveals nothing about later rounds (a 48-bit `java.util.Random`
  seed is recoverable from round-1 outputs). Seed never appears in
  sandbox-visible args/env/files; not published with results until
  the battle is final and the seed retired.
- Requests are signed with expiry + unique request id (replay =
  cost DoS); queue dedups on request id.
- **Lease-bound results**: the platform issues a short-lived
  single-use lease binding worker identity ↔ battleId ↔ jar hashes
  ↔ config hash. A result is accepted only with a valid lease,
  signed (KMS asymmetric, sign-only, per-worker identity) over the
  canonical encoding of battleId, config hash, jar hashes,
  recording hash, and scores. Expired/replayed leases and second
  results for a battleId are rejected. `engineVersion` is pinned by
  the platform to acceptable image digests, not self-asserted.

Result (supervisor -> platform), signed by supervisor:

```json
{
  "battleId": "uuid",
  "status": "finished | failed | invalid",
  "scores": [{"robotId": "uuid", "score": 1234, "...": "..."}],
  "leaseId": "uuid",
  "recordingSha256": "hex",
  "jarSha256": ["hex", "hex"],
  "engineVersion": "git-sha",
  "validation": "passed"
}
```

- Platform verifies signature, battleId, and jar hashes match what
  it requested before recording standings. Unsigned/mismatched
  results are dropped and alerted.
- Recording goes to object storage (gzipped JSONL) under a
  **content-addressed key** (`recordings/<sha256>.jsonl.gz`), not
  Mongo documents: cheaper at ladder scale, no DB credentials in the
  runner, and post-signing substitution is detectable. Workers get
  write-once IAM (put to their battle prefix, never overwrite);
  bucket versioning/Object Lock; replay verifies the hash.
- Hard caps everywhere: recording bytes/events (pipe drained with a
  cap, early abort), config bounds (rounds/arena) validated by
  platform *and* supervisor, validator time/memory limits with
  streaming validation. The validator shares engine rule code
  (replay mode of the same library) and is fuzzed against the
  engine with mutated recordings in CI; validation failure means
  "untrusted", not proof of cheating.

## Sandbox rules

- One battle per sandbox process; fresh process/tmpfs/classloaders,
  verified per battle even when workers are reused. No robot data
  files until per-robot isolation exists (persistence = cross-battle
  adaptation). In Phase 1 both jars are in one sandbox, so a robot
  can read the opponent's classes via its classloader — code theft
  is a known Phase 1 exposure, closed by per-robot processes in
  Phase 2. Stdout/recording are covert channels; stdout is capped,
  sanitized, and never parsed for results.
- Distinct UID from supervisor, `no_new_privs`, hidepid=2, all
  supervisor fds close-on-exec (robot code must not inherit queue/
  storage sockets or a writable pipe it can forge frames into).
- Separate network namespace with no routes (not just egress-deny:
  DNS/metadata/IPv6 bypasses); startup self-test attempts
  connect/DNS/metadata and fails the battle closed if reachable.
  Mechanism specified per deployment target (ECS Fargate restricts
  seccomp/namespace control — verify before choosing it).
- Read-only root filesystem; tmpfs scratch `noexec,nosuid,nodev`
  with size cap; jars mounted read-only; no writable path shared
  with supervisor.
- Environment scrubbed: no credentials, no platform URLs, no seed.
- cgroup limits: CPU, memory, pids, fds, disk writes; wall-clock
  deadline proportional to rounds with an absolute max, enforced by
  supervisor kill. One battle per core (cpu.max/pinning) so host
  contention and GC/thread pressure don't decide battles; per-robot
  CPU accounting charges threads/GC to the robot.
- No native code: scanner rejects native methods; seccomp allowlist
  blocks exec/fork/ptrace/mount.

- **Data-file APIs decision (2026-12-04)**: `java/io/File*` stays
  denied for public uploads (waived only for admin legacy imports)
  until this sandbox exists. ~18 of 56 top legacy bots use data
  files; once the sandbox confines file access to a per-robot data
  directory, the scanner allows them publicly. Uploadability is
  gated on isolation, not on relaxing the scanner first.

## Scaling / deployment options

Same container image, three ways to run it:

1. **Queue + worker pool (recommended first)**: SQS (or existing
   Kafka) + ECS service or ASG; autoscale on queue depth. Workers
   are stateless; jar cache on local disk keyed by SHA-256.
2. **Lambda per battle**: *not equivalent isolation* — supervisor
   and sandbox would share a process/filesystem, `/tmp` persists
   across invocations (cross-battle persistence), and AWS
   credentials sit in the environment readable by robot code.
   Dropped unless a Firecracker-level separation per robot is
   available. The contract survives either way.
3. **Current host, more workers**: no throughput gain (CPU-bound),
   but the isolation boundary still improves security.

Backpressure is explicit: queue depth is the signal; scheduler
enqueues at its own cadence, workers drain as fast as hardware
allows. Battle budgets/quotas per user (anti-abuse cost control)
enforced at enqueue time, not in the runner.

### Battle throughput (measured 2026-12-04)

Robot CPU dominates: JFR on an elite 35-round battle puts CPU
overwhelmingly in robot code (KDTree/gun math), engine <10%.
Elite robots burn the full per-turn CPU budget (6 ms/robot/turn),
so wall time is roughly turns × budget × robots ÷ cores — the
budget is the throughput lever, not engine micro-optimization.
Lowering it changes robot quality/skipped turns, so it is a
game-design knob, not a free speedup.

Sandbox JVM tuning (5-round elite battle, fresh JVM per run,
1.5 shared CPUs, seed fixed; shared-CPU noise ±10%):

| flags | wall |
|---|---|
| default tiered, `-Xmx512m` | 39.3s |
| `-XX:TieredStopAtLevel=1` (C1 only) | 30.2 / 31.9 / 30.8s |
| `-XX:-TieredCompilation -XX:CompileThreshold=1000` | 48.2s |
| `-Xverify:none` | 44.1s (no gain; rejected — verification is sandbox defense) |
| `-XX:+UseSerialGC` | 36.8s |
| G1, `-XX:ParallelGCThreads=2` | 37.8s |
| `-Xmx256m` | 44.4s |
| `-Xmx1g` | 36.4 / 33.3 / 37.4s |
| C1-only + `-Xmx1g` | 31.1s |

C1-only is the sandbox default (`BATTLE_SANDBOX_JVM_FLAGS`
overrides, `off` disables): the sandbox JVM is short-lived and
CPU-capped, so C2 compiler threads compete with robots and the
optimized code arrives too late to pay for itself. Trade-off:
within the CPU budget, robots execute less-optimized code than
in a long-lived JVM, i.e. somewhat less work per turn. Heap
stays 512m (1g measured within noise; memory is the scarcer
resource when scaling replicas).

Engine-side, recording was ~15% of wall time for lightweight
robots (Derp vs Test0, 200 rounds: 11.0s with recording, 9.4s
without), dominated by `String.format("%.4f")` in `Json.number`
and a flush per recording event. Both fixed (hand-rolled number
formatting, 64 KB buffer, flush on close): 8.7s with recording,
overhead ~0.7s. For elite battles this is noise; it matters for
cheap battles and replay/storage volume.

Budget/pacing evaluation (#104, 2026-12-05; BeepBoop vs DrussGT,
5 rounds, seed 42, C1-only, shared CPUs so wall times are noisy
and battle lengths differ — compare per-1000-turns and skipped):

| budget | wall | turns | skipped | s/1000 turns |
|---|---|---|---|---|
| 3 ms | 117.7s | 18,331 | 463 | 6.4 |
| 6 ms (default) | 68.9s | 27,989 | 28 | 2.5 |
| 12 ms | 88.2s | 34,582 | 0 | 2.6 |

Decision: keep 6 ms. Halving the budget does not buy throughput
— elite robots overrun it constantly, skipped turns pile up
(463 vs 28), robot quality collapses, and wall time per turn
gets worse, not better. Doubling it eliminates skipped turns
but gains nothing per turn while doubling the CPU allowance
relative to the original engine's ~5.4 ms slice, which the
6 ms default was calibrated to match. The pacing floor is
therefore a fidelity choice, not a tunable speedup; throughput
scaling comes from more runner cores, not a smaller budget.

Validator throughput (#104): `RecordingValidator` read the
recording byte-at-a-time and decoded each line to a String
before Jackson re-encoded it. It now scans 64 KB chunks for
newlines into a reused bounded buffer and parses the raw bytes.
On a 111 MB synthetic recording (200k turn events), the line
reader alone went from 9.5–16.2s to 0.15–0.28s across three
runs on shared CPUs. The 1 MB line cap, event cap, and 30 s
validation deadline are unchanged.

## Failure handling

- **Crash after start = forfeit, never a reroll** (implemented
  2026-12-04): if the sandbox dies after the battle starts
  (crash, OOM, deadline kill, disk-quota kill, invalid
  output/recording), the
  battle finishes with a forfeit result instead of being voided.
  Attribution is best-effort from supervisor-visible evidence
  (the engine's structured `ROBOT_FAULT`/`ROBOT_CONTEXT` stderr
  markers, instantiate failure naming a robot, trailing
  `robot_error` recording event, unloadable jar): the attributed
  robot scores 0 and is flagged `forfeit`/`forfeit_reason`, the
  opponent wins every round (60×rounds). Robot stdout/stderr is
  routed to the robot's console capture inside the sandbox, so a
  fake `BattleResult` line, a closed/flooded stream, or a forged
  fault marker cannot reach the supervisor or force a double
  forfeit (issue #149). Heap exhaustion in the shared sandbox
  JVM (F2, GHSA-569m-fg9g-3mh7) is named `heap_exhaustion`:
  the supervisor cannot sample per-robot allocation inside the
  child JVM (ThreadMXBean attribution must live in the engine;
  Phase 2 per-robot processes are the structural fix), so a
  battle with OutOfMemoryError evidence — including a fought
  result whose recording carries a `robot_error` OOM, where the
  named robot may be the heap hoarder's victim — finishes as a
  forfeit charged to the robot behind on score-so-far at the
  OOM (last turn snapshot), or a tracked double forfeit when
  tied/unknown. Robot details count `heap_exhaustion_battles`
  per current version. Other unattributable failures
  are double forfeits (both 0, both flagged) — voiding would
  reward a losing robot that crashes its way out, and awarding a
  win to either side would be a coin flip. Supervisor/host
  failure *before* sandbox start (netns/isolation unavailable
  in required mode, temp dir, jar copy, spawn failure) records
  no result and stays
  retryable via pending expiry. Otherwise a losing robot crashes
  its way to fresh dice rolls.
- Poison battles: circuit breaker per robot version — first crash
  flags it; no repeated full-deadline retries burning worker time.
- Per-user battle budgets count *all* sources (public, private,
  private ladders) at enqueue; private battles get the same sandbox +
  validation as public (no tampering oracle), audits may sample
  less, isolation never less.
- Validation failure: result rejected, recording quarantined for
  review, robot flagged for anti-cheat review. Never silently
  counted.
- Supervisor/host loss: queue visibility timeout redelivers;
  idempotency by battleId prevents double-counting.
- Poison battles (jar crashes every worker): dead-letter after N
  attempts, alert; never blocks the queue.

## Migration plan

1. Extract runner: supervisor + sandbox entrypoint around the
   existing engine; battle-service enqueues instead of running
   in-process. Recording to object storage; replay reads it.
   - Slice 1 (done 2026-12-04, in battle-service): each battle
     spawns a sandbox JVM running the engine jar (DemoBattle)
     with scrubbed environment, heap cap
     (`BATTLE_SANDBOX_XMX`, default 512m), wall-clock deadline
     scaled by rounds — `max(BATTLE_DEADLINE_SECONDS` (base,
     default 180), `rounds * BATTLE_DEADLINE_PER_ROUND_SECONDS`
     (default 25))`, destroyForcibly. A flat 180s cap killed
     35-round main-division battles (~320s observed for top
     robots on shared CPU, ~9s/round); defaults give 250s for
     10 rounds and 875s for 35. The prlimit CPU cap derives
     from the same effective deadline (2x + 30s). Scheduler
     stale-pending expiry defaults to 60min
     (`PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES`) so
     queued battles survive worst-case queue+run (8 pending,
     pool 2, ~6min battles) instead of expiring at 30min.
     stdout/stderr/recording temp files with size caps, results
     parsed from BattleResult lines (exactly 2, battleId checked),
     recording stored via the existing RecordingStore. Engine jar
     at `BATTLE_ENGINE_JAR` (default `/battle-engine.jar`, copied
     into the runtime image); missing jar falls back to in-process
     with a loud log (dev/tests only). Still missing from the
     design: seccomp, forfeit semantics (timeout/crash currently
     just fails the battle, no BattleFinished). Distinct UID and
     network namespace landed in slice 5 (below).
2. Recording validator in supervisor; score recomputed from events.
   - Slice 2 (done 2026-12-04, in battle-service):
     `RecordingValidator` streams the sandbox recording with caps
     (256MB, 1MB/line, 2M events, 30s) and checks structure
     (battle_started/config match, rounds 1..N each closed,
     exactly one battle_ended last), turn monotonicity, arena
     bounds, energy/velocity/gun-heat bounds, and recomputes
     survival, last-survivor bonus, firsts/seconds, bullet
     damage, bullet/ram kill bonuses, and ram damage from
     events. Sandbox stdout must match the validated
     `battle_ended` results field for field; the validated
     results are what is accepted, and an invalid recording
     fails the battle with a loud log (no BattleFinished).
     Precision limits: recorded numbers are rounded to 4
     decimals and components truncated to ints, so comparisons
     are truncation-aware; a killing ram's credited damage
     (capped at the victim's remaining energy, not recorded)
     is validated as a range. Residual Phase-1 limit: the
     validator checks legality/consistency, not authenticity —
     while engine + robots share one JVM, a fully
     self-consistent fabricated recording would still pass
     (hard gate above). Invalid recordings are quarantined
     since slice 6 (below).
   - Slice 3 (done 2026-12-04): jar hash verification.
     robot-service records each version's SHA-256 at upload
     (`robot_version.jar_sha256`, exposed in API + RobotCreated;
     pre-existing versions backfilled from the stored jar on
     startup). championship-service carries both hashes on
     BattleCreated (public-ladder entries sync them; private
     entries snapshot them). battle-service verifies the jar
     bytes against the recorded hash before execution (sandbox
     and in-process fallback alike); mismatch or malformed hash
     fails the battle loudly with no BattleFinished. A missing
     hash (legacy event/robot whose jar could not be re-hashed)
     warns and proceeds for now. Jars are still fetched by URL,
     not yet by content hash from object storage.
   - Slice 4 (done 2026-12-04): runner/API role split. The same
     battle-service image runs as `BATTLE_ROLE=runner` (consumes
     BattleCreated/RobotCreated, runs sandbox battles, publishes
     BattleFinished, writes recordings, no web server) or
     `BATTLE_ROLE=api` (recording HTTP API + retention job, never
     consumes battles); unset = all-in-one for dev/tests. Compose
     runs one of each (`battle-service` = api, `battle-runner` =
     runner, CPU/heap budget on the runner); scale with
     `docker compose up -d --scale battle-runner=N`. Replicas
     share the `battle-service` Kafka consumer group. BattleCreated
     moved to a dedicated `robot-championship.battles` topic with
     8 partitions (created by the `kafka-init` one-shot before any
     producer can auto-create it with 1; `BATTLE_TOPIC_PARTITIONS`
     overrides), so up to 8 replicas get parallel work — beyond
     that, raise partitions first. The shared championships topic
     deliberately stays single-partition: event ordering and
     championship-service's partition-0 event-store replay depend
     on it, so partitioning it would break both. Caveat:
     `kafka-init` uses `--if-not-exists` and does not raise
     partitions on an existing topic; if the battles topic ever
     exists with fewer, increase in place (partitions can only
     grow): `kafka-topics.sh --bootstrap-server <broker> --alter
     --topic robot-championship.battles --partitions 8`. The
     runner still listens on the championships topic for
     BattleCreated queued before the switch. Jar cache is
     container-local per replica (re-download + hash verify on
     demand); Mongo is shared by both roles.
   - Slice 5 (done 2026-12-04): sandbox OS hardening. The image
     carries a distinct unprivileged sandbox user (uid/gid
     10001, nologin, no home) and util-linux. When the
     supervisor runs as root, the sandbox JVM drops to that UID
     via setpriv (`BATTLE_SANDBOX_UID`, `off` disables) with
     no_new_privs, cleared groups, and an empty capability
     bounding set; the per-battle temp dir is chowned to the
     sandbox UID (0700; per-battle leased UID since #85),
     engine jar readable, robot jars private copies (#85). A
     separate network namespace is
     attempted via unshare (`BATTLE_SANDBOX_NETNS=auto|off|
     required`, default auto): two chains are probed once at
     startup — drop-then-user+net-namespace (needs
     unprivileged user namespaces) and net-namespace-then-drop
     (needs CAP_SYS_ADMIN) — and only a chain the probe
     verifies (expected UID, netns different from the
     supervisor's) is used. prlimit adds CPU-seconds (2x
     deadline + 30), file-size (recording cap), nproc, nofile,
     and core=0 caps when its chain probes clean. The runner
     logs one `SANDBOX ISOLATION:` line at startup stating what
     is actually in effect; degradation (non-root supervisor,
     missing setpriv/unshare, blocked namespaces) is a loud
     warning in that line, never silently claimed, and
     `required` fails battles instead of running them with
     network access. Docker smoke (2026-12-04) proved the UID
     drop and prlimit in effect in the split stack, but both
     netns chains probe-failed under Docker's default
     seccomp/AppArmor with no CAP_SYS_ADMIN — so prod compose
     stays `auto` and battles currently run with network
     access (logged at startup). Making netns `required` in
     prod needs a deliberate platform change: cap_add
     SYS_ADMIN on battle-runner (netns-then-drop) or relaxed
     seccomp/AppArmor (drop-then-userns); neither taken yet.
     Residuals after #85 (below): custom seccomp profile since
     landed (see residuals bullet at the end), no hidepid
     (sandbox can see supervisor process metadata in /proc,
     though not other battles' files), no cgroup pids/memory
     limits beyond heap + prlimit + container CPU cap, and
     Phase-1 in-JVM tampering is still only contained (hard
     gate above).
   - Slice 6 (done 2026-12-04): recordings to object storage.
     Validated recordings are stored as gzipped JSONL under
     `recordings/<battleId>.jsonl.gz`; Mongo
     one-document-per-event is no longer written for new battles.
     `RecordingStore` abstraction (write/writeFile, streaming
     readLines, exists, delete, list, quarantine) with three
     implementations selected by `RECORDING_STORE`: `s3`
     (AWS SDK v2, bucket `RECORDING_S3_BUCKET`, region
     `RECORDING_S3_REGION`/`AWS_REGION`, default ca-central-1),
     `fs` (`RECORDING_FS_DIR`, dev/smoke shared volume between
     runner and API roles), and `mongo` (default when unset,
     backward compatible). fs/s3 wrap Mongo as a legacy read
     fallback: pre-slice-6 recordings stay replayable, and
     retention lists/deletes across both stores so legacy
     recordings age out under the same keep-days/max-count
     policy (object stores list by last-modified). Replay
     streams the recording line by line, prefix-filtering event
     types before JSON parsing; the endpoint contract
     (round/stride) is unchanged. Validator-rejected recordings
     are quarantined best-effort under
     `quarantine/<battleId>.jsonl.gz` (mongo mode:
     `quarantine:`-prefixed documents) instead of being deleted
     with the sandbox temp dir; quarantine is not retention-pruned
     (anti-cheat review owns it — unbounded growth is bounded
     only by battle budgets, a residual). Key is battleId-based,
     not yet the content-addressed `recordings/<sha256>` above,
     and there is no write-once/Object Lock enforcement or
     replay hash verification yet. Prod compose selects `s3`
     with the bucket from the host .env; until bucket + IAM are
     set up and `RECORDING_S3_BUCKET` is filled in, the app logs
     loudly and falls back to Mongo so deploys stay safe
     (one-time setup in docs/aws-auto-deploy.md).
3. Signing: platform signs requests, supervisor signs results
   (keys in SSM/KMS; sandbox never sees them).
4. Re-run audit job: sample + suspicious results.
5. Phase 2 protocol: robots out-of-process per turn; engine moves
   to trusted side. Contract unchanged.

## Open questions

- Queue: SQS vs existing Kafka (operational simplicity vs new AWS
  dependency; SQS + ECS autoscaling is the standard shape).
- Recording retention in object storage (lifecycle rules vs current
  newest-500 policy).
- Whether private ladders get the same validation/audit
  rigor as public ladders (cost vs trust).

## Critical fixes from 2026-12-04 adversarial review

- **Seed secrecy**: fresh SecureRandom seed per battle, passed to the
  sandbox over stdin (never argv/env), absent from recordings.
  Per-round placement/bullet streams derive via HMAC-SHA256 from the
  master seed, so observed starts predict nothing.
- **Scanner**: denylist expanded to file/network/thread/reflection-
  equivalent families, descriptor references scanned, manifest
  `Class-Path` rejected at upload and load, `.properties` parsing
  aligned with `java.util.Properties` (all files incl. `.data/`,
  exactly one robot declaration). Legacy-import waiver covers
  data-file classes + `System.gc/getProperty` only.
- **Validator binding**: participants/results bound to expected
  robots in order (derived from hash-verified jars), full config
  bound, physics/energy/gun-heat continuity and shot accounting
  enforced; fabricated recordings from the review probes reject.
- **Sandbox network**: iptables owner-match OUTPUT DROP for the
  sandbox UID range, installed by the runner entrypoint with
  NET_ADMIN only (netns would need CAP_SYS_ADMIN).
  `BATTLE_SANDBOX_FIREWALL=required` in compose/prod: runner
  refuses to start without it, so sandbox code cannot reach
  internal services or IMDS while the root supervisor keeps
  Kafka/Mongo/S3 access. Smoke asserts the rule.
- **Sandbox isolation residuals (#85)**: each battle leases a
  distinct UID from a pool (`BATTLE_SANDBOX_UID` base 10001 +
  `BATTLE_SANDBOX_UID_COUNT` 64; battles wait for a lease rather
  than share), held until the battle's process group and
  UID-owned files are cleaned up. Robot jars are private copies
  in the battle's 0700 temp dir; the shared jar cache and the
  filesystem recording store are supervisor-only (0700/0600).
  The sandbox runs in its own session/process group (setsid,
  probe-verified): timeout, output-cap, disk-quota, interrupt,
  and normal-exit cleanup signal the whole group plus the
  descendant snapshot, with a final leased-UID sweep for
  daemons that escaped the group. Disk is bounded by a
  per-battle temp-dir quota (320 MiB: recording/stdout/stderr
  caps + scratch) and compose mounts /tmp as size-capped tmpfs
  (1 GiB, noexec/nosuid/nodev) with a read-only rootfs and a
  supervisor-only jar-cache tmpfs.
  `BATTLE_SANDBOX_ISOLATION=required` in compose/prod fails
  startup and battles closed if the UID pool, process group,
  prlimit, tmpfs cap, or custom seccomp profile (below) is
  missing; the startup `SANDBOX ISOLATION:` line reports each
  control and `required-controls=ok|MISSING[...]`. Smoke and
  deploy health assert the line. Residuals: hidepid unavailable
  without CAP_SYS_ADMIN (process metadata visible, files are
  not) and shared-JVM Phase-1 limits remain (see review).
- **Custom seccomp profile**: compose applies
  `battle-service/seccomp/battle-runner.json` to the
  battle-runner container via `security_opt`
  (`seccomp=./battle-service/seccomp/battle-runner.json`, path
  relative to the compose file; `security_opt` merges across
  compose files, so the prod override inherits it and must not
  repeat it). Docker
  profiles are per-container, not per-process, so the profile
  covers the supervisor JVM, entrypoint iptables, and the
  sandbox JVMs that inherit it — it cannot deny syscalls the
  supervisor itself needs (`execve` to spawn battles,
  `socket`/`connect` for Kafka/Mongo/S3), which a sandbox escape
  therefore retains (bounded by the leased UID, empty caps,
  no_new_privs, and the UID firewall). Within that constraint it
  is Docker's default allowlist trimmed of: ptrace and
  process_vm_readv/writev (default-allowed on kernel >= 4.8),
  memfd_create/memfd_secret + execveat (fileless exec bypassing
  the noexec tmpfs), SysV and POSIX IPC (cross-battle
  persistence/covert channels), kernel AIO, mknod, pidfd,
  pkey_*, fanotify, mount-info and time-adjust calls, exotic
  socket families (only AF_UNIX/AF_INET/AF_INET6/AF_NETLINK
  remain), and every cap-gated allow except namespace creation
  (`clone`/`clone3`/`setns`/`unshare` under CAP_SYS_ADMIN for
  the netns chain, NUMA policy under CAP_SYS_NICE) — cap gates
  resolve from the container cap set at creation, so trimming
  them protects the sandbox even if a cap is added later.
  Verification is fail-closed and probe-based, not declarative:
  `/proc/self/status` only proves *a* filter exists, so the
  image carries `/usr/local/bin/seccomp-probe`
  (`battle-service/seccomp/seccomp-probe.c`), which exits 0 only
  if ptrace, process_vm_readv, memfd_create, and execveat all
  fail with EPERM (denied here, allowed by Docker's default).
  The supervisor runs it at startup; filters are inherited
  across fork/exec and UID drops and cannot be removed, so a
  pass proves the sandbox denials. The isolation line reports
  `seccomp=custom-profile` only on a probe pass, and
  `BATTLE_SANDBOX_ISOLATION=required` fails startup/battles
  closed otherwise (e.g. if `security_opt` is dropped and the
  default profile silently takes over).
  `scripts/check-seccomp-profile.py` guards the profile's
  denied/required syscall sets in CI, and smoke re-runs the
  probe inside the runner container. The API role keeps Docker's
  default profile (no sandbox, no spawn). Residual: a tighter
  sandbox-only filter (denying execve/socket to robot code)
  needs a per-process launcher that installs seccomp before
  exec'ing the sandbox JVM — and even then execve must stay
  allowed for that final exec — or JNI in-process JVM startup;
  not taken yet.
