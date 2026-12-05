package lucasslf.battle_service.event;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.core.BattleResult;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * BattleFinished wire event. Serialized with Jackson
 * (adversarial review 2026-12-04, code-quality finding 3):
 * the old hand-rolled concatenation interpolated the robot
 * name unescaped, so a quote/backslash in a name produced
 * invalid JSON and the result was silently dropped downstream.
 */
public class BattleFinishedEvent {

    // Fields only, so no duplicate camelCase properties.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setVisibility(com.fasterxml.jackson.annotation.PropertyAccessor.ALL,
                    com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.NONE)
            .setVisibility(com.fasterxml.jackson.annotation.PropertyAccessor.FIELD,
                    com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY);

    @JsonProperty("id")
    private final String id;
    @JsonProperty("championship_id")
    private final String championshipId;
    @JsonProperty("battle_id")
    private final String battleId;
    @JsonProperty("robot_1")
    private final String robot1;
    @JsonProperty("robot_2")
    private final String robot2;
    @JsonProperty("battle_result_robot_1")
    private final BattleResult robot1BattleResult;
    @JsonProperty("battle_result_robot_2")
    private final BattleResult robot2BattleResult;
    @JsonProperty("event")
    private final String event = "BattleFinished";
    @JsonProperty("created_at")
    private final String createdAt;

    public BattleFinishedEvent(UUID championshipId, UUID robot1, UUID robot2, BattleResult robot1BattleResult, BattleResult robot2BattleResult) {
        this.id = UUID.randomUUID().toString();
        this.championshipId = championshipId.toString();
        this.battleId = robot1BattleResult.getBattleId();
        this.robot1 = robot1.toString();
        this.robot2 = robot2.toString();
        this.robot1BattleResult = robot1BattleResult;
        this.robot2BattleResult = robot2BattleResult;
        this.createdAt = DateTimeFormatter.ISO_DATE_TIME.format(LocalDateTime.now());
    }

    /** Wire JSON for Kafka (Jackson-escaped, numeric scores). */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "cannot serialize BattleFinishedEvent", e);
        }
    }

    @Override
    public String toString() {
        return toJson();
    }
}
