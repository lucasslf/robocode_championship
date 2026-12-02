package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;
import robocode.HitWallEvent;

/**
 * Advanced robot capped at velocity 1, crawling toward the nearest
 * wall and recording every wall-hit notice it receives. Wall damage
 * at |velocity| = 1 is 0, so this pins the event rule: the old
 * engine reports the wall-hit notice regardless of damage, while
 * this engine used to emit wall_hit only when damage > 0.
 */
public class WallSlowRobot extends AdvancedRobot {

    private int wallHits;
    private double lastHitVelocity = Double.NaN;

    @Override
    public void run() {
        setMaxVelocity(1);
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
