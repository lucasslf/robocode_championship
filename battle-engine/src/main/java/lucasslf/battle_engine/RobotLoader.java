package lucasslf.battle_engine;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import robocode._RobotBase;

/**
 * Loads a robot from a jar, the way Robocode does: the robot class
 * name comes from the jar's {@code .properties} file
 * ({@code robot.classname}), and the jar loads in its own
 * {@link AllowlistClassLoader} whose parent is the engine's
 * classloader. The robot's base classes resolve to <em>this
 * engine's</em> {@code robocode.*} classes — that is what makes an
 * existing jar run unchanged — while non-allowlisted JDK and
 * engine classes are unreachable (issue #86).
 */
public final class RobotLoader implements AutoCloseable {

    /** Length caps (issue #156), mirrored in the upload scanner. */
    static final int MAX_CLASSNAME_CHARS = 128;
    static final int MAX_VERSION_CHARS = 64;

    private final AllowlistClassLoader loader;

    private RobotLoader(AllowlistClassLoader loader) {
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
        if (className.length() > MAX_CLASSNAME_CHARS) {
            throw new IOException("robot.classname over "
                    + MAX_CLASSNAME_CHARS + " chars in " + jarPath);
        }
        String version = props.getProperty("robot.version");
        if (version != null) {
            version = version.trim();
            if (version.isEmpty()) {
                version = null;
            } else if (version.length() > MAX_VERSION_CHARS) {
                // An unbounded version flows into displayName, scan
                // events and battle_started; a ~1 MiB version made
                // every recording line exceed the validator cap.
                throw new IOException("robot.version over "
                        + MAX_VERSION_CHARS + " chars in " + jarPath);
            }
        }
        AllowlistClassLoader loader = new AllowlistClassLoader(
                jarPath.toUri().toURL(),
                RobotLoader.class.getClassLoader());
        // Static initializers and the constructor run robot code:
        // pin the TCCL to the robot's loader so ServiceLoader and
        // resource lookups cannot resolve against the engine
        // classpath (review finding 10).
        ClassLoader previousTccl =
                Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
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
        } finally {
            Thread.currentThread().setContextClassLoader(previousTccl);
        }
    }

    /**
     * Reads the one .properties file that declares robot.classname.
     *
     * <p>Every .properties entry is considered, including ones under
     * a {@code <Robot>.data/} directory, and more than one
     * declaration is an error: the upload scanner applies the same
     * rule, so the class validated at upload is the class loaded
     * here (first-in-jar-order would let a second declaration make
     * the engine instantiate a different class). A declaration is a
     * robot.classname whose trimmed value is non-empty; other
     * .properties files are ignored. Also rejects a manifest
     * {@code Class-Path} (any section) and a jar index
     * ({@code META-INF/INDEX.LIST}), which URLClassLoader would
     * honour by loading unscanned code from other jars or URLs
     * (the index is ignored at runtime since JDK 18, but the
     * jar-only invariant should not depend on that; issue #148).
     * The upload scanner applies the same rejections.
     */
    static Properties findRobotProperties(Path jarPath) throws IOException {
        Properties found = null;
        String foundIn = null;
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.equalsIgnoreCase("META-INF/INDEX.LIST")) {
                    throw new IOException(
                            "jar index " + name + " in " + jarPath
                                    + " would load unscanned code");
                }
                if (name.equalsIgnoreCase("META-INF/MANIFEST.MF")) {
                    rejectManifestClassPath(jar, entry, jarPath);
                    continue;
                }
                if (!name.endsWith(".properties")) {
                    continue;
                }
                Properties props = new Properties();
                try (InputStream in = jar.getInputStream(entry)) {
                    props.load(in);
                } catch (IllegalArgumentException e) {
                    // Malformed unicode escape in the properties file.
                    throw new IOException(
                            "invalid .properties file " + name + " in " + jarPath, e);
                }
                String className = props.getProperty("robot.classname");
                if (className != null && !className.trim().isEmpty()) {
                    if (found != null) {
                        throw new IOException(
                                "multiple .properties files declare robot.classname in "
                                        + jarPath + " (" + foundIn + ", " + name + ")");
                    }
                    found = props;
                    foundIn = name;
                }
            }
        }
        return found;
    }

    /**
     * Rejects a manifest declaring Class-Path in the main section or
     * any per-entry section. The manifest entry name is matched
     * case-insensitively by the caller; java.util.jar.Manifest
     * handles continuation lines and case-insensitive attribute
     * names.
     */
    private static void rejectManifestClassPath(JarFile jar, JarEntry entry, Path jarPath)
            throws IOException {
        Manifest manifest;
        try (InputStream in = jar.getInputStream(entry)) {
            manifest = new Manifest(in);
        }
        if (manifest.getMainAttributes().containsKey(Attributes.Name.CLASS_PATH)) {
            throw new IOException(
                    "manifest " + entry.getName() + " declares Class-Path in " + jarPath);
        }
        for (Attributes attributes : manifest.getEntries().values()) {
            if (attributes.containsKey(Attributes.Name.CLASS_PATH)) {
                throw new IOException(
                        "manifest " + entry.getName() + " declares Class-Path in " + jarPath);
            }
        }
    }

    @Override
    public void close() throws IOException {
        loader.close();
    }
}
