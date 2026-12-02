package lucasslf.battle_engine;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import robocode._RobotBase;

/**
 * Loads a robot from a jar, the way Robocode does: the robot class
 * name comes from the jar's {@code .properties} file
 * ({@code robot.classname}), and the jar loads in its own
 * {@link URLClassLoader} whose parent is the engine's classloader.
 * Parent-first delegation means the robot's base classes resolve to
 * <em>this engine's</em> {@code robocode.*} classes — that is what
 * makes an existing jar run unchanged.
 */
public final class RobotLoader implements AutoCloseable {

    private final URLClassLoader loader;

    private RobotLoader(URLClassLoader loader) {
        this.loader = loader;
    }

    /**
     * A robot loaded from a jar, ready to hand to the engine.
     * {@code version} is the jar's {@code robot.version} (may be
     * null); robots see each other as "name version" (see
     * RobotHost.displayName).
     */
    public record LoadedRobot(String name, String version, _RobotBase robot) {
    }

    /**
     * Loads the robot from {@code jarPath}. The robot name is the
     * class name from the jar's .properties file (e.g.
     * {@code smoke.SmokeBotA}).
     */
    public static LoadedRobot load(Path jarPath) throws IOException {
        Properties props = findRobotProperties(jarPath);
        String className = props == null ? null : props.getProperty("robot.classname");
        if (className == null || className.isBlank()) {
            throw new IOException("no robot.classname found in " + jarPath);
        }
        className = className.trim();
        String version = props.getProperty("robot.version");
        if (version != null) {
            version = version.trim();
            if (version.isEmpty()) {
                version = null;
            }
        }
        URLClassLoader loader = new URLClassLoader(
                new URL[]{jarPath.toUri().toURL()},
                RobotLoader.class.getClassLoader());
        try {
            Class<?> clazz = Class.forName(className, true, loader);
            Object instance = clazz.getDeclaredConstructor().newInstance();
            if (!(instance instanceof _RobotBase robot)) {
                throw new IOException(className + " is not a robocode robot");
            }
            return new LoadedRobot(className, version, robot);
        } catch (ReflectiveOperationException e) {
            try {
                loader.close();
            } catch (IOException ignored) {
            }
            throw new IOException("cannot instantiate robot " + className + " from " + jarPath, e);
        }
    }

    /** Reads the first .properties file that has robot.classname. */
    static Properties findRobotProperties(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (!entry.getName().endsWith(".properties")) {
                    continue;
                }
                Properties props = new Properties();
                try (InputStream in = jar.getInputStream(entry)) {
                    props.load(in);
                }
                String className = props.getProperty("robot.classname");
                if (className != null && !className.isBlank()) {
                    return props;
                }
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        loader.close();
    }
}
