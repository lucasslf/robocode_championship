# battle-engine

The lean Robocode-core replacement (Phase 4 of the
Robocode Championship modernization). A Java 21 library with **zero
runtime dependencies** that runs battles between robot jars — no
Robocode code, no Robocode jars.

Existing Java robot jars keep working: the engine provides the
`robocode.*` base classes and event types those jars were compiled
against, so a jar uploaded today runs here unchanged. The viewer for
the recordings is a later deliverable; the engine's job is to fight
battles and record them turn by turn.

## Layout

```
battle-engine/
  pom.xml                     Java 21, no dependencies; DemoBattle is the main class
  build.sh                    compile + self-test with plain javac/java (also used by CI)
  src/main/java/
    lucasslf/battle_engine/   the engine (BattleEngine, RobotHost, RobotLoader,
                              BattleConfig, BattleResult, ScoreKeeper, ...)
      recording/              RecordingWriter interface + JSON Lines writer
    robocode/                 the compat API: Robot, AdvancedRobot, events,
                              Rules, Bullet, ... (see "API surface")
  src/test/java/
    lucasslf/battle_engine/   EngineSelfTest (plain-Java runner, no framework)
    lucasslf/battle_engine/test/  NoOpRobot, MoverRobot, ShooterRobot
```

## The turn gate (threading model)

Robots run on their own threads; the engine advances one turn at a
time. A robot thread parks inside a blocking call (`ahead`, `turn*`,
`execute`, `waitFor`) until the engine has carried the command out.
The gate is a two-phase barrier per turn, guarded by the engine's
turn lock:

1. **Robot phase:** each robot thread runs its code until it parks
   in a blocking call (or its `run()` returns, or it dies). A park
   records the turn it is waiting for.
2. **Engine phase:** once every live robot is parked for the current
   turn, the engine applies one turn of physics, queues events, bumps
   the turn counter and wakes the robots.

Because a robot only counts as parked for the turn it actually
waited for, the engine can never apply a turn while a robot is still
issuing commands. Events are delivered on the robot thread at turn
boundaries: when a robot wakes after a turn, it first dispatches its
queued events (in time/priority order — `Event.compareTo`: time
ascending, then priority descending), then resumes its blocking call.

**Per-turn time limit (slice 1 sandboxing):** a robot that does not
park within `maxTurnWaitMillis` (default 1000 ms) gets a skipped turn
(`SkippedTurnEvent`) and the engine moves on. Full isolation
(separate classloaders per robot are already in place via
`RobotLoader`; CPU/memory limits, SecurityManager-style sandboxing)
is a later slice.

## Engine/robot boundary

The `robocode.*` base classes delegate to peer interfaces
(`robocode.robotinterfaces.peer.*`); `RobotHost` implements them all.
State flows in through the peer getters, commands flow out through
the peer setters — no reflection into robot internals, no shared Java
objects beyond the defined API. This boundary is what keeps the
future language-agnostic phase possible: a non-Java robot would get
its own host behind the same engine core.

One deliberate addition to the peer API: `IBasicRobotPeer.getRobotSize()`
(needed for `Robot.getWidth()/getHeight()`; peer interfaces are
internal — robots never link against them).

**Firing and determinism.** `fire()`/`setFire()` do not create a
bullet on the robot thread. They queue the shot; the engine creates
all queued bullets at the start of the next turn, in host order.
Creating bullets on the robot threads made the recording order depend
on thread scheduling (two robots firing "at the same time" could
land in either order). The bullet's first move happens on the same
turn either way, since a robot only fires between turns — but the
`Bullet` returned by `fire()` is a provisional snapshot, and gun heat
is only applied when the engine creates the bullet. Slice 1
deviation, noted here so it isn't mistaken for a bug.

## Configuration

`BattleConfig` is the only place battle parameters live — no engine
code reads a hardcoded constant instead of the config. Defaults
reproduce today's game: 800×600 battlefield, 50 rounds, 2 robots,
100 energy, 36×36 robots, gun cooling 0.1/turn, 1000-turn round cap.
Everything else (rounds, arena, seed, gun cooling, inactivity time,
sentry border, per-turn wait limit) is a builder option.

`maxTurnsPerRound` (default 1000) ends a round when neither robot
can kill the other; both survivors get survival points and no firsts.
Classic Robocode ends such rounds with its inactivity rule instead —
that rule is a slice 2/5 fidelity item.

## Determinism

Seeded `java.util.Random` from the config; start positions and
headings derive from the seed. Same config + seed + robots = same
battle (byte-identical recording — verified, see below). Two caveats,
both inherent, not bugs:

- Robots that use their own randomness (`Math.random()`,
  `Utils.getRandom()`) are outside the engine's control, exactly as
  in Robocode. The old engine was non-deterministic for the same
  reason (plus unseeded start positions).
- The per-turn time limit is wall-clock: a robot that misses it gets
  a skipped turn, which is timing-dependent. Well-behaved robots
  never trigger it.

## Recording

Turn-by-turn JSON Lines, one event per line, written live as the
battle runs (`RecordingWriter`; the Mongo writer for battle-service
is a later slice — this interface is what it will implement). Event
types:

| type | when |
|---|---|
| `battle_started` | once; config, seed, participants |
| `round_started` | each round |
| `turn` | every turn; per-robot x/y/headings/velocity/energy/gunHeat/score, bullets in flight |
| `shot` | a bullet is created |
| `bullet_hit` / `bullet_missed` | a bullet hits a robot / leaves the arena |
| `scan` | a radar sweep crosses a robot |
| `robot_hit` | two robots collide |
| `wall_hit` | a robot hits a wall |
| `death` | a robot dies (with killer and cause) |
| `skipped_turn` | a robot missed the per-turn time limit |
| `robot_error` | a robot thread threw (best-effort; also on stderr) |
| `round_ended` | each round; winner (or null on a draw) and turn count |
| `battle_ended` | once; the `BattleResult` array |

`BattleResult` keeps the old runner's exact shape (string values),
so battle-service can consume it unchanged:
`{"BattleResult":{"battleId","robotName","score","survival","survivalBonus","bulletDamage","ramDamageTimes2","ramBonus","firsts","seconds"}}`.

## Physics and scoring (provenance)

Constants and formulas are Robocode's, read off the real 1.9.3.9
artifacts (run against `battle-service/lib/robocode.jar`, not from
memory): acceleration 1, deceleration 2, max velocity 8, radar range
1200, bullet speed 20−3·power, bullet damage 4·power + 2·(power−1)
for power > 1, bullet hit bonus 3·power, gun heat 1 + power/5, turn
rate 10 − 0.75·|velocity|, wall damage max(0.5·|velocity| − 1, 0),
ram 0.6 damage / 1.2 score.

Scoring follows `RobotStatistics` (bytecode): survival +50/round,
last-survivor bonus +10·(robots−1)/round won, bullet damage +1 per
point, bullet kill bonus 20% of the damage dealt to that victim
*this round*, ram +1.2/hit, ram kill bonus 30% of the damage dealt
to that victim this round. Totals are doubles, truncated to ints in
`BattleResult`, as Robocode does.

**Slice 1 approximations (slice 2 fixed the first; the rest are
slice 3/4/5 work):**

- ~~The final stop of a move is abrupt (velocity forced to 0 when
  the remaining distance is consumed) instead of Robocode's smooth
  deceleration profile.~~ **Fixed in slice 2** — see "Slice 2:
  movement/physics fidelity" below. The deceleration profile,
  turn-rate-vs-velocity rule and wall margin are now measured
  against the old engine (probe traces in `reference-battles/probe/`).
- Bullet hits use a circle of radius `robotSize/2` instead of
  Robocode's bounding-box check (the box is ~27% larger).
- Bullet–bullet collisions are skipped.
- No inactivity rule; the round cap ends stalemates instead.
- `setInterruptible` is stored but events never interrupt a blocking
  call (they dispatch at turn boundaries).
- Data-file quota (200,000) is reported but not enforced; robot data
  files are not confined to their data directory yet.

Observable effect today: the smoke bots (see below) score ~3,300
per 50-round battle here vs ~6,000 on the old engine, mostly because
35–36/50 rounds end as draws at the 1000-turn cap. Slice 2 proved
the gap is **not** movement: with the movement model now faithful,
scores did not move (20-battle batch: A 3305 / B 3316 vs baseline A
6087 / B 5926). The gap is in hit rate (16.6% here; the old engine
lands ~5× the bullet damage) and in scan rate — see "Slice 2" and
the slice-3 lead below. Scoring itself is the bytecode-derived
model; the gap is physics, not scoring.

## Slice 2: movement/physics fidelity

Slice 2 replaced the slice-1 movement approximations with the real
Robocode movement model, measured against the old engine
(1.9.3.9 on Java 21) with two probe robots
(`reference-battles/probe/ProbeRobot.java`, `ProbeRobot2.java`).
New file `MovementPhysics.java` holds the pure deterministic
functions; `BattleEngine.updateMovement` now uses them.

What is faithful now:

- **Acceleration/deceleration:** +1/turn up, −2/turn down, max
  velocity 8. A move picks the largest velocity from which it can
  still stop within the remaining distance (stopping distance =
  sum of v, v−2, v−4, …; e.g. S(8)=20, S(7)=16, S(5)=9, S(1)=1).
  Measured `ahead(100)` from rest: velocities 1,2,3,4,5,6,7,8,8,8,
  8,8,8,8,7,5,3,1,0 — 18 turns, exactly 100 px, byte-for-byte the
  old engine's trace.
- **Turn rate vs velocity:** body turn is 10 − 0.75·|velocity at the
  START of the turn| (before that turn's velocity update). Measured:
  `setAhead(200)` + `setTurnRight(90)` from rest gives heading
  deltas 10, 9.25, 8.5, 7.75, 7, 6.25, 5.5, 4.75, 4, 4, … — the
  first turn is 10° even though the robot accelerates to 1 that
  same turn. A robot that hits a wall mid-move still turns at the
  pre-impact velocity's rate that turn.
- **Gun/radar rates:** gun 20°/turn, radar 45°/turn; the radar
  follows the gun by default, so it advances 20°/turn during gun
  turns.
- **Wall handling:** the wall margin is a fixed `robotSize/2` (18
  px) regardless of heading — measured at heading 0° and 45° (y
  stopped at 582.0 on a 600-high arena in both cases), NOT the
  rotated-square bounding-box margin (~25.5 at 45°). Wall damage
  is max(0.5·|velocity| − 1, 0). A wall hit stops the robot
  (velocity 0 that turn) exactly 18 px from the wall.
- **Incidental fix:** floating-point dust in turn remainders
  (~1e-15 after 18 turns of π/9) made a blocking
  `turnGunRight(360)` wait one extra turn; body/gun/radar turn
  remainders now snap to 0 below 1e-9 (moveRemaining already had
  this snap).

What slice 2 measured but did **not** fix (the score gap lives
here — slices 3/4):

- **20-battle batch** (seeds 1–20, SmokeBotA vs SmokeBotB, 50
  rounds, 800×600; raw results in
  `reference-battles/slice2-batch/results.txt`, stats in
  `summary.json`): A mean 3305 (range 2906–3932), B mean 3316
  (2801–3708), A wins 10/20, draws 35.5/50 rounds, bullet damage
  A 797 / B 811, survival A 2143 / B 2125. Baseline (old engine):
  A 6087 (5320–7334), B 5926 (4894–7077), A wins 12/20, bullet
  damage A 4117 / B 3988, survival A 1238 / B 1208. Draws and
  scores are essentially unchanged from slice 1 — movement was
  not the bottleneck.
- **Hit rate:** 16.6% here (6241 hits / 37670 shots over the 15
  recorded battles). Replaying one demo battle's trajectories
  showed the bounding-box hit check (slice 4) would only raise
  this to ~20% (534 vs 467 hits on identical trajectories) — the
  box alone does not explain the old engine's ~5× bullet damage.
- **Scan rate (prime suspect for slice 3):** the old engine fires
  a scan event on (nearly) every turn the target is within the
  radar beam — including while the radar is stationary during
  movement — while this engine only fires on sweep crossings.
  Measured with ProbeShooter (`reference-battles/probe/`,
  behaves exactly like SmokeBotA, logs every scan): old engine
  121 scan events in round 1, 72 of them on consecutive turns
  (gap = 1), aim error at fire time mean 3.1° (abs mean 6.6°).
  This engine: ~28 scans per robot per round, spaced exactly
  35–36 turns apart, zero consecutive-turn scans. So the old
  engine scans ~4× more often and fires ~3× more real shots,
  with better aim — that is where the missing bullet damage
  lives. Slice 3 must make the scan rule a per-turn "target is
  within the beam" check, not just a crossing check, and verify
  the scan/aim timing against the probe trace.

## API surface

The compat layer covers the classes real jars link against:
`Robot`, `AdvancedRobot`, `AdvancedRadiansRobot`, `JuniorRobot`,
`TeamRobot`, `RateControlRobot`, `BorderSentry`, `Droid`; all event
classes; `Rules`, `BattleRules`, `BattleResults`, `Bullet`,
`RobotStatus`, `RobocodeFileWriter`, `RobocodeFileOutputStream`,
`Condition` (+ `*CompleteCondition`), `Utils`, the
`robotinterfaces` (including `peer`) and `exception` packages,
`annotation.SafeStatic`.

Deliberately skipped: `robocode.Robocode` (the GUI entry point),
`robocodeGL/*`, `robocode.control/*` and `control.snapshot/*` —
none of those belong in a headless engine.

## Build, test, demo

Maven cannot resolve plugins on this VM (Java clients can't reach
the internet from here), so the local build is plain `javac`/`java`
— no downloads, no test framework. CI runs the same script.

```sh
sh battle-engine/build.sh        # compile + EngineSelfTest (49 checks)
sh battle-engine/build.sh demo   # full battle, SmokeBotA vs SmokeBotB
```

`DemoBattle` is the CLI: `DemoBattle <battleId> <jar1> [jar2 ...]
[--seed N] [--rounds N] [--width N] [--height N] [--max-turns N]
[--recording file.jsonl]`. It prints the `BattleResult` lines to
stdout, exactly as the old runner did.

## Verification (2026-12-01, this VM)

- `sh build.sh` — compiles clean, `EngineSelfTest: ALL CHECKS
  PASSED` (49 checks, was 21 in slice 1): no-op pair survives a
  full 50-round battle (score 2500 each, 50,000 turn events),
  determinism, non-default config, shooting, movement. New slice-2
  checks: `MovementPhysics` unit checks; the deceleration profile
  (velocity sequence 1,2,3,4,5,6,7,8,8,8,8,8,8,8,7,5,3,0 and 99 px
  between turn 0 and turn 17); turn-rate heading deltas 9.25, 8.5,
  7.75, 7, 6.25, 5.5, 4.75, 4, 4; wall stop (velocity 0 on hit turn,
  energy drop = wall damage, stopped exactly 18 px from the wall,
  stays put); gun 20°/turn and radar 45°/turn.
- Demo, full defaults, real jars (`reference-battles/*.jar`):
  SmokeBotA 3338 (9 firsts), SmokeBotB 3479 (10 firsts); recording
  47,120 turns, 2,602 shots, 560 bullet hits, 19 deaths. No
  `NoSuchMethodError` — the jars run on the engine's `robocode.*`.
- Determinism with real jars: `--seed 12345` twice → byte-identical
  recordings (`cmp` clean) and identical scores.
- Non-default config: `--seed 999 --rounds 10 --width 1000
  --height 800` → 10 rounds, 10,000 turns, `battle_started`
  records 1000×800.
- Slice-2 20-battle batch (seeds 1–20, no recordings, deterministic
  re-run reproduces the numbers exactly): A mean 3305
  (2906–3932), B mean 3316 (2801–3708), A wins 10/20, draws
  35.5/50 rounds. Raw results:
  `reference-battles/slice2-batch/results.txt`, stats:
  `reference-battles/slice2-batch/summary.json`. Note: the batch
  was first run with recordings to `/tmp`, which filled the 512 MB
  tmpfs at seed 16 — write large recordings under `~/workspace/`,
  never `/tmp`.

## What's deferred (later slices)

- Slice 3: radar/events — the scan rule must fire a scan event on
  (nearly) every turn the target is within the radar beam, not just
  on sweep crossings (measured: old engine 121 scans/robot/round
  vs 28 here; see "Slice 2" above). Verify against the ProbeShooter
  trace in `reference-battles/probe/`.
- Slice 4: bullets/collisions/energy — bounding-box bullet hits
  (replay says ~1.14× the circle hits, not the whole gap),
  bullet–bullet collisions, and robot–robot collision resolution
  (this engine's bots grind against each other — 364 robot_hits
  per battle vs ~0 ram damage on the old engine — because a
  collision does not cancel the move; verify whether the old engine
  does).
- Slice 5: scoring verification against the reference battles and
  the RoboRumble-style APS mirror ladder; inactivity rule.
- Mongo recording writer (battle-service integration).
- Sandboxing: data-directory confinement, quota enforcement,
  CPU/memory limits.
- Event interrupt/resume semantics (`setInterruptible`).
- Battle-service wiring: replacing the robocode-battle-runner
  subprocess with this library (the runner itself is deleted in
  slice 7, not here).
- A viewer for the recordings (separate deliverable).

## Why this exists (bigger picture)

This modernization is a study/exercise for a separate game project:
tank/robot fights like Robocode, but a player owns a chassis and
plugs in components that alter behavior — hardware (parameters/stats,
e.g. cannon shot power, cooldown) and software (behavior/strategy,
e.g. gun strategy) independently swappable, different builds for
different terrains, components that wear out and need repair, a
player-owned factory producing them over time. That's why the
engine/robot boundary is clean and the configuration is first-class:
the same core should one day drive that game, not just Robocode jars.
