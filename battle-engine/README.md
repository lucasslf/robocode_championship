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

**Slice 1 approximations (slice 2/5 verify against the reference
battles):**

- The final stop of a move is abrupt (velocity forced to 0 when the
  remaining distance is consumed) instead of Robocode's smooth
  deceleration profile.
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
31/50 rounds end as draws at the 1000-turn cap — fewer hits land
with the circle check and the abrupt stops change the geometry.
Scoring itself is the bytecode-derived model; the gap is physics,
not scoring, and closing it is slice 2/5 work against the
statistical baseline (see `reference-battles/`).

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
sh battle-engine/build.sh        # compile + EngineSelfTest (21 checks)
sh battle-engine/build.sh demo   # full battle, SmokeBotA vs SmokeBotB
```

`DemoBattle` is the CLI: `DemoBattle <battleId> <jar1> [jar2 ...]
[--seed N] [--rounds N] [--width N] [--height N] [--max-turns N]
[--recording file.jsonl]`. It prints the `BattleResult` lines to
stdout, exactly as the old runner did.

## Verification (2026-12-01, this VM)

- `sh build.sh` — compiles clean, `EngineSelfTest: ALL CHECKS
  PASSED` (21 checks): no-op pair survives a full 50-round battle
  (score 2500 each, 50,000 turn events), determinism, non-default
  config, shooting, movement.
- Demo, full defaults, real jars (`reference-battles/*.jar`):
  SmokeBotA 3338 (9 firsts), SmokeBotB 3479 (10 firsts); recording
  47,120 turns, 2,602 shots, 560 bullet hits, 19 deaths. No
  `NoSuchMethodError` — the jars run on the engine's `robocode.*`.
- Determinism with real jars: `--seed 12345` twice → byte-identical
  recordings (`cmp` clean) and identical scores.
- Non-default config: `--seed 999 --rounds 10 --width 1000
  --height 800` → 10 rounds, 10,000 turns, `battle_started`
  records 1000×800.

## What's deferred (later slices)

- Slice 2: physics fidelity — deceleration profile, bounding-box
  bullet hits, bullet–bullet collisions, inactivity rule.
- Slice 5: scoring verification against the reference battles and
  the RoboRumble-style APS mirror ladder.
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
