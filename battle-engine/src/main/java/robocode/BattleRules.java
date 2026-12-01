package robocode;

import java.io.Serializable;

/**
 * The rules of a battle, as seen by robots. The engine builds one
 * from {@link lucasslf.battle_engine.BattleConfig}.
 */
public final class BattleRules implements Serializable {

    private static final long serialVersionUID = 1L;

    private final int battlefieldWidth;
    private final int battlefieldHeight;
    private final int numRounds;
    private final double gunCoolingRate;
    private final long inactivityTime;
    private final boolean hideEnemyNames;
    private final int sentryBorderSize;

    /** Engine-side constructor (public here; Robocode's was hidden). */
    public BattleRules(int battlefieldWidth, int battlefieldHeight, int numRounds,
                       double gunCoolingRate, long inactivityTime,
                       boolean hideEnemyNames, int sentryBorderSize) {
        this.battlefieldWidth = battlefieldWidth;
        this.battlefieldHeight = battlefieldHeight;
        this.numRounds = numRounds;
        this.gunCoolingRate = gunCoolingRate;
        this.inactivityTime = inactivityTime;
        this.hideEnemyNames = hideEnemyNames;
        this.sentryBorderSize = sentryBorderSize;
    }

    public int getBattlefieldWidth() {
        return battlefieldWidth;
    }

    public int getBattlefieldHeight() {
        return battlefieldHeight;
    }

    public int getNumRounds() {
        return numRounds;
    }

    public double getGunCoolingRate() {
        return gunCoolingRate;
    }

    public long getInactivityTime() {
        return inactivityTime;
    }

    public boolean getHideEnemyNames() {
        return hideEnemyNames;
    }

    public int getSentryBorderSize() {
        return sentryBorderSize;
    }
}
