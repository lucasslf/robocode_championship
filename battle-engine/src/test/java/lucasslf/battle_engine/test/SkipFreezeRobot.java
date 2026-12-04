package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;

/**
 * Pass-5 self-test robot: commands a long move/turns, then
 * busy-waits 30 ms before each execute so turns are skipped.
 * On the old engine remaining values freeze on skipped turns
 * while headings/position keep advancing (overshoot).
 */
public class SkipFreezeRobot extends AdvancedRobot {

    public static double startX;
    public static double startY;
    public static double endX;
    public static double endY;
    public static double distRemainingAfter;
    public static double gunTurned;
    public static int skipped;

    private double lastGunHeading;

    @Override
    public void run() {
        setAdjustGunForRobotTurn(true);
        setAdjustRadarForGunTurn(true);
        setAdjustRadarForRobotTurn(true);
        startX = getX();
        startY = getY();
        lastGunHeading = getGunHeading();
        gunTurned = 0;
        skipped = 0;
        for (int i = 0; i < 12; i++) {
            execute();
        }
        startX = getX();
        startY = getY();
        lastGunHeading = getGunHeading();
        setAhead(1000);
        setTurnRight(90);
        setTurnGunRight(180);
        setTurnRadarRight(360);
        for (int i = 0; i < 8; i++) {
            long end = System.nanoTime() + 30_000_000L;
            long x = 0;
            while (System.nanoTime() < end) {
                x += 1;
            }
            if (x == Long.MIN_VALUE) {
                System.out.println(x);
            }
            execute();
            double delta = getGunHeading() - lastGunHeading;
            while (delta > 180) {
                delta -= 360;
            }
            while (delta < -180) {
                delta += 360;
            }
            gunTurned += delta;
            lastGunHeading = getGunHeading();
        }
        endX = getX();
        endY = getY();
        distRemainingAfter = getDistanceRemaining();
        while (true) {
            execute();
        }
    }

    @Override
    public void onSkippedTurn(robocode.SkippedTurnEvent e) {
        skipped++;
    }
}
