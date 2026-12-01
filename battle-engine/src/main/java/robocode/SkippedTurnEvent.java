package robocode;

/** Fired when this robot misses its per-turn time limit. Critical event. */
public final class SkippedTurnEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final long skippedTurn;

    public SkippedTurnEvent(long skippedTurn) {
        this.skippedTurn = skippedTurn;
    }

    public long getSkippedTurn() {
        return skippedTurn;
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
