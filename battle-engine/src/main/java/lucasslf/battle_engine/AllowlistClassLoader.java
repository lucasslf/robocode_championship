package lucasslf.battle_engine;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.Set;

/**
 * Classloader for one robot jar: an allowlist, not a denylist
 * (issue #86). The upload scanner is a denylist and therefore a
 * treadmill — every JDK API it has not named yet is a potential
 * bypass, and names assembled at runtime are invisible to it. This
 * loader is the structural backstop: a robot can only ever resolve
 *
 * <ul>
 *   <li>its own jar's classes (child-first, jar only — no fallback
 *       to the engine classpath, so engine libraries and the
 *       opponent's classes are unreachable),</li>
 *   <li>the {@code robocode.*} API (except the peer interfaces in
 *       {@code robocode.robotinterfaces}, which are engine
 *       internals), and</li>
 *   <li>an enumerated set of JDK packages/classes a robot
 *       legitimately needs (collections, math, geometry, painting,
 *       in-memory streams, the legacy data-file classes the admin
 *       waiver admits), with the dangerous classes inside those
 *       packages named and denied.</li>
 * </ul>
 *
 * Everything else — {@code java.net}, {@code javax.script},
 * {@code java.beans.XMLDecoder}, {@code ServiceLoader},
 * {@code Thread}, reflection, JDK internals, engine internals —
 * fails with {@link ClassNotFoundException} even if the scanner
 * never saw the reference.
 *
 * <p>Resources are jar-only for the same reason: a robot reading
 * {@code getResourceAsStream} gets its own jar, not the engine
 * classpath.
 *
 * <p>Limits, stated plainly: this controls which classes load, not
 * which methods are called on an allowed class ({@code System},
 * {@code Runtime} and the data-file classes stay loadable because
 * legitimate robots use them; the scanner's member rules and the
 * sandbox remain the guard there), and it does not make Phase 1
 * strictly anti-cheating — engine and robots still share a JVM.
 * The allowlist was measured against the 56-jar legacy corpus;
 * see docs/battle-runner-service.md.
 */
final class AllowlistClassLoader extends URLClassLoader {

    /** JDK packages a robot may resolve wholesale (minus denials). */
    private static final Set<String> ALLOWED_PACKAGES = Set.of(
            "java.lang",
            "java.lang.annotation",
            "java.lang.runtime",
            "java.math",
            "java.text",
            "java.time",
            "java.time.chrono",
            "java.time.format",
            "java.time.temporal",
            "java.time.zone",
            "java.util",
            "java.util.function",
            "java.util.regex",
            "java.util.stream",
            "java.util.concurrent.atomic",
            "java.util.concurrent.locks",
            "java.nio",
            "java.nio.charset",
            "java.awt",
            "java.awt.color",
            "java.awt.event",
            "java.awt.font",
            "java.awt.geom",
            "java.awt.image",
            "java.awt.image.renderable");

    /**
     * Exact classes allowed inside otherwise-denied packages:
     * reflect/Array is a dynamic-array utility, the beans
     * property-change classes are listener plumbing, logging's
     * Logger/Level carry no file/network reach by themselves
     * (handlers do, and stay denied), and java.io is enumerated
     * class by class below rather than by package.
     */
    private static final Set<String> ALLOWED_CLASSES = Set.of(
            "java.lang.reflect.Array",
            "java.beans.PropertyChangeListener",
            "java.beans.PropertyChangeEvent",
            "java.beans.IndexedPropertyChangeEvent",
            "java.beans.PropertyChangeSupport",
            "java.beans.VetoableChangeListener",
            "java.beans.VetoableChangeSupport",
            "java.beans.PropertyVetoException",
            // invokedynamic bootstrap machinery: lambda and
            // string-concat bootstraps resolve through the robot's
            // loader, so these must load. The scanner member-denies
            // actual calls (MethodHandles.lookup, any MethodHandle
            // member), so loadable is not callable from robot code.
            "java.lang.invoke.CallSite",
            "java.lang.invoke.LambdaMetafactory",
            "java.lang.invoke.MethodHandle",
            "java.lang.invoke.MethodHandles",
            "java.lang.invoke.MethodHandles$Lookup",
            "java.lang.invoke.MethodType",
            "java.lang.invoke.StringConcatFactory",
            "java.lang.invoke.TypeDescriptor",
            "java.util.logging.Logger",
            "java.util.logging.Level",
            "java.util.logging.LogRecord",
            // java.io: in-memory/wrapping streams, plus the legacy
            // data-file classes the admin-import waiver admits
            // (waived bots are live in the ladder; the scanner is
            // what keeps public uploads from referencing them).
            "java.io.BufferedInputStream",
            "java.io.BufferedOutputStream",
            "java.io.BufferedReader",
            "java.io.BufferedWriter",
            "java.io.ByteArrayInputStream",
            "java.io.ByteArrayOutputStream",
            "java.io.CharArrayReader",
            "java.io.CharArrayWriter",
            "java.io.DataInput",
            "java.io.DataInputStream",
            "java.io.DataOutput",
            "java.io.DataOutputStream",
            "java.io.EOFException",
            "java.io.File",
            "java.io.FileInputStream",
            "java.io.FileNotFoundException",
            "java.io.FileOutputStream",
            "java.io.FileReader",
            "java.io.FileWriter",
            "java.io.FilterInputStream",
            "java.io.FilterOutputStream",
            "java.io.FilterReader",
            "java.io.FilterWriter",
            "java.io.IOException",
            "java.io.InputStream",
            "java.io.InputStreamReader",
            "java.io.InterruptedIOException",
            "java.io.InvalidClassException",
            "java.io.InvalidObjectException",
            "java.io.LineNumberReader",
            "java.io.NotSerializableException",
            "java.io.ObjectInput",
            "java.io.ObjectInputStream",
            "java.io.ObjectOutput",
            "java.io.ObjectOutputStream",
            "java.io.OptionalDataException",
            "java.io.OutputStream",
            "java.io.OutputStreamWriter",
            "java.io.PipedInputStream",
            "java.io.PipedOutputStream",
            "java.io.PipedReader",
            "java.io.PipedWriter",
            "java.io.PrintStream",
            "java.io.PrintWriter",
            "java.io.PushbackInputStream",
            "java.io.PushbackReader",
            "java.io.RandomAccessFile",
            "java.io.Reader",
            "java.io.SequenceInputStream",
            "java.io.Serializable",
            "java.io.StreamCorruptedException",
            "java.io.StringReader",
            "java.io.StringWriter",
            "java.io.SyncFailedException",
            "java.io.UncheckedIOException",
            "java.io.UnsupportedEncodingException",
            "java.io.UTFDataFormatException",
            "java.io.Writer",
            // java.util.zip: stream codecs only; ZipFile/JarFile
            // read arbitrary paths and stay denied.
            "java.util.zip.Adler32",
            "java.util.zip.CRC32",
            "java.util.zip.CheckedInputStream",
            "java.util.zip.CheckedOutputStream",
            "java.util.zip.Checksum",
            "java.util.zip.DataFormatException",
            "java.util.zip.Deflater",
            "java.util.zip.DeflaterOutputStream",
            "java.util.zip.GZIPInputStream",
            "java.util.zip.GZIPOutputStream",
            "java.util.zip.Inflater",
            "java.util.zip.InflaterInputStream",
            "java.util.zip.ZipEntry",
            "java.util.zip.ZipException",
            "java.util.zip.ZipInputStream",
            "java.util.zip.ZipOutputStream");

    /**
     * Dangerous classes inside allowed packages. Inner classes of
     * these count too (ProcessHandle$Info is ProcessHandle).
     */
    private static final Set<String> DENIED_CLASSES = Set.of(
            // Threads, processes, classloading, native code.
            "java.lang.Thread",
            "java.lang.ThreadGroup",
            "java.lang.Process",
            "java.lang.ProcessBuilder",
            "java.lang.ProcessHandle",
            "java.lang.ClassLoader",
            "java.lang.Compiler",
            "java.lang.SecurityManager",
            "java.lang.Package",
            "java.lang.InheritableThreadLocal",
            // StackWalker hands robot code live Class objects for
            // engine frames (issue #156; scanner mirrors this).
            "java.lang.StackWalker",
            // ServiceLoader instantiates provider classes by name;
            // Formatter(String) writes a file; Timer starts a
            // thread; ResourceBundle loads classes/resources by
            // name from the classpath. StreamSupport's factories
            // take a parallel flag and run on the ForkJoin common
            // pool; EventQueue.invokeLater runs on the AWT
            // dispatch thread — both escape the robot thread-group
            // CPU accounting (issue #148; scanner mirrors this).
            "java.util.ServiceLoader",
            "java.util.Formatter",
            "java.util.Timer",
            "java.util.TimerTask",
            "java.util.stream.StreamSupport",
            "java.awt.EventQueue",
            "java.util.ResourceBundle",
            "java.util.PropertyResourceBundle",
            "java.util.ListResourceBundle",
            // AWT surface beyond painting: windows, desktop,
            // screen capture/input synthesis, clipboard, tray.
            "java.awt.Robot",
            "java.awt.Desktop",
            "java.awt.Toolkit",
            "java.awt.SystemTray",
            "java.awt.TrayIcon",
            "java.awt.Window",
            "java.awt.Frame",
            "java.awt.Dialog",
            "java.awt.FileDialog",
            "java.awt.Canvas",
            "java.awt.Component",
            "java.awt.Container",
            "java.awt.Panel",
            "java.awt.Label",
            "java.awt.Button",
            "java.awt.Checkbox",
            "java.awt.Choice",
            "java.awt.List",
            "java.awt.TextArea",
            "java.awt.TextField",
            "java.awt.TextComponent",
            "java.awt.Menu",
            "java.awt.MenuBar",
            "java.awt.MenuItem",
            "java.awt.PopupMenu",
            "java.awt.Scrollbar",
            "java.awt.ScrollPane",
            "java.awt.KeyboardFocusManager",
            "java.awt.DefaultKeyboardFocusManager",
            "java.awt.MouseInfo",
            "java.awt.SplashScreen",
            "java.awt.Taskbar",
            "java.awt.GraphicsDevice",
            "java.awt.GraphicsEnvironment",
            "java.awt.DisplayMode");

    AllowlistClassLoader(URL jarUrl, ClassLoader parent) {
        super(new URL[]{jarUrl}, parent);
    }

    /**
     * True if {@code name} (binary name, e.g.
     * {@code java.util.ArrayList}) is a JDK/API class a robot may
     * resolve through the parent. Robot-jar classes are not
     * decided here; they load from the jar or not at all.
     */
    static boolean isAllowlisted(String name) {
        // Serialization of a robot's own data classes generates
        // accessor classes in jdk.internal.reflect and resolves
        // them through the robot's loader; without these, every
        // waived data-file bot that serializes state breaks
        // (XanderCat). The scanner denies jdk/ references, so
        // robot code cannot name them directly.
        if (name.startsWith("jdk.internal.reflect.Generated")
                || name.equals(
                        "jdk.internal.reflect.SerializationConstructorAccessorImpl")
                || name.equals(
                        "jdk.internal.reflect.ConstructorAccessorImpl")
                || name.equals("jdk.internal.reflect.FieldAccessorImpl")
                || name.equals("jdk.internal.reflect.MethodAccessorImpl")) {
            return true;
        }
        String base = name.split("\\$", 2)[0];
        if (DENIED_CLASSES.contains(base)) {
            return false;
        }
        if (ALLOWED_CLASSES.contains(base) || ALLOWED_CLASSES.contains(name)) {
            return true;
        }
        if (name.startsWith("robocode.")) {
            return !name.startsWith("robocode.robotinterfaces.");
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String pkg = name.substring(0, dot);
        if (pkg.equals("java.util.concurrent")) {
            // Collections, queues and synchronizers stay; anything
            // that starts work on another thread goes (mirrors the
            // scanner's family rule).
            String simple = base.substring(dot + 1);
            return !(simple.contains("Executor")
                    || simple.startsWith("ForkJoin")
                    || simple.equals("CompletableFuture")
                    || simple.equals("FutureTask")
                    || simple.equals("RecursiveTask")
                    || simple.equals("RecursiveAction")
                    || simple.equals("CountedCompleter"));
        }
        return ALLOWED_PACKAGES.contains(pkg);
    }

    private static boolean isJdkOrEngine(String name) {
        return name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jdk.")
                || name.startsWith("sun.")
                || name.startsWith("com.sun.")
                || name.startsWith("robocode.");
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve)
            throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            // Array class names ("[Ljava.net.Socket;"): the
            // component decides.
            String component = name;
            while (component.startsWith("[")) {
                component = component.substring(1);
            }
            if (component.startsWith("L") && component.endsWith(";")) {
                component = component.substring(1, component.length() - 1);
            }
            if (isAllowlisted(component)) {
                Class<?> clazz = getParent().loadClass(name);
                if (resolve) {
                    resolveClass(clazz);
                }
                return clazz;
            }
            if (isJdkOrEngine(component)) {
                throw new ClassNotFoundException(
                        name + " is not on the robot class allowlist");
            }
            // The robot's own classes: jar only, never the engine
            // classpath (findClass throws ClassNotFoundException
            // when the jar does not contain the class). A jar class
            // that happens to share an engine package name defines
            // a separate class in this loader, not the engine's;
            // the scanner rejects such shadowing entries anyway.
            Class<?> clazz = findClass(name);
            if (resolve) {
                resolveClass(clazz);
            }
            return clazz;
        }
    }

    /** Resources come from the robot's jar only. */
    @Override
    public URL getResource(String name) {
        return findResource(name);
    }

    /** Resources come from the robot's jar only. */
    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        return findResources(name);
    }
}
