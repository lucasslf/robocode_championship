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
import org.apache.kafka.clients.consumer.ConsumerRecord;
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

    // Test seam: null in production (keys from env).
    Map<String, String> signingKeys;



    // BattleCreated moved to its own topic (slice 4) so it can be
    // partitioned for runner replicas; the shared championships
    // topic must stay single-partition (ordering + the partition-0
    // event-store replay in championship-service). The legacy
    // championships listener stays so battles queued before the
    // switch still run; producers send BattleCreated to exactly
    // one of the two topics, never both.
    // Consumer-side config bounds (issue #83), enforced regardless
    // of producer: even a signed-but-compromised producer cannot
    // queue unbounded-round battles.
    static final int MAX_ROUNDS = 100;

    // Poison-message policy (adversarial review 2026-12-04): a
    // malformed message is logged with its stack trace and skipped,
    // never thrown into the listener container to stall/redeliver
    // forever. The container thread itself is Spring-supervised.
    // Listeners take the whole ConsumerRecord so the signature
    // headers can be verified before trusting the payload (#83).
    @KafkaListener(topics = "robot-championship.battles", groupId = "battle-service")
    public void listenToBattleEvents(ConsumerRecord<String, String> record) {
        try {
            handleChampionshipEvent(record);
        } catch (Exception e) {
            System.err.println("Skipping poison battles message: " + e);
            e.printStackTrace(System.err);
        }
    }

    @KafkaListener(topics = "robot-championship.championships", groupId = "battle-service")
    public void listenToChampionshipEvents(ConsumerRecord<String, String> record) {
        try {
            handleChampionshipEvent(record);
        } catch (Exception e) {
            System.err.println("Skipping poison championships message: " + e);
            e.printStackTrace(System.err);
        }
    }

    private void handleChampionshipEvent(ConsumerRecord<String, String> record) throws Exception {
        String event = record.value();
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> map = mapper.readValue(event, new TypeReference<Map<String, Object>>() {
        });
        if (BATTLE_CREATED_EVENT.equals(map.get("event"))) {
            // Verify signature before trusting the payload (#83):
            // forged BattleCreated (attacker jar URL, unbounded
            // rounds) must never reach the runner.
            if (!verify(BATTLE_CREATED_EVENT, event, record)) {
                return;
            }
            Object roundsValue = map.get("rounds");
            if (roundsValue != null && (!(roundsValue instanceof Number)
                    || ((Number) roundsValue).intValue() < 1
                    || ((Number) roundsValue).intValue() > MAX_ROUNDS)) {
                System.out.println("REJECTED BattleCreated: rounds "
                        + roundsValue + " out of bounds");
                return;
            }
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

    private boolean verify(String eventType, String event,
                           ConsumerRecord<String, String> record) {
        return signingKeys == null
                ? EventSigning.verify(eventType, event,
                        record.headers())
                : EventSigning.verify(eventType, event,
                        record.headers(), signingKeys);
    }

    @KafkaListener(topics = "robot-championship.robots", groupId = "battle-service")
    public void listenToRobotsEvents(ConsumerRecord<String, String> record) {
        try {
            handleRobotsEvent(record);
        } catch (Exception e) {
            System.err.println("Skipping poison robots message: " + e);
            e.printStackTrace(System.err);
        }
    }

    private void handleRobotsEvent(ConsumerRecord<String, String> record) throws Exception {
        String event = record.value();
        ObjectMapper mapper = new ObjectMapper();
        Map<String, String> map = mapper.readValue(event, new TypeReference<Map<String, String>>() {
        });
        if (ROBOT_CREATED_EVENT.equals(map.get("event"))) {
            if (!verify(ROBOT_CREATED_EVENT, event, record)) {
                return;
            }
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
