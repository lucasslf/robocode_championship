package lucasslf.battle_service.event;

import java.util.UUID;

public class RobotCreatedEvent {
    private final UUID id;
    private final UUID robotId;
    private final String robotName;
    private final String robotURL;
    // Slice 3: recorded jar SHA-256. Null on older events.
    private final String jarSha256;
    private final String event = "RobotCreated";

    public RobotCreatedEvent(UUID id, UUID robotId, String robotName, String robotURL) {
        this(id, robotId, robotName, robotURL, null);
    }

    public RobotCreatedEvent(UUID id, UUID robotId, String robotName,
                             String robotURL, String jarSha256) {
        this.id = id;
        this.robotId = robotId;
        this.robotName = robotName;
        this.robotURL = robotURL;
        this.jarSha256 = jarSha256;
    }

    public UUID getId() {
        return id;
    }

    public UUID getRobotId() {
        return robotId;
    }

    public String getRobotName() {
        return robotName;
    }

    public String getRobotURL() {
        return robotURL;
    }

    public String getJarSha256() {
        return jarSha256;
    }

    public String getEvent() {
        return event;
    }
}
