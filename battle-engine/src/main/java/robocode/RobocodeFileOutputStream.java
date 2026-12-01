package robocode;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * An output stream a robot can use to write to its data file. Slice 1
 * writes straight through to the given file; the sandbox rule that
 * confines robots to their own data directory is a later slice.
 */
public class RobocodeFileOutputStream extends OutputStream {

    private final FileOutputStream out;
    private final String name;

    public RobocodeFileOutputStream(File file) throws IOException {
        this.out = new FileOutputStream(file);
        this.name = file.getName();
    }

    public RobocodeFileOutputStream(FileDescriptor fd) {
        this.out = new FileOutputStream(fd);
        this.name = null;
    }

    public RobocodeFileOutputStream(String name) throws IOException {
        this.out = new FileOutputStream(name);
        this.name = name;
    }

    public RobocodeFileOutputStream(String name, boolean append) throws IOException {
        this.out = new FileOutputStream(name, append);
        this.name = name;
    }

    @Override
    public void write(int b) throws IOException {
        out.write(b);
    }

    @Override
    public void write(byte[] b) throws IOException {
        out.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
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
