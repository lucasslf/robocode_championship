package robocode;

/**
 * Fired when the radar scans another robot. Angles in the
 * constructor are radians; the degree getters convert, exactly as
 * in Robocode 1.9.3.9.
 */
public class ScannedRobotEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final String name;
    private final double energy;
    private final double bearing; // radians, relative to own heading
    private final double distance;
    private final double heading; // radians, absolute
    private final double velocity;
    private final boolean isSentryRobot;

    public ScannedRobotEvent() {
        this(null, 0, 0, 0, 0, 0, false);
    }

    public ScannedRobotEvent(String name, double energy, double bearing,
                             double distance, double heading, double velocity) {
        this(name, energy, bearing, distance, heading, velocity, false);
    }

    public ScannedRobotEvent(String name, double energy, double bearing,
                             double distance, double heading, double velocity,
                             boolean isSentryRobot) {
        this.name = name;
        this.energy = energy;
        this.bearing = bearing;
        this.distance = distance;
        this.heading = heading;
        this.velocity = velocity;
        this.isSentryRobot = isSentryRobot;
    }

    public double getBearing() {
        return Math.toDegrees(bearing);
    }

    public double getBearingRadians() {
        return bearing;
    }

    public double getDistance() {
        return distance;
    }

    public double getEnergy() {
        return energy;
    }

    public double getHeading() {
        return Math.toDegrees(heading);
    }

    public double getHeadingRadians() {
        return heading;
    }

    public double getLife() {
        return energy;
    }

    public String getName() {
        return name;
    }

    public double getRobotBearing() {
        return getBearing();
    }

    public double getRobotBearingDegrees() {
        return getBearing();
    }

    public double getRobotBearingRadians() {
        return bearing;
    }

    public double getRobotDistance() {
        return distance;
    }

    public double getRobotHeading() {
        return getHeading();
    }

    public double getRobotHeadingDegrees() {
        return getHeading();
    }

    public double getRobotHeadingRadians() {
        return heading;
    }

    public double getRobotLife() {
        return energy;
    }

    public String getRobotName() {
        return name;
    }

    public double getRobotVelocity() {
        return velocity;
    }

    public double getVelocity() {
        return velocity;
    }

    public boolean isSentryRobot() {
        return isSentryRobot;
    }

    @Override
    public final int compareTo(Event event) {
        return super.compareTo(event);
    }

    @Override
    int getDefaultPriority() {
        return 10;
    }
}
