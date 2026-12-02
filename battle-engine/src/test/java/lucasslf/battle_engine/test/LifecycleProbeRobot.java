package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.AdvancedRobot;
import robocode.RoundEndedEvent;

/**
 * Pins the fresh-instance-per-round lifecycle (real-bot-compat fix):
 * the old engine re-instantiates the robot every round (probe-proven
 * with LifecycleProbe on the old engine: a new identity and an
 * instance runCount of 1 every round, while a static counter runs
 * 1,2,3...). It also mimics the BeepBoop failure mode: per-round
 * state (here {@code enemyState}) starts non-null from the field
 * initializer, run() dereferences it every turn, and onRoundEnded
 * nulls it. On a reused instance that NPEs at round 2 turn 0 —
 * exactly BeepBoop's 49x NPE (round 2 turn 0, then every round) —
 * because its own onRoundEnded nulled the state and the first
 * doTurn ran before the first scan repopulated it. On the old
 * engine the fresh instance carries the non-null initial state, so
 * it never NPEs.
 */
public class LifecycleProbeRobot extends AdvancedRobot {

    /** One "identity:runCount:staticRunCount" entry per run() call. */
    public static final List<String> rounds = new ArrayList<>();

    public static int staticRunCount = 0;

    private int runCount = 0;
    /** Enemy state: non-null initial value, nulled at round end. */
    private Object enemyState = new Object();

    @Override
    public void run() {
        runCount++;
        staticRunCount++;
        rounds.add(System.identityHashCode(this) + ":" + runCount + ":" + staticRunCount);
        while (true) {
            // BeepBoop's first doTurn dereferences its enemy state.
            enemyState.toString();
            execute();
        }
    }

    @Override
    public void onRoundEnded(RoundEndedEvent event) {
        enemyState = null;
    }
}
