package robocode;

/** Fired when the robot should paint itself. Headless engine: never fired. */
public final class PaintEvent extends Event {

    private static final long serialVersionUID = 1L;

    public PaintEvent() {
    }

    @Override
    int getDefaultPriority() {
        return 5;
    }
}
