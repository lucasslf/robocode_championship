package robocode;

/** Fired when this robot hits a wall. Bearing is radians in the constructor. */
public final class HitWallEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final double bearing; // radians, relative to own heading

    public HitWallEvent(double bearing) {
        this.bearing = bearing;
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

    @Override
    int getDefaultPriority() {
        return 30;
    }
}
