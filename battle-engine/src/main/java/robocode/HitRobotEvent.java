package robocode;

/**
 * Fired when this robot hits (collides with) another robot.
 * Bearing is radians in the constructor.
 */
public final class HitRobotEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final String name;
    private final double bearing; // radians, relative to own heading
    private final double energy;
    private final boolean atFault;

    public HitRobotEvent(String name, double bearing, double energy, boolean atFault) {
        this.name = name;
        this.bearing = bearing;
        this.energy = energy;
        this.atFault = atFault;
    }

    public double getBearing() {
        return Math.toDegrees(bearing);
    }

    public double getBearingDegrees() {
        return getBearing();
    }

    public double getBearingRadians() {
        return bearing;
    }

    public double getEnergy() {
        return energy;
    }

    public String getName() {
        return name;
    }

    public String getRobotName() {
        return name;
    }

    public boolean isMyFault() {
        return atFault;
    }

    @Override
    public final int compareTo(Event event) {
        return super.compareTo(event);
    }

    @Override
    int getDefaultPriority() {
        return 40;
    }
}
