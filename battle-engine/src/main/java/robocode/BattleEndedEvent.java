package robocode;

/** Fired at the end of the battle. Critical event. */
public final class BattleEndedEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final boolean aborted;
    private final BattleResults results;

    public BattleEndedEvent(boolean aborted, BattleResults results) {
        this.aborted = aborted;
        this.results = results;
    }

    public boolean isAborted() {
        return aborted;
    }

    public BattleResults getResults() {
        return results;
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
