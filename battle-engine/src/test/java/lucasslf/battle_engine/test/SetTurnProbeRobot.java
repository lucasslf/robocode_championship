package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.AdvancedRobot;

/**
 * Pins the set-turn REPLACE semantics (real-bot-compat fix): a second
 * setTurn* call replaces the pending remainder instead of adding to
 * it. Mirrors the old-engine probe (SetTurnProbe): set 90 on gun,
 * radar and body, execute one turn, then set 10 on all three,
 * execute one turn, then setAhead(30) and setAhead(20) on the next
 * two turns, recording the remainders each turn. The old engine
 * leaves [70, 45, 80, 0] after the first turn and [0, 0, 0, 0]
 * after the second, then dist 29 and 18; the pre-fix engine left
 * [60, 10, 80, 0] after the second (the gun kept spinning). The
 * turns run at velocity 0 on purpose, so the body rate is the full
 * 10 degrees/turn and no velocity confound enters.
 */
public class SetTurnProbeRobot extends AdvancedRobot {

    private final List<double[]> snapshots = new ArrayList<>();

    @Override
    public void run() {
        setTurnGunRight(90);
        setTurnRadarRight(90);
        setTurnRight(90);
        execute();
        snapshots.add(new double[]{
                getGunTurnRemaining(), getRadarTurnRemaining(),
                getTurnRemaining(), getDistanceRemaining()});
        setTurnGunRight(10);
        setTurnRadarRight(10);
        setTurnRight(10);
        execute();
        snapshots.add(new double[]{
                getGunTurnRemaining(), getRadarTurnRemaining(),
                getTurnRemaining(), getDistanceRemaining()});
        setAhead(30);
        execute();
        snapshots.add(new double[]{
                getGunTurnRemaining(), getRadarTurnRemaining(),
                getTurnRemaining(), getDistanceRemaining()});
        setAhead(20);
        execute();
        snapshots.add(new double[]{
                getGunTurnRemaining(), getRadarTurnRemaining(),
                getTurnRemaining(), getDistanceRemaining()});
        while (true) {
            execute();
        }
    }

    /** One [gun, radar, body, distance] remainder snapshot per turn, in degrees/px. */
    public List<double[]> snapshots() {
        return List.copyOf(snapshots);
    }
}
