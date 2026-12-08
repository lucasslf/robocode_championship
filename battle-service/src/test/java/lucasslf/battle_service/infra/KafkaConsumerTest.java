package lucasslf.battle_service.infra;

import lucasslf.battle_service.event.BattleCreatedEvent;
import lucasslf.battle_service.event.RobotCreatedEvent;
import lucasslf.battle_service.service.BattleService;
import lucasslf.battle_service.service.RobotService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.support.Acknowledgment;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KafkaConsumerTest {

    @Mock
    BattleService battleService;

    @Mock
    RobotService robotService;

    @Mock
    Acknowledgment acknowledgment;

    // Throwaway test keypairs (F3): producers sign with their
    // own Ed25519 private key; the consumer holds public keys.
    private static final Map<String, String> PRIVATE_KEYS = Map.of(
            "championship-service",
            "Y0KN1cE5ECLLP9UvB_NFgvFIMOf-jdgapWm7SAMDuD8",
            "battle-service",
            "qUee1F3KNaqKV478qV8V9ekJuPRh1uMrY527VfV8tmA",
            "robot-service",
            "1xyTLIdN55vuZv_gSqXY3vTkYHasY4TgA5Yf6N_1fMU");
    private static final Map<String, String> PUBLIC_KEYS = Map.of(
            "championship-service",
            "-UpNiIplEoMmBeml6OJ94m6IsNeas2GziwFPap0GcbQ",
            "battle-service",
            "iNhAJHirWmbV2dUQzSisxOCuOk_7coF0-tPBkgawX7s",
            "robot-service",
            "lVGbjddBjFjMyqGknJgVErCEM-Y6jyi9V9h-_q6IH8A");

    private static EventSigning.Config verifyConfig() {
        EventSigning.Config config = new EventSigning.Config();
        config.publicKeys = PUBLIC_KEYS;
        return config;
    }

    private KafkaConsumer consumer() {
        KafkaConsumer consumer = new KafkaConsumer(
                robotService, battleService);
        consumer.signingConfig = verifyConfig();
        return consumer;
    }

    private ConsumerRecord<String, String> signed(
            String topic, String json, String keyId) {
        ProducerRecord<String, String> produced =
                new ProducerRecord<>(topic, json);
        EventSigning.Config producer = new EventSigning.Config();
        producer.privateKeySeed = PRIVATE_KEYS.get(keyId);
        EventSigning.sign(produced, keyId, producer);
        ConsumerRecord<String, String> record =
                new ConsumerRecord<>(topic, 0, 0L, null, json);
        produced.headers().forEach(h -> record.headers().add(h));
        return record;
    }

    private ConsumerRecord<String, String> unsigned(
            String topic, String json) {
        return new ConsumerRecord<>(topic, 0, 0L, null, json);
    }

    @Test
    void battleCreatedDispatchesToBattleService() throws Exception {
        UUID id = UUID.randomUUID();
        UUID battleId = UUID.randomUUID();
        UUID championshipId = UUID.randomUUID();
        UUID robot1 = UUID.randomUUID();
        UUID robot2 = UUID.randomUUID();
        String json = "{\"id\":\"" + id + "\""
                + ",\"battle_id\":\"" + battleId + "\""
                + ",\"championship_id\":\"" + championshipId + "\""
                + ",\"robot_1\":\"" + robot1 + "\""
                + ",\"robot_2\":\"" + robot2 + "\""
                + ",\"event\":\"BattleCreated\"}";

        consumer().listenToBattleEvents(signed(
                "robot-championship.championships", json,
                "championship-service"), acknowledgment);

        ArgumentCaptor<BattleCreatedEvent> captor =
                ArgumentCaptor.forClass(BattleCreatedEvent.class);
        verify(battleService).handle(captor.capture(), any());
        BattleCreatedEvent event = captor.getValue();
        assertEquals(id, event.getId());
        assertEquals(battleId, event.getBattleId());
        assertEquals(championshipId, event.getChampionshipId());
        assertEquals(robot1, event.getRobot1());
        assertEquals(robot2, event.getRobot2());
        assertEquals(1, event.getAttempt());
        verifyNoInteractions(robotService);
        // Durable ack: not acked on dispatch/queue-submit; the
        // callback handed to BattleService acks only after the
        // terminal signal is sent.
        verify(acknowledgment, never()).acknowledge();
        ArgumentCaptor<Runnable> ackCaptor =
                ArgumentCaptor.forClass(Runnable.class);
        verify(battleService).handle(any(), ackCaptor.capture());
        ackCaptor.getValue().run();
        verify(acknowledgment).acknowledge();
    }

    @Test
    void battleCreatedWithEntryUrlsDispatchesUrls() throws Exception {
        // Slice 5: private-ladder entries are specific versions; the
        // jar URLs travel with BattleCreated.
        String json = "{\"id\":\"" + UUID.randomUUID() + "\""
                + ",\"battle_id\":\"" + UUID.randomUUID() + "\""
                + ",\"championship_id\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_2\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1_url\":\"http://robot-service:8080/_uploads/robots/A_0.9.jar\""
                + ",\"robot_2_url\":\"http://robot-service:8080/_uploads/robots/B_2.0.jar\""
                + ",\"robot_1_name\":\"A\""
                + ",\"robot_2_name\":\"B\""
                + ",\"rounds\":10"
                + ",\"attempt\":2"
                + ",\"robot_1_jar_sha256\":\"" + "a".repeat(64) + "\""
                + ",\"robot_2_jar_sha256\":\"" + "b".repeat(64) + "\""
                + ",\"event\":\"BattleCreated\"}";

        consumer().listenToBattleEvents(signed(
                "robot-championship.championships", json,
                "championship-service"), acknowledgment);

        ArgumentCaptor<BattleCreatedEvent> captor =
                ArgumentCaptor.forClass(BattleCreatedEvent.class);
        verify(battleService).handle(captor.capture(), any());
        assertEquals("http://robot-service:8080/_uploads/robots/A_0.9.jar",
                captor.getValue().getRobot1Url());
        assertEquals("http://robot-service:8080/_uploads/robots/B_2.0.jar",
                captor.getValue().getRobot2Url());
        assertEquals("A", captor.getValue().getRobot1Name());
        assertEquals(10, captor.getValue().getRounds());
        assertEquals(2, captor.getValue().getAttempt());
        assertEquals("a".repeat(64), captor.getValue().getRobot1JarSha256());
        assertEquals("b".repeat(64), captor.getValue().getRobot2JarSha256());
    }

    @Test
    void robotCreatedDispatchesToRobotService() throws Exception {
        UUID id = UUID.randomUUID();
        UUID robotId = UUID.randomUUID();
        String json = "{\"id\":\"" + id + "\""
                + ",\"robot_id\":\"" + robotId + "\""
                + ",\"robot_name\":\"SmokeBotA\""
                + ",\"robot_url\":\"http://localhost:8080/_uploads/robots/smoke.SmokeBotA_1.0.jar\""
                + ",\"jar_sha256\":\"" + "c".repeat(64) + "\""
                + ",\"event\":\"RobotCreated\"}";

        consumer().listenToRobotsEvents(signed(
                "robot-championship.robots", json, "robot-service"),
                acknowledgment);

        ArgumentCaptor<RobotCreatedEvent> captor =
                ArgumentCaptor.forClass(RobotCreatedEvent.class);
        verify(robotService).handle(captor.capture());
        RobotCreatedEvent event = captor.getValue();
        assertEquals(id, event.getId());
        assertEquals(robotId, event.getRobotId());
        assertEquals("SmokeBotA", event.getRobotName());
        assertEquals("http://localhost:8080/_uploads/robots/smoke.SmokeBotA_1.0.jar",
                event.getRobotURL());
        assertEquals("c".repeat(64), event.getJarSha256());
        verifyNoInteractions(battleService);
    }

    @Test
    void unknownChampionshipEventIsIgnored() throws Exception {
        consumer().listenToBattleEvents(unsigned(
                "robot-championship.championships",
                "{\"id\":\"" + UUID.randomUUID()
                        + "\",\"event\":\"BattleFinished\"}"),
                acknowledgment);

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void unknownRobotEventIsIgnored() throws Exception {
        consumer().listenToRobotsEvents(unsigned(
                "robot-championship.robots",
                "{\"id\":\"" + UUID.randomUUID()
                        + "\",\"event\":\"RobotDeleted\"}"),
                acknowledgment);

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void forgedBattleCreatedIsRejected() throws Exception {
        String json = "{\"id\":\"" + UUID.randomUUID() + "\""
                + ",\"battle_id\":\"" + UUID.randomUUID() + "\""
                + ",\"championship_id\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_2\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1_url\":\"http://evil.example/x.jar\""
                + ",\"rounds\":100000"
                + ",\"event\":\"BattleCreated\"}";

        // Unsigned injection on the topic: rejected, never run.
        consumer().listenToBattleEvents(unsigned(
                "robot-championship.battles", json), acknowledgment);
        // Signed by the wrong service's key: also rejected.
        consumer().listenToBattleEvents(signed(
                "robot-championship.battles", json, "robot-service"),
                acknowledgment);

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void signedBattleCreatedWithUnboundedRoundsIsRejected()
            throws Exception {
        String json = "{\"id\":\"" + UUID.randomUUID() + "\""
                + ",\"battle_id\":\"" + UUID.randomUUID() + "\""
                + ",\"championship_id\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_2\":\"" + UUID.randomUUID() + "\""
                + ",\"rounds\":100000"
                + ",\"event\":\"BattleCreated\"}";

        consumer().listenToBattleEvents(signed(
                "robot-championship.battles", json,
                "championship-service"), acknowledgment);

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void signedBattleCreatedWithUnboundedAttemptIsRejected()
            throws Exception {
        // Retry attempts are capped; a signed-but-buggy producer
        // must not mint attempt numbers past the ceiling.
        String json = "{\"id\":\"" + UUID.randomUUID() + "\""
                + ",\"battle_id\":\"" + UUID.randomUUID() + "\""
                + ",\"championship_id\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_2\":\"" + UUID.randomUUID() + "\""
                + ",\"attempt\":11"
                + ",\"event\":\"BattleCreated\"}";

        consumer().listenToBattleEvents(signed(
                "robot-championship.battles", json,
                "championship-service"), acknowledgment);

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void malformedJsonIsSkippedAsPoison() {
        // Poison-message policy: logged and skipped, never thrown
        // into the listener container to stall/redeliver forever.
        assertDoesNotThrow(
                () -> consumer().listenToBattleEvents(unsigned(
                        "robot-championship.championships", "not json"),
                        acknowledgment));
        assertDoesNotThrow(
                () -> consumer().listenToBattleEvents(unsigned(
                        "robot-championship.battles", "not json"),
                        acknowledgment));
        assertDoesNotThrow(
                () -> consumer().listenToRobotsEvents(unsigned(
                        "robot-championship.robots", "not json"),
                        acknowledgment));
    }

    @Test
    void battleDispatchFailureIsNotAcked() throws Exception {
        // A failure before queueing must not ack: Kafka redelivers
        // instead of the battle vanishing as a phantom pending.
        String json = "{\"id\":\"" + UUID.randomUUID() + "\""
                + ",\"battle_id\":\"" + UUID.randomUUID() + "\""
                + ",\"championship_id\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_1\":\"" + UUID.randomUUID() + "\""
                + ",\"robot_2\":\"" + UUID.randomUUID() + "\""
                + ",\"event\":\"BattleCreated\"}";
        doThrow(new RuntimeException("db down"))
                .when(battleService).handle(any(), any());

        assertDoesNotThrow(() -> consumer().listenToBattleEvents(
                signed("robot-championship.battles", json,
                        "championship-service"), acknowledgment));

        verify(acknowledgment, never()).acknowledge();
    }
}
