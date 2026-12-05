package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.Condition;

/**
 * Issue #156 self-test robot: NaN/infinity peer inputs, null and
 * flooding debug properties / custom events / event priorities.
 * None of it may poison engine state or crash the round.
 */
public class ResidualsRobot extends AdvancedRobot {

    @Override
    public void run() {
        setAhead(Double.NaN);
        setTurnRight(Double.NaN);
        setTurnGunRight(Double.POSITIVE_INFINITY);
        setTurnRadarRight(Double.NaN);
        setMaxVelocity(Double.NaN);
        setMaxTurnRate(Double.NaN);
        setDebugProperty(null, "x");
        setDebugProperty("null-value", null);
        for (int i = 0; i < 500; i++) {
            setDebugProperty("k" + i, "v".repeat(500));
            setEventPriority("E" + i, i);
            addCustomEvent(new Condition("c" + i) {
                @Override
                public boolean test() {
                    return false;
                }
            });
        }
        addCustomEvent(null);
        setEventPriority(null, 1);
        ahead(Double.NaN);
        ahead(20);
        while (true) {
            execute();
        }
    }
}
