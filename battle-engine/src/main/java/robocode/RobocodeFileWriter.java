package robocode;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStreamWriter;

/**
 * A writer a robot can use to write to its data file. Slice 1
 * writes straight through to the given file; the sandbox rule that
 * confines robots to their own data directory is a later slice.
 */
public class RobocodeFileWriter extends OutputStreamWriter {

    public RobocodeFileWriter(File file) throws IOException {
        super(new RobocodeFileOutputStream(file));
    }

    public RobocodeFileWriter(FileDescriptor fd) {
        super(new RobocodeFileOutputStream(fd));
    }

    public RobocodeFileWriter(String fileName) throws IOException {
        super(new RobocodeFileOutputStream(fileName));
    }

    public RobocodeFileWriter(String fileName, boolean append) throws IOException {
        super(new RobocodeFileOutputStream(fileName, append));
    }
}
