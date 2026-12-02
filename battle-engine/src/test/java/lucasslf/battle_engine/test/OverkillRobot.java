package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Pass-5 self-test robot: shoots a stationary target with
 * power-3 bullets (16 damage). Seven hits kill a 100-energy
 * target; bullet-damage credit caps at 100, not 112.
 */
public class OverkillRobot extends AdvancedRobot {

    private double bearing;
    private boolean seen;

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        while (true) {
            setTurnRadarRight(360);
            if (seen && getGunHeat() == 0) {
                double diff = getHeading() + bearing - getGunHeading();
                while (diff > 180) {
                    diff -= 360;
                }
                while (diff < -180) {
                    diff += 360;
                }
                setTurnGunRight(diff);
                if (Math.abs(diff) < 0.01) {
                    setFireBullet(3);
                }
            }
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        bearing = e.getBearing();
        seen = true;
    }
}
