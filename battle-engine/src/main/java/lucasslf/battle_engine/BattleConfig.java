package lucasslf.battle_engine;

import java.util.Random;

/**
 * First-class battle configuration. Every value the engine uses comes
 * from here — no engine code reads a hardcoded constant instead of the
 * config. Defaults reproduce today's game (800x600, 50 rounds,
 * 2 robots), but any battle may override them.
 *
 * <p>Rule/scoring parameters live here too, so rule variants remain
 * possible without touching engine code. Slice 1 implements the
 * standard Robocode values as defaults; slices 2 and 5 verify and
 * tune the physics and scoring against the reference battles.
 */
public final class BattleConfig {

    private final int battlefieldWidth;
    private final int battlefieldHeight;
    private final int rounds;
    private final long seed;
    private final int maxTurnsPerRound;
    private final double gunCoolingRate;
    private final long inactivityTime;
    private final int maxConsecutiveDraws;
    private final int sentryBorderSize;
    private final boolean hideEnemyNames;
    private final int maxTurnWaitMillis;
    private final int maxTurnWallMillis;
    private final double initialEnergy;
    private final double robotSize;
    private final double initialGunHeat;
    private final double bulletWallMargin;
    private final int bulletExplosionTurns;

    private BattleConfig(Builder b) {
        this.battlefieldWidth = b.battlefieldWidth;
        this.battlefieldHeight = b.battlefieldHeight;
        this.rounds = b.rounds;
        this.seed = b.seed;
        this.maxTurnsPerRound = b.maxTurnsPerRound;
        this.gunCoolingRate = b.gunCoolingRate;
        this.inactivityTime = b.inactivityTime;
        this.maxConsecutiveDraws = b.maxConsecutiveDraws;
        this.sentryBorderSize = b.sentryBorderSize;
        this.hideEnemyNames = b.hideEnemyNames;
        this.maxTurnWaitMillis = b.maxTurnWaitMillis;
        this.maxTurnWallMillis = b.maxTurnWallMillis;
        this.initialEnergy = b.initialEnergy;
        this.robotSize = b.robotSize;
        this.initialGunHeat = b.initialGunHeat;
        this.bulletWallMargin = b.bulletWallMargin;
        this.bulletExplosionTurns = b.bulletExplosionTurns;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Defaults: today's game. */
    public static BattleConfig defaults() {
        return builder().build();
    }

    public int battlefieldWidth() {
        return battlefieldWidth;
    }

    public int battlefieldHeight() {
        return battlefieldHeight;
    }

    public int rounds() {
        return rounds;
    }

    public long seed() {
        return seed;
    }

    /**
     * Hard cap on turns in a round. A round also ends when at most one
     * robot is still alive, or when the match is killed for
     * inconclusive draws (see below). Inactivity never kills the
     * match (spec section 13): the drain ends the round instead.
     * The default is no cap ({@code Integer.MAX_VALUE}): classic
     * Robocode has no round turn cap either — it ends stalemates
     * with its inactivity rule instead, which this engine implements
     * (slice 5). Set an explicit cap here as an opt-in safety valve
     * when a never-ending round between two active robots is not
     * wanted.
     */
    public int maxTurnsPerRound() {
        return maxTurnsPerRound;
    }

    public double gunCoolingRate() {
        return gunCoolingRate;
    }

    /**
     * Inactivity threshold, in turns. Once the shared inactivity
     * counter exceeds this many turns — i.e. no firing cost, bullet
     * damage, ram damage or death anywhere in the battle has taken
     * the cumulative energy loss to 10 for more than this long —
     * every living robot starts draining 0.1 energy per turn,
     * exactly as measured on the old engine (slice 5 probes: drain
     * starts on turn {@code inactivityTime + 1} for a battle that
     * never loses energy). Movement does NOT reset the counter.
     * Recorded for compatibility with
     * {@link robocode.BattleRules} and enforced by the engine.
     */
    public long inactivityTime() {
        return inactivityTime;
    }

    /**
     * How many consecutive drawn rounds end the battle as
     * inconclusive (the match-kill backstop for battles that cannot
     * produce a winner). Default 10: a 3-draw streak is a normal
     * fluctuation in a 50-round battle, but 10 straight draws is a
     * stuck pairing. 0 disables the inconclusive kill. Only fires
     * when rounds remain — a draw on the final round just ends the
     * battle normally. This is the only match kill: inactivity
     * never kills the match (spec section 13), the drain ends the
     * round instead.
     */
    public int maxConsecutiveDraws() {
        return maxConsecutiveDraws;
    }

    public int sentryBorderSize() {
        return sentryBorderSize;
    }

    public boolean hideEnemyNames() {
        return hideEnemyNames;
    }

    /**
     * Per-robot CPU budget per turn, in milliseconds of robot-thread
     * CPU time (pass 3, probe-proven 2026-12-02: the old engine's
     * slice is about 5.4 ms on this machine, ten times larger on the
     * first turn; a robot that overruns it gets skipped turns while
     * its thread keeps working). The name is kept from the earlier
     * shared wall-clock deadline for compatibility: pinning it to
     * 1000 still means an effectively unlimited budget. A robot
     * that parks within its budget is never skipped because an
     * opponent is heavy — the budget is accounted per host from
     * thread CPU time, not from a shared deadline.
     */
    public int maxTurnWaitMillis() {
        return maxTurnWaitMillis;
    }

    /**
     * Wall-clock safety bound per turn phase, in milliseconds: a
     * robot that neither parks nor consumes CPU (sleeping, blocked
     * on its own locks or I/O, or starved by the scheduler) is
     * skipped once this bound passes, so a hung robot cannot stall
     * a battle forever. Sleeping counts against the old engine's
     * slice too (probe: sleep(30) skips about 5 turns), so a
     * sleeping/blocked robot is skipped at the CPU-budget pace;
     * this bound only caps how long a runnable-but-starved robot
     * can hold the turn.
     */
    public int maxTurnWallMillis() {
        return maxTurnWallMillis;
    }

    public double initialEnergy() {
        return initialEnergy;
    }

    /** Robots are 36x36 in Robocode; kept configurable as a rule parameter. */
    public double robotSize() {
        return robotSize;
    }

    /**
     * Gun heat at the start of each round. Robocode starts every round
     * with the gun hot (3.0), so a robot cannot fire for the first ~30
     * turns; measured on the old engine with probes (slice 4). The heat
     * then cools at {@link #gunCoolingRate()} per turn.
     */
    public double initialGunHeat() {
        return initialGunHeat;
    }

    /**
     * Slice 7: how close to an arena edge a bullet must get to count
     * as a wall hit. The old engine destroys a bullet whose new
     * position is within this distance of any edge (measured on the
     * old engine's snapshot data: every wall-resolved bullet is at
     * most this far inside at its resolution turn, none deeper).
     * Default 3.0.
     */
    public double bulletWallMargin() {
        return bulletWallMargin;
    }

    /**
     * Slice 7: how many turns a destroyed bullet stays in its
     * explosion state before being removed. While exploding it does
     * not move and cannot collide with anything. Default 17.
     */
    public int bulletExplosionTurns() {
        return bulletExplosionTurns;
    }

    /** Copy with a different round count (per-battle rounds, app
     * slice 6: access divisions run fewer rounds than main). */
    public BattleConfig withRounds(int newRounds) {
        Builder b = new Builder();
        b.battlefieldWidth = battlefieldWidth;
        b.battlefieldHeight = battlefieldHeight;
        b.rounds = newRounds;
        b.seed = seed;
        b.maxTurnsPerRound = maxTurnsPerRound;
        b.gunCoolingRate = gunCoolingRate;
        b.inactivityTime = inactivityTime;
        b.maxConsecutiveDraws = maxConsecutiveDraws;
        b.sentryBorderSize = sentryBorderSize;
        b.hideEnemyNames = hideEnemyNames;
        b.maxTurnWaitMillis = maxTurnWaitMillis;
        b.maxTurnWallMillis = maxTurnWallMillis;
        b.initialEnergy = initialEnergy;
        b.robotSize = robotSize;
        b.initialGunHeat = initialGunHeat;
        b.bulletWallMargin = bulletWallMargin;
        b.bulletExplosionTurns = bulletExplosionTurns;
        return b.build();
    }

    /** A fresh RNG seeded from this config. Same seed = same battle. */
    public Random newRandom() {
        return new Random(seed);
    }

    /** JSON fragment for the recording's battle_started event. */
    String toJson() {
        return "{\"battlefieldWidth\":" + battlefieldWidth
                + ",\"battlefieldHeight\":" + battlefieldHeight
                + ",\"rounds\":" + rounds
                + ",\"seed\":" + seed
                + ",\"maxTurnsPerRound\":" + maxTurnsPerRound
                + ",\"gunCoolingRate\":" + Json.number(gunCoolingRate)
                + ",\"inactivityTime\":" + inactivityTime
                + ",\"maxConsecutiveDraws\":" + maxConsecutiveDraws
                + ",\"sentryBorderSize\":" + sentryBorderSize
                + ",\"hideEnemyNames\":" + hideEnemyNames
                + ",\"initialEnergy\":" + Json.number(initialEnergy)
                + ",\"robotSize\":" + Json.number(robotSize)
                + ",\"initialGunHeat\":" + Json.number(initialGunHeat)
                + ",\"bulletWallMargin\":" + Json.number(bulletWallMargin)
                + ",\"bulletExplosionTurns\":" + bulletExplosionTurns + "}";
    }

    public static final class Builder {
        private int battlefieldWidth = 800;
        private int battlefieldHeight = 600;
        private int rounds = 50;
        private long seed = new Random().nextLong();
        private int maxTurnsPerRound = Integer.MAX_VALUE;
        private double gunCoolingRate = 0.1;
        private long inactivityTime = 450;
        private int maxConsecutiveDraws = 10;
        private int sentryBorderSize = 100;
        private boolean hideEnemyNames = false;
        // Old engine per-turn CPU slice measured ~5.4 ms on this
        // machine (CpuProbe, 2026-12-02); 1000 ms granted heavy
        // bots ~185x the compute and distorted the mirror ladder
        // (Anastasia). Per-robot CPU budget (pass 3); the first
        // turn gets ten times this, as on the old engine.
        private int maxTurnWaitMillis = 6;
        private int maxTurnWallMillis = 100;
        private double initialEnergy = 100.0;
        private double robotSize = 36.0;
        private double initialGunHeat = 3.0;
        private double bulletWallMargin = 3.0;
        private int bulletExplosionTurns = 17;

        public Builder battlefieldWidth(int w) {
            this.battlefieldWidth = w;
            return this;
        }

        public Builder battlefieldHeight(int h) {
            this.battlefieldHeight = h;
            return this;
        }

        public Builder rounds(int r) {
            this.rounds = r;
            return this;
        }

        public Builder seed(long s) {
            this.seed = s;
            return this;
        }

        public Builder maxTurnsPerRound(int m) {
            this.maxTurnsPerRound = m;
            return this;
        }

        public Builder gunCoolingRate(double g) {
            this.gunCoolingRate = g;
            return this;
        }

        public Builder inactivityTime(long t) {
            this.inactivityTime = t;
            return this;
        }

        public Builder maxConsecutiveDraws(int n) {
            this.maxConsecutiveDraws = n;
            return this;
        }

        public Builder sentryBorderSize(int s) {
            this.sentryBorderSize = s;
            return this;
        }

        public Builder hideEnemyNames(boolean h) {
            this.hideEnemyNames = h;
            return this;
        }

        public Builder maxTurnWaitMillis(int m) {
            this.maxTurnWaitMillis = m;
            return this;
        }

        public Builder maxTurnWallMillis(int m) {
            this.maxTurnWallMillis = m;
            return this;
        }

        public Builder initialEnergy(double e) {
            this.initialEnergy = e;
            return this;
        }

        public Builder robotSize(double s) {
            this.robotSize = s;
            return this;
        }

        public Builder initialGunHeat(double h) {
            this.initialGunHeat = h;
            return this;
        }

        public Builder bulletWallMargin(double m) {
            this.bulletWallMargin = m;
            return this;
        }

        public Builder bulletExplosionTurns(int t) {
            this.bulletExplosionTurns = t;
            return this;
        }

        public BattleConfig build() {
            if (battlefieldWidth < 100 || battlefieldHeight < 100) {
                throw new IllegalArgumentException("battlefield too small");
            }
            if (rounds < 1) {
                throw new IllegalArgumentException("rounds must be >= 1");
            }
            if (maxTurnsPerRound < 1) {
                throw new IllegalArgumentException("maxTurnsPerRound must be >= 1");
            }
            if (gunCoolingRate <= 0) {
                throw new IllegalArgumentException("gunCoolingRate must be > 0");
            }
            if (maxConsecutiveDraws < 0) {
                throw new IllegalArgumentException("maxConsecutiveDraws must be >= 0");
            }
            if (maxTurnWaitMillis < 1) {
                throw new IllegalArgumentException("maxTurnWaitMillis must be >= 1");
            }
            if (maxTurnWallMillis < 1) {
                throw new IllegalArgumentException("maxTurnWallMillis must be >= 1");
            }
            if (initialEnergy <= 0) {
                throw new IllegalArgumentException("initialEnergy must be > 0");
            }
            return new BattleConfig(this);
        }
    }
}
