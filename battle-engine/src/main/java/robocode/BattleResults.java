package robocode;

import java.io.Serializable;

/**
 * A robot's final battle results, in Robocode's own shape. Score
 * components are doubles internally; the getters truncate to int,
 * exactly as Robocode 1.9.3.9 does.
 */
public class BattleResults implements Serializable, Comparable<BattleResults> {

    protected static final long serialVersionUID = 1L;

    protected String teamLeaderName;
    protected int rank;
    protected double score;
    protected double survival;
    protected double lastSurvivorBonus;
    protected double bulletDamage;
    protected double bulletDamageBonus;
    protected double ramDamage;
    protected double ramDamageBonus;
    protected int firsts;
    protected int seconds;
    protected int thirds;

    public BattleResults(String teamLeaderName, int rank, double score, double survival,
                         double lastSurvivorBonus, double bulletDamage, double bulletDamageBonus,
                         double ramDamage, double ramDamageBonus,
                         int firsts, int seconds, int thirds) {
        this.teamLeaderName = teamLeaderName;
        this.rank = rank;
        this.score = score;
        this.survival = survival;
        this.lastSurvivorBonus = lastSurvivorBonus;
        this.bulletDamage = bulletDamage;
        this.bulletDamageBonus = bulletDamageBonus;
        this.ramDamage = ramDamage;
        this.ramDamageBonus = ramDamageBonus;
        this.firsts = firsts;
        this.seconds = seconds;
        this.thirds = thirds;
    }

    public String getTeamLeaderName() {
        return teamLeaderName;
    }

    public int getRank() {
        return rank;
    }

    public int getScore() {
        return (int) score;
    }

    public int getSurvival() {
        return (int) survival;
    }

    public int getLastSurvivorBonus() {
        return (int) lastSurvivorBonus;
    }

    public int getBulletDamage() {
        return (int) bulletDamage;
    }

    public int getBulletDamageBonus() {
        return (int) bulletDamageBonus;
    }

    public int getRamDamage() {
        return (int) ramDamage;
    }

    public int getRamDamageBonus() {
        return (int) ramDamageBonus;
    }

    public int getFirsts() {
        return firsts;
    }

    public int getSeconds() {
        return seconds;
    }

    public int getThirds() {
        return thirds;
    }

    @Override
    public int compareTo(BattleResults results) {
        return Double.compare(results.score, score);
    }

    @Override
    public int hashCode() {
        return teamLeaderName.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof BattleResults other) {
            return teamLeaderName.equals(other.teamLeaderName);
        }
        return false;
    }
}
