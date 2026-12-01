package robocode;

/** Fired when this robot dies. Critical event. */
public final class DeathEvent extends Event {

    private static final long serialVersionUID = 1L;

    public DeathEvent() {
    }

    @Override
    public final int getPriority() {
        return -1;
    }

    @Override
    int getDefaultPriority() {
        return -1;
    }

    @Override
    boolean isCriticalEvent() {
        return true;
    }
}
