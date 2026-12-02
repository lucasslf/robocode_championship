package lucasslf.battle_engine;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Per-robot score state, following the scoring model read out of
 * Robocode 1.9.3.9's own {@code RobotStatistics} bytecode
 * (see README "Scoring" for the derivation):
 *
 * <ul>
 *   <li>Survival: +50 per round survived (alive at round end).</li>
 *   <li>Last-survivor bonus: +10 per round won, times (robots - 1).</li>
 *   <li>Bullet damage: +1 per point of bullet damage dealt.</li>
 *   <li>Bullet kill bonus: when a robot dies by bullet, its killer
 *       gets 20% of the damage it dealt to that victim <em>this
 *       round</em> (tracked in {@code damageToVictimThisRound}).</li>
 *   <li>Ram damage: +1.2 per ram hit; the victim takes 0.6 damage,
 *       also recorded in the per-round damage map.</li>
 *   <li>Ram kill bonus: when a robot dies by ramming, its killer
 *       gets 30% of the damage it dealt to that victim this round.</li>
 * </ul>
 *
 * Totals are doubles; {@link #toBattleResult} truncates to ints, as
 * Robocode's {@code BattleResults} does. Slice 1 implements this
 * model as-is; slice 5 verifies it against the reference battles
 * (the model was derived from the real bytecode, but the per-round
 * damage-map reset and the kill-bonus attribution are the parts most
 * worth re-checking there).
 */
final class ScoreKeeper {

    private double survival;
    private double lastSurvivorBonus;
    private double bulletDamage;
    private double bulletKillBonus;
    private double ramDamage;
    private double ramKillBonus;
    private int firsts;
    private int seconds;
    private int thirds;

    /** Damage dealt to each victim this round (bullet + ram). Reset per round. */
    private final Map<String, Double> damageToVictimThisRound = new HashMap<>();

    void resetRound() {
        damageToVictimThisRound.clear();
    }

    /** +50, called once per round for each robot alive at round end. */
    void scoreSurvival() {
        survival += 50;
    }

    /** +10 * (robots - 1), called for the round winner. */
    void scoreLastSurvivor(int robotsInBattle) {
        lastSurvivorBonus += 10 * (robotsInBattle - 1);
    }

    /** +damage, and record it against the victim for kill bonuses. */
    void scoreBulletDamage(String victim, double damage) {
        bulletDamage += damage;
        damageToVictimThisRound.merge(victim, damage, Double::sum);
    }

    /** 20% of the damage dealt to the victim this round. */
    double scoreBulletKill(String victim) {
        double bonus = 0.2 * damageToVictimThisRound.getOrDefault(victim, 0.0);
        bulletKillBonus += bonus;
        return bonus;
    }

    /**
     * +1.2 score for a full ram; the victim takes 0.6 damage
     * (recorded in the map). On a killing ram against a victim
     * with less than 0.6 energy left, only the energy actually
     * removed counts — the same overkill cap as bullet damage
     * (probe-proven for bullets 2026-12-02).
     */
    void scoreRamDamage(String victim, double victimEnergyBefore) {
        double dealt = Math.min(0.6, Math.max(0, victimEnergyBefore));
        ramDamage += 2 * dealt;
        damageToVictimThisRound.merge(victim, dealt, Double::sum);
    }

    /** 30% of the damage dealt to the victim this round. */
    double scoreRamKill(String victim) {
        double bonus = 0.3 * damageToVictimThisRound.getOrDefault(victim, 0.0);
        ramKillBonus += bonus;
        return bonus;
    }

    void scoreFirst() {
        firsts++;
    }

    void scoreSecond() {
        seconds++;
    }

    void scoreThird() {
        thirds++;
    }

    double totalScore() {
        return survival + lastSurvivorBonus + bulletDamage
                + bulletKillBonus + ramDamage + ramKillBonus;
    }

    double survival() {
        return survival;
    }

    double lastSurvivorBonus() {
        return lastSurvivorBonus;
    }

    double bulletDamage() {
        return bulletDamage;
    }

    double bulletKillBonus() {
        return bulletKillBonus;
    }

    double ramDamage() {
        return ramDamage;
    }

    double ramKillBonus() {
        return ramKillBonus;
    }

    int firsts() {
        return firsts;
    }

    int seconds() {
        return seconds;
    }

    int thirds() {
        return thirds;
    }

    BattleResult toBattleResult(UUID battleId, String robotName) {
        return new BattleResult(battleId, robotName,
                (int) totalScore(),
                (int) survival,
                (int) lastSurvivorBonus,
                (int) bulletDamage,
                (int) ramDamage,
                (int) ramKillBonus,
                firsts, seconds);
    }

    /** robocode.BattleResults for the onBattleEnded event. */
    robocode.BattleResults toBattleResults(String robotName, int rank) {
        return new robocode.BattleResults(robotName, rank,
                totalScore(), survival, lastSurvivorBonus,
                bulletDamage, bulletKillBonus, ramDamage, ramKillBonus,
                firsts, seconds, thirds);
    }
}
