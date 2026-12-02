package robocode;

import java.io.IOException;
import java.io.Serializable;
import java.util.Vector;
import robocode.robotinterfaces.ITeamEvents;
import robocode.robotinterfaces.ITeamRobot;
import robocode.robotinterfaces.peer.ITeamRobotPeer;

/**
 * Team robot API. Teams are not configured in this system (every
 * robot fights alone), so {@link #getTeammates()} returns null and
 * a robot is its own only teammate ({@link #isTeammate(String)}
 * is true for its own name), matching the original engine; messaging
 * throws {@link IOException} for unknown teammates, as in Robocode.
 * The engine's message bus exists so team support can be added
 * without changing this API.
 */
public class TeamRobot extends AdvancedRobot implements ITeamRobot, ITeamEvents {

    public TeamRobot() {
    }

    private ITeamRobotPeer teamPeer() {
        if (peer == null) {
            uninitializedException();
        }
        return (ITeamRobotPeer) peer;
    }

    public void broadcastMessage(Serializable message) throws IOException {
        teamPeer().broadcastMessage(message);
    }

    public Vector<MessageEvent> getMessageEvents() {
        return new Vector<>(teamPeer().getMessageEvents());
    }

    @Override
    public final ITeamEvents getTeamEventListener() {
        return this;
    }

    public String[] getTeammates() {
        return teamPeer().getTeammates();
    }

    public boolean isTeammate(String name) {
        return teamPeer().isTeammate(name);
    }

    public void onMessageReceived(MessageEvent event) {
    }

    public void sendMessage(String name, Serializable message) throws IOException {
        teamPeer().sendMessage(name, message);
    }
}
