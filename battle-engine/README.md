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

Observable effect today: the smoke bots (see below) score ~3,480
per 50-round battle here vs ~6,000 on the old engine, mostly because
~31/50 rounds end as draws at the 1000-turn cap. Slice 2 proved
the gap is **not** movement, and slice 3 proved it is **not** the
scan rule either (see "Slice 3" below — the rule is now verified
exact against the old engine, and identical-pair scan rates match).
The gap is in hit rate (19.9% here) and in how much damage each
battle accumulates — the leading suspect is now round length: our
rounds cap at 1000 turns (923 avg) while old-engine probe rounds
ran 1537–2629 turns with no evident cap, so a 50-round battle
here has ~46k turns against plausibly ~100k on the old engine.
Scoring itself is the bytecode-derived model; the gap is physics
and battle length, not scoring.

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
  the target's angular span. Measured on the old engine, a frozen
  radar with `scan()` every turn fires on about every other
  in-beam turn (an internal flag-timing quirk — the `scan` flag
  interacts with the robot/battle thread handshake); this engine
  fires every in-beam turn instead, which is the documented
  behaviour of the API. Deliberate, documented deviation.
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
  apart, headings exactly opposite. This engine checks pairwise
  end-of-turn distance ≤ `BattleConfig.bulletHitBulletDistance`
  (default 10.0) and destroys both bullets, queuing a
  `BulletHitBulletEvent` for both owners (no `BulletMissedEvent`).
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
per turn is 0.0233/robot vs the baseline's implied ~0.0405/robot
(if old-engine rounds average ~2000 turns), so the old engine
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
- **Inactivity energy drain stays slice 5.** Measured but NOT
  implemented here: fully idle robots start draining at turn 452
  (450 inactive turns, then −0.1/turn until death at ~t=1452);
  ram robots drain from turn 452 despite being active until t=29
  (movement does not reset the counter); the heat battle drained
  from turn 550 (98 turns later — firing/hits delay it by an
  unresolved mechanism, and the "all guns cold" cumulative count
  reaches 450 at turn 535, not 550); the drain stops when a
  robot dies. The drain does not affect the smoke-bot baseline
  (those robots move/fire continuously, never 450 turns
  inactive).
- **Round length stays slice 5** (see the deferred list): our
  rounds cap at 1000 turns while old-engine probe rounds ran
  1537–2629 turns.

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
sh battle-engine/build.sh        # compile + EngineSelfTest (90 checks)
sh battle-engine/build.sh demo   # full battle, SmokeBotA vs SmokeBotB
```

`DemoBattle` is the CLI: `DemoBattle <battleId> <jar1> [jar2 ...]
[--seed N] [--rounds N] [--width N] [--height N] [--max-turns N]
[--recording file.jsonl]`. It prints the `BattleResult` lines to
stdout, exactly as the old runner did.

## Verification (2026-12-01, this VM)

- `sh build.sh` — compiles clean, `EngineSelfTest: ALL CHECKS
  PASSED` (90 checks, was 70 in slice 3, 49 in slice 2, 21 in
  slice 1): no-op pair survives a full 50-round battle (score
  2500 each, 50,000 turn events), determinism, non-default
  config, shooting, movement. New slice-4 checks: gun heat (no
  shot before turn 30, shots once the gun cools); bullet flight
  (starts at the firing robot's centre, 17 px/turn from the turn
  after creation, along the gun heading); the `Rules` constants
  (speed, damage, gun heat, hit bonus) for powers 0.1/1/2/3; a
  power-3 hit does 16 damage and a power-1 hit does 4; hit
  bonuses push the shooter above 100 energy (no cap);
  bullet–bullet collisions (events recorded, no bullet reaches a
  robot when every volley collides); robot collision cancels the
  move (exactly one robot_hit event, both robots at 99.4 energy,
  rammer velocity 0, position frozen).
- Demo, full defaults, real jars (`reference-battles/*.jar`):
  SmokeBotA 3338 (9 firsts), SmokeBotB 3479 (10 firsts); recording
  47,120 turns, 2,602 shots, 560 bullet hits, 19 deaths. No
  `NoSuchMethodError` — the jars run on the engine's `robocode.*`.
- Determinism with real jars: `--seed 12345` twice → byte-identical
  recordings (`cmp` clean) and identical scores.
- Non-default config: `--seed 999 --rounds 10 --width 1000
  --height 800` → 10 rounds, 10,000 turns, `battle_started`
  records 1000×800.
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

## What's deferred (later slices)

- Slice 5: scoring verification against the reference battles and
  the RoboRumble-style APS mirror ladder; inactivity rule; and the
  round-length question slices 3–4 raised — our rounds cap at 1000
  turns (923 avg) while old-engine probe rounds ran 1537–2629
  turns with no evident cap, so a 50-round battle here has ~46k
  turns against plausibly ~100k on the old engine; the baseline's
  turn/shot counts were never instrumented, so a direct per-turn
  damage-rate comparison needs this slice's work.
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
