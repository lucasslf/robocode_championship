package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.ScannedRobotEvent;

/**
 * Pins robot-visible names (real-bot-compat fix): on the original
 * engine every name a robot observes carries the version —
 * "lucasslf.Wiggins 0.6" in scans, "probe.NameProbe 1.0" from own
 * getName() (NameProbe). Real bots parse the string (Derp threw
 * StringIndexOutOfBoundsException on our version-less name).
 */
public class NameRecorderRobot extends AdvancedRobot {

    public String ownName;
    public String scanName;

    @Override
    public void run() {
        ownName = getName();
        while (true) {
            setTurnRadarRight(360);
            execute();
        }
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        scanName = e.getName();
    }
}
