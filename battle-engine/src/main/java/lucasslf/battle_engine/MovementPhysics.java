package lucasslf.battle_engine;

/**
 * Pure movement-physics helpers: the Robocode movement model as
 * measured on the real 1.9.3.9 engine (see
 * {@code reference-battles/probe/README.md} for the probe traces).
 *
 * <p>The model, in the engine's own terms:
 * <ul>
 *   <li>Acceleration is 1/turn, deceleration at most 2/turn, max
 *       velocity 8 (or the robot's {@code setMaxVelocity}).</li>
 *   <li>Deceleration is smooth: the robot picks the largest velocity
 *       from which it can still stop within the remaining distance,
 *       so a move ends exactly at its destination instead of the
 *       slice-1 abrupt stop (velocity forced to 0 when the remaining
 *       distance ran out). For {@code ahead(100)} from rest the
 *       measured profile is 1,2,3,4,5,6,7,8,8,8,8,8,8,8,7,5,3,1
 *       over 18 turns.</li>
 *   <li>The body turn rate for a turn is {@code 10 - 0.75 * |v|}
 *       degrees, where {@code v} is the velocity at the START of
 *       the turn (before this turn's velocity update) — measured:
 *       a robot accelerating from rest while turning turns 10
 *       degrees on the first turn, then 9.25, 8.5, ...; a robot
 *       whose move completes still turns at the rate of its last
 *       movement velocity that turn.</li>
 *   <li>Wall margin is a fixed {@code robotSize/2} regardless of
 *       heading (measured: a robot at heading 45 stops at y = 582
 *       on a 600-high arena, the same 18 px margin as heading 0) —
 *       the robot is a circle of radius {@code robotSize/2} for
 *       wall purposes, not the rotated-square bounding box.</li>
 * </ul>
 *
 * <p>All methods here are pure and deterministic: same inputs, same
 * outputs, no state. They are unit-tested directly by
 * {@link EngineSelfTest} and used by
 * {@link BattleEngine}'s movement step.
 */
final class MovementPhysics {

    private MovementPhysics() {
    }

    /**
     * Distance covered while decelerating from {@code velocity} to a
     * stop at {@link robocode.Rules#DECELERATION}/turn: the sum of
     * {@code v, v-2, v-4, ...} down to the last positive term. For
     * example {@code stoppingDistance(8) = 8+6+4+2 = 20} and
     * {@code stoppingDistance(7) = 7+5+3+1 = 16}.
     */
    static double stoppingDistance(double velocity) {
        double v = Math.abs(velocity);
        if (v == 0) {
            return 0;
        }
        double d = robocode.Rules.DECELERATION;
        double n = Math.ceil(v / d); // number of deceleration steps
        return n * v - d * n * (n - 1) / 2;
    }

    /**
     * Largest velocity (at most {@code maxVelocity}) from which the
     * robot can still stop within {@code remaining} distance, i.e.
     * the largest {@code v} with {@code stoppingDistance(v) <=
     * remaining}. With {@code n} deceleration steps the velocity
     * lies in {@code (d*(n-1), d*n]} and the stopping distance is
     * {@code n*v - d*n*(n-1)/2}, so the bound for that {@code n} is
     * {@code v <= remaining/n + d*(n-1)/2}.
     */
    static double maxVelocityForDistance(double remaining, double maxVelocity) {
        if (remaining <= 0 || maxVelocity <= 0) {
            return 0;
        }
        double d = robocode.Rules.DECELERATION;
        double best = 0;
        int maxSteps = (int) Math.ceil(maxVelocity / d);
        for (int n = 1; n <= maxSteps; n++) {
            double v = Math.min(d * n, remaining / n + d * (n - 1) / 2);
            if (v > d * (n - 1)) {
                best = Math.max(best, v);
            }
        }
        return Math.min(best, maxVelocity);
    }

    /**
     * The velocity the robot moves at this turn: accelerate by at
     * most {@link robocode.Rules#ACCELERATION} toward the largest
     * velocity that still stops within {@code remaining}, and
     * decelerate by at most {@link robocode.Rules#DECELERATION}.
     * A robot moving the wrong way (velocity and remaining of
     * opposite signs) brakes to 0 first, then accelerates the other
     * way; with no move in progress it coasts to a stop. If the
     * target suddenly shrinks below what deceleration allows (a
     * mid-move re-task), the velocity is capped by the deceleration
     * limit and the engine's step clamp stops the robot exactly at
     * the destination.
     *
     * @param current     velocity going into this turn (signed)
     * @param remaining   signed distance left to move (0 = no move)
     * @param maxVelocity the robot's velocity cap (positive)
     */
    static double nextVelocity(double current, double remaining, double maxVelocity) {
        if (remaining == 0) {
            return approachZero(current);
        }
        if (remaining > 0) {
            if (current < 0) {
                return Math.min(0, current + robocode.Rules.DECELERATION);
            }
            double cap = maxVelocityForDistance(remaining, maxVelocity);
            double v = Math.min(current + robocode.Rules.ACCELERATION, cap);
            return Math.max(v, current - robocode.Rules.DECELERATION);
        }
        // remaining < 0: mirror image.
        if (current > 0) {
            return Math.max(0, current - robocode.Rules.DECELERATION);
        }
        double cap = maxVelocityForDistance(-remaining, maxVelocity);
        double v = Math.max(current - robocode.Rules.ACCELERATION, -cap);
        return Math.min(v, current + robocode.Rules.DECELERATION);
    }

    /** Move {@code v} toward 0 by at most one deceleration step. */
    private static double approachZero(double v) {
        if (v > 0) {
            return Math.max(0, v - robocode.Rules.DECELERATION);
        }
        if (v < 0) {
            return Math.min(0, v + robocode.Rules.DECELERATION);
        }
        return 0;
    }
}
