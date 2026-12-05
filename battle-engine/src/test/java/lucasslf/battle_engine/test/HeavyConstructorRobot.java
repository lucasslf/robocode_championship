package lucasslf.battle_engine.test;

import java.lang.management.ManagementFactory;
import robocode.AdvancedRobot;

/**
 * Issue #156 self-test robot: burns ~900 ms of CPU in its
 * constructor (load + per-round re-instantiation). That work ran
 * uncharged on the engine thread; now it is debt against the
 * robot's first CPU phases, so the robot skips turns while a
 * light opponent does not.
 */
public class HeavyConstructorRobot extends AdvancedRobot {

    public HeavyConstructorRobot() {
        // Spin by CPU time, not wall: on a contended host 800 ms
        // of wall is far less CPU, and CPU is what is charged.
        long end = ManagementFactory.getThreadMXBean()
                .getCurrentThreadCpuTime() + 900_000_000L;
        long x = 0;
        while (ManagementFactory.getThreadMXBean()
                .getCurrentThreadCpuTime() < end) {
            x += 1;
        }
        if (x == Long.MIN_VALUE) {
            System.out.println(x);
        }
    }

    @Override
    public void run() {
        while (true) {
            execute();
        }
    }
}
