package robocode;

/** Fired when another robot dies. */
public final class RobotDeathEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final String name;

    public RobotDeathEvent(String name) {
        this.name = name;
    }

    public String getName() {
        return name;
    }

    public String getRobotName() {
        return name;
    }

    @Override
    int getDefaultPriority() {
        return 70;
    }
}
