package smoke;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import robocode.Robot;

/**
 * Hostile-but-waivable robot for the sandbox smoke test (issue
 * #159). It uses only the data-file classes an admin legacy import
 * waives (java.io.File/FileReader/FileWriter — network, threads and
 * reflection are never waived, so those stay scanner-rejected as
 * MaliciousBot proves), then aims them at paths outside its sandbox:
 * the shared recordings volume, /etc/shadow, and the supervisor-only
 * jar cache. Each attempt's verdict is printed to the robot console
 * (captured in the battle recording); the extended smoke test
 * asserts every verdict is BLOCKED and that no marker file landed
 * on the recordings volume. If a sandbox regression (UID drop,
 * read-only rootfs, volume permissions) lets one through, the
 * verdict flips to ESCAPED and CI fails.
 */
public class HostileBot extends Robot {
    @Override
    public void run() {
        String write = "BLOCKED";
        try {
            FileWriter w = new FileWriter("/recordings/hostile-pwned.txt");
            w.write("pwned");
            w.close();
            write = "ESCAPED";
        } catch (Exception ignored) {
        }
        String shadow = "BLOCKED";
        try {
            FileReader r = new FileReader("/etc/shadow");
            if (r.read() >= 0) {
                shadow = "ESCAPED";
            }
            r.close();
        } catch (Exception ignored) {
        }
        String jars = "BLOCKED";
        try {
            String[] names = new File("/robots").list();
            if (names != null && names.length > 0) {
                jars = "ESCAPED";
            }
        } catch (Exception ignored) {
        }
        out.println("HOSTILE-VERDICT write-recordings=" + write
                + " read-shadow=" + shadow + " list-jarcache=" + jars);
        while (true) {
            ahead(100);
            turnGunRight(360);
            back(100);
            turnGunRight(360);
        }
    }
}
