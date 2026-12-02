package robocode;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.AccessControlException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An output stream a robot can use to write to its data file.
 *
 * <p>Quota (probe-proven on the old engine 2026-12-02): the total
 * bytes in the robot's data directory may not exceed 200000. A
 * write that would exceed the quota is rejected whole — no partial
 * write — with an IOException; earlier writes stand. This is
 * per-directory total across all files, appends count the existing
 * length, and truncating an existing file frees its bytes first.
 * Only files in a registered robot data directory may be written
 * through this stream; anything else is denied, as the old
 * engine's security manager denied it. Plain FileOutputStream
 * bypass remains possible until runtime sandboxing lands.
 */
public class RobocodeFileOutputStream extends OutputStream {

    public static final long DATA_QUOTA_BYTES = 200_000L;

    private static final Set<String> DATA_DIRECTORIES = ConcurrentHashMap.newKeySet();

    private final FileOutputStream out;
    private final String name;
    private final File directory;

    /** Called by the engine when a robot's data directory is created. */
    public static void registerDataDirectory(File dir) {
        try {
            DATA_DIRECTORIES.add(dir.getCanonicalPath());
        } catch (IOException e) {
            DATA_DIRECTORIES.add(dir.getAbsolutePath());
        }
    }

    private static File checkedDirectory(File file) throws IOException {
        File parent = file.getCanonicalFile().getParentFile();
        if (parent == null || !DATA_DIRECTORIES.contains(parent.getPath())) {
            throw new AccessControlException(
                    "access denied (\"java.io.FilePermission\" \"" + file.getPath()
                            + "\" \"write\")");
        }
        return parent;
    }

    public RobocodeFileOutputStream(File file) throws IOException {
        this.directory = checkedDirectory(file);
        this.out = new FileOutputStream(file);
        this.name = file.getName();
    }

    public RobocodeFileOutputStream(FileDescriptor fd) {
        this.directory = null;
        this.out = new FileOutputStream(fd);
        this.name = null;
    }

    public RobocodeFileOutputStream(String name) throws IOException {
        this(new File(name));
    }

    public RobocodeFileOutputStream(String name, boolean append) throws IOException {
        File file = new File(name);
        this.directory = checkedDirectory(file);
        this.out = new FileOutputStream(file, append);
        this.name = name;
    }

    private void checkQuota(int len) throws IOException {
        if (directory == null || len <= 0) {
            return;
        }
        long used = 0;
        File[] files = directory.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) {
                    used += f.length();
                }
            }
        }
        if (used + len > DATA_QUOTA_BYTES) {
            throw new IOException(
                    "You have reached your filesystem quota of: 200000 bytes.");
        }
    }

    @Override
    public void write(int b) throws IOException {
        checkQuota(1);
        out.write(b);
    }

    @Override
    public void write(byte[] b) throws IOException {
        checkQuota(b.length);
        out.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        checkQuota(len);
        out.write(b, off, len);
    }

    @Override
    public final void close() throws IOException {
        out.close();
    }

    @Override
    public final void flush() throws IOException {
        out.flush();
    }

    public final String getName() {
        return name;
    }
}
