package robocode.robotinterfaces;

import java.io.PrintStream;
import robocode.robotinterfaces.peer.IBasicRobotPeer;

/** Robot API: the runnable + event listeners + peer plumbing. */
public interface IBasicRobot {
    Runnable getRobotRunnable();

    IBasicEvents getBasicEventListener();

    void setPeer(IBasicRobotPeer peer);

    void setOut(PrintStream out);
}
