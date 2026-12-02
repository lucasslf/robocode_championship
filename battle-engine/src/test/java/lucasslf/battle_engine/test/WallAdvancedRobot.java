package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.HitWallEvent;

/**
 * Advanced robot that turns toward the nearest wall and drives into
 * it at full speed, recording every wall-hit notice it receives.
 * Used for the wall-damage checks: an advanced robot loses
 * max(|velocity| / 2 - 1, 0) on a wall hit (3.0 at velocity 8).
 */
public class WallAdvancedRobot extends AdvancedRobot {

    private int wallHits;
    private double lastHitVelocity = Double.NaN;

    @Override
    public void run() {
        turnTowardNearestWall();
        setAhead(10000);
        while (true) {
            execute();
        }
    }

    @Override
    public void onHitWall(HitWallEvent e) {
        wallHits++;
        lastHitVelocity = getVelocity();
    }

    /** Number of wall-hit notices received. */
    public int wallHits() {
        return wallHits;
    }

    /** Velocity at the most recent wall hit. */
    public double lastHitVelocity() {
        return lastHitVelocity;
    }

    /** Turn the body to face the nearest arena wall. */
    private void turnTowardNearestWall() {
        double w = getBattleFieldWidth();
        double h = getBattleFieldHeight();
        double x = getX();
        double y = getY();
        double targetHeading;
        double dLeft = x, dRight = w - x, dBottom = y, dTop = h - y;
        double d = Math.min(Math.min(dLeft, dRight), Math.min(dBottom, dTop));
        if (d == dTop) {
            targetHeading = 0;
        } else if (d == dRight) {
            targetHeading = 90;
        } else if (d == dBottom) {
            targetHeading = 180;
        } else {
            targetHeading = 270;
        }
        double turn = targetHeading - getHeading();
        while (turn > 180) {
            turn -= 360;
        }
        while (turn < -180) {
            turn += 360;
        }
        setTurnRight(turn);
        execute();
    }
}
