package lucasslf.battle_engine.test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import robocode.AdvancedRobot;
import robocode.RobocodeFileOutputStream;

/**
 * Pass-5 self-test robot: data-quota enforcement. Writes 330000
 * bytes in 1000-byte chunks; the old engine rejects the chunk
 * that would exceed 200000 total with an IOException, leaving
 * 199000 bytes (plus any other data files).
 */
public class QuotaRobot extends AdvancedRobot {

    public static long fileLength = -1;
    public static long quotaAfter = -1;
    public static String exception = "";
    public static boolean dataFileCreated;
    public static boolean subpathDenied;

    @Override
    public void run() {
        if (getRoundNum() == 0) {
            File a = getDataFile("a.bin");
            dataFileCreated = a.exists();
            try {
                getDataFile("sub/x.bin");
                subpathDenied = false;
            } catch (SecurityException e) {
                subpathDenied = true;
            }
            byte[] buf = new byte[1000];
            Arrays.fill(buf, (byte) 'x');
            try (OutputStream out = new RobocodeFileOutputStream(a)) {
                for (int i = 0; i < 330; i++) {
                    out.write(buf);
                }
                exception = "none";
            } catch (IOException e) {
                exception = e.getMessage();
            }
            fileLength = a.length();
            quotaAfter = getDataQuotaAvailable();
        }
        while (true) {
            execute();
        }
    }
}
