package robocode;

/**
 * Rate-control robot API: movement expressed as rates instead of
 * absolute distances. Slice 1 implements the rate setters as caps
 * applied by the engine (setVelocityRate limits the velocity the
 * engine will drive toward; the turn/gun/radar rates cap the turn
 * rates). The {@link #execute()} override applies the rates for one
 * turn.
 */
public class RateControlRobot extends TeamRobot {

    private double velocityRate;
    private double turnRate;
    private double gunRotationRate;
    private double radarRotationRate;

    public RateControlRobot() {
    }

    public void setVelocityRate(double velocityRate) {
        this.velocityRate = velocityRate;
    }

    public double getVelocityRate() {
        return velocityRate;
    }

    public void setTurnRate(double degreesPerTurn) {
        this.turnRate = degreesPerTurn;
    }

    public double getTurnRate() {
        return turnRate;
    }

    public void setTurnRateRadians(double radiansPerTurn) {
        this.turnRate = Math.toDegrees(radiansPerTurn);
    }

    public double getTurnRateRadians() {
        return Math.toRadians(turnRate);
    }

    public void setGunRotationRate(double degreesPerTurn) {
        this.gunRotationRate = degreesPerTurn;
    }

    public double getGunRotationRate() {
        return gunRotationRate;
    }

    public void setGunRotationRateRadians(double radiansPerTurn) {
        this.gunRotationRate = Math.toRadians(radiansPerTurn);
    }

    public double getGunRotationRateRadians() {
        return Math.toRadians(gunRotationRate);
    }

    public void setRadarRotationRate(double degreesPerTurn) {
        this.radarRotationRate = degreesPerTurn;
    }

    public double getRadarRotationRate() {
        return radarRotationRate;
    }

    public void setRadarRotationRateRadians(double radiansPerTurn) {
        this.radarRotationRate = Math.toRadians(radiansPerTurn);
    }

    public double getRadarRotationRateRadians() {
        return Math.toRadians(radarRotationRate);
    }

    @Override
    public void execute() {
        // Apply the rates as one-turn set commands, then execute.
        // A zero velocity rate brakes to a stop (probe-measured
        // pass 4: velocity 5 -> 3 -> 1 -> 0); it must cancel the
        // previous unbounded move, not leave it running.
        if (velocityRate != 0) {
            setAhead(velocityRate > 0 ? Double.MAX_VALUE : -Double.MAX_VALUE);
            setMaxVelocity(Math.abs(velocityRate));
        } else {
            setAhead(0);
        }
        if (turnRate != 0) {
            setTurnRight(turnRate);
        }
        if (gunRotationRate != 0) {
            setTurnGunRight(gunRotationRate);
        }
        if (radarRotationRate != 0) {
            setTurnRadarRight(radarRotationRate);
        }
        super.execute();
    }
}
