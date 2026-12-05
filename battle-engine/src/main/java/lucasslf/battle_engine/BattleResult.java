package lucasslf.battle_engine;

import java.util.UUID;

/**
 * One robot's final battle result, in exactly the shape the old
 * robocode-battle-runner printed; battle-service maps it onto the
 * BattleFinished payload unchanged:
 *
 * <pre>
 * {"BattleResult":{"battleId":"...","robotName":"...","score":...,"survival":...,
 *   "survivalBonus":...,"bulletDamage":...,"ramDamageTimes2":...,
 *   "ramBonus":...,"firsts":...,"seconds":...}}
 * </pre>
 *
 * All score components are ints, truncated from the double totals
 * exactly as Robocode's {@code BattleResults} does. Note the field
 * names are the historical ones: {@code survivalBonus} is the
 * last-survivor bonus, {@code ramDamageTimes2} is the ramming damage
 * score (2 points per point of ram damage dealt), and {@code ramBonus}
 * is the ramming kill bonus. The bullet kill bonus (20% of the bullet
 * damage dealt to a robot in the round it died) is folded into
 * {@code score} but has no field of its own — same as the old runner.
 */
public final class BattleResult {

    private final UUID battleId;
    private final String robotName;
    private final int score;
    private final int survival;
    private final int survivalBonus;
    private final int bulletDamage;
    private final int ramDamageTimes2;
    private final int ramBonus;
    private final int firsts;
    private final int seconds;

    public BattleResult(UUID battleId, String robotName, int score, int survival,
                        int survivalBonus, int bulletDamage, int ramDamageTimes2,
                        int ramBonus, int firsts, int seconds) {
        this.battleId = battleId;
        this.robotName = robotName;
        this.score = score;
        this.survival = survival;
        this.survivalBonus = survivalBonus;
        this.bulletDamage = bulletDamage;
        this.ramDamageTimes2 = ramDamageTimes2;
        this.ramBonus = ramBonus;
        this.firsts = firsts;
        this.seconds = seconds;
    }

    public UUID battleId() {
        return battleId;
    }

    public String robotName() {
        return robotName;
    }

    public int score() {
        return score;
    }

    public int survival() {
        return survival;
    }

    public int survivalBonus() {
        return survivalBonus;
    }

    public int bulletDamage() {
        return bulletDamage;
    }

    public int ramDamageTimes2() {
        return ramDamageTimes2;
    }

    public int ramBonus() {
        return ramBonus;
    }

    public int firsts() {
        return firsts;
    }

    public int seconds() {
        return seconds;
    }

    /** JSON object for the recording's battle_ended event (numbers, not strings). */
    String toJsonObject() {
        return "{\"battleId\":" + Json.string(battleId.toString())
                + ",\"robotName\":" + Json.string(robotName)
                + ",\"score\":" + score
                + ",\"survival\":" + survival
                + ",\"survivalBonus\":" + survivalBonus
                + ",\"bulletDamage\":" + bulletDamage
                + ",\"ramDamageTimes2\":" + ramDamageTimes2
                + ",\"ramBonus\":" + ramBonus
                + ",\"firsts\":" + firsts
                + ",\"seconds\":" + seconds + "}";
    }

    /**
     * The stdout line battle-service parses. Strings go through
     * {@link Json#string} (adversarial review 2026-12-04: the old
     * concatenation interpolated robotName unescaped, so a quote
     * or backslash in a name produced invalid JSON); numbers are
     * numbers, not strings (the supervisor's parser accepts both).
     */
    @Override
    public String toString() {
        return "{\"BattleResult\":{"
                + "\"battleId\":" + Json.string(battleId.toString())
                + ",\"robotName\":" + Json.string(robotName)
                + ",\"score\":" + score
                + ",\"survival\":" + survival
                + ",\"survivalBonus\":" + survivalBonus
                + ",\"bulletDamage\":" + bulletDamage
                + ",\"ramDamageTimes2\":" + ramDamageTimes2
                + ",\"ramBonus\":" + ramBonus
                + ",\"firsts\":" + firsts
                + ",\"seconds\":" + seconds
                + "}}";
    }
}
