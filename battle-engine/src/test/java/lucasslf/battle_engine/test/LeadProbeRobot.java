package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;
import robocode.util.Utils;

/**
 * Pins the setFire lead behavior (real-bot-compat fix): aims with a
 * FIXED +30 degree lead off the direct bearing and fires with
 * setFire from onScannedRobot — the way WaveSerpent, Maui and
 * Dodger fire. The old engine honors the lead: the bullet is
 * created after the turn's movement, so the gun has turned one
 * turn toward the lead when the bullet is created, and the bullet
 * flies off-target (probe-proven by LeadProbe: 0 bullet damage
 * over 50 rounds against a stationary target on the old engine).
 * An earlier version of this engine forced handler fires onto the
 * scan-time direct bearing, so the lead was discarded and every
 * bullet flew direct (500 bullet damage, offset +0.0 degrees) —
 * lead-aiming bots hit ~1-3% instead of 6-13%.
 */
public class LeadProbeRobot extends AdvancedRobot {

    @Override
    public void run() {
        setTurnRadarRight(Double.POSITIVE_INFINITY);
        while (true) {
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        double direct = Utils.normalRelativeAngleDegrees(
                getHeading() + e.getBearing() - getGunHeading());
        setTurnGunRight(direct + 30);
        setFire(1.0);
    }
}
