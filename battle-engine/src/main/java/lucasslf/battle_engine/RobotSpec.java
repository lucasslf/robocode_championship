package lucasslf.battle_engine;

import java.nio.file.Path;
import robocode._RobotBase;

/**
 * One robot entered into a battle: either a jar to load
 * ({@link #fromJar(Path)}) or an already-instantiated robot
 * ({@link #fromInstance(_RobotBase)}), used by tests.
 */
public final class RobotSpec {

    final String name;
    final Path jar;
    final _RobotBase instance;

    private RobotSpec(String name, Path jar, _RobotBase instance) {
        this.name = name;
        this.jar = jar;
        this.instance = instance;
    }

    /** Load the robot from this jar (name comes from its .properties file). */
    public static RobotSpec fromJar(Path jar) {
        return new RobotSpec(null, jar, null);
    }

    /** Use an already-instantiated robot (name = its class name). */
    public static RobotSpec fromInstance(_RobotBase robot) {
        return new RobotSpec(robot.getClass().getName(), null, robot);
    }

    /** Use an already-instantiated robot under a given name. */
    public static RobotSpec fromInstance(String name, _RobotBase robot) {
        return new RobotSpec(name, null, robot);
    }
}
