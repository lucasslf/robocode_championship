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
      protocol/               Phase 2 per-turn protocol codec + intent gate
                              (docs/phase2-design.md slice 1; not wired into
                              the Phase 1 battle path, no trust claim;
                              behind the PHASE2_ROBOTS_ENABLED kill-switch,
                              default off — see Phase2Gate)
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

**Per-robot CPU budget:** each robot is charged its own thread CPU
time against `maxTurnWaitMillis` per turn (default 6 ms — the old
engine's per-turn CPU slice measured ~5.4 ms on this machine,
CpuProbe 2026-12-02; ten times that on the first turn; the earlier
1000 ms default granted heavy bots ~185x the compute and distorted
the mirror ladder). A robot that overruns gets skipped turns
(`SkippedTurnEvent`, queued events cleared) while its thread keeps
working, paced at one budget of wall time per skipped turn; a light
robot is never skipped because its opponent is heavy, which the
earlier shared wall-clock deadline did. Sleeping/waiting robots are
skipped at the same pace (sleep counts against the old slice too;
a robot merely blocked on the engine lock is starved, not sleeping,
and is not skipped for it),
and `maxTurnWallMillis` (default 100 ms) bounds how long a
runnable-but-starved robot can hold a turn, so a hung robot cannot
stall a battle. Full isolation (separate classloaders per robot are
already in place via `RobotLoader`; memory limits,
SecurityManager-style sandboxing) is a later slice.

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
land in either order). Robot-visible semantics match the old engine
(probe-proven 2026-12-02): power is clamped to [0.1, 3], NaN and
firing while hot return null, energy drops and gun heat rises the
moment the shot is queued, and the returned `Bullet` object is kept
current (x/y/heading/victim/active) as the bullet flies.

## Configuration

`BattleConfig` is the only place battle parameters live — no engine
code reads a hardcoded constant instead of the config. Defaults
reproduce today's game: 800×600 battlefield, 50 rounds, 2 robots,
100 energy, 36×36 robots, gun cooling 0.1/turn, no round turn cap
(classic Robocode has none either — stalemates end by the inactivity
rule, slice 5; `maxTurnsPerRound` remains as an opt-in cap).
Everything else (rounds, arena, gun cooling, inactivity time,
sentry border, per-turn wait limit) is a builder option. The seed
is a builder option only for tests/offline reproduction: by
default each builder draws a fresh secret seed from
`SecureRandom`, and production callers refresh it per battle
(`withRounds(...)` carries the seed over, so it must be followed
by `withSeed(freshSecret)`).

`maxTurnsPerRound` (default no cap) is an opt-in safety valve: it ends
a round when neither robot can kill the other, both survivors getting
survival points and sharing first. Classic Robocode has no such cap — it
ends such rounds with its inactivity rule instead (slice 5).

## Determinism

The master seed is a per-battle secret (fresh `SecureRandom` value
per battle; never in argv, the environment, logs, or the
recording). There is no battle-long RNG: each round derives
independent `java.util.Random` streams per purpose — `placement`
(start positions/headings) and `bullets` (bullet processing
shuffle) — from the first 8 bytes of HMAC-SHA256 keyed with the
master seed over `robocode-round-seed-v1:<round>:<purpose>`, so
observing one round cannot recover the seed or predict later
rounds. Same config + seed + robots = same battle (byte-identical
recording — verified, see below). Two caveats, both inherent, not
bugs:

- Robots that use their own randomness (`Math.random()`,
  `Utils.getRandom()`) are outside the engine's control, exactly as
  in Robocode. The old engine was non-deterministic for the same
  reason (plus unseeded start positions).
- The per-robot CPU budget is machine-dependent, as is the old
  engine's calibrated slice: a robot that overruns it gets skipped
  turns, which is timing-dependent. Tests that need determinism pin
  the budget to 1000 ms (effectively unlimited).

## Recording

Turn-by-turn JSON Lines, one event per line, written live as the
battle runs (`RecordingWriter`; the Mongo writer for battle-service
is a later slice — this interface is what it will implement). Event
types:

| type | when |
|---|---|
| `battle_started` | once; config (no seed — it is secret), participants |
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
| `match_killed` | the match was killed early (inactivity or inconclusive); reason, round, turn |
| `battle_ended` | once; the `BattleResult` array, plus `endReason`: `"completed"`, `"inactive"` or `"inconclusive"` |

`BattleResult` keeps the old runner's exact shape (string values),
so battle-service can consume it unchanged:
`{"BattleResult":{"battleId","robotName","score","survival","survivalBonus","bulletDamage","ramDamageTimes2","ramBonus","firsts","seconds"}}`.

## Physics and scoring (provenance)

Constants and formulas are Robocode's, read off the real 1.9.3.9
artifacts (measured against the vendored jars before they were
deleted in slice 9, not from memory): acceleration 1, deceleration 2, max velocity 8, radar range
1200, bullet speed 20−3·power, bullet damage 4·power + 2·(power−1)
for power > 1, bullet hit bonus 3·power, gun heat 1 + power/5, turn
rate 10 − 0.75·|velocity|, wall damage max(0.5·|velocity| − 1, 0),
ram 0.6 damage / 1.2 score.

Scoring: survival +50/round alive at round end,
last-survivor bonus +10·(robots−1)/round won, bullet damage +1 per
point capped at the victim's remaining energy (overkill does not
count; the 3·power hit bonus is still paid in full on a killing
blow — probe-proven 2026-12-02), bullet kill bonus 20% of the
capped damage dealt to that victim *this round*, ram +1.2/hit
(capped the same way on a killing ram), ram kill bonus 30% of the
damage dealt to that victim this round. Simultaneous deaths share
placement: two robots dying on the same turn both get a first and
neither gets survival or the last-survivor bonus. Totals are
doubles, truncated to ints in `BattleResult`.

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
- ~~No inactivity rule yet; with no round cap a stalemate round runs
  until a death (the inactivity rule is a slice 5 item).~~ **Fixed
  in slice 5** — see "Slice 5: inactivity and match kill" below.
- `setInterruptible` is stored but events never interrupt a blocking
  call (they dispatch at turn boundaries).
- ~~Data-file quota (200,000) is reported but not enforced.~~
  **Fixed in pass 5** — see below. Plain `FileOutputStream` bypass
  remains possible until runtime sandboxing.

Observable effect today: the smoke bots (see below) score ~3,863 /
~4,107 per 50-round battle here vs ~6,000 on the old engine, with
rounds now resolving by death (1.6 draws/battle) instead of
drawing at the cap. Slice 2 proved the gap is **not** movement,
slice 3 proved it is **not** the scan rule, slice 4 proved it is
**not** bullets/collisions/energy, and slice 5 proved it is **not**
round length either (rounds run 2,670 turns on average with no cap,
yet scores are still ~31–36% low). Slice 6 fixed two real bugs — a
`back()` that never completed (wall grind) and scan-triggered fire
using the wrong gun heading (aim error +5° → 0°) — which doubled
the hit rate (19.9% → ~39%, old engine 42%) and raised bullet
damage ~76–81% (1244/1280 → 2185/2314). The remaining gap is
bullet damage per turn: 0.0164–0.0173/robot/turn here vs the old
engine's **measured** 0.0414–0.0423. Scoring itself is the
bytecode-derived model; the gap is now dominated by bullet-bullet
collisions (58.5% of our shots die to them vs 1.3% on the old
engine) — see "Slice 6" below.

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
here — slices 3 and 4 took these up; see below):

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
- **Scan rate (was the prime suspect for slice 3):** the old
  engine fires a scan event on (nearly) every turn the target is
  within the radar beam — including while the radar is stationary
  during movement — while this engine only fired on sweep
  crossings. Measured with ProbeShooter (`reference-battles/probe/`,
  behaves exactly like SmokeBotA, logs every scan): old engine
  121 scan events in round 1, 72 of them on consecutive turns
  (gap = 1), aim error at fire time mean 3.1° (abs mean 6.6°).
  This engine: ~28 scans per robot per round, spaced exactly
  35–36 turns apart, zero consecutive-turn scans. Slice 3 took
  this up and found the comparison was confounded by geometry
  (the probe target stayed 168–225 px away, so its angular span
  was wide); the exact rule is now proven — see "Slice 3" below.
  The old engine does **not** scan ~4× more often on identical
  pairs: ProbeShooter2 vs SmokeBotB gives 0.0540 scans/turn on
  the old engine vs 0.0544 here.

## Slice 3: radar/events — the scan rule

Slice 3 replaced the slice-1/2 sweep-crossing scan check (fire
only when the target's center bearing crossed the radar's swept
arc) with the old engine's actual rule, proven against Robocode
1.9.3.9 with probes and against its `RobotPeer` bytecode
(`reference-battles/probe/ProbeShooter2.java`,
`ProbeScanB.java` — a moving scanner whose radar is dragged by
the gun, logging per-turn radar/gun/position plus every scan).

The rule, in `BattleEngine.doRadarScans`:

- **The scan tests the radar's swept arc for this turn against
  each other robot's axis-aligned 36×36 bounding box** (centered
  on the robot, `x ± 18, y ± 18`, NOT rotated by heading — the
  bytecode's `updateBoundingBox` is `setRect(x−18, y−18, 36,
  36)`). The arc runs from the previous turn's radar heading to
  the current one, in the direction the radar turned, radius
  1200. A scan fires iff the arc intersects the box, at most one
  event per target per turn. The box is tested through the angular
  span of its four corners as seen from the scanner
  (`targetAngularSpan`, unwrapped around the first corner so a
  span straddling the −180°/+180° seam is measured correctly).
- **A zero-width sweep never fires.** A stationary radar produces
  no scans, however close the target's bearing is to the radar
  heading (proven by probe: 95 turns with the bearing within 25°
  of a fixed radar, zero scans).
- **`scan()` / `rescan()` forces the check with a frozen radar:**
  a scan fires whenever the radar's current heading lies inside
  the target's angular span. The scan call itself ticks a turn
  (probe-proven 2026-12-02), so a frozen radar with
  `scan(); execute();` fires on about every other in-beam turn,
  matching the old engine.
- **Droids have no radar and never scan** (the old engine's
  scan routine returns early for droids).

Verification — the rule is exact, not approximate:

- **FP=0, FN=0 on 3032 testable old-engine turns:** 1451 turns
  of a moving scanner (gun-dragged radar at 20°/turn) and 1581
  turns of a stationary scanner (clockwise sweeps at 1° and
  45°/turn, plus a counter-clockwise run). A 2-turn-wide arc was
  tested as an alternative and refuted (FP=38). The radar drag
  itself was measured: exactly 20°/turn during gun turns, 0°
  otherwise.
- **Identical-pair scan rates match:** ProbeShooter2 vs
  SmokeBotB gives 0.0540 scans/turn on the old engine (142
  scans / 2629 turns, all 71 runs exactly length 2) vs 0.0544
  here (56 / 1030, all 28 runs length 2). Scan rates vary a lot
  run to run with the geometry (old engine 0.041–0.079/turn
  across runs; here 0.038–0.058) — the slice-2 "4×" comparison
  was confounded by the probe target staying close (168–225 px).
- **Self-test** (`EngineSelfTest`, 21 new checks): geometry
  units (CW/CCW arc hits and misses, zero sweep, rescan
  in-beam/out-of-beam, seam-straddling span), a 1°/turn slow
  sweep producing runs of ≥4 consecutive scans, events delivered
  in increasing turn order with none dropped, no scans from a
  stationary radar, rescan firing on ≥95% of post-freeze turns
  with every scan's radar heading inside the target span, and a
  droid never scanning while its radar sweeps with its body.

What slice 3 measured (20-battle batch, seeds 1–20, same setup
as the baseline and slice 2; `reference-battles/slice3-batch/`):
A mean 3480 (3078–4057), B mean 3443 (3145–4001), A wins 11/20,
draws 30.7/50 rounds, bullet damage A 1014 / B 1032, hit rate
19.9% (10232/51425), scans 35.7/35.9 per robot per round (vs
~28 in slice 2). Scores moved up only modestly (+5%) and bullet
damage +27% — still far from the baseline (A 6087 / B 5926,
bullet damage ~4100). **The scan rule is not the bottleneck.**
What remains for the gap: round length is the leading suspect
(our 1000-turn cap vs old-engine probe rounds of 1537–2629
turns; the baseline's damage implies ≥51k turns/battle, plausibly
~100k, vs our 46k), then the slice-4 collision/energy model.
Aim error at scan time is 11.9° mean abs here vs 6.6° in the old
probe3 run, but that comparison is confounded by geometry (the
probe target was much closer) and the hit rates match, so aim is
not the gap. One open observation: old-engine scan runs are
systematically a turn longer than the bare geometric model
predicts in some geometries (all-2 runs in the batch geometry),
but this engine reproduces the same run structure on identical
pairs, so it is geometry-driven, not a rule difference.

Known deviations (documented, not bugs): the rescan
every-other-turn quirk (above); event handlers see `getTime()`
= event time + 1, where the old engine's handlers see the event
time itself (this engine dispatches after the turn counter
increments — restructuring the turn gate was judged too risky
for slice 3; the event order and fields match); the 1200 radar
range is bytecode-confirmed but its exact boundary behaviour at
1200 was never exercised (max distance in 800×600 is ~1000).

## Slice 4: bullets/collisions/energy

Slice 4 replaced the slice-1 bullet/collision approximations with
the old engine's measured rules, probed against Robocode 1.9.3.9
on Java 21 with purpose-built probe robots
(`reference-battles/probe/ProbeBulletShooter.java`,
`ProbeBulletTarget.java`, `ProbeHeatShooter.java`,
`ProbeRamA.java`, `ProbeRamTarget.java`,
`ProbeBulletBulletBase.java` + `ProbeBulletBulletA/B`,
`ProbeIdleBase.java` + `ProbeIdleA/B`; build with
`reference-battles/probe/build-probes4.sh`).

What is faithful now:

- **Initial gun heat 3.0** (`BattleConfig.initialGunHeat`,
  default 3.0): a robot cannot fire for the first ~30 turns of a
  round — the gun cools 0.1/turn from 3.0, and the first
  successful fire lands at attempt turn 30–31. Probed: the heat
  before an attempt at turn 28 was 0.2 and at turn 30 was 0.0,
  which fits 3.0 exactly (not 2.9). The old engine's `Rules`
  gives the heat per shot as `1 + power/5` (1.02 / 1.2 / 1.4 /
  1.6 for power 0.1 / 1 / 2 / 3). The refire gap for power 1 is
  ~13 turns after the shot, not 12 as 1.2/0.1 would suggest:
  1.2 cooled by 0.1/turn leaves a floating-point residue of
  2.78e-17 (still > 0) after 12 cools and needs a 13th cool to
  reach ≤ 0 — this engine preserves that residue (it does not
  clamp the heat to 0), so the gap matches.
- **Bullet flight: muzzle 0, lag 1, speed 20 − 3·power.**
  The bullet starts at the firing robot's centre (NOT 18 px out
  along the gun heading) and first moves on the turn after it is
  created. Probed by the bullet–bullet position data: the logged
  bullet position at the first bullet–bullet event is exactly
  8 × 17 = 136 px from the firing robot's centre along the gun
  heading (to 0.01 px) — muzzle 18 predicts it 16 px off and
  lag 2 predicts it wrong too. Speed confirmed by the `Rules`
  API (19.7 / 17 / 14 / 11 for power 0.1 / 1 / 2 / 3) and by the
  same position data (17 px/turn). `fireBullet()` blocks one
  turn: the attempt's heat/energy are read one turn before the
  logged time, and the bullet is created at the next turn
  boundary.
- **Bullet hit test: the same axis-aligned 36×36 box as the
  scan rule** (`|bx − tx| ≤ 18 && |by − ty| ≤ 18`), NOT a circle
  of radius 18. Probed: a power-1 bullet hit while 20.33 px from
  the target centre — outside the 18-circle but inside the box —
  and the box fits the power-1 hit geometry exactly in both
  bullet battles.
- **Damage, cost, bonus:** fire costs the power in energy at
  fire time; a hit does `4·power + 2·max(power−1, 0)` damage
  (0.4 / 4 / 10 / 16), confirmed from hits for power 1 (4) and
  power 3 (16) and from the `Rules` API for power 2 (10); the
  shooter gains `3·power` on a hit (0.3 / 3 / 6 / 9). **There
  is no 100 energy cap on the hit bonus** — the probed heat
  shooter reached 110 energy (100 − 5 fire costs + 15 hit
  bonuses of 3), so the old engine's `Math.min(100, …)` cap is
  gone from this engine too.
- **Bullet–bullet collisions are real and destroy both bullets.**
  Probed: two robots firing power 1 at each other in lockstep
  logged 100 bullet–bullet events per robot in round 1, spaced
  every 13 turns, with 0 bullet hits in that round (every volley
  collided mid-air); the round lasted 1726 turns and both died
  with 0 energy. At a collision the two bullets were ~9.4 px
  apart, headings exactly opposite. This engine checked pairwise
  end-of-turn distance ≤ `BattleConfig.bulletHitBulletDistance`
  (default 10.0) and destroyed both bullets, queuing a
  `BulletHitBulletEvent` for both owners (no `BulletMissedEvent`).
  **Superseded by slice 7** (below): the distance check was
  wrong, and the probe result it was built on does not reproduce
  — see the slice-7 section.
- **Robot–robot collision cancels the move.** Probed: exactly
  one ram event per robot in round 1; the ramming robot's
  `ahead(400)` returned after 15 turns (the collision cancelled
  the move), both robots stayed frozen at the same positions for
  the rest of the round (centre distance 43.323 px, NOT 36 — the
  move that would have overlapped was never applied), both took
  0.6 damage, and the ramming robot's velocity went to 0. This
  engine now restores a robot that moved toward the other this
  turn to its pre-move position (`prevX`/`prevY`, snapshotted at
  the start of the turn) and clears its `moveRemaining` (so its
  `ahead()`/`back()` returns), instead of letting the pair grind
  against each other. Only when neither robot moved toward the
  other (started the turn already overlapping, e.g. spawn
  overlap) does it fall back to separating them to just touching.
  Both robots still take 0.6 damage and their velocities go to 0;
  ram score/event attribution is unchanged.

Verification — self-test (`EngineSelfTest`, 20 new checks, 90
total, all passing): no shot before turn 30 and shots once the
gun cools; the bullet starts at the firing robot's centre and
moves 17 px/turn from the turn after creation, along the gun
heading; the `Rules` constants (speed, damage, gun heat, hit
bonus) for powers 0.1/1/2/3; a power-3 hit does 16 damage and a
power-1 hit does 4; hit bonuses push the shooter above 100
energy (no cap); two robots firing in lockstep produce
bullet–bullet events and no bullet reaches a robot; a ram gives
exactly one robot_hit event, both robots at 99.4 energy after
it, the rammer's velocity 0 and its position frozen for the rest
of the round.

What slice 4 measured (20-battle batch, seeds 1–20, same setup
as the baseline and slices 2–3; `reference-battles/slice4-batch/`):
A mean 3417 (2750–4039), B mean 3418 (2927–3893), A wins 10/20,
draws 34.8/50 rounds, bullet damage A 1105 / B 1138, hit rate
21.0% (11213/53292), ram damage×2 A 49 / B 48 (was 246/263),
robot_hit events 1202 (was 6918), bullet–bullet collisions 1400,
deaths 304 (was 386), turns 960,634 (961 avg/round). **Scores
did NOT move toward the baseline — they went slightly down and
draws went up.** The slice-4 rules are verified correct per
probe, and the collision grind is fixed (ram damage down 5.4×,
robot_hit down 5.8×), but fewer deaths means more rounds hit
the 1000-turn cap and draw. **The gap is NOT in
bullets/collisions/energy.** Decomposing it: our bullet damage
per turn is 0.0233/robot vs the baseline's 0.0406–0.0423/robot
(now measured in slice 6: old-engine rounds average 2,028 turns,
so the baseline rate is 0.0406–0.0423), so the old engine
deals ~1.7× more damage per turn AND has ~2.1× more turns
(100k vs 48k per battle) — the two multiply to the 3.7× damage
gap. Both the per-turn rate difference (more shots/turn? higher
hit rate?) and the round length are slice-5 work. The smoke
bots fire only power 1 (seed 1: 2671 shots, all power 1), so
power is not a lever here.

What remains approximate or open (slice 4's own notes):

- **Bullet–bullet threshold 10.0 is approximate.** The probe
  constrains it to [9.38, 43.38): the bullets were 43.38 px apart
  at t=47 (no collision) and 9.38 apart at t=48 (collision), and
  they had not yet crossed, so it is a distance threshold, not a
  segment-crossing test. 10.0 is a default inside that range;
  the exact value is unmeasured.
- **1-turn HIT timestamp offset (open).** With muzzle 0 / lag 1
  the old engine's `HitByBulletEvent` is timestamped exactly 1
  turn before the collision the physics predicts (all hits, power
  1 and 3, both bullet battles); with muzzle 0 / lag 0 the HIT
  turns fit exactly but the bullet–bullet position is 1 move
  off. Slice 4 implements the bullet–bullet-proven physics
  (muzzle 0, lag 1, box 36) and documents the offset rather than
  inventing a lookahead — the hit rate depends on trajectories,
  which match, so the batch comparison stays valid.
- ~~**Inactivity energy drain stays slice 5.**~~ **Fixed in slice
  5** — the drain is implemented and the fresh probes pinned the
  rule down (see "Slice 5" below): firing a bullet and bullet hits
  (dealt or taken) reset the counter, movement does not. The one
  open discrepancy is the stale heat-shooter log, which drained at
  turn 550 — 13 turns earlier than last-hit + 451 (563) predicts;
  the four controlled fresh probes all fit exactly, so the stale
  log is treated as mixed-run data, not a rule.
- **Round length stays slice 5** (see the deferred list): our
  rounds cap at 1000 turns while old-engine probe rounds ran
  1537–2629 turns.

## Slice 5: inactivity and match kill

Slice 5 implements the inactivity rule and removes the round turn
cap's role as the stalemate guard (the cap default is now no cap —
classic Robocode has none either). Two things, one classic and one
stronger than classic.

**The classic rule (per-robot drain), probed on the old engine.**
Four fresh probe robots (`reference-battles/probe/`, logs in
`reference-battles/inactivity-probe-logs/`) pinned the rule down:

- A robot that moves forever at full speed but never fires still
  starts draining on turn 452 and dies at ~1452. **Movement does
  NOT count as activity.**
- A robot that stands still and fires power 1 whenever cool (every
  ~14 turns) never drains while firing, and dies 451 turns after
  its last shot (last fire t=1417, death t=1868). **Firing resets
  the counter.** It sat at exactly 0.0 energy for 451 turns without
  dying — firing to exactly 0 does not kill; the first drain tick
  does.
- A robot hit 7 times early (last hit t=138) starts draining at
  t=589 = last hit + 451, and the shooter that dealt those hits
  drains on the same turn. **Bullet hits reset the counter for
  both the shooter and the victim.**
- A robot that moves, turns and fires continuously never drains
  while it is doing so.

So: the counter resets on firing a bullet and on bullet hits
(dealt or taken); nothing else resets it. Once a robot has been
inactive for more than `inactivityTime` (default 450) turns it
loses 0.1 energy per turn, and dies when its energy reaches 0
(the death is recorded with cause `"inactivity"`, no killer, no
kill bonus). The drain itself is not activity, so it keeps ticking
until the robot acts again. The first drain tick lands on turn
`inactivityTime + 1` of a round for a robot that never acts (turn
451 in this engine's 0-based turns = turn 452 in the old engine's
1-based turns). One open discrepancy: a stale heat-shooter log
drained at turn 550, 13 turns earlier than last-hit + 451 (563)
predicts; the four controlled probes all fit exactly, so the stale
log is treated as mixed-run data, not a rule.

**The stronger rule (match kill), per the user's decision.** The
battle is killed — ended at once, whole battle, not just the
round — when it cannot conclude:

- **Extended inactivity:** every robot still alive is draining
  (inactive past the threshold) at the end of a turn. A single
  survivor ends the round normally, so this only fires with 2+
  alive.
- **Inconclusive battle:** `maxConsecutiveDraws` rounds in a row
  end drawn (default 10; 0 disables). A 3-draw streak is a normal
  fluctuation in a 50-round battle, but 10 straight draws is a
  stuck pairing. Only fires when rounds remain — a draw on the
  final round just ends the battle normally.

A killed battle scores as it stands: bullet/ram damage already
banked counts, the partial round scores no survival points and no
firsts. The recording marks it with a `match_killed` event
(`{"type":"match_killed","round":…,"turn":…,"reason":"inactive" |
"inconclusive"}`) and `battle_ended` carries
`"endReason":"inactive" | "inconclusive"` (`"completed"`
otherwise). `BattleResult` itself is unchanged — battle-service
parses its exact shape. Killing the match is stronger than
classic Robocode, which only drains; it is what the user asked
for, and it is also what makes a no-cap battle terminate: without
it, a round between robots that never fire runs forever and the
recording grows without bound (that is exactly the OOM the
cap removal exposed — `testNonDefaultConfig` died in the
self-test until this landed).

**Batch (inactivity-batch, seeds 1–20, 50 rounds, 800×600, no
cap):** A mean 3080 (2454–3983), B mean 2768 (2243–3445), A wins
15/20 by score, draws 0.1/50 rounds (2 total, both simultaneous
deaths), bullet damage A 1244 / B 1280, hit rate 0.199, turns
1,137,521 (1137/round), deaths 1002, all 20 battles
`endReason` completed, 0 match kills. Raw results:
`reference-battles/inactivity-batch/results.txt`, stats:
`reference-battles/inactivity-batch/summary.json`. **Honest
result: longer rounds did NOT move scores toward baseline —
they went down** (A 3417→3080, B 3418→2768). Rounds now resolve
instead of drawing at the cap, so the double survival points
cap-draws paid both robots are gone (survival A 2042→1390,
B 1992→1105), while bullet damage only rose 12–13%. The
round-length/draw hypothesis is closed: survival is now in the
baseline's ballpark (A 1390 vs 1238, B 1105 vs 1208) and the
remaining gap is almost entirely bullet damage — A 1244 vs
4117 (3.3×), B 1280 vs 3988 (3.1×). Per-turn damage rate is
0.0222/robot/turn vs the baseline's 0.0406–0.0423 — **now measured
in slice 6** (old engine's true average round length is ~2,028
turns/round, so the baseline rate is 0.0406–0.0423, not the
0.0405–0.0713 range quoted here before measurement) — the old
engine deals ~1.8–1.9× more bullet damage per turn. The gap is now
in hit rate and/or shots per turn, not round length. The match kill
never fired on a real fight (0/20), which validates the default
thresholds: no false kills.

## Slice 6: scoring verification — two real bugs, gap moved, not closed

Slice 6 measured both engines apples-to-apples and closed most
of the bullet-damage gap, but not all of it. The work is in
`reference-battles/slice6-batch/` (scripts, snapshot batches and
the final 20-battle batch) and `reference-battles/probe/`.

**Measuring the old engine (SnapshotRunner).** The old engine's
true per-turn rates had never been measured — only implied from
the baseline totals. `reference-battles/probe/SnapshotRunner.java`
observes from outside via the public `robocode.control` API: every
`TurnEndedEvent` snapshot (per-robot energy, gun heat, headings,
positions, score) and every bullet (id, owner, power, heading,
position, state, victim). It derives per round per robot: turns,
shots, hits, misses, bullet-bullet hits, bullet damage (from the
score snapshot), scans (re-derived with the slice-3 arc-vs-36×36-box
rule), aim error at fire (bullet heading vs bearing to the victim on
its creation turn) and flight time. No robot-side logging, so every
round is complete. Bullet ids are per-robot — key by owner+id, not
id alone, or most of one robot's bullets are silently dropped.
Bullet `getHeading()` is **radians** (verified against position
tracking). A bullet can pass through several terminal states
(`HIT_VICTIM` then `EXPLODED`) — count resolution once, on first
terminal sighting. `EXPLODED` bullets (3 in the 3-round validation)
have victim = owner, not the real victim, and are not hits.

Old engine, 10 battles × 50 rounds, smoke bots
(`reference-battles/slice6-batch/snapshot-old/`, 1,014,045 turns,
~2,028 turns/round): A shots/turn 0.0253, hit rate 0.418, damage
41,967, damage/turn 0.0414, damage/battle 4,197; B shots/turn
0.0255, hit rate 0.424, damage 42,861, damage/turn 0.0423,
damage/battle 4,286. Combined shots/turn 0.0508. Aim error mean
0.02° median 0.00, |err|>10 frac 0.000 (n=50,286). Fire distance
mean 363 px median 368. Bullet-bullet hits: 660 total over the 10
battles (66/battle, 1.3% of shots); per round, 411/500 rounds have
zero, and the per-round destroyed fraction is bimodal-low (mean
0.022, median 0.000). **This pins the baseline's true damage
rate: 0.0406–0.0423/robot/turn, not the 0.0405–0.0713 range
quoted in slice 5 (which depended on the old engine's average
round length, now measured at ~2,028 turns/round).**

Scoring itself was verified NOT to be the bug: the slice-5
recording's bullet damage matches `BattleResult` exactly, and
`ScoreKeeper` is `4·power+2·max(power−1,0)` per hit.

**Fix 1 — `back()` never completes (movement bug).**
`BattleEngine.updateMovement` consumed remaining distance as
`moveRemaining -= Math.abs(step)`. For a backward move
`moveRemaining` is negative and `step` is negative, so subtracting
`|step|` makes it *more* negative forever — the move never
completes. Evidence: the new engine's robots ping-ponged into the
same wall every ~70 turns (wall hits perfectly periodic, ~30/round
vs ~1/round on the old engine), and wall deaths were half of all
deaths. `reference-battles/probe/BackProbe.java` (BackRobot does
`back(100)` then idles): before the fix the robot travelled
499.7 px and `back(100)` only "returned" via the wall; after,
99.0 px and returned on turn 18. Fix: `s.moveRemaining -= step;`
(signed). `testBackMoveCompletes` pins it.

**Fix 2 — scan-triggered fire used the wrong gun heading (aim
bug).** The new engine dispatches events only after the turn, so
by dispatch time the gun has swept ~5° past the target (gun turns
20°/turn; a scan fires the arc-crossing, the fire executes next
turn). Before the fix the new engine's aim error was mean +5.00°
median 6.26°, 38.5% of shots |error|>10° (n=3165), while the old
engine fires with the gun on target (aim mean 0.02°). Fix, no
config change, no hardcoded angle: `RobotState.PendingFire`
(power, heading); `RobotHost.scanFireHeading` is set only while
dispatching a `ScannedRobotEvent`, to the body heading plus the
event bearing read under the engine lock, and cleared in `finally`;
`RobotHost.queueFire` captures that heading when set (else the
gun heading at call time) and `BattleEngine.fireBullet` takes the
heading as a parameter. `testScanTriggeredFireUsesScanHeading`
pins it (first shot flies along the scan bearing, err 0.00°).
JuniorRobots do not get this — they poll the scanned event and
fire later from `run()`, outside any dispatch.

Also fixed in passing: `getRoundNum()` is 0-based on the old
engine (trace proves the first round is 0) but the new engine
returned 1-based; `RobotHost.getRoundNum()` and
`BattleEngine.buildRobotStatus` now return `round − 1`.
`RoundEndedEvent.getRound()` is still unpinned — unknown whether
it is 0-based on the old engine.

**Batch (slice6-batch, both fixes, seeds 1–20, 50 rounds,
800×600, no cap):** A mean 3863 (2689–4765), B mean 4107
(3170–5032), A wins 9/20 by score, firsts A 23.8 / B 24.6, bullet
damage A 2185 / B 2314, survival A 1187 / B 1232, drawn rounds
1.6/battle, turns 2,669,869 (2,670/round), shots 139,458,
hit rate A 0.384 / B 0.400, aim error mean 0.0 median 0.0 stdev
0.25, |err|>10 frac 0.0, fire distance mean 357 px, deaths 1032
(inactivity 434, bullet 598), wall hits 344, `endReason`
completed 20/20, 0 match kills. Raw results:
`reference-battles/slice6-batch/results.txt`, stats:
`reference-battles/slice6-batch/summary.json`, sample recording
`reference-battles/slice6-batch/rec-1.jsonl` (other recordings
deleted after aggregating).

**Honest result: the gap moved a lot but did NOT close.** Vs
slice 5 (A 3080 / B 2768, damage 1244/1280, hit rate 0.199):
scores up ~25–48%, damage up ~76–81%, hit rate ~doubled to
~0.39 (old engine 0.42), aim error to 0, wall hits to ~0.3/round.
Vs baseline (6087/5926, damage 4117/3988): scores still ~36–31%
low, damage still ~47–42% low. Survival now matches baseline
(1187 vs 1238, 1232 vs 1208).

**What remains open — bullet-bullet collisions (the next
suspect).** New engine: 40,859 `bullet_hit_bullet` events over the
20 battles (~2,043/battle, 58.5% of shots destroyed) vs old
engine 660 over 10 battles (66/battle, 1.3%). Per-round destroyed
fraction is bimodal on the new engine (0, ~0.5, ~1.0) and mostly
zero on the old engine. Geometry differs AND the check differs —
both measured, neither fully explained:

- Shot-event path reconstruction (straight line, 17 px/turn,
  anchored at the bullet's own first-sighting position):
  opposing pairs within 25 turns — old engine frac min-dist ≤10 px
  0.329, ≤17 px 0.513, median 16.7 px (n=8,324); new engine ≤10 px
  0.541, ≤17 px 0.845, median 9.1 px (n=3,851). New bullets do
  come closer more often, but old bullets also come within 10 px
  in ~33% of pairs yet collide only ~2% of the time — a plain
  end-of-turn distance ≤10 check cannot explain the old engine.
- ROC-style, old engine (min distance to any opposing live
  bullet, excluding the resolution turn, 2 battles): even bullets
  coming within 3 px collide only 1.9% of the time (32/1698);
  3–6 px 1.3%, 6–10 px 1.1%, 10–17 px 4.1%, 17–34 px 11.9%
  (n=67, noisy), far 0%. The old engine's check is NOT a simple
  distance check on end-of-turn positions.
- Slice-4 probe constraint (still the best direct evidence):
  `reference-battles/slice4-batch/probe-logs/bbb-0009/` (two
  stationary robots firing power 1 at each other every 13 turns):
  100 ok fires each, 100 BBB events each, first fire t=40, first
  BBB t=48, spacing 13 turns. Bullets were 43.38 px apart at t=47
  (no collision) and 9.38 apart at t=48 (collision), and had not
  yet crossed — so a distance threshold in [9.38, 43.38), not a
  segment-crossing test; 10.0 was chosen as default inside that
  range, exact value unmeasured. Simultaneous head-on volleys DO
  collide reliably on the old engine.
- Fresh slice-6 offset probe
  (`ProbeBulletBulletOffA/B`, A fires on t%13==0, B on t%13==5 —
  the smoke bots' typical 5-turn offset, stationary): 100 ok fires
  each, **100 BBB events each, 0 hits taken** — offset volleys
  collide just as readily as simultaneous ones. **The firing
  offset is NOT the reason smoke battles have so few
  bullet-bullet collisions.** The difference must be the robots'
  movement (trajectories / firing positions while moving), which
  is the next investigation — a volley-by-volley comparison of the
  old engine's bullet trajectories and collision outcomes in the
  moving case against the new engine's. Do not change the
  bullet-bullet check speculatively; the slice-4 probe pins the
  simultaneous case and the moving case is not yet understood.
  **Resolved by slice 7** (below): the slice-4 probe result does
  not reproduce, the offset probe does not reproduce either, and
  the old engine's rule is a segment-crossing test, not a
  distance threshold.
- Related: rounds now run 2,670 turns/round vs the old engine's
  2,028, and 434/1032 deaths (42%) are inactivity — robots stop
  firing after ~3,500 turns in long rounds (backfix-check seed 1:
  last shot ~3514, death ~3965 = last activity + 451). Why firing
  stops in long rounds is still open. **Diagnosed in slice 7**
  (below): energy depletion, not an engine bug — the robots reach
  ~0 energy and cannot afford to fire.

## Slice 7: bullet-bullet is a segment-crossing test, not a distance check

Slice 7 replaces the slice-4 end-of-turn distance check with the
old engine's actual rule, and closes most of the remaining score
gap. The work is in `reference-battles/slice7-batch/` (probe
scripts, the 20-battle batch) and `reference-battles/probe/`; the
behavioral spec the implementation follows is
`reference-battles/slice7-bullet-bullet-spec.md` (local-only, never
uploaded; plain-English behavior, no copied code or comments).

**The old engine's rule.** Two bullets collide only when the
straight-line paths they travelled during their most recent
movement actually cross. Coming close is not enough; ending the
turn near each other is not enough. A bullet that has not moved
yet has no segment and cannot collide until after its first
movement. Parallel — including collinear/overlapping — segments
never intersect, even if they overlap. Per turn, bullets are
processed one at a time in shuffled order (seeded, so
deterministic); per bullet the checks run wall, then robot, then
bullet, and the first hit stops the rest. The bullet check
compares this bullet's current segment against the other bullet's
most recent segment (this turn's if already processed, else last
turn's). Same-robot bullets never collide. On a collision both
bullets are destroyed at once, each reported position rewound to
the start of its own most recent movement; both owners get a
bullet-hit-bullet event; the destroyed bullet stays in explosion
state 17 turns, then is removed. The same segment is what the
robot hit test uses: a bullet hits a robot when its movement
segment passes through the robot's 36x36 box, not merely when it
ends the turn inside the box. A bullet whose new position is
within 3 px of an arena edge is destroyed as a wall hit (no
further checks).

**Why the probes forced this.** The slice-4 stationary probe
(100 BBB, 0 hits, `bbb-0009`) does NOT reproduce: re-running the
same robots gives 0 BBB and 48-49 hits, and the slice-6 offset
probe (100 BBB, 0 hits) does not reproduce either. Fresh probes
all agree: single head-on volleys, 30 rounds — 0 BBB, both
bullets hit every time (min end-of-turn distance 1.87 px, min
swept distance 0.25 px, segments parallel, offset ~0.003 px);
repeated firing, rounds 0 and 1, 3 battles — 0 BBB in both
rounds, ~50 volleys per robot per round, all hit; lateral-offset
volleys (exp1a, offsets 6/12/20/30 px, 3 rounds each) — 0 BBB at
every offset, 291-293 of ~300 bullets hit. Head-on volleys are
essentially exactly collinear (lateral offset ~1e-6 px), so under
the segment rule they never cross and never collide — which is
what the old engine does. The old engine's snapshot data agrees
in shape: colliders cluster at 10-17 px end-of-turn distance, not
0-10 (inverted vs a distance rule), and only 2 of 11,064 pairs
had same-turn segments that cross.

**What changed in the engine.** `BattleConfig.bulletHitBulletDistance`
is gone; `bulletWallMargin` (default 3.0) and
`bulletExplosionTurns` (default 17) are added. `BulletState`
gains `prevX`/`prevY` (start of the most recent movement),
`hasSegment` (false until the first move) and
`explosionTurnsLeft`. `BattleEngine.moveBullets()` now processes
bullets one at a time in `Collections.shuffle(order, random)`
order; per bullet: record the segment start, move, wall check
(within 3 px of an edge), robot check via `segmentHitsBox`
(Liang-Barsky, 36x36 box), bullet check via `segmentsIntersect`
(parametric crossing, `denom == 0` means parallel/collinear and
never intersects, epsilon only guards exact endpoint touch). On a
bullet-bullet collision both bullets are destroyed, positions
rewound to segment starts, events for both owners, and the check
stops at the first collision (one per bullet per turn). The old
`checkBulletBulletCollisions()` (end-of-turn distance) is deleted.
Only live bullets are written to the turn event's bullets list;
exploding bullets are tracked internally for 17 turns and not
rendered, so the recording format and size are stable.
One deliberate deviation from the spec, documented here: the
turn order was NOT restructured in this slice — robots still
move before bullets in `applyTurnLocked` (fires, movement,
bullets, robot collisions, radar, cooling), while the spec has
bullets before robot movement. So the robot hit test uses the
robots' post-move positions. This was the leading suspect for
the remaining hit-rate gap (below) and was tested in the
turn-order slice that follows this section: the restructure
barely moved the hit rate, so turn order was not the cause.

**20-battle batch (seeds 1-20, 50 rounds, 800x600, no cap).**
`reference-battles/slice7-batch/` (run-batch.py, summarize.py,
results.txt, batch-totals.json, summary.json; rec-1.jsonl kept as
the sample, the rest deleted after aggregating).

| | slice 7 | slice 6 | old-engine baseline |
|---|---|---|---|
| A score mean | 5649.7 | 3863.1 | 6087 |
| B score mean | 5590.6 | 4107.1 | 5926 |
| A bullet damage | 3703.0 | 2185.4 | 4117 |
| B bullet damage | 3659.8 | 2314.4 | 3988 |
| A survival | 1262.5 | 1187.5 | 1238 |
| B survival | 1212.5 | 1232.5 | 1208 |
| A wins by score | 12 | 9 | 12 |
| bullet_hit_bullet (total) | 552 | 40,859 | ~1,320 (~66/battle) |
| hit rate A / B | 0.355 / 0.349 | 0.384 / 0.400 | 0.418 / 0.424 |
| damage/turn A / B | 0.0365 / 0.0361 | 0.0164 / 0.0173 | 0.0414 / 0.0423 |
| shots/turn A / B | 0.0262 / 0.0263 | 0.0260 / 0.0262 | 0.0253 / 0.0255 |
| turns/round | 2,027 | 2,670 | 2,028 |
| inactivity deaths | 281 | 434 | — |
| drawn rounds (total) | 10 | 32 | — |

Scores are now 93% (A) and 94% (B) of baseline, bullet damage
90% / 92%, survival essentially at baseline, turns/round 2,027 vs
the old engine's 2,028. The bullet-bullet rate fell from 58.5%
of shots to 0.52% (552 of 106,313), vs the old engine's ~1.3%.
The self-test is 126 checks, all passing (was 111).

**The ~3,500-turn firing stop, diagnosed (open item b).** It is
energy depletion, not an engine bug. In long rounds both robots
lose ~25 energy per 1,000 turns (firing costs + bullet and wall
damage, minus hit bonuses) and reach ~0 energy at ~3,500-3,600
turns; at 0 energy a robot cannot afford to fire (power 1 costs
1), so all firing stops even though both robots are alive, still
moving, and still scanning (rec-1.jsonl round 1: A energy 1 at
t=3590, 0 at t=3594; gun still spinning 20 deg/turn; scans
continue at t=3623/3628/3629 but no shots). With no bullets
flying neither robot is hit, so neither is "active", and after
450 inactive turns the inactivity detector drains them and the
round ends — the detector working as designed, ending a
stalemate the old engine's inactivity rule would end the same
way. No engine fix; the smoke robots are simply evenly matched
enough to stalemate. Inactivity deaths fell 434 to 281 because
rounds are shorter now (robots die by bullets faster).

**getRoundNum 0-based (open item a).** The fix landed in slice 6
(`RobotHost.getRoundNum()` returns `engine.round - 1`); slice 7
adds the missing self-test check (`RoundNumRobot` records
[0, 1, 2] over 3 rounds). Done.

**What is still open — read before claiming parity.**
- Hit rate is 0.355/0.349 vs the old engine's 0.418/0.424, and
  it FELL from slice 6 (0.384/0.400) even though the bullet-bullet
  rate collapsed. The segment robot-hit test is a superset of the
  point test (snapshot validation: it adds ~40 hits), so it is not
  the cause. The leading suspect was the turn-order deviation
  above (robots move before bullets, so the hit test uses
  post-move positions; the old engine checks bullets before the
  robots move). That was tested in the turn-order slice that
  follows: restructuring `applyTurnLocked` to bullets-before-
  robots barely moved the hit rate (0.368/0.351), so turn order
  was NOT the cause — the gap is still open.
- The spec's exact segment rule, as reconstructed from snapshot
  data, does NOT predict the snapshot bullet-bullet pairs
  (validate-spec.py: TP=1, FP=38, FN=98, recall 0.010 against 99
  ground-truth pairs). The snapshot reconstruction cannot recover
  the per-turn shuffled processing order or which segment was
  "most recent" at check time, so this is a limitation of the
  reconstruction, not necessarily of the spec — but it is an
  honest gap: the batch (scores, damage, BBB rate) is the
  validation that matters, and it moved strongly toward the old
  engine. The worked example (a pair that missed by a hair under
  the reconstruction yet collided in the real engine) is in the
  slice-7 notes.
- The spec's head-on regression constraint (the stationary
  head-on case "must still collide") does not hold as stated:
  fresh probes show head-on volleys essentially never collide on
  the old engine, and the slice-4 probe result it rested on does
  not reproduce. The geometric explanation in the spec (the two
  firing headings are not exactly opposite, so the segments cross
  at a shallow angle) is insufficient as stated: for head-on
  volleys the two lines intersect at the firing robot, not
  mid-flight, unless the heading deviations are same-sign. The
  engine implements the spec's rule (parallel never intersects),
  which matches the fresh probes; the constraint as worded is
  superseded by the probe evidence.
- The bullet-bullet rate is now 27.6/battle vs the old engine's
  ~66/battle (42% of it). Same order of magnitude, but the old
  engine collides more often than the segment rule alone
  predicts — consistent with the snapshot-validation gap above.
  Whether the difference is the shuffled-order segment choice or
  something else is not pinned down.
- The turn-order deviation is now CLOSED as a suspect (see the
  turn-order slice below): restructuring `applyTurnLocked` to
  bullets-before-robots barely moved the hit rate, so turn order
  was not the cause of the gap.

## Turn-order slice: bullets before robots

This slice tests the leading suspect for the remaining hit-rate
gap from slice 7: the old engine updates bullets before robots
move, while this engine moved robots first, so the robot hit
test used post-move positions. The work is in
`reference-battles/turn-order-batch/` (run-batch.py,
summarize.py, results.txt, batch-totals.json, summary.json;
rec-1.jsonl kept as the sample, the rest deleted after
aggregating).

**What changed.** One reorder in `BattleEngine.applyTurnLocked`,
nothing else: the per-turn order is now fires, bullets,
movement, robot-robot collisions, radar, gun cooling,
inactivity, status, record — matching the old engine's order
(load fires, update bullets, update robots, publish statuses,
wake robots). `moveBullets()` itself is unchanged (slice 7:
shuffled per-bullet processing, wall, then robot, then bullet
checks, segment crossing). Consequences, all deliberate:

- The robot hit test now uses the robots' pre-move positions
  (the 36x36 box and the Liang-Barsky segment test are
  unchanged).
- A robot killed by a bullet this turn never moves this turn.
- A robot that moves into a bullet's path this turn is not hit
  until the bullet moves again next turn; a robot that moves
  out of the path still gets hit at its pre-move position.
- Bullet creation timing is unchanged: a bullet fired on turn T
  is created in turn T's fires phase (at the firing robot's
  position before it moves) and first moves in turn T+1's bullet
  phase — lag 1 still holds. (The old engine creates it at the
  start of T+1 instead; the observable timing is the same
  because this engine's robots execute between turns with
  getTime() already advanced.)
- The slice-6 scan-fire heading capture is untouched: scans
  still run after movement, events still dispatch after the
  turn, and `RobotHost.scanFireHeading` still reads the body
  heading at dispatch time. Aim error in the batch (mean 0.0
  deg, stdev 0.31 deg, no shot more than 10 deg off) confirms
  it still holds.
- Inactivity accounting is unchanged: firing and being hit
  still set `lastActivityTurn` within the same turn, before the
  inactivity rule runs.
- The recording format is unchanged; turn lines still show
  end-of-turn state.

**Self-test pin.** New `testTurnOrderBulletsBeforeRobots` (5
checks): a DrainerRobot patrols at 2 px/turn while firing
power-3 to drain itself to 1 energy (wall hits at velocity 2
deal 0 damage, so only its own firing drains it); a
SniperRobot waits for its scanned energy to drop to 4 or less
and kills it with one power-1 bullet. On the death turn the
victim's recorded position equals the previous turn's (it never
moved), while the turn before shows movement — so the check is
not vacuous. A/B validation: with the swap temporarily
reverted, exactly one check fails ("the victim does not move
on the turn it is killed") and the other 130 pass, so the test
genuinely pins the order. The self-test is 131 checks, all
passing (was 126).

**20-battle batch (seeds 1-20, 50 rounds, 800x600, no cap).**

| | turn-order | slice 7 | old-engine baseline |
|---|---|---|---|
| A score mean | 5770.0 | 5649.7 | 6087 |
| B score mean | 5485.8 | 5590.6 | 5926 |
| A bullet damage | 3779.4 | 3703.0 | 4117 |
| B bullet damage | 3619.4 | 3659.8 | 3988 |
| A survival | 1280.0 | 1262.5 | 1238 |
| B survival | 1175.0 | 1212.5 | 1208 |
| A wins by score | 15 | 12 | 12 |
| bullet_hit_bullet (total) | 547 | 552 | ~1,320 (~66/battle) |
| hit rate A / B | 0.368 / 0.351 | 0.355 / 0.349 | 0.418 / 0.424 |
| damage/turn A / B | 0.0380 / 0.0364 | 0.0365 / 0.0361 | 0.0414 / 0.0423 |
| shots/turn A / B | 0.0262 / 0.0264 | 0.0262 / 0.0263 | 0.0253 / 0.0255 |
| turns/round | 1,988 | 2,027 | 2,028 |
| inactivity deaths | 277 | 281 | — |
| drawn rounds (total) | 18 | 10 | — |

**Verdict: the hypothesis did NOT hold.** The hit rate moved
only 0.355 to 0.368 for A and 0.349 to 0.351 for B — still far
from the old engine's 0.418/0.424. Total score is essentially
flat (11,256 vs 11,240; A up 120, B down 105 — within
battle-to-battle noise for 20 battles), total bullet damage
flat (7,399 vs 7,363), bullet-bullet collisions unchanged (547
vs 552, as expected — the BBB rule did not change). Turn order
was not the cause of the hit-rate gap. Scores are now 94.8%
(A) / 92.6% (B) of baseline — A improved, B slipped, net zero.

## Hit-rate gap, part 1: the gun-turn idle turn

**Found by probe, not by reading source.** Decomposing clean
half-cycles (ahead(100) + turnGunRight(360)) from the old-engine
snapshot batch and the new engine's recordings, turn by turn:

| | old engine | new engine (before fix) |
|---|---|---|
| move (ahead(100)) | 18 turns, last turn velocity ±1 | 18 turns, last turn velocity 0 |
| gun turn (360 deg) | 18 turns at 20 deg/turn | 18 turns at 20 deg/turn |
| idle turn after the gun turn | 1 (velocity 0, radar static) | 0 — next move starts at once |
| half-cycle (move-start to move-start) | **37 turns** | **36 turns** |

On the old engine the robot sits still for exactly one turn
after a gun turn completes before its next command takes effect
(verified on clean half-cycles in 3 snapshot battles and on
wall-hit-truncated half-cycles, which also show the idle turn).
The new engine started the next move immediately, so its
stationary window was 18 turns instead of 19 and its cycle was
one turn short per half-cycle. A stationary victim therefore
stays put one turn longer on the old engine, and a bullet in
flight has one more turn to arrive before the victim moves —
which is a direct hit-rate effect, not a uniform time dilation
(bullet flight time in turns is fixed by physics while the
victim's stationary window lengthens).

**Fix:** `RobotHost.turnGun()` waits one extra turn (an
`execute()`) after a nonzero gun turn completes, before
returning so the next command is submitted. During the idle
turn the robot neither moves nor turns (so it does not scan),
and the gun still cools. The self-test pins it
(`testGunTurnIdleTurn`, 4 checks: gun still turning 20 deg on
the last gun turn, gun static on the idle turn, no movement on
the idle turn, move starts the turn after). A/B validation:
with the fix temporarily reverted, exactly the two behavioral
idle-turn checks fail and the other 145 pass. Two existing
checks needed their expectations moved to the corrected timing
(the gun/radar test's radar sweep now runs turns 19..26, and
the bullet-bullet moving case needed seed 5 — seeds 1–4 produce
no crossing in 3 rounds under the corrected sweep period).
The self-test is 147 checks, all passing (was 143; now 152 after
part 2 below).

**20-battle batch (seeds 1-20, 50 rounds, 800x600, no cap),
`reference-battles/gun-turn-idle-batch/`.**

| | gun-turn idle | slice 8 | old-engine baseline |
|---|---|---|---|
| A score mean | 5945.7 | 5770.0 | 6087 |
| B score mean | 6006.4 | 5485.8 | 5926 |
| A bullet damage | 4003.2 | 3779.4 | 4117 |
| B bullet damage | 4034.4 | 3619.4 | 3988 |
| A survival | 1235.0 | 1280.0 | 1238 |
| B survival | 1225.0 | 1175.0 | 1208 |
| A wins by score | 10 | 15 | 12 |
| bullet_hit_bullet (total) | 689 | 547 | ~1,320 (~66/battle) |
| hit rate A / B | 0.384 / 0.386 | 0.368 / 0.351 | 0.418 / 0.424 |
| damage/turn A / B | 0.0387 / 0.0390 | 0.0380 / 0.0364 | 0.0414 / 0.0423 |
| shots/turn A / B | 0.0256 / 0.0257 | 0.0262 / 0.0264 | 0.0253 / 0.0255 |
| turns/round | 2071.5 | 1,988 | 2,028 |
| inactivity deaths | 274 | 277 | — |
| drawn rounds (total) | 16 | 18 | — |

**Verdict: a major contributor, not the whole gap.** The hit
rate moved 0.368/0.351 to 0.384/0.386 — about half the gap to
the old engine's 0.418/0.424 — and the scores moved to 97.7%
(A) / 101.3% (B) of baseline, bullet damage to 97.2% /
101.2%. The residual hit-rate gap is ~0.034/0.038. Open
questions on this fix: whether body-turn and radar-turn
commands also idle a turn on the old engine (unprobed — the
smoke robots never turn body or radar alone, and the fix
applies to gun turns only); whether the idle turn also applies
when a gun turn is cut short by stop() (unprobed); and whether
the non-blocking setTurnGunRight path needs it (unprobed —
advanced robots drive their own execute loop).

## Hit-rate gap, part 2: the wall slide

**Found by targeted probe.** Wall hits are the only thing that
desynchronises the two robots' cycles, and the old engine's wall
rule was unprobed: the 615 clean wall hits in the old snapshot
batch all had slide corrections under 0.5 px (decelerating hits
into walls), so they could not distinguish clamp from slide. A
DiagWall probe robot (turns to an absolute 45 deg heading, then
drives ahead(10000) into a wall at full speed, never
decelerating) on the old engine gave 3 discriminating hits
(overshoots 1.88 / 4.29 / 2.57 px): the pure clamp errs by
1.88 / 4.29 / 2.57 px, while the ray-wall intersection —
shorten the step along the heading so the robot stops where its
line of motion crosses the wall — matches the recorded position
to <0.001 px on all three. (The first analysis script inferred
the hit-turn velocity from the recorded displacement, which
already contains the slide — circular, and it reported
overshoot 0. The corrected version uses the snapshot velocity
on the pre-hit turn.) The spec's section 11 describes the same
rule ("position is slid along the wall, perpendicular correction
extended along heading by tangent"); the probe confirms it and
settles the direction — the robot ends up behind the clamp
point along its path, not ahead of it.

**Fix:** `BattleEngine` movement now shortens the step along
the heading to the first violated edge (left/right/bottom/top
order, spec section 11), then clamps (which only matters on a
corner hit). The `HitWallEvent` bearing now comes from the hit
edge instead of the clamp comparison (same result for every
case the old code could produce); the old `wallBearing` helper
is deleted. The self-test pins it (`testWallSlide`, 5 checks:
wall_hit recorded, pre-hit velocity is full speed 8, the hit
discriminates slide from clamp by >0.5 px, post-hit position is
the ray-wall intersection within 1e-3 — the recording rounds
positions to 4 decimals — and velocity 0 on the hit turn).
A/B validation: with the fix reverted, exactly the
ray-intersection check fails and the other 151 pass. The
self-test is 152 checks, all passing (was 147).

**20-battle batch (seeds 1-20, 50 rounds, 800x600, no cap),
`reference-battles/wall-slide-batch/`** — same seeds as the
part-1 batch, so the comparison is paired.

| | wall slide | gun-turn idle | old-engine baseline |
|---|---|---|---|
| A score mean | 5990.4 | 5945.7 | 6087 |
| B score mean | 6004.0 | 6006.4 | 5926 |
| A bullet damage | 4040.2 | 4003.2 | 4117 |
| B bullet damage | 4029.2 | 4034.4 | 3988 |
| A survival | 1240.0 | 1235.0 | 1238 |
| B survival | 1225.0 | 1225.0 | 1208 |
| A wins by score | 11 | 10 | 12 |
| bullet_hit_bullet (total) | 617 | 689 | ~1,320 (~66/battle) |
| hit rate A / B | 0.393 / 0.390 | 0.384 / 0.386 | 0.418 / 0.424 |
| damage/turn A / B | 0.0396 / 0.0395 | 0.0387 / 0.0390 | 0.0414 / 0.0423 |
| shots/turn A / B | 0.0257 / 0.0258 | 0.0256 / 0.0257 | 0.0253 / 0.0255 |
| turns/round | 2038.0 | 2071.5 | 2,028 |
| inactivity deaths | 259 | 274 | — |
| drawn rounds (total) | 14 | 16 | — |

**Verdict: the rule is proven and the scores are now at
baseline, but the slide's own hit-rate contribution is small.**
The hit rate moved 0.384/0.386 to 0.393/0.390 — about a quarter
of the remaining gap — and the paired per-seed differences
swing ±0.10 (a 2 px position shift diverges whole battles
chaotically), so the slide's +0.006 paired mean sits inside its
own noise (±0.017). Scores are now 98.4% (A) / 101.3% (B) of
baseline and bullet damage 98.1% / 101.0%. The residual
hit-rate gap is ~0.025/0.034 on the seeds 1–20 comparison —
roughly 2 standard errors of the 20-battle mean given the
per-seed spread (0.26–0.50), so it is narrowed to near-noise
but not proven closed. A 10-battle case decomposition on the
slide engine (seeds 41–50,
`reference-battles/hit-rate-gap/rec-slide/`) gives case A 0.376
vs the old engine's 0.423, but on different seeds from the
idle-only set (0.416 on seeds 31–40), so that comparison is
seed noise, not a slide effect — do not quote it as one.

**What remains open.** The hit-rate gap is narrowed to
~0.025/0.034 (0.393/0.390 vs 0.418/0.424) with scores at
98.4%/101.3% of baseline — close to seed noise, not proven
closed. What is ruled out alongside turn order, aim, firing
rate, bullet-bullet losses, the hit test, and the rescan
deviation: the wall rule (the slide is proven and fixed — this
engine previously clamped, the old engine shortens the step
along the heading). The event-timing deviation is FIXED
(remaining-divergences item 1): events generated during a turn
now carry that turn's number, so handlers see getTime() ==
event time, proven by probe on both engines (old: 749 scans +
25 hits, all equal; this engine before the fix: 127 scans + 25
hits, all +1; after: 66 scans + 25 hits, all equal) and pinned
by 6 self-test checks (`testEventTimeEqualsHandlerClock`, A/B
validated — reverting the stamp makes exactly the 4 equality
checks fail). The smoke robots never read the clock, and
scan-to-shot lag is 1 turn on both engines, so it does not
explain this pair's gap. Wall damage is FIXED
(remaining-divergences item 2): it is advanced-robots only
(spec section 7), proven on the old engine — a basic robot
driving into a wall at |velocity| = 8 loses nothing, an
advanced robot loses max(|v| / 2 - 1, 0) = 3.0 — and the
wall-hit notice now fires on every contact whatever the damage
(proven: an advanced robot crawling at |velocity| = 1 gets the
notice with zero damage), pinned by 7 self-test checks
(`testWallDamageAdvancedOnly`, `testWallHitEventAtLowSpeed`,
plus the basic half in `testWallStop`; A/B validated —
reverting makes exactly 4 checks fail). The low-speed wall
contacts are no longer silent in our recordings — wall_hit
lines are now written for every contact, with the damage
actually dealt (0 for basic robots and |velocity| <= 2). The
inactivity counter is FIXED (remaining-divergences item 3): it
is ONE shared counter for the whole battle (spec section 13),
reset whenever cumulative energy loss anywhere reaches 10 —
firing costs, bullet and ram damage, and deaths (10 each) count;
gains, wall damage and the drain itself do not. Proven on the
old engine: a robot firing power-1 shots (never hitting
anything) keeps a quiet robot at 100 energy for 1768 turns and
the drain starts exactly 451 turns after the shooter's last
shot; repeated rams (~1 per 14 turns) keep both robots
drain-free for 2549 turns. Pinned by 6 self-test checks
(`testSharedInactivityCounter`, `testRamDamageResetsInactivity`;
A/B validated per hook — the fire hook's revert also breaks 4
pre-existing tests that depend on firing resetting inactivity).
The probe pair now plays identically on both engines (quiet
robot wins with 99.9 energy; before the fix the shooter won).
Still open from the spec: only the bullet-bullet
rate gap (ours ~43/battle on seeds 1-10 vs ~66/battle old,
spec says no extra check exists — ordering/segment-freshness
effects). The shuffle-per-check-list hypothesis was TESTED and
DISPROVEN (remaining-divergences item 4): freshly shuffling the
robot-check and bullet-check lists for every bullet — exactly
what spec section 9 describes — changed nothing. The clean
experiment used a separate RNG for the shuffles, so the start
positions were identical to the baseline and the per-seed
numbers came out byte-identical (BBB 42.7/battle, hit rate
0.440, scores 5924.3/6082.8 on seeds 1-10, before and after).
With two robots a bullet's segment essentially never crosses
two opponents' segments in the same turn, so the choice of
collision partner never arises; the robot-check shuffle is a
literal no-op with one other robot. (A first variant that drew
the shuffles from the main RNG moved BBB 42.7 to 46.0 — within
noise — and broke the fragile seed-5 `testBulletBulletMovingCase`
check, which depends on the random stream for rounds 2-3
positions; that is what motivated the isolated experiment.)
The change was reverted — no code kept. What would settle the
gap: a probe comparing bullets-in-flight per turn on both
engines (more bullets aloft means more crossings), and the
check-order question (robot check before bullet check vs the
reverse) via a dedicated old-engine crossing scenario where one
bullet's segment crosses both a robot and another bullet in the
same turn. Final 50-battle batch (remaining-divergences item 5,
`reference-battles/final-50-batch/`, seeds 1-50, all three fixes):
hit rate 0.4075/0.4057 vs the old baseline 0.418/0.424 — gaps
0.011/0.018, about 0.8/1.4 standard errors of the difference
(per-battle hit-rate stddev ~0.05), so the residual gap is NOT
proven real; it is consistent with noise. Scores A 5693.5
(93.5% of 6087) / B 5847.3 (98.7% of 5926); bullet damage
4124.6/4119.0 vs 4117/3988 (essentially exact); turns/round
2012.9 vs ~2028; shots/turn 0.0257 both. The score shortfall is
drawn rounds: 11.6 per battle (23%, vs 0.7 in the wall-slide
batch) — a direct consequence of the shared inactivity counter:
both robots grind to 0 energy (~turn 3724), go quiet, and die
together on the first drain tick 451 turns later (traced in seed
1 round 1: last shot turn 3724, both dead turn 4175 at -0.1
energy; all 1156 inactivity deaths are paired, 1156 = 2 x 578
drawn rounds). The old engine should do the same — its shooter
also stops firing at 0 energy (item-3 probe) — but the old
baseline never recorded drawn rounds or firsts, so the
drawn-round rate is still unverified against the old engine.
Wall hits are 117.8/battle (was 17.6) because every low-speed
contact is now recorded (item 2).

**Real-bot compatibility (mirror ladder).** The smoke robots use
a thin slice of the API; real RoboRumble bots use far more, and
the mirror ladder (BeepBoop vs DrussGT calibration: new engine
0-0, old engine 3406-2197) exposed thirteen compat gaps, all
probe-proven on the old engine and FIXED here:

- set* turns REPLACE, they do not add. A second
  `setTurnGunRight(x)` replaces the pending remainder; the old
  probe leaves gun/radar/body [0, 0, 0] after set 90 then set 10
  at velocity 0, and `setAhead` replaces the same way (dist 29
  then 18). The old code added, so a bot re-issuing
  `setTurnGunRight(bearingError)` every turn spun its gun at max
  rate forever and never fired — that was DrussGT going inert
  (it scanned but never fired; its `onScannedRobot` was
  dispatched 16 times in 120 turns but `queueFire` was never
  called). The blocking `turnBody`/`turnGun`/`turnRadar` and
  `turnAndMove` replace too, matching the old engine's
  interruption semantics. Pinned by 11 self-test checks
  (`testSetTurnReplaces`, A/B validated — reverting makes exactly
  the 3 "after 10s" checks fail).
- `getGraphics()` returns a non-null no-op Graphics2D. The old
  engine always hands the bot one; HariSeldon died 50 times on
  ours returning null (`Graphics2D.setColor` NPE). The no-op is a
  PLACEHOLDER pending the visualizer: it is a real Graphics2D
  backed by a throwaway 1x1 image, so every Graphics2D call
  works and nothing is displayed or recorded — the `getGraphics()`
  API and the onPaint dispatch path are kept in place so the
  visualizer can later back this with its surface and make onPaint
  output visible instead of discarded. Do not build visualizer
  work on top of this note. Pinned by 2 self-test checks
  (`testGraphicsNonNull`, A/B validated).
- `getTeammates()` is null for a lone robot (not an empty array),
  and `isTeammate()` is true for the robot's own name (both
  probe-measured on the old engine). SandboxDT null-checks
  `getTeammates()` to detect "no team" and indexes [0] on a
  non-null array — our old empty array made it throw
  `ArrayIndexOutOfBoundsException` in round 1 of every battle
  while fighting fine on the old engine (4371-2538 vs Wiggins,
  no errors, even with a wiped data dir). Pinned by 3 self-test
  checks (`testTeammatesNullForLoneRobot`, A/B validated — the
  two discriminating checks fail on revert).
- No match kill for inactivity. The old engine has no match
  kill, no draw detection and no maximum round length (spec
  section 13): a round with no activity ends only because the
  drain eventually kills the robots. Our engine killed the whole
  match the first turn the drain started when more than one
  robot was alive, which truncated real battles mid-way
  (DrussGT vs Wiggins died at round 13 turn 1272 although both
  robots were still moving, scanning and firing — 177 shots in
  that round — with cumulative energy loss under 10 over 451
  turns). The drain now runs until the robots die and the round
  ends normally (drawn, or with a winner if the low-energy robot
  dies first). FLAG: this contradicts an earlier decision
  recorded in the BattleEngine doc, which said killing the match
  "is what the user asked for" and is what makes a no-cap battle
  terminate — that premise is wrong (the drain kills every robot
  within 1000 turns of starting, and the battle is capped at
  `config.rounds()`), so the kill was removed; the decision needs
  re-confirming at review. The `maxConsecutiveDraws` backstop
  (default 10, config-gated) is kept. Pinned by 9 rewritten
  self-test checks (`testNoOpBattleDrawsAllRounds`,
  `testInactivityDrain`, A/B validated).
- Events keep dispatching after run() returns. Derp and Test0
  went completely inert (0 shots in 50 rounds) although they
  scanned: their run() returns immediately (Derp after only
  `setTurnRadarRight(Infinity)`, 5 ms; Test0 after nothing,
  0 ms) and their handlers do the fighting. Probe-proven: a
  ReturnProbe whose run() only sets the radar spinning and
  returns scores 3712 (bullet damage 2917, firsts 9) on the old
  engine, 0 shots here before the fix. The robot thread now
  parks on the turn gate after run() returns and dispatches
  events until the round ends. Pinned by 3 self-test checks
  (`testRunReturnStillDispatchesEvents`, A/B validated —
  reverting makes exactly the 2 firing checks fail).
- A FRESH robot instance every round. The old engine
  re-instantiates the robot per round from the same class:
  LifecycleProbe on the old engine shows a different identity
  and an instance runCount of 1 every round, while a static
  counter runs 1,2,3... Our engine reused one instance for the
  whole battle. That was BeepBoop's 49x NPE: its enemy state
  starts non-null, its own onRoundEnded nulls it, and round 2's
  first doTurn dereferences it before the first scan repopulates
  it — `GameState.updateWithoutScan` reading `enemyState.gameTime`
  at round 2 turn 0 (not in onHitByBullet, as first assumed).
  Jar and class robots are now re-instantiated per round (same
  classloader, so statics persist, matching the old engine);
  already-instantiated test robots are the exception and keep
  one instance per battle so tests can read their state. Pinned
  by 5 self-test checks (`testFreshInstancePerRound`, A/B
  validated — reverting makes exactly the 3 discriminating
  checks fail, including a reproduced round-2 NPE).

- Bullet heading is the gun heading at call time, for both
  `fire()` and `setFire()` (probe-proven 2026-12-02:
  `setTurnGunRight(20)` then `setFireBullet(1)` produces a bullet
  heading equal to the pre-turn gun heading). An earlier version
  resolved setFire's heading after the next turn's gun rotation,
  giving every shot up to 20 degrees of extra gun turn — the
  largest single mirror-ladder divergence (BeepBoop vs
  WaveSerpent 233–5602 before, 3924–2448 after, old 4757–919).
  `fire()` also ticks a turn. Queued bullets are created at
  command load, before the bullet update and movement, and move
  in the turn they are created. Basic robots' scan-handler
  `fire()` with gun and radar together still gets the aim assist
  (scan-time bearing); advanced robots never do.
- execute() from inside a handler does not starve the batch.
  Test0's pattern is run() returns, onStatus polls
  getAllEvents()/getGunHeat() and calls execute() every turn.
  The nested execute() used to drain and dispatch the NEXT batch
  before the current batch finished, so the same-turn
  ScannedRobotEvent sat under an ever-growing recursion and never
  dispatched (0 shots in 50 rounds; StackOverflowError in long
  drawn rounds). A re-entrant wait now parks without draining —
  the current batch finishes first (scan dispatches one turn
  late, as on the old engine: ExecProbe) — and already-queued
  events dispatch before parking again, so statuses stay on time
  instead of lagging one more turn per batch. Pinned by
  self-test checks (`testExecuteInStatusDispatchesScan`).
- RobotStatus.getTime() equals the event time and the handler
  clock (StatusTimeProbe on the old engine: all three equal every
  turn). Ours carried the 0-based simulation label, one less, so
  freshness checks against the status clock saw every scan as
  stale. Pinned by self-test checks
  (`testStatusTimeEqualsEventTime`).
- getAllEvents() lists the current turn's events including
  custom events, never the StatusEvent, in priority order
  (AllEventsProbe: polled from onStatus, [ScannedRobotEvent,
  CustomEvent] with scan priority raised to 90; a gunCool custom
  event appears from the turn the gun cools). Ours listed the
  status and never custom events — Test0 polls getAllEvents for
  its scan + gunCool trigger, so it never fired. Custom
  conditions are now tested at dispatch start and satisfied ones
  join the batch (onCustomEvent dispatches in priority order),
  and setEventPriority actually applies to queued events (it was
  stored but never used). Pinned by self-test checks
  (`testGetAllEventsContents`).
- getAllEvents() is the *remaining* queue (probe-proven
  2026-12-02): the event being dispatched and already-dispatched
  events are no longer listed, and the StatusEvent never is.
  Events older than the current clock minus 2 are dropped at
  dispatch (except critical ones), custom conditions are tested
  at most once per turn, `setInterruptible(true)` unwinds a
  blocking handler with EventInterruptedException when an
  equal/higher-priority event is pending, and
  `getEventPriority("CustomEvent")` is 0 in the registry (a
  CustomEvent's own priority comes from its Condition).
- Robot-visible names carry the jar version: "name version"
  (NameProbe on the old engine: own getName() "probe.NameProbe
  1.0", scan/hit/bullet-owner names "lucasslf.Wiggins 0.6").
  Real bots parse the string — Derp threw
  StringIndexOutOfBoundsException (index 16, length 16) on our
  version-less name. The loader now reads robot.version and every
  observable name (getName, scan/hit/death events, bullet owner)
  uses it; results, recording and score keys keep the short
  name, matching the old runner's BattleResult. Pinned by
  self-test checks (`testVersionedRobotNames`).

- Built-in condition names are fully qualified
  ("robocode.RadarTurnCompleteCondition") and a plain Condition's
  default name is its class name (CondNameProbe). This was
  Test0's final gate: it identifies its radar-complete custom
  event by that name, and with our unqualified name it never
  fired (0 shots in 50 rounds; 76 shots in 5 rounds with the
  qualified name, A/B measured on the real bot). Pinned by
  self-test checks (`testConditionNames`, A/B validated).
- Round-start status notice at clock 0, delivered before run()
  is invoked (probe: first onStatus clock=evTime=statusTime=0,
  ahead of the run() body; spec section 14). Ours delivered the
  first status at clock 1 after an idle simulated turn, so
  setup done in a first onStatus (Test0 registers its custom
  events there) applied a turn late. Pinned by self-test checks
  (`testStatusTimeEqualsEventTime`, A/B validated).

Scope probe (all 11 sample bots vs Wiggins, 50 rounds, seed 1)
after these fixes: see the session report; per-robot shot counts
must be taken from the recordings — the probe's `shots=` is the
battle total for both robots. Known residuals: Derp still throws
one StringIndexOutOfBoundsException (index 16, length 16) in
round 1 and scores well below its old-engine mark, and Test0
fires but hits rarely; both are noted in the session report.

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
sh battle-engine/build.sh        # compile + EngineSelfTest (219 checks)
sh battle-engine/build.sh demo   # full battle, SmokeBotA vs SmokeBotB
```

`DemoBattle` is the CLI: `DemoBattle <battleId> <jar1> [jar2 ...]
[--seed-stdin] [--rounds N] [--width N] [--height N] [--max-turns N]
[--recording file.jsonl]`. It prints the `BattleResult` lines to
stdout, exactly as the old runner did. There is no `--seed` argv
option (argv is robot-readable via `/proc/self/cmdline`): with
`--seed-stdin` the supervisor writes one bounded decimal seed line
to the child's stdin pipe, which DemoBattle reads, then closes
stdin and replaces `System.in` with an empty stream before loading
any robot jar (stdin is closed/replaced without the flag too, and
a fresh `SecureRandom` seed is used). A missing/malformed seed
line exits 1 without echoing the value.

## Verification (2026-12-01, this VM)

- `sh build.sh` — compiles clean, `EngineSelfTest: ALL CHECKS
  PASSED` (131 checks, was 126 in slice 7, 111 in slice 6, 108
  in slice 5, 90 in slice 4, 70 in slice 3, 49 in slice 2, 21 in
  slice 1): a no-op pair is killed for inactivity
  in round 1 (452 turn events, scores 0, `endReason` inactive —
  the test that OOM'd when the cap was removed). Historical note:
  the inactivity match-kill described here has since been removed
  (real-bot compat work, 2026-12-02 — the old engine has no match
  kill; the drain ends the round instead), so a no-op pair now
  draws all rounds; see the real-bot compatibility section above.
  Determinism, non-default config (DuelRobot vs NoOp, 10 rounds), shooting,
  movement. New slice-5 checks: the drain starts on turn 451
  (−0.1, energy 99.9) and movement does not reset it; a robot
  that keeps firing is never flagged (real fight completes,
  `endReason` completed); an inconclusive battle is killed after
  3 consecutive draws (configured) with survival for the 3
  completed rounds and no firsts; a killed battle is
  deterministic.
- Slice-4 checks (still passing): gun heat (no shot before turn
  30, shots once the gun cools); bullet flight (starts at the
  firing robot's centre, 17 px/turn from the turn after creation,
  along the gun heading); the `Rules` constants (speed, damage,
  gun heat, hit bonus) for powers 0.1/1/2/3; a power-3 hit does 16
  damage and a power-1 hit does 4; hit bonuses push the shooter
  above 100 energy (no cap); bullet–bullet collisions (events
  recorded, no bullet reaches a robot when every volley collides);
  robot collision cancels the move (exactly one robot_hit event,
  both robots at 99.4 energy, rammer velocity 0, position frozen).
- Demo, full defaults, real jars (`reference-battles/*.jar`):
  SmokeBotA 3338 (9 firsts), SmokeBotB 3479 (10 firsts); recording
  47,120 turns, 2,602 shots, 560 bullet hits, 19 deaths. No
  `NoSuchMethodError` — the jars run on the engine's `robocode.*`.
- Determinism with real jars: `--seed 12345` twice → byte-identical
  recordings (`cmp` clean) and identical scores. (Historical:
  `--seed` argv has since been removed for seed secrecy; the seed
  now arrives via `--seed-stdin`.)
- Non-default config: `--seed 999 --rounds 10 --width 1000
  --height 800` → 10 rounds, 10,000 turns, `battle_started`
  records 1000×800. (Historical, same `--seed` note as above.)
- Slice-5 20-battle batch (seeds 1–20, no cap, deterministic
  re-run reproduces the numbers exactly): A mean 3080
  (2454–3983), B mean 2768 (2243–3445), A wins 15/20, draws
  0.1/50 rounds, bullet damage A 1244 / B 1280, hit rate 0.199,
  turns 1,137,521 (1137/round), deaths 1002, all 20 battles
  `endReason` completed, 0 match kills. Raw results:
  `reference-battles/inactivity-batch/results.txt`, stats:
  `reference-battles/inactivity-batch/summary.json`. Seed 1
  re-run reproduces the manual pre-batch run exactly (A 3043,
  B 2788).
- Slice-4 20-battle batch (seeds 1–20, no recordings, deterministic
  re-run reproduces the numbers exactly): A mean 3417
  (2750–4039), B mean 3418 (2927–3893), A wins 10/20, draws
  34.8/50 rounds, bullet damage A 1105 / B 1138, hit rate 0.210,
  robot_hit 1202, bullet_hit_bullet 1400. Raw results:
  `reference-battles/slice4-batch/results.txt`, stats:
  `reference-battles/slice4-batch/summary.json`. Note: the batch
  was first run with recordings to `/tmp`, which filled the 512 MB
  tmpfs at seed 16 — write large recordings under `~/workspace/`,
  never `/tmp`.

## Mirror-ladder divergence fixes (2026-12-02)

The full 66-pairing mirror ladder showed competitive parity did not
hold (Spearman rho 0.538). Probe-proven causes fixed here:

- Per-turn CPU budget: old slice ~5.4 ms; ours was 1000 ms.
  Anastasia (about 14 ms/turn) was effectively unthrottled here and
  skipped about 2 turns per execute there. Default wait is now
  6 ms; Wiggins-Anastasia at 5 ms went 586-4523 to 6576-804
  (old engine 6918-491).
- Aim assist is basic-robots only: an AdvancedRobot aiming +30
  degrees off bearing in its scan handler deals 0 damage on the old
  engine (lead honored); ours forced the scan bearing for every
  robot and dealt 5000.
- Lifecycle events all dispatch, in old order RoundEnded -> Win ->
  BattleEnded -> RobotDeath, and RoundEnded goes to dead robots
  too. Ours threw after RoundEnded (Win/RobotDeath/BattleEnded
  never ran) and queued RoundEnded only for survivors, so learning
  bots that save in those handlers never saved.
- Fire semantics above (clamp, null while hot, immediate
  energy/heat, live Bullet object). Derp bullet damage vs Wiggins
  went 35 to 1273 after this fix.
- Data quota decreases by bytes in the data directory
  (200000 minus used), as on the old engine.

Second pass (same day) fixed setFire heading resolution (gun
heading at call time, not after the next rotation), bullet creation
timing (created before movement, moves on the creation turn), event
queue semantics (getAllEvents is the remaining queue, custom
conditions are not duplicate-tested, stale events drop,
setInterruptible unwinds, CustomEvent priority 0), and scan()/fire()
ticking a turn. BeepBoop-WaveSerpent went 406-5348 to 3924-2448
(old 4757-919); Test0 scans recovered 3812 to 13592.

Third pass (same day) replaced the shared wall-clock deadline with
per-robot CPU accounting (above), implemented the scan flag
(moved/turned this turn, explicit scan, or satisfied wait
condition — a frozen radar scans while the gun turns), and made
waitFor match the old engine: it always ticks at least one turn,
tests the condition at entry, at dispatch start, and after each
tick, and a condition true before a tick sets the scan flag for
that tick. Queued non-critical events clear on a skipped turn.

Fourth pass (same day) fixed adjust-flag turn math (headings are
always dragged by parents; adjust flags subtract the parent turn
from the gun/radar remaining amount before the motor clamp, so a
30/50/70 body/gun/radar command with all flags on rotates
10/30/70 on the first turn), the optimal-velocity movement
profile (goal speed for the remaining distance; braking through
zero blends deceleration/acceleration, so velocity 1 reversing
becomes -0.5; remaining distance is consumed by signed velocity
even while reversing, with over-drive finishing the move at
velocity 0), and RateControlRobot zero velocity rate braking to
a stop instead of leaving the previous move running.

Fifth pass (same day) fixed the remaining pass-4 gaps, each
probe-proven: skipped-turn remaining freeze (on a skipped turn
position/velocity/headings advance but distance/body/gun/radar
remaining do not decrement, so the last command set overshoots
its totals until the robot executes again); data-quota
enforcement (200000 bytes total across the data directory, a
write that would exceed it is rejected whole with an
IOException, `getDataFile` creates the empty file and rejects
subpaths, appends count existing length, truncating frees
bytes); and bullet/ram overkill caps plus simultaneous-death
placement above. A stronger Test0 replica (orbit ~350 px, poll
fire trigger) showed no old/new gap (261 old vs 313 new).

Still open: Test0 remains below its old-engine mark (though
repeated old-engine runs score 858-1098, below the ladder's
1523) and BeepBoop below old at the 6 ms budget; the old
150-turn end timer and shuffled processing order are
unimplemented. Data directories
remain per-battle under the system temp dir (old:
robots/.data/<package>/<Robot>.data, wiped per battle in the
ladder, persistent across rounds in both).

## What's deferred (later slices)

- The hit-rate gap (turn-order slice tested and eliminated turn
  order: 0.368/0.351 vs the old engine's 0.418/0.424). The
  bullet-bullet check is done (slice 7): 0.52% of shots die
  to it vs 1.3% on the old engine, scores 93-95% of baseline.
  What remains is the hit rate — aim, firing rate and BBB
  losses are all ruled out, so the next suspects are the
  bullet-robot hit-test details and the rescan deviation (see
  the turn-order section). The event-timing deviation is fixed
  (remaining-divergences item 1). The ~3,500-turn firing stop is
  diagnosed (energy depletion, not a bug) and needs no fix. The
  stale heat-shooter drain discrepancy (13 turns) is still open
  but does not affect the inactivity rule. The RoboRumble-style
  APS mirror ladder is still unbuilt. The old engine's
  bullet-bullet rate (~66/battle) is still above ours
  (27.4/battle); whether the difference is the shuffled-order
  segment choice is not pinned down (see the slice-7 section).
- Sandboxing: plain-FileOutputStream / arbitrary-path
  confinement, CPU/memory limits (quota enforcement via
  RobocodeFileOutputStream is done, pass 5).
- Event interrupt/resume semantics (`setInterruptible`).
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
