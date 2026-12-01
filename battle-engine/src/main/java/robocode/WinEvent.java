package robocode;

/** Fired when this robot wins the round. Critical event. */
public final class WinEvent extends Event {

    private static final long serialVersionUID = 1L;

    public WinEvent() {
    }

    @Override
    public final int getPriority() {
        return 100;
    }

    @Override
    int getDefaultPriority() {
        return 100;
    }

    @Override
    boolean isCriticalEvent() {
        return true;
    }
}
