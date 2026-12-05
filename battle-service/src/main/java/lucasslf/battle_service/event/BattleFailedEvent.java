package lucasslf.battle_service.event;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * BattleFailed wire event: a battle failed before it started for
 * a transient infra reason (queue full, jar unavailable, sandbox
 * spawn failure, ...), so no robot code ran and no result exists.
 * Championship-service uses it to schedule a bounded retry for
 * private-ladder battles (same battle id, attempt+1) and to show
 * the retrying/failed state. Battles that started never produce
 * this event: they finish by result or forfeit (BattleFinished),
 * so a retry can never reroll a started battle.
 */
public class BattleFailedEvent {

    // Fields only, so no duplicate camelCase properties (same
    // serialization approach as BattleFinishedEvent).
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
    @JsonProperty("attempt")
    private final int attempt;
    @JsonProperty("failure_reason")
    private final String failureReason;
    @JsonProperty("event")
    private final String event = "BattleFailed";
    @JsonProperty("created_at")
    private final String createdAt;

    public BattleFailedEvent(UUID championshipId, UUID battleId,
                             UUID robot1, UUID robot2, int attempt,
                             String failureReason) {
        this.id = UUID.randomUUID().toString();
        this.championshipId = championshipId.toString();
        this.battleId = battleId.toString();
        this.robot1 = robot1.toString();
        this.robot2 = robot2.toString();
        this.attempt = Math.max(1, attempt);
        this.failureReason = failureReason;
        this.createdAt = DateTimeFormatter.ISO_DATE_TIME.format(LocalDateTime.now());
    }

    /** Wire JSON for Kafka. */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "cannot serialize BattleFailedEvent", e);
        }
    }

    @Override
    public String toString() {
        return toJson();
    }
}
