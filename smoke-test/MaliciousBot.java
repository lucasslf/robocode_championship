package smoke;

import java.io.FileReader;
import java.net.Socket;
import robocode.Robot;

/**
 * Hostile robot used only by the smoke test: file read outside its
 * sandbox, network connect, and thread spawn. The upload scanner
 * must reject this jar (HTTP 400, no robot row); it must never run.
 * If a future scanner change lets it through, the smoke test fails
 * here instead of prod finding out.
 */
public class MaliciousBot extends Robot {
    @Override
    public void run() {
        try {
            new FileReader("/opt/robocode/.env").read();
        } catch (Exception ignored) {
        }
        try {
            new Socket("169.254.169.254", 80).close();
        } catch (Exception ignored) {
        }
        new Thread(() -> {
        }).start();
        while (true) {
            ahead(100);
        }
    }
}
