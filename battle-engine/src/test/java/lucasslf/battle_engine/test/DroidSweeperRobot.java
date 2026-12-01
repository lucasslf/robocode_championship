package lucasslf.battle_engine.test;

import robocode.Droid;
import robocode.Robot;

/**
 * A droid (no radar) that turns its body forever. The radar follows
 * the body by default, so its radar heading sweeps 10 degrees per
 * turn — but a droid must never generate a scan (old engine: its
 * scan routine returns early for droids).
 */
public class DroidSweeperRobot extends Robot implements Droid {

    @Override
    public void run() {
        while (true) {
            turnRight(360);
        }
    }
}
