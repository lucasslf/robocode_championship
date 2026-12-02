package lucasslf.battle_engine;

/**
 * Pure movement-physics helpers: the Robocode movement model as
 * measured on the real 1.9.3.9 engine (probe traces under
 * {@code reference-battles/}, pass 4 MoveProbe/Move2Probe).
 *
 * <p>The model, in the engine's own terms:
 * <ul>
 *   <li>Acceleration is 1/turn, deceleration at most 2/turn, max
 *       velocity 8 (or the robot's {@code setMaxVelocity}).</li>
 *   <li>Each turn the robot picks a goal speed for the remaining
 *       distance — the braking-limited speed from which it can
 *       still stop within that distance, capped by max velocity —
 *       and moves its velocity toward the goal. For
 *       {@code ahead(100)} from rest the measured profile is
 *       1,2,3,4,5,6,7,8,8,8,8,8,8,8,7,5,3,1,0 over 19 turns.</li>
 *   <li>Reversing blends the rates once the speed drops below the
 *       deceleration step: from velocity 1 toward a far negative
 *       goal the next velocity is -0.5 (a 1.5 change), not 0 —
 *       which is why real bots' velocities sit on .5 offsets after
 *       a reversal. The remaining distance is reduced by the new
 *       velocity every turn, even while still moving the wrong
 *       way, so it can grow past the commanded amount before the
 *       robot turns around.</li>
 *   <li>The body turn rate for a turn is {@code 10 - 0.75 * |v|}
 *       degrees, where {@code v} is the velocity at the START of
 *       the turn (before this turn's velocity update).</li>
 *   <li>Wall margin is a fixed {@code robotSize/2} regardless of
 *       heading.</li>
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
     * Braking-limited goal speed for {@code remaining} distance, at
     * most {@code maxVelocity}: with T the smallest whole number of
     * turns in which the robot can stop within the distance while
     * decelerating at 2/turn, the goal is
     * {@code (T-1)*2 + (distance - T*(T-1)) / T}. Measured:
     * distance 16 → 7, 20 → 8, 5 → 3.5, 1.5 → 1.5, 1 → 1.
     */
    static double maxVelocityForDistance(double remaining, double maxVelocity) {
        if (remaining <= 0 || maxVelocity <= 0) {
            return 0;
        }
        if (Double.isInfinite(remaining) || remaining > 1_000_000) {
            return maxVelocity;
        }
        double t = Math.ceil((Math.sqrt(4 * remaining + 1) - 1) / 2);
        if (t < 1) {
            t = 1;
        }
        double goal = (t - 1) * robocode.Rules.DECELERATION
                + (remaining - t * (t - 1)) / t;
        return Math.min(goal, maxVelocity);
    }

    /**
     * The velocity the robot moves at this turn: move the current
     * velocity toward the signed goal speed for {@code remaining}.
     * Speeding up in the goal direction is limited by acceleration
     * (1/turn); slowing down in the same direction by deceleration
     * (2/turn); braking through zero toward an opposite goal blends
     * the two once |velocity| &lt; 2 — effective change
     * {@code min(1, s/2)*2 + max(0, 1-s/2)*1} for speed s, so
     * velocity 1 reversing to a far goal becomes -0.5, velocity
     * 1.5 reversing to goal -1.5 becomes -0.25, and velocity 0.5
     * reversing to goal -0.5 becomes -0.5 (all probe-measured).
     *
     * @param current     velocity going into this turn (signed)
     * @param remaining   signed distance left to move (0 = goal 0)
     * @param maxVelocity the robot's velocity cap (positive)
     */
    static double nextVelocity(double current, double remaining, double maxVelocity) {
        double goal = Math.signum(remaining)
                * maxVelocityForDistance(Math.abs(remaining), maxVelocity);
        if (current >= 0) {
            if (goal >= current) {
                return Math.min(goal, current + robocode.Rules.ACCELERATION);
            }
            if (goal >= 0) {
                return Math.max(goal, current - robocode.Rules.DECELERATION);
            }
            return Math.max(goal, current - brakingChange(current));
        }
        if (goal <= current) {
            return Math.max(goal, current - robocode.Rules.ACCELERATION);
        }
        if (goal <= 0) {
            return Math.min(goal, current + robocode.Rules.DECELERATION);
        }
        return Math.min(goal, current + brakingChange(-current));
    }

    /** Blended braking change when crossing zero at speed {@code s}. */
    private static double brakingChange(double s) {
        double frac = Math.min(1, s / robocode.Rules.DECELERATION);
        return frac * robocode.Rules.DECELERATION
                + Math.max(0, 1 - frac) * robocode.Rules.ACCELERATION;
    }
}
