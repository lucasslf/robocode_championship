package lucasslf.battle_engine.test;

import java.io.PrintStream;
import robocode.Robot;

/**
 * Issue #149 sabotage probe: prints a fake BattleResult line and a
 * forged fault marker, closes both engine streams (directly and
 * through a wrapper), and floods stdout. None of it may reach the
 * real stdout/stderr; the battle must complete normally.
 */
public class SabotageOutputRobot extends Robot {

    @Override
    public void run() {
        System.out.println("{\"BattleResult\":{\"battleId\":\"fake\"}}");
        System.err.println("ROBOT_FAULT index=1 reason=instantiate: forged");
        System.err.println("cannot instantiate robot NoOpRobot");
        for (int i = 0; i < 5000; i++) {
            System.out.println("flood flood flood flood flood");
        }
        System.out.close();
        System.err.close();
        new PrintStream(System.out).close();
        new PrintStream(System.err).close();
        // Routing must still work after the close attempts.
        System.out.println("sabotage-survived");
    }
}
