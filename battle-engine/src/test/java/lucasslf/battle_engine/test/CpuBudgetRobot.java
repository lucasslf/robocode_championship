package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.SkippedTurnEvent;

/**
 * Pass-3 self-test robot: busy-waits 25 ms before each of its first
 * six execute() calls. Against the default 6 ms per-robot CPU
 * budget (60 ms on the first turn) the first execute should not
 * skip and later ones should, while a light opponent is never
 * skipped for this robot's load.
 */
public class CpuBudgetRobot extends AdvancedRobot {

    public static long clockAfterFirstExecute = -1;
    public static int skippedTurns;

    @Override
    public void run() {
        int n = 0;
        while (true) {
            if (n < 20) {
                long end = System.nanoTime() + 25_000_000L;
                long x = 0;
                while (System.nanoTime() < end) {
                    x += 1;
                }
                if (x == Long.MIN_VALUE) {
                    System.out.println(x);
                }
            }
            execute();
            if (n == 0) {
                clockAfterFirstExecute = getTime();
            }
            n++;
        }
    }

    @Override
    public void onSkippedTurn(SkippedTurnEvent e) {
        skippedTurns++;
    }
}
