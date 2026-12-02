package lucasslf.battle_service.event;

import java.util.UUID;

public class BattleCreatedEvent {

    private final UUID id;
    private final UUID battleId;
    private final UUID championshipId;
    private final UUID robot1;
    private final UUID robot2;
    private final String robot1Url;
    private final String robot2Url;
    private final String robot1Name;
    private final String robot2Name;
    // Slice 6: per-battle rounds (public-ladder access divisions run
    // fewer). Null on older events: BattleManager default applies.
    private final Integer rounds;
    private final String event = "BattleCreated";

    public BattleCreatedEvent(UUID id, UUID battleId, UUID championshipId, UUID robot1, UUID robot2) {
        this(id, battleId, championshipId, robot1, robot2, null, null, null, null, null);
    }

    public BattleCreatedEvent(UUID id, UUID battleId, UUID championshipId, UUID robot1, UUID robot2,
                              String robot1Url, String robot2Url,
                              String robot1Name, String robot2Name) {
        this(id, battleId, championshipId, robot1, robot2,
                robot1Url, robot2Url, robot1Name, robot2Name, null);
    }

    public BattleCreatedEvent(UUID id, UUID battleId, UUID championshipId, UUID robot1, UUID robot2,
                              String robot1Url, String robot2Url,
                              String robot1Name, String robot2Name, Integer rounds) {
        this.id = id;
        this.battleId = battleId;
        this.championshipId = championshipId;
        this.robot1 = robot1;
        this.robot2 = robot2;
        this.robot1Url = robot1Url;
        this.robot2Url = robot2Url;
        this.robot1Name = robot1Name;
        this.robot2Name = robot2Name;
        this.rounds = rounds;
    }


    public UUID getId() {
        return id;
    }

    public UUID getBattleId() {
        return battleId;
    }

    public UUID getChampionshipId() {
        return championshipId;
    }

    public UUID getRobot1() {
        return robot1;
    }

    public UUID getRobot2() {
        return robot2;
    }

    public String getRobot1Url() {
        return robot1Url;
    }

    public String getRobot2Url() {
        return robot2Url;
    }

    public String getRobot1Name() {
        return robot1Name;
    }

    public String getRobot2Name() {
        return robot2Name;
    }

    public Integer getRounds() {
        return rounds;
    }

    public String getEvent() {
        return event;
    }

}
