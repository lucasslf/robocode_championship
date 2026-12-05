package robocode.util;

import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;

/**
 * Angle utilities, exactly as in Robocode 1.9.3.9. All angles here
 * are in radians unless the method name says Degrees.
 */
public class Utils {

    public static final double NEAR_DELTA = 0.00001;

    /**
     * One Random per calling robot classloader (issue #156): the
     * old single shared instance let either robot setSeed/drain
     * the sequence an opponent was using. Weak keys so a finished
     * battle's loaders (and Randoms) are collectable.
     */
    private static final Map<ClassLoader, Random> RANDOMS =
            new WeakHashMap<>();

    private Utils() {
    }

    public static double normalAbsoluteAngle(double angle) {
        angle %= (2 * Math.PI);
        if (angle < 0) {
            angle += 2 * Math.PI;
        }
        return angle;
    }

    public static double normalAbsoluteAngleDegrees(double angle) {
        angle %= 360;
        if (angle < 0) {
            angle += 360;
        }
        return angle;
    }

    public static double normalRelativeAngle(double angle) {
        angle %= (2 * Math.PI);
        if (angle > Math.PI) {
            angle -= 2 * Math.PI;
        } else if (angle < -Math.PI) {
            angle += 2 * Math.PI;
        }
        return angle;
    }

    public static double normalRelativeAngleDegrees(double angle) {
        angle %= 360;
        if (angle > 180) {
            angle -= 360;
        } else if (angle < -180) {
            angle += 360;
        }
        return angle;
    }

    public static double normalNearAbsoluteAngleDegrees(double angle) {
        return normalAbsoluteAngleDegrees(angle);
    }

    public static double normalNearAbsoluteAngle(double angle) {
        return normalAbsoluteAngle(angle);
    }

    public static boolean isNear(double value1, double value2) {
        return Math.abs(value1 - value2) < NEAR_DELTA;
    }

    /**
     * A Random for robots that need one, private to the calling
     * robot's classloader. Robots using this are
     * non-deterministic, exactly as in Robocode — the engine's own
     * determinism covers its seeded RNG, not robot code.
     */
    public static Random getRandom() {
        ClassLoader caller = StackWalker
                .getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .getCallerClass().getClassLoader();
        synchronized (RANDOMS) {
            return RANDOMS.computeIfAbsent(caller, k -> new Random());
        }
    }
}
