package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.Robot;

/**
 * Records the round number it sees at the start of each round, then
 * goes idle. Used to pin getRoundNum() as 0-based (the old engine's
 * first round is 0, measured slice 6): over N rounds the recorded
 * list must be [0, 1, ..., N-1].
 */
public class RoundNumRobot extends Robot {

    private final List<Integer> roundsSeen = new ArrayList<>();

    @Override
    public void run() {
        roundsSeen.add(getRoundNum());
        // Idle for the rest of the round.
    }

    /** Round numbers recorded at the start of each round, in order. */
    public List<Integer> roundsSeen() {
        return roundsSeen;
    }
}
