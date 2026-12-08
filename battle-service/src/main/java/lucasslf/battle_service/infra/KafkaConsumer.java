package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.RunnerRole;
import lucasslf.battle_service.event.BattleCreatedEvent;
import lucasslf.battle_service.event.RobotCreatedEvent;
import lucasslf.battle_service.service.BattleService;
import lucasslf.battle_service.service.RobotService;
import org.springframework.kafka.annotation.KafkaListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;


@Component
@RunnerRole
public class KafkaConsumer {

    private static final Logger log =
            LoggerFactory.getLogger(KafkaConsumer.class);

    static String BATTLE_CREATED_EVENT = "BattleCreated";
    static String ROBOT_CREATED_EVENT = "RobotCreated";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RobotService robotService;
    private final BattleService battleService;

    public KafkaConsumer(RobotService robotService,
                         BattleService battleService) {
        this.robotService = robotService;
        this.battleService = battleService;
    }

    // Test seam: null in production (keys from env).
    EventSigning.Config signingConfig;



    // BattleCreated has its own partitioned topic (slice 4) so
    // runner replicas can split battles; producers route it there
    // only. The legacy championships-topic BattleCreated listener
    // was deleted in #163 (pre-split queue long drained).
    // Consumer-side config bounds (issue #83), enforced regardless
    // of producer: even a signed-but-compromised producer cannot
    // queue unbounded-round battles.
    static final int MAX_ROUNDS = 100;
    // Private-ladder retry attempts are capped upstream
    // (championship-service, default 3); enforce the same hard
    // ceiling here so a signed-but-buggy producer cannot mint
    // unbounded attempts.
    static final int MAX_ATTEMPT = 10;

    // Poison-message policy (adversarial review 2026-12-04): a
    // malformed message is logged with its stack trace, acked, and
    // skipped, never thrown into the listener container to
    // stall/redeliver forever. The container thread itself is
    // Spring-supervised. Listeners take the whole ConsumerRecord so
    // the signature headers can be verified before trusting the
    // payload (#83).
    //
    // Durable ack: BattleCreated is acked only after the battle's
    // terminal signal (BattleFinished/BattleFailed) is durably
    // sent -- acking on queue-submit lost every queued battle when
    // a deploy recreated battle-runner, leaving phantom pending
    // records pinning the scheduler cap until stale expiry.
    // Manual-immediate + async acks (application.yml) let the
    // battle worker ack out of order; offsets commit contiguously.
    // A dispatch failure before queueing is NOT acked, so Kafka
    // redelivers instead of the battle vanishing.
    @KafkaListener(topics = "robot-championship.battles", groupId = "battle-service")
    public void listenToBattleEvents(ConsumerRecord<String, String> record,
                                     Acknowledgment acknowledgment) {
        BattleCreatedEvent event;
        try {
            event = parseBattleEvent(record);
        } catch (Exception e) {
            log.warn("Skipping poison battles message", e);
            acknowledgment.acknowledge();
            return;
        }
        if (event == null) {
            // Unknown/forged/out-of-bounds: rejected for good.
            acknowledgment.acknowledge();
            return;
        }
        try {
            battleService.handle(event, acknowledgment::acknowledge);
        } catch (RuntimeException e) {
            log.error("BattleCreated dispatch failed for battle "
                    + event.getBattleId()
                    + "; leaving unacked for redelivery", e);
        }
    }

    private BattleCreatedEvent parseBattleEvent(
            ConsumerRecord<String, String> record) throws Exception {
        String event = record.value();
        Map<String, Object> map = MAPPER.readValue(event, new TypeReference<Map<String, Object>>() {
        });
        if (BATTLE_CREATED_EVENT.equals(map.get("event"))) {
            // Verify signature before trusting the payload (#83):
            // forged BattleCreated (attacker jar URL, unbounded
            // rounds) must never reach the runner.
            if (!verify(BATTLE_CREATED_EVENT, event, record)) {
                return null;
            }
            Object roundsValue = map.get("rounds");
            if (roundsValue != null && (!(roundsValue instanceof Number)
                    || ((Number) roundsValue).intValue() < 1
                    || ((Number) roundsValue).intValue() > MAX_ROUNDS)) {
                log.warn("REJECTED BattleCreated: rounds "
                        + roundsValue + " out of bounds");
                return null;
            }
            Object attemptValue = map.get("attempt");
            if (attemptValue != null && (!(attemptValue instanceof Number)
                    || ((Number) attemptValue).intValue() < 1
                    || ((Number) attemptValue).intValue() > MAX_ATTEMPT)) {
                log.warn("REJECTED BattleCreated: attempt "
                        + attemptValue + " out of bounds");
                return null;
            }
            return new BattleCreatedEvent(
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
                    (String) map.get("robot_2_jar_sha256"),
                    attemptValue instanceof Number
                            ? ((Number) attemptValue).intValue() : 1
            );
        }
        return null;
    }

    private boolean verify(String eventType, String event,
                           ConsumerRecord<String, String> record) {
        return signingConfig == null
                ? EventSigning.verify(eventType, event,
                        record.headers())
                : EventSigning.verify(eventType, event,
                        record.headers(), signingConfig);
    }

    @KafkaListener(topics = "robot-championship.robots", groupId = "battle-service")
    public void listenToRobotsEvents(ConsumerRecord<String, String> record,
                                     Acknowledgment acknowledgment) {
        RobotCreatedEvent event;
        try {
            event = parseRobotsEvent(record);
        } catch (Exception e) {
            log.warn("Skipping poison robots message", e);
            acknowledgment.acknowledge();
            return;
        }
        if (event == null) {
            acknowledgment.acknowledge();
            return;
        }
        try {
            robotService.handle(event);
            acknowledgment.acknowledge();
        } catch (RuntimeException e) {
            log.error("RobotCreated dispatch failed for robot "
                    + event.getRobotId()
                    + "; leaving unacked for redelivery", e);
        }
    }

    private RobotCreatedEvent parseRobotsEvent(
            ConsumerRecord<String, String> record) throws Exception {
        String event = record.value();
        Map<String, String> map = MAPPER.readValue(event, new TypeReference<Map<String, String>>() {
        });
        if (ROBOT_CREATED_EVENT.equals(map.get("event"))) {
            if (!verify(ROBOT_CREATED_EVENT, event, record)) {
                return null;
            }
            return new RobotCreatedEvent(
                    UUID.fromString(map.get("id")),
                    UUID.fromString(map.get("robot_id")),
                    map.get("robot_name"),
                    map.get("robot_url"),
                    map.get("jar_sha256")
            );
        }
        return null;
    }
}
