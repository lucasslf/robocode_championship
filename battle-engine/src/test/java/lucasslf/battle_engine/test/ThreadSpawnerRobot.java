package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.SkippedTurnEvent;

/**
 * Issue #87 self-test robot: the main thread parks immediately
 * every turn while a spawned thread busy-spins. The spawned
 * thread's CPU must be charged to this robot, producing skipped
 * turns even though the main thread never overruns.
 */
public class ThreadSpawnerRobot extends AdvancedRobot {

    public static volatile boolean stopSpinner;
    public static volatile int skippedTurns;

    @Override
    public void run() {
        Thread spinner = new Thread(() -> {
            long x = 0;
            while (!stopSpinner) {
                x += 1;
                if (x == Long.MIN_VALUE) {
                    System.out.println(x);
                }
            }
        }, "spawner-spinner");
        spinner.setDaemon(true);
        spinner.start();
        while (true) {
            execute();
        }
    }

    @Override
    public void onSkippedTurn(SkippedTurnEvent e) {
        skippedTurns++;
    }
}
