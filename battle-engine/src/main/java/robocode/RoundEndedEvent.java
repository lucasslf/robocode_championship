package robocode;

/** Fired at the end of each round. Critical event. */
public final class RoundEndedEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final int round;
    private final int turns;
    private final int totalTurns;

    public RoundEndedEvent(int round, int turns, int totalTurns) {
        this.round = round;
        this.turns = turns;
        this.totalTurns = totalTurns;
    }

    public int getRound() {
        return round;
    }

    public int getTurns() {
        return turns;
    }

    public int getTotalTurns() {
        return totalTurns;
    }

    @Override
    public final int getPriority() {
        return 110;
    }

    @Override
    int getDefaultPriority() {
        return 110;
    }

    @Override
    boolean isCriticalEvent() {
        return true;
    }
}
