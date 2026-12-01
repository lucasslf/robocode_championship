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
    private final int sentryBorderSize;
    private final boolean hideEnemyNames;
    private final int maxTurnWaitMillis;
    private final double initialEnergy;
    private final double robotSize;
    private final double initialGunHeat;
    private final double bulletHitBulletDistance;

    private BattleConfig(Builder b) {
        this.battlefieldWidth = b.battlefieldWidth;
        this.battlefieldHeight = b.battlefieldHeight;
        this.rounds = b.rounds;
        this.seed = b.seed;
        this.maxTurnsPerRound = b.maxTurnsPerRound;
        this.gunCoolingRate = b.gunCoolingRate;
        this.inactivityTime = b.inactivityTime;
        this.sentryBorderSize = b.sentryBorderSize;
        this.hideEnemyNames = b.hideEnemyNames;
        this.maxTurnWaitMillis = b.maxTurnWaitMillis;
        this.initialEnergy = b.initialEnergy;
        this.robotSize = b.robotSize;
        this.initialGunHeat = b.initialGunHeat;
        this.bulletHitBulletDistance = b.bulletHitBulletDistance;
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
     * robot is still alive. Without a cap, two robots that never kill
     * each other would fight forever; classic Robocode ends such rounds
     * with its inactivity rule instead. The cap is a rule parameter,
     * not a constant, and the inactivity rule itself is a slice 2/5
     * fidelity item (see README).
     */
    public int maxTurnsPerRound() {
        return maxTurnsPerRound;
    }

    public double gunCoolingRate() {
        return gunCoolingRate;
    }

    /**
     * Recorded for compatibility with {@link robocode.BattleRules};
     * not enforced by the engine in slice 1 (see {@link #maxTurnsPerRound()}).
     */
    public long inactivityTime() {
        return inactivityTime;
    }

    public int sentryBorderSize() {
        return sentryBorderSize;
    }

    public boolean hideEnemyNames() {
        return hideEnemyNames;
    }

    /**
     * Per-turn time limit: how long the engine waits for every robot
     * to park (finish its turn's work) before advancing the turn
     * anyway. A robot that misses the deadline gets a skipped turn.
     * This is the slice 1 sandboxing limit; full isolation is a later
     * slice.
     */
    public int maxTurnWaitMillis() {
        return maxTurnWaitMillis;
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
     * Bullet-bullet collision distance: two live bullets whose
     * end-of-turn positions are this far apart or closer destroy each
     * other. Measured on the old engine (slice 4) only as a range —
     * the probe constrains it to [9.38, 43.38) — so the default 10.0
     * is an approximation, documented as such; see README.
     */
    public double bulletHitBulletDistance() {
        return bulletHitBulletDistance;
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
                + ",\"sentryBorderSize\":" + sentryBorderSize
                + ",\"hideEnemyNames\":" + hideEnemyNames
                + ",\"initialEnergy\":" + Json.number(initialEnergy)
                + ",\"robotSize\":" + Json.number(robotSize)
                + ",\"initialGunHeat\":" + Json.number(initialGunHeat)
                + ",\"bulletHitBulletDistance\":" + Json.number(bulletHitBulletDistance) + "}";
    }

    public static final class Builder {
        private int battlefieldWidth = 800;
        private int battlefieldHeight = 600;
        private int rounds = 50;
        private long seed = new Random().nextLong();
        private int maxTurnsPerRound = 1000;
        private double gunCoolingRate = 0.1;
        private long inactivityTime = 450;
        private int sentryBorderSize = 100;
        private boolean hideEnemyNames = false;
        private int maxTurnWaitMillis = 1000;
        private double initialEnergy = 100.0;
        private double robotSize = 36.0;
        private double initialGunHeat = 3.0;
        private double bulletHitBulletDistance = 10.0;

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

        public Builder bulletHitBulletDistance(double d) {
            this.bulletHitBulletDistance = d;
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
            if (initialEnergy <= 0) {
                throw new IllegalArgumentException("initialEnergy must be > 0");
            }
            return new BattleConfig(this);
        }
    }
}
