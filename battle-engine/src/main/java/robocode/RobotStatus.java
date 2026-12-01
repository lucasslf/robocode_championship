package robocode;

import java.io.Serializable;

/**
 * A snapshot of a robot's state at a turn boundary, delivered with
 * every {@link StatusEvent}. Degree getters convert from the
 * radians stored here.
 */
public final class RobotStatus implements Serializable {

    private static final long serialVersionUID = 1L;

    private final double energy;
    private final double x;
    private final double y;
    private final double headingRadians;
    private final double gunHeadingRadians;
    private final double radarHeadingRadians;
    private final double velocity;
    private final double turnRemainingRadians;
    private final double radarTurnRemainingRadians;
    private final double gunTurnRemainingRadians;
    private final double distanceRemaining;
    private final double gunHeat;
    private final int others;
    private final int numSentries;
    private final int numRounds;
    private final int roundNum;
    private final long time;

    /** Engine-side constructor (public here; Robocode's was hidden). */
    public RobotStatus(double energy, double x, double y,
                       double headingRadians, double gunHeadingRadians, double radarHeadingRadians,
                       double velocity, double turnRemainingRadians,
                       double radarTurnRemainingRadians, double gunTurnRemainingRadians,
                       double distanceRemaining, double gunHeat,
                       int others, int numSentries, int numRounds, int roundNum, long time) {
        this.energy = energy;
        this.x = x;
        this.y = y;
        this.headingRadians = headingRadians;
        this.gunHeadingRadians = gunHeadingRadians;
        this.radarHeadingRadians = radarHeadingRadians;
        this.velocity = velocity;
        this.turnRemainingRadians = turnRemainingRadians;
        this.radarTurnRemainingRadians = radarTurnRemainingRadians;
        this.gunTurnRemainingRadians = gunTurnRemainingRadians;
        this.distanceRemaining = distanceRemaining;
        this.gunHeat = gunHeat;
        this.others = others;
        this.numSentries = numSentries;
        this.numRounds = numRounds;
        this.roundNum = roundNum;
        this.time = time;
    }

    public double getEnergy() {
        return energy;
    }

    public double getX() {
        return x;
    }

    public double getY() {
        return y;
    }

    public double getHeadingRadians() {
        return headingRadians;
    }

    public double getHeading() {
        return Math.toDegrees(headingRadians);
    }

    public double getGunHeadingRadians() {
        return gunHeadingRadians;
    }

    public double getGunHeading() {
        return Math.toDegrees(gunHeadingRadians);
    }

    public double getRadarHeadingRadians() {
        return radarHeadingRadians;
    }

    public double getRadarHeading() {
        return Math.toDegrees(radarHeadingRadians);
    }

    public double getVelocity() {
        return velocity;
    }

    public double getTurnRemainingRadians() {
        return turnRemainingRadians;
    }

    public double getTurnRemaining() {
        return Math.toDegrees(turnRemainingRadians);
    }

    public double getRadarTurnRemainingRadians() {
        return radarTurnRemainingRadians;
    }

    public double getRadarTurnRemaining() {
        return Math.toDegrees(radarTurnRemainingRadians);
    }

    public double getGunTurnRemainingRadians() {
        return gunTurnRemainingRadians;
    }

    public double getGunTurnRemaining() {
        return Math.toDegrees(gunTurnRemainingRadians);
    }

    public double getDistanceRemaining() {
        return distanceRemaining;
    }

    public double getGunHeat() {
        return gunHeat;
    }

    public int getOthers() {
        return others;
    }

    public int getNumSentries() {
        return numSentries;
    }

    public int getNumRounds() {
        return numRounds;
    }

    public int getRoundNum() {
        return roundNum;
    }

    public long getTime() {
        return time;
    }
}
