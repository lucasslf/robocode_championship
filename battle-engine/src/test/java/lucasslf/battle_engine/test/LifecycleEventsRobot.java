package lucasslf.battle_engine.test;

import java.util.ArrayList;
import java.util.List;
import robocode.AdvancedRobot;
import robocode.BattleEndedEvent;
import robocode.Bullet;
import robocode.DeathEvent;
import robocode.RobotDeathEvent;
import robocode.RoundEndedEvent;
import robocode.ScannedRobotEvent;
import robocode.WinEvent;
import robocode.util.Utils;

/**
 * Pins lifecycle delivery and fire semantics (ladder-divergence
 * diagnosis, probe-proven on the old engine 2026-12-02): every
 * lifecycle handler runs, in RoundEnded -> Win -> BattleEnded ->
 * RobotDeath order; setFireBullet clamps power to [0.1, 3], drops
 * energy / raises heat immediately, and returns null while hot.
 */
public class LifecycleEventsRobot extends AdvancedRobot {

    public static final List<String> events = new ArrayList<>();
    public static double clampedPower = -1;
    public static double energyAfterFire = -1;
    public static double heatAfterFire = -1;
    public static boolean secondFireNull;
    public static Bullet trackedBullet;

    private boolean probed;

    @Override
    public void run() {
        setTurnRadarRight(Double.POSITIVE_INFINITY);
        while (true) {
            if (!probed && getGunHeat() == 0) {
                probed = true;
                Bullet bullet = setFireBullet(3.5);
                if (bullet != null) {
                    clampedPower = bullet.getPower();
                    trackedBullet = bullet;
                }
                energyAfterFire = getEnergy();
                heatAfterFire = getGunHeat();
                secondFireNull = setFireBullet(1) == null;
            }
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        setTurnGunRight(Utils.normalRelativeAngleDegrees(
                getHeading() + e.getBearing() - getGunHeading()));
        setFire(3);
    }

    @Override
    public void onRoundEnded(RoundEndedEvent e) {
        events.add("roundEnded");
    }

    @Override
    public void onWin(WinEvent e) {
        events.add("win");
    }

    @Override
    public void onDeath(DeathEvent e) {
        events.add("death");
    }

    @Override
    public void onRobotDeath(RobotDeathEvent e) {
        events.add("robotDeath");
    }

    @Override
    public void onBattleEnded(BattleEndedEvent e) {
        events.add("battleEnded");
    }
}
