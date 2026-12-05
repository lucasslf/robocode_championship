package lucasslf.battle_service.infra;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.RunnerRole;
import lucasslf.battle_service.event.BattleCreatedEvent;
import lucasslf.battle_service.event.RobotCreatedEvent;
import lucasslf.battle_service.service.BattleService;
import lucasslf.battle_service.service.RobotService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;


@Component
@RunnerRole
public class KafkaConsumer {

    static String BATTLE_CREATED_EVENT = "BattleCreated";
    static String ROBOT_CREATED_EVENT = "RobotCreated";

    @Autowired
    RobotService robotService;

    @Autowired
    BattleService battleService;



    // BattleCreated moved to its own topic (slice 4) so it can be
    // partitioned for runner replicas; the shared championships
    // topic must stay single-partition (ordering + the partition-0
    // event-store replay in championship-service). The legacy
    // championships listener stays so battles queued before the
    // switch still run; producers send BattleCreated to exactly
    // one of the two topics, never both.
    // Poison-message policy (adversarial review 2026-12-04): a
    // malformed message is logged with its stack trace and skipped,
    // never thrown into the listener container to stall/redeliver
    // forever. The container thread itself is Spring-supervised.
    @KafkaListener(topics = "robot-championship.battles", groupId = "battle-service")
    public void listenToBattleEvents(@Payload String event) {
        try {
            handleChampionshipEvent(event);
        } catch (Exception e) {
            System.err.println("Skipping poison battles message: " + e);
            e.printStackTrace(System.err);
        }
    }

    @KafkaListener(topics = "robot-championship.championships", groupId = "battle-service")
    public void listenToChampionshipEvents(@Payload String event) {
        try {
            handleChampionshipEvent(event);
        } catch (Exception e) {
            System.err.println("Skipping poison championships message: " + e);
            e.printStackTrace(System.err);
        }
    }

    private void handleChampionshipEvent(String event) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> map = mapper.readValue(event, new TypeReference<Map<String, Object>>() {
        });
        if (BATTLE_CREATED_EVENT.equals(map.get("event"))) {
            BattleCreatedEvent battleCreatedEvent = new BattleCreatedEvent(
                    UUID.fromString((String)map.get("id")),
                    UUID.fromString((String)map.get("battle_id")),
                    UUID.fromString((String)map.get("championship_id")),
                    UUID.fromString((String)map.get("robot_1")),
                    UUID.fromString((String)map.get("robot_2")),
                    (String) map.get("robot_1_url"),
                    (String) map.get("robot_2_url"),
                    (String) map.get("robot_1_name"),
                    (String) map.get("robot_2_name"),
                    map.get("rounds") instanceof Number
                            ? ((Number) map.get("rounds")).intValue() : null,
                    (String) map.get("robot_1_jar_sha256"),
                    (String) map.get("robot_2_jar_sha256")
            );
            battleService.handle(battleCreatedEvent);
        }
    }

    @KafkaListener(topics = "robot-championship.robots", groupId = "battle-service")
    public void listenToRobotsEvents(@Payload String event) {
        try {
            handleRobotsEvent(event);
        } catch (Exception e) {
            System.err.println("Skipping poison robots message: " + e);
            e.printStackTrace(System.err);
        }
    }

    private void handleRobotsEvent(String event) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Map<String, String> map = mapper.readValue(event, new TypeReference<Map<String, String>>() {
        });
        if (ROBOT_CREATED_EVENT.equals(map.get("event"))) {
            RobotCreatedEvent robotCreatedEvent = new RobotCreatedEvent(
                    UUID.fromString(map.get("id")),
                    UUID.fromString(map.get("robot_id")),
                    map.get("robot_name"),
                    map.get("robot_url"),
                    map.get("jar_sha256")
            );
            robotService.handle(robotCreatedEvent);
        }
    }
}
