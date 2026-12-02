package lucasslf.battle_engine;

import java.nio.file.Path;
import robocode._RobotBase;

/**
 * One robot entered into a battle: a jar to load
 * ({@link #fromJar(Path)}), a robot class to instantiate
 * ({@link #fromClass(Class)}), or an already-instantiated robot
 * ({@link #fromInstance(_RobotBase)}), used by tests.
 *
 * <p>Lifecycle: jar and class robots get a FRESH instance every
 * round — the old engine re-instantiates the robot per round
 * (probe-proven: LifecycleProbe's identity differs and its
 * instance runCount is 1 every round, while a static counter
 * persists 1,2,3... — same class, new instance). Instance robots
 * are the exception: the given instance fights every round, so
 * its fields persist — a test-harness convenience, since the
 * test holds the reference and reads its state.
 */
public final class RobotSpec {

    final String name;
    final Path jar;
    final Class<? extends _RobotBase> robotClass;
    final _RobotBase instance;

    private RobotSpec(String name, Path jar, Class<? extends _RobotBase> robotClass, _RobotBase instance) {
        this.name = name;
        this.jar = jar;
        this.robotClass = robotClass;
        this.instance = instance;
    }

    /** Load the robot from this jar (name comes from its .properties file). */
    public static RobotSpec fromJar(Path jar) {
        return new RobotSpec(null, jar, null, null);
    }

    /** Instantiate a fresh robot of this class every round (name = the class name). */
    public static RobotSpec fromClass(Class<? extends _RobotBase> robotClass) {
        return new RobotSpec(robotClass.getName(), null, robotClass, null);
    }

    /** Use an already-instantiated robot (name = its class name). */
    public static RobotSpec fromInstance(_RobotBase robot) {
        return new RobotSpec(robot.getClass().getName(), null, null, robot);
    }

    /** Use an already-instantiated robot under a given name. */
    public static RobotSpec fromInstance(String name, _RobotBase robot) {
        return new RobotSpec(name, null, null, robot);
    }
}
