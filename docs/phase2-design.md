# Phase 2 design — out-of-process robots, per-turn protocol, Python SDK

Status: proposal, 2026-12-05. Slice 1 (protocol + conformance)
implemented 2026-12-05: framing, strict-JSON codec for
hello/ready/shutdown/turn/intent, and the trusted-side intent gate
(seq/nonce, scan-assist eligibility, clamping to the effective
intent) in `battle-engine`'s `lucasslf.battle_engine.protocol`
package, with golden-frame, malformed-corpus, and mutation-fuzz
tests. It is not wired into the Phase 1 battle path and changes no
ranked behaviour; slices 0 and 2-5 remain unimplemented, so the
hard gate below is exactly as closed as before. Slice-1 naming
decisions where this document left the wire shape open: the status
snapshot is the turn frame's `status` field (no `status` event
entry); `maxTurnRate` is radians like every wire angle;
`stop(overwrite)` is expressed as `stop` plus zero move/turns;
`round_ended`/`battle_ended` results payloads and the
`round_start`/`round_end`/`battle_end` lifecycle frames are
deferred to slice 2 rather than invented here. No implementation
beyond slice 1 is authorized by this document alone.

**Kill-switch:** `PHASE2_ROBOTS_ENABLED` (default `false`, wired
to battle-runner and robot-service in compose) gates every
Phase 2 path. Phase 1.5 (docs/phase-1.5-agentic.md) added the
robot-service upload check: a language/runtime/protocol_version
declaration beyond java/jvm/no-protocol is rejected with
`403 phase2_robots_disabled` while off. While off —
including unset or invalid values, which fail closed — every
public entry point of the slice-1 protocol package (frame codec,
message codec, intent gate, version negotiation) refuses with
`IllegalStateException`, so no Phase 2 path is reachable and
Phase 1 behaviour is unchanged. Enabling it today only unblocks
that codec surface and storing a protocol_version declaration
on a Java jar; it does not wire Phase 2 into battles or
scheduling, and non-Java uploads stay rejected. Each later
slice must check this same flag in its own service before
adding a Phase 2 path there (scheduling in
championship-service, supervisor spawn in battle-runner), the
supervisor must pass `PHASE2_ROBOTS_ENABLED=true` explicitly into
a robot sandbox only when enabled (the scrubbed sandbox
environment otherwise keeps the protocol blocked inside the
sandbox too), and a blocked Phase 2 battle must never fall back
to the in-JVM Phase 1 path as ranked.

Companion to `docs/battle-runner-service.md`, whose contract
(signed requests, lease-bound signed results, recordings to
object storage) this
design keeps unchanged. Where the two disagree, this document is
the newer statement of the Phase 2 parts and the battle-runner
document should be updated in the implementation slice that lands
them.

**Hard gate (strict anti-cheat):** a result may be presented as
strictly anti-cheating only when all of the following hold for
that battle: the engine ran on the trusted side of the boundary
below; each robot ran in its own sandbox process containing only
its own artifact; no robot code was loaded into any trusted
process; the required isolation controls (section 6) verified
in effect, failing closed rather than degrading; and the result
was computed and signed by the supervisor from its own engine
state and recording. Anything else — including today's Phase 1
shared-JVM battles, however well contained — is *contained, not
trustworthy*, per the battle-runner hard gate. There is no
fallback from a ranked Phase 2 battle to the in-JVM path: if
Phase 2 cannot run with its controls in effect, the battle does
not run as ranked.

## 1. Purpose and decisions

Phase 2 makes the platform language-agnostic by running robots
out of process over a small per-turn protocol (Python SDK first),
and is simultaneously the structural sandboxing fix: robot code
physically cannot touch engine state, the opponent, credentials,
or the result, because none of those are in its process.

Decisions this document makes (owner sign-off items are collected
in section 13):

| Question | Decision |
|---|---|
| Order of work | Java first, Python second. Slice 2 moves existing jars behind the protocol unchanged; that alone closes the hard gate for the current ladder. Python (slice 4) then adds a runtime, not a new trust model. |
| Wire shape | Declarative per-turn intent: state + events in, one command intent out. No per-getter/per-setter RPC. |
| Encoding | Length-prefixed UTF-8 JSON frames over an inherited socketpair. Encoding is replaceable behind the frame boundary if the slice-0 benchmark fails its budget (section 9). |
| Python API | Callback-first: `decide(state, events) -> Commands` once per turn. A blocking, Java-shaped facade is deferred (section 5). |
| Standings | Python robots get separate standings until cross-runtime fairness is measured and the owner decides to mix (section 9). Same protocol, same physics, same CPU budget definition. |
| Persistence | No cross-battle robot data in v1. Per-battle scratch/data directory inside the sandbox, wiped with it. |
| Teams / melee / interactive | Deferred. The protocol is N-robot shaped, but v1 ranks 1v1 only, as today. |

Non-goals: changing physics, scoring, or APS; arbitrary native
binaries; installing dependencies at battle time; WASM/GraalVM
(already ruled out, not revisited here); cross-battle learning
state; team messaging; key/mouse interactive events in ranked
battles.

## 2. Architecture and trust zones

```
platform (championship/robot services)
   |  signed battle request + lease (battle-runner contract)
   v
+---------------- runner host / task ----------------------+
| SUPERVISOR (trusted)                                       |
|  - holds credentials (queue, object storage, signing)      |
|  - verifies artifact hashes; copies each artifact          |
|    read-only into that robot's sandbox only                |
|  - runs the ENGINE: physics, events, scoring, recording,   |
|    intent log                                              |
|  - spawns/kills sandboxes, enforces budgets and limits     |
|  - validates every intent frame; signs the result          |
|        | socketpair (protocol)      | socketpair           |
|        v                            v                      |
| SANDBOX A (untrusted)          SANDBOX B (untrusted)       |
|  - robot A's artifact only     - robot B's artifact only   |
|  - Java shim or Python SDK     - Java shim or Python SDK   |
|  - no creds, no network,       - distinct UID from A,      |
|    read-only FS + tmpfs          supervisor, and B         |
+------------------------------------------------------------+
   |  signed result + recording + intent log (object storage)
   v
platform verifies signature + lease + battleId + artifact hashes
```

Rules that follow from the diagram:

- **The engine never loads robot code.** No classloading, no
  import, no reflection into artifacts on the trusted side. The
  supervisor treats artifact bytes as opaque except for hashing,
  size/entry caps, and the upload-time manifest checks that
  already ran in robot-service (section 5). Anything that must
  execute robot code to inspect it runs in the sandbox or not
  at all.
- **Each sandbox sees exactly one robot.** Its own artifact, its
  own state and events, its own scratch. The opponent's artifact
  is never mounted, copied, or named by path in the other
  sandbox — closing the Phase 1 code-theft exposure where both
  jars share a sandbox and a robot can read the opponent's
  classes through its classloader.
- **The only robot-to-engine channel is the protocol socketpair.**
  Stdout/stderr are captured, size-capped, untrusted logs (robot
  console output), never parsed for results or commands. The
  protocol fd is a dedicated inherited fd, not stdout, so a
  stray `print` cannot corrupt framing; a robot that finds and
  writes the protocol fd directly is only forging its own
  intents, which the sequence/nonce rules (section 3.1) bound
  to one accepted intent per turn.
- **The supervisor's protocol parser is attack surface.** It is
  the one place untrusted bytes enter trusted code, so it gets
  the strict schema, caps, and fuzzing of sections 3.4 and 12.
  Everything downstream of a validated intent is engine code
  operating on engine state.
- The battle-runner contract around this box is unchanged:
  signed requests with expiry, jars/artifacts fetched by content
  hash only, fresh CSPRNG seed per battle with HMAC per-round
  sub-seeds, lease-bound signed results, content-addressed
  recordings. Phase 2 changes what happens inside the runner,
  not what the platform trusts.

Implementation shape: today's `RobotHost` is both halves of this
boundary in one class — engine-side command state and the
robot-side peer that blocking calls park in. Phase 2 splits it:
engine-side state stays in the supervisor; the peer half becomes
the Java shim inside the sandbox (section 4), speaking the
protocol instead of sharing memory. `battle-engine` physics,
`ScoreKeeper`, and the recording writer do not move or change
semantics.

## 3. Per-turn protocol

### 3.1 Transport, framing, versioning

- Transport: one inherited socketpair per robot, created by the
  supervisor before spawn. Not TCP/localhost (a network namespace
  with no routes must stay route-free; ports are guessable and
  reachable by the other sandbox), not shared memory (tamper and
  lifetime complexity for no measured need), not files.
- Framing: 4-byte big-endian unsigned length + that many bytes
  of UTF-8 JSON, one message per frame. Caps, enforced before
  allocating the payload buffer: intent frames at most 128 KiB,
  engine frames at most 256 KiB (proposed; slice 0 measures real
  frame sizes, paint ops included, and adjusts). A length prefix
  over cap is a protocol violation, not a reason to read on.
- Every engine `turn` frame carries `seq` (monotonic per robot
  per battle) and an unpredictable per-turn `nonce`. The reply
  must echo both. This kills pre-sent intents: a robot cannot
  queue decisions for future turns before seeing their state,
  because it cannot guess the nonce, and the engine accepts
  exactly one intent per `seq`, only after sending that turn.
  Extra, duplicate, stale, or nonce-mismatched frames are
  protocol violations (section 8).
- JSON strictness on the trusted side: duplicate keys rejected,
  unknown fields rejected, nesting depth capped, numbers must be
  finite (JSON has no NaN/Infinity; a parser that accepts them
  as extensions is a bug here), strings length-capped per field,
  invalid UTF-8 rejected. Unknown-field rejection is deliberate:
  silent ignoring is how parser differentials start. Evolution
  goes through versioning, not tolerance.
- Numbers are IEEE doubles; encoders must emit a shortest
  round-trip decimal (Java `Double.toString`, Python `repr`) so
  state the robot sees is bit-identical to engine state. Angles
  on the wire are radians, the engine's native unit; degree
  conversion is an SDK/shim presentation concern, done once,
  locally, so conversion drift cannot enter physics.
- Versioning: `protocol: {major, minor}` in the handshake.
  Supervisor offers the set it supports; shim/SDK picks the
  highest common minor within a major it understands. Ranked
  battles require a version in the runner image's pinned set —
  a robot cannot negotiate the engine down to an older, weaker
  semantics. The shim/SDK version the robot reports is recorded
  for debugging and trusted for nothing.
- The robot's runtime kind (java/python), identity, and display
  name are assigned by the supervisor from the signed request,
  never self-declared in the handshake. A robot claiming to be a
  basic (non-advanced) robot to gain scan-assist fire semantics
  (section 4) must be claiming something the platform recorded
  at upload from the artifact itself, or the claim is ignored.

### 3.2 Lifecycle messages

Engine to robot: `hello` (protocol offer, own display name,
legitimate battle config only: arena size, rounds, gun cooling
rate, robot size, sentry border, name-hiding flag, per-turn
budget), `round_start` (round number, initial status),
`turn` (section 3.3), `round_end` (own round results),
`battle_end` (own battle results), `shutdown`. Robot to engine:
`hello` (chosen protocol version, SDK/shim version), `ready`
(artifact loaded, entry point constructed — startup failures
before `ready` are attributable to that robot), `intent`
(section 3.4), and nothing else. There is no robot-initiated
message type: no requests, no queries, no acknowledgements
beyond the per-turn intent. A robot that wants to say something
between turns has stdout, capped and ignored.

The seed, opponent identity beyond what the game API exposes,
battleId internals, lease, and platform URLs never appear in any
frame. Config in `hello` is exactly what `getBattleFieldWidth()`
and friends legitimately expose today, no more.

One sandbox process lives for the whole battle, across rounds:
fresh robot instance per round, module/static state persisting
across rounds — mirroring today's probe-proven Java behaviour
(fresh instance, static counter keeps counting). Python mirrors
it: fresh robot object per round, module state persists.
Cross-round adaptation within a battle is gameplay; cross-battle
persistence is not (fresh process, fresh tmpfs, every battle).

### 3.3 Turn frame: status and events

One `turn` frame per robot per turn, sent to all robots
concurrently; the engine advances physics only when every live
robot has replied or exhausted its budget (section 3.5). The
frame is the robot's complete legitimate view:

```json
{
  "type": "turn", "seq": 412, "nonce": "…",
  "round": 2, "turn": 137,
  "status": {
    "energy": 84.2, "x": 401.5, "y": 288.0,
    "heading": 1.5708, "gunHeading": 1.5708,
    "radarHeading": 1.5708, "velocity": 8.0,
    "bodyTurnRemaining": 0.0, "gunTurnRemaining": 0.12,
    "radarTurnRemaining": -0.4, "distanceRemaining": 53.0,
    "gunHeat": 0.0, "others": 1, "numSentries": 0,
    "roundNum": 2, "numRounds": 10
  },
  "events": [ {"type": "scanned", "time": 137, "name": "…",
               "energy": 71.0, "bearing": 0.03, "distance": 212.4,
               "heading": -1.2, "velocity": 5.0, "sentry": false} ]
}
```

Status mirrors `RobotStatus` field for field. Events are the
queued events since the robot's last turn, in the engine's
canonical order, with exactly the fields the current API exposes:

| Event | Fields beyond `type`/`time` |
|---|---|
| `status` | (the status snapshot above; sent every turn) |
| `scanned` | name (unless names hidden), energy, bearing, distance, heading, velocity, sentry |
| `hit_by_bullet` | bearing, power, bullet heading/velocity, owner name |
| `bullet_hit` | victim name, victim energy, own bullet id |
| `bullet_hit_bullet` | own bullet id, bullet heading/power |
| `bullet_missed` | own bullet id |
| `hit_robot` | name, bearing, energy, atFault |
| `hit_wall` | bearing |
| `robot_death` | name |
| `death`, `win`, `round_ended`, `battle_ended` | own results where the API provides them |
| `skipped_turn` | the turn that was skipped |

Bullet identity: the engine assigns ids to a robot's own bullets
and reports outcomes against those ids. A robot never receives
opponent bullet state beyond the `hit_by_bullet` fields the API
already exposes, and never receives opponent position/energy
except through `scanned`/`hit_robot` — radar remains the only
sensor, exactly as today. Event counts per turn are capped by
construction (physics bounds them); the frame cap is the backstop.

Custom events and conditions do not cross the wire. A
`Condition` is robot code; it is tested locally in the shim/SDK
against the status snapshot, as section 4 describes. The engine
neither knows nor cares what conditions a robot registered.

### 3.4 Intent frame: commands out

The reply is one intent: the robot's command state changes for
this turn. Presence semantics matter and are the whole contract:

```json
{
  "type": "intent", "seq": 412, "nonce": "…",
  "move": 100.0, "turnBody": 0.5, "turnRadar": -6.2832,
  "fire": {"power": 2.0, "mode": "gun"},
  "adjustGunForBodyTurn": true, "maxVelocity": 8.0,
  "rescan": false,
  "colors": {"body": "#3366ff"},
  "paint": [ {"op": "line", "x1": 0, "y1": 0, "x2": 10, "y2": 10,
              "color": "#ff0000"} ],
  "debug": {"target": "locked"}
}
```

- `move`, `turnBody`, `turnGun`, `turnRadar`: when present,
  *replace* the engine's remaining distance/angle with this
  value, effective this turn — the existing `setAhead`/`setTurn*`
  replace semantics. When absent, the engine's remaining value
  keeps decrementing under physics. Absence is not zero; zero is
  a value, and sending it stops the motion. This distinction is
  what lets a robot set a long move once and then send empty
  intents while it executes.
- `fire`: at most one shot per turn, `{power, mode}`. There is
  deliberately no heading field: a robot that could name its
  bullet heading could fire sideways without turning its gun.
  The engine derives heading from mode — `gun` (gun heading at
  the start of the turn, preserving call-time semantics, since
  no physics has run since the snapshot the robot decided on)
  and `scan_assist` (body heading + scan bearing). The engine
  grants `scan_assist` only when every condition of the current
  probe-proven semantics holds in engine state: the platform
  recorded the robot as a basic (non-advanced) robot
  (section 3.1), gun and radar headings were together at the
  snapshot, and a `scanned` event was delivered this turn;
  otherwise it is a protocol violation. Within those conditions
  the exact call site (inside the scan handler vs later in the
  same turn) has no physics or information difference, so the
  wire does not try to prove it.
  Power is clamped to the rules range exactly as the API clamps
  today; a shot the gun heat/energy check refuses is refused
  by the engine and reported through the absence of bullet
  events, as today.
- `stop`/`resume`, `adjustGunForBodyTurn`,
  `adjustRadarForGunTurn`, `adjustRadarForBodyTurn`,
  `maxVelocity`, `maxTurnRate`: present = set this latch/value,
  absent = unchanged. Values clamped to rules ranges as today.
- `rescan`: force a radar check this turn (the `rescan()` and
  satisfied-`waitFor` scan flag).
- `colors`, `paint`, `debug`: cosmetic capture, bounded exactly
  as recording schema v2 bounds them today (paint ops per event
  and per battle, text length, debug entries and clipping,
  `#rrggbb` colors). Excess is dropped, not a violation —
  cosmetics must not be a way to forfeit an opponent or oneself
  by accident. Console output is not in the intent; it is the
  capped stdout log, folded into `console` recording events
  under the existing bounds.

Validation splits in two, and the split is a security decision:

- *Gameplay values* the API would clamp (fire power, max
  velocity, turn amounts) are clamped by the engine identically
  to today. Clamping is not a violation and is not flagged.
- *Protocol violations* — malformed JSON, oversized frame,
  unknown field, wrong `seq`/`nonce`, duplicate reply, intent
  after death/`battle_end`, non-finite or wrong-typed values,
  more than one fire, invalid color/paint shapes beyond the
  drop-excess rule — are attributable faults of that robot
  (section 8). A value no legitimate SDK/shim can produce is
  evidence of a hand-rolled or tampered client, and the
  response is forfeit, not repair. The engine never guesses
  what a malformed intent meant.

The intent the engine *accepts* (post-clamp, effective values)
is what enters the intent log (section 7), so replay reproduces
the battle that actually happened, not the one the robot asked
for.

### 3.5 Timing, CPU budget, skipped turns

The budget definition is unchanged from today: per-robot CPU
time per turn (currently 6 ms, ten times that on the first turn
of a round), accounted per robot so a heavy opponent cannot
starve a light one. What changes is measurement: the supervisor
charges each sandbox process group/cgroup — all threads and
children included — not a thread group inside a shared JVM.
Protocol and SDK/shim work inside the sandbox is charged to the
robot; excluding it would create a free-compute channel in the
shim. Startup (JVM/interpreter start, artifact load, first
instance construction) gets a separate per-battle startup budget
and is not charged against turn 1 beyond the existing first-turn
allowance; a robot that cannot reach `ready` within it forfeits
attributably.

Turn mechanics:

1. Engine sends `turn` frames to all live robots concurrently.
2. Each robot has its CPU budget to produce its intent. CPU
   time, not wall time, is the fairness criterion: on a contended
   host the battle slows down but neither robot loses turns to
   the other's load or the host's.
3. A wall-clock backstop per turn (much larger than the CPU
   budget; calibrated in slice 2) exists only to bound a robot
   that sleeps or blocks instead of computing. Sleeping through
   turns is a throughput attack, not a strategy.
4. Budget exhausted with no intent: skipped turn. Physics
   advances with the robot's existing command state (remaining
   move/turns continue, no new fire), a `skipped_turn` event is
   queued, and any late intent for that `seq` is discarded when
   it arrives. The overrun's CPU is charged against the robot's
   ongoing phase, as today, so a robot cannot bank skipped turns
   into a larger later decision: it must resync to the newest
   frame and decide from current state.
5. Repeated non-response is bounded: no valid intent for a
   calibrated number of consecutive turns, or process exit, is
   death/forfeit (section 8), never an unbounded wait. The
   battle wall-clock deadline from the battle-runner design
   remains the outer bound.

Residual: a robot can measure its own wall time between frames
and infer something about opponent compute and host load. The
engine reveals nothing directly (frames go out together, the
next frame waits for both robots or budget expiry), but timing
is a covert channel no pipe protocol fully closes. Fixed pacing
— holding every turn to a constant wall duration — would close
most of it and destroy throughput; it is an owner decision for
ranked play (section 13), not a v1 default.

## 4. Java shim: existing jars, unchanged

The Java sandbox contains: the pinned `robocode.*` API classes,
the shim (the peer half of today's `RobotHost`, reimplemented
over the protocol), the allowlist classloader, and the one
robot jar, read-only. Existing jars run unchanged — same
`.properties` declaration, same base classes, same scanner and
allowlist as defense in depth. Result integrity no longer
depends on either: a jar that escapes the allowlist inside its
own sandbox has escaped into an empty room.

Threading mirrors today, moved across the boundary. A protocol
thread owns the socketpair; the robot thread runs `run()` and
event handlers and parks in blocking calls (`ahead`, `turnGun`,
`execute`, `waitFor`, …) exactly as it parks in `RobotHost`
today. Getters read the latest status snapshot; `set*` calls
mutate the pending intent; a blocking call marks the robot
parked for the current turn, the protocol thread sends the
intent, and the next `turn` frame wakes the robot thread, which
dispatches queued events in time/priority order before resuming
— including the re-entrancy rules real bots depend on
(`execute()` inside `onStatus`, `getAllEvents()` listing the
remaining dispatch queue, interruptible handlers, event
priorities). All of that policy is local to the shim; the wire
only carries state, events, and intents.

Fidelity obligations, each pinned by an existing probe or test
robot and re-verified against the shim before the strict gate
flips (section 10): replace-not-add `setTurn*`; fire heading
call-time semantics for `fire()` vs `setFire()`, including the
basic-robot scan-assist; the blocking gun-turn idle turn;
`waitFor` testing at entry, ticking at least one turn, and
setting the scan flag; custom conditions tested locally at the
same points in the turn; fresh instance per round with static
state persisting; `run()` returning while handlers keep
dispatching; death/win/round-end exceptions unwinding the robot
thread locally; colors/paint/console/debug capture under the
recording v2 bounds; data-file quota behaviour against the
sandbox data directory (section 6). The shim is the largest
fidelity risk in this design (section 12); the conformance suite
is how it is retired, not by inspection.

One deliberate narrowing: at most one queued shot per turn on
the wire (section 3.4). If a jar queues a second `setFire()` in
one turn, the shim resolves it locally the way the engine would
have refused it at creation, and returns the same provisional
`Bullet`/null the API returns today. A probe must confirm no
real bot observes a difference; if one does, the wire grows a
bounded fire list rather than the shim faking it.

## 5. Python SDK and artifact

Artifact: a `.zip` containing `robot.json` (name, version,
entry module and class, declared SDK version) and Python source
with `robot.py` as the conventional entry. The supervisor never
extracts it: the sandbox runs it via zipimport from the
read-only artifact, so path traversal and symlink attacks have
no extraction step to attack. Upload-time checks in
robot-service are hygiene, not security: manifest shape, entry
present, size/file-count/uncompressed-size caps, no native
extensions (`.so`/`.pyd`), no reserved package names that could
shadow the SDK or stdlib. Security does not rely on scanning
Python source — the sandbox is the boundary, and a scanner that
pretended otherwise would be the denylist mistake again.
Vendored pure-Python dependencies inside the artifact are
allowed within the size cap; there is no pip, no network, and no
dependency installation at battle time, ever. The interpreter
is the runner image's pinned Python (3.13, matching the service
images), run isolated (`-I`, controlled `sys.path`: SDK first,
artifact second, no user site, no environment influence).
`artifact_sha256` generalizes today's `jar_sha256` through
robot-service, events, and the signed request/result; the
migration keeps jar hashes valid for Java robots.

SDK shape, callback-first:

```python
from robocode_sdk import Robot, Commands

class Tracker(Robot):
    def decide(self, state, events):
        cmd = Commands()
        for e in events:
            if e.type == "scanned":
                cmd.turn_gun_to(e.bearing + state.heading)
                cmd.fire(2.0)
        cmd.turn_radar(6.2832)
        cmd.ahead(100)
        return cmd
```

`decide` is called once per turn with the status snapshot and
the event list; returning `Commands` is the `execute()`. Command
methods mirror the `set*` names and replace semantics of
section 3.4 (`ahead`, `turn_body`, `turn_gun`, `turn_radar`,
`fire`, `stop`/`resume`, adjust flags, max velocity/turn rate,
colors, paint, debug, `rescan`). State and event objects expose
the same fields as the wire, in radians, with degree helpers.
There is no blocking facade in v1: a Java-style `ahead(100)`
that waits is a state machine in Python, and the SDK
documentation and template robots show that pattern explicitly
(wall crawler, tracker, rammer). Rationale: the callback is the
protocol with no thread emulation, no handler re-entrancy, and
no second semantics to keep faithful; agents — a first-class
audience for this platform — generate callback code more
reliably than blocking loops. If author demand proves the
facade necessary, it is an SDK-layer addition over the same
wire, not a protocol change.

Local development uses the same protocol and SDK against a
local engine (`battle local` in the agentic-CLI plan): template
project, one-command local battles, conformance harness authors
can run before upload. Local results are never submittable as
ranked results; ranked battles run only on the runner.

## 6. Per-robot sandbox

Each robot sandbox gets the battle-runner slice-5 controls,
applied per robot instead of per battle, and ranked Phase 2
battles require them verified in effect (`required`, fail
closed — the `SANDBOX ISOLATION:` startup line reports each
control, and a battle that cannot establish them does not run
as ranked):

- Distinct leased UID per robot (two leases per battle, distinct
  from each other and the supervisor), `no_new_privs`, cleared
  groups, empty capability bounding set, own session/process
  group, cleanup by group kill plus leased-UID sweep.
- No network: separate network namespace with no routes where
  the platform allows it, else the UID-owner firewall rule;
  either way a startup self-test (connect/DNS/metadata) fails
  the battle closed if reachable. "No network" is verified,
  not asserted — the current prod posture (netns `auto`,
  firewall `required`) is the floor, and the ranked gate
  requires one mechanism proven in effect.
- Read-only root filesystem; tmpfs scratch `noexec,nosuid,nodev`
  with size cap; own artifact read-only; a per-battle data
  directory inside the scratch with a quota, wiped after the
  battle. No writable path shared with the supervisor or the
  other sandbox. All supervisor fds close-on-exec except the
  one protocol socketpair end; the other robot's socketpair is
  never inherited.
- Environment scrubbed: no credentials, no platform URLs, no
  seed, no battleId. Python runs isolated; the Java sandbox
  keeps the allowlist classloader and pinned TCCL.
- cgroup/rlimit bounds: CPU (section 3.5), memory (per-robot
  heap/interpreter caps calibrated in slice 2; today's 512 MiB
  covers engine + both robots, so per-robot caps are a measured
  decision, not a copy), pids, fds, file size, core dumps off,
  disk quota on the temp dir. Seccomp: a custom allowlist
  profile per runtime (Java and Python need different syscall
  sets), probe-verified fail-closed; the inherited container
  profile is the floor until then, and the gate checklist
  (section 10) says which is required to flip.
- Stdout/stderr captured with size caps; excess discarded.
  Console capture into the recording keeps the v2 bounds.

Data files: with per-robot isolation proven, the battle-runner
decision applies — `java/io/File*` may be allowed for public
uploads once confined to the per-robot data directory, and
Python `open()` is confined by the same filesystem boundary.
The scanner change is gated on sandbox isolation tests, never
the reverse. Data does not survive the battle in v1; persistent
per-robot data (cross-battle adaptation, opponent modelling,
storage abuse, privacy) is a separate owner decision.

## 7. Recording, intent log, audit

The supervisor's engine produces the recording exactly as today
(schema v2, validator-checked, object storage), because the
recording is now trustworthy by construction rather than by
validation. The validator stays as a consistency check and
regression net; it is no longer load-bearing for integrity.

New: the **intent log** — per turn, per robot, the accepted
effective intent (or skipped-turn marker), hashed and stored
alongside the recording under the same retention. It makes
audits exact in a way re-running robots never can:

- **Replay audit:** seed + config + intent log re-run through
  the engine must reproduce the recording byte-for-byte
  (deterministic engine, same config + seed). This proves the
  recording is the battle the intents describe. It does not
  re-run robot code, so robot-side randomness, timing, and
  runtime differences are irrelevant — they are already captured
  in the intents actually received within budget.
- This corrects an overstatement in the battle-runner document:
  out-of-process robots do not make robot-visible randomness
  seedable (a Python robot can read entropy and clocks inside
  its sandbox; blocking that would break the runtimes). They
  make it *irrelevant*: integrity rests on engine-computed
  results from received intents, not on reproducing the robot's
  choices.
- The seed stays secret during the battle and is never sent to
  a sandbox; per-round HMAC sub-seeds keep observed start
  positions from predicting later rounds. Seed + intent log
  access is audit/admin only until the battle is final and the
  seed retired, after which publishing them for public replay
  verification is safe (fresh seed every battle).
- The signed result additionally binds: protocol version,
  runtime kinds, artifact hashes, recording hash, intent-log
  hash, engine version (pinned image digest, not self-asserted).
  A result that does not bind all of them is not a Phase 2
  result and must not be ranked as one.

## 8. Failure and forfeit attribution

Per-robot processes make attribution mechanical instead of
best-effort. The battle-runner rule stands: crash after start
is a forfeit, never a reroll.

- Robot-attributable: process exit/crash/OOM, startup failure
  (including per-round instance construction failure),
  protocol violation (section 3.4), consecutive non-response
  past the bound, disk-quota kill. That robot scores 0, is
  flagged `forfeit` with reason, and the opponent wins every
  remaining round, as today. The other sandbox is shut down
  cleanly; its robot is never punished for the forfeit.
- Supervisor/engine failure before any sandbox starts:
  retryable, no result recorded, as today.
- Supervisor/engine failure after start: the dangerous case,
  because voiding rewards a robot that can crash the engine.
  Defenses in order: the parser and intent validation are
  fuzzed and capped so robot input should not be able to crash
  trusted code; if the crash is attributable to a robot's input
  (the offending frame is in the intent log's raw capture),
  that robot forfeits; otherwise the battle is retried under
  the same lease/idempotency rules with a small retry cap and
  an alert, and repeated engine crashes halt ranked battles
  rather than minting rerolls. A signed result is final;
  retries never replace one.
- Normal death/win/round-end is not failure: the engine sends
  the terminal events, the sandbox exits or is shut down, and
  exit after `battle_end` is expected, not a forfeit.
- Poison artifacts: circuit breaker per robot version, as
  today — first attributable crash flags it; no repeated
  full-deadline retries burning worker time.

## 9. Fairness, performance, cost

- **Same budget definition, not same work.** Both runtimes get
  the same CPU milliseconds per turn, charged for everything in
  the sandbox including SDK/shim protocol work. Python will do
  less computation per millisecond than JIT-compiled Java; that
  is a property of the runtime choice, stated plainly to
  authors, not compensated by a larger Python budget (which
  would be a different game). Hence separate standings until
  measured: mixed-runtime ranked battles only after a parity
  benchmark (reference bots in both runtimes, APS spread under
  identical budgets) and an owner decision. The fallback if IPC
  or runtime overhead makes mixed play meaningless is
  same-language leagues on the shared protocol — the protocol
  survives either way.
- **IPC overhead budget (slice-0 gate):** round-trip + parse +
  SDK/shim dispatch p95 under 0.5 ms per turn on runner
  hardware, i.e. under a tenth of the 6 ms turn budget, measured
  with realistic event/paint load. JSON is expected to meet
  this; if it does not, the payload encoding changes (compact
  binary) behind the same framing and semantics, before any
  SDK is published. No number in this paragraph is a measurement
  yet; slice 0 exists to replace it with one.
- **Throughput model:** unchanged in shape — turns × budget ×
  robots ÷ cores, robot CPU dominant. Costs that grow: two
  sandbox processes (two JVMs for Java-vs-Java, with C1-only
  compilation as today) plus supervisor, per-battle startup for
  both, memory caps per robot. A battle slot is therefore
  engine share + two robot cores for fairness under contention;
  oversubscription slows battles (CPU-time budgets) rather than
  corrupting them, and queue depth remains the scaling signal.
  Battle budgets/quotas per user are enforced at enqueue, as
  today, counting all battle sources.
- **Hardware/runtime pinning:** runner image pins engine,
  shim, SDK, JVM, and Python versions; results bind them
  (section 7). A runtime upgrade is a new competitive
  environment and should be treated like an engine change:
  shadow battles first, then flip.

## 10. Migration slices and the strict gate

Each slice is PR-sized, CI green, and independently revertible.
Phase 2 implementation sequencing still respects the README
rule — Phase 1 works end to end first — except that slice 2 is
also the hard-gate fix for the existing ladder, so the owner
may pull it forward explicitly; this document does not.

0. **Spike/benchmark.** Throwaway protocol loop: Java shim
   prototype and Python callback prototype against a stub
   engine; measure IPC overhead, frame sizes, startup time,
   per-robot memory. Exit: section 9 numbers measured, encoding
   decision confirmed or changed.
1. **Protocol + conformance** (done 2026-12-05, except the
   `RobotHost` split, deferred to slice 2 where the shim needs it;
   mutation fuzzing runs in the engine self-test CI already runs).
   This spec as test vectors: golden frames, malformed-frame
   corpus, parser fuzzing in CI; split `RobotHost` into
   engine-side state vs peer interface with no behaviour change
   (engine self-tests green).
2. **Java per-robot sandbox.** Supervisor runs the engine;
   each jar in its own sandbox behind the shim. Shadow battles
   against the in-JVM path (statistical comparison; intent
   replay exact). Isolation probes: network, filesystem,
   opponent artifact, credentials, fork/memory/disk abuse,
   protocol forgery, pre-sent intents. Exit: fidelity suite
   (section 4) and probes pass.
3. **Strict gate flip.** Ranked results only from the Phase 2
   path, fail-closed on isolation controls; in-JVM path becomes
   dev/local/unranked only. Checklist: per-robot UID, verified
   no-network, read-only FS + capped tmpfs, cgroup/rlimit
   bounds, seccomp profile (custom or explicitly accepted
   container profile), signed results binding section 7 fields,
   intent log stored, replay audit job sampling. Until every
   box is checked, results are labelled contained, not strict.
4. **Python runtime.** Artifact format, upload checks,
   `artifact_sha256` migration, SDK + templates + local runner,
   separate standings, agent docs updated (scanner rules become
   sandbox rules for Python authors).
5. **Hardening/audit.** Replay-audit sampling in production,
   anomaly monitoring, data-file scanner allowance decision,
   custom seccomp if deferred, team/melee only if the game
   grows them.

## 11. Deferred and explicitly unsupported in v1

Team robots and message events (arbitrary serialized Java
objects are a deserialization hazard; any future team protocol
is engine-routed, JSON-only, size-capped, never a direct
robot-to-robot channel); melee (>2 robots ranked); interactive
key/mouse events; cross-battle persistent data; native
extensions and battle-time dependency installation; a blocking
Python facade; mixed-runtime ranked standings; fixed pacing.
Each is a protocol-compatible addition later; none is smuggled
into v1 semantics.

## 12. Adversarial self-review

Attacker: a robot author, including an AI agent optimizing win
rate, with code execution inside its robot and an API account.
Each attack against this design, and the answer or the residual:

| Attack | Answer / residual |
|---|---|
| Forge or alter result/recording | No channel: result computed and signed by supervisor; robot's only output is intents, capped logs, cosmetics. |
| Read opponent's artifact (code theft) | Only own artifact in sandbox; opponent never mounted or path-named. |
| Read credentials/env/seed/other battles | Scrubbed env, distinct UID, read-only FS, seed never sent, fresh process/tmpfs per battle, close-on-exec fds. |
| Network exfiltration / call home / hit platform APIs | Verified no-network (netns or UID firewall + startup self-test), fail closed for ranked. |
| Pre-send intents for future turns | Per-turn unpredictable nonce + exactly one accepted intent per `seq`. |
| Extra/duplicate/desync frames | Protocol violation → attributable forfeit; engine never resyncs by guessing. |
| Parser exploit (length prefix, duplicate keys, deep nesting, non-finite numbers, invalid UTF-8) | Caps before allocation, strict schema, unknown fields rejected, fuzz corpus in CI. Residual: parser bugs are the top trusted-code risk; keep the parser small and dependency-light. |
| Arbitrary bullet heading / impossible commands | No heading field; engine derives from mode; gameplay values clamped as today; impossible shapes are violations. |
| Claim basic-robot scan-assist | Runtime kind and robot kind come from platform records, not the handshake. |
| Shadow SDK/stdlib/API classes from artifact | Reserved names rejected at upload; SDK/API on read-only pinned paths ahead of artifact; Python isolated mode; Java allowlist loader jar-only. |
| Zip/jar bombs, path traversal, symlinks | Streaming hash with caps; no extraction (zipimport/jar read-only); entry/count/uncompressed caps at upload. |
| CPU/memory/pids/disk/fork DoS | cgroup + rlimits per robot, charged process group, wall backstop, battle deadline, poison circuit breaker. |
| Sleep/block to stall throughput | Wall backstop per turn, consecutive non-response bound, forfeit attribution. |
| Timing covert channel (infer opponent/host) | Residual, accepted in v1: simultaneous frames, no direct reveal; fixed pacing is an owner decision (section 13). |
| Cross-battle adaptation via persisted state | Fresh process/tmpfs; no persistent data in v1. Standings/replay observation is public information, governed by ladder policy, not sandboxing. |
| Collusion via legitimate play | Out of scope for the sandbox; ladder policy, similarity checks, takedown. |
| Crash the engine for a reroll | Fuzzed/capped parser; attributable crash = forfeit; unattributable retry capped + alerted; signed results final. |
| Kernel/container escape | Residual of any container sandbox: UID, caps dropped, seccomp, no_new_privs. MicroVM/gVisor-class isolation is the escalation if public scale or a concrete escape demands it; not a v1 requirement, and the protocol/supervisor split survives it. |
| Supply-chain the SDK/shim/runtime | Pinned in runner image, read-only in sandbox, versions bound into signed results; robot cannot replace them. |

Weaknesses of this design, stated plainly:

- **The Java shim is a second implementation of delicate
  semantics.** Event dispatch re-entrancy, `waitFor` timing,
  fire-heading rules, and handler priorities were probe-proven
  into `RobotHost` over many slices; reimplementing the peer
  half risks subtle divergence that statistical shadow battles
  may not catch. Mitigation is the conformance/probe suite
  (section 4), and it is a gate, not a nicety.
- **JSON may be too slow or too loose.** Overhead is budgeted
  and measured in slice 0; looseness is contained by strict
  schema, but a hand-rolled strict parser is itself risk.
  Prefer a maintained parser configured strictly over a custom
  one, and fuzz whichever ships.
- **Per-robot JVMs cost memory and startup.** Two JVMs + engine
  per battle vs one sandbox JVM today. If memory caps force
  heap sizes that change robot quality, that is a game-design
  change to surface, not absorb silently.
- **CPU-time fairness is not outcome fairness across runtimes
  or hosts.** Separate standings and pinned images contain it;
  they do not eliminate it.
- **Data-file robots wait.** Legacy bots using data files gain
  nothing until per-robot isolation is proven and the scanner
  allowance flips; v1 scratch is per-battle only.
- **Determinism is narrower than earlier docs claimed.**
  Section 7 corrects this: replay proves recording-from-intents,
  not robot reproducibility. Any audit or benchmark design that
  assumed re-running robots reproduces battles must be revised.

## 13. Open questions for the owner

1. Pull slice 2 (Java out-of-process) forward ahead of the
   Phase 1-complete rule, since it is the hard-gate fix for the
   current ladder — or hold the sequencing?
2. Python standings: separate until parity is measured (this
   design), mixed from day one, or permanent same-language
   leagues?
3. Python API: callback-first with no blocking facade in v1
   (this design), or is Java-shaped blocking code a requirement
   for author adoption?
4. Fixed pacing for ranked battles to close the timing channel,
   at throughput cost — now, later, or never?
5. Persistent per-robot data across battles: ever, and under
   what quota/privacy rules?
6. Team/melee scope: is the N-robot protocol shape enough, or
   are team battles a planned game mode that should shape v1?
7. Isolation escalation: is container + seccomp + UID the
   ranked bar, or is microVM-class isolation required before
   public/AI ladder opening?
