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

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KafkaConsumerTest {

    @Mock
    BattleService battleService;

    @Mock
    RobotService robotService;

    private KafkaConsumer consumer() {
        KafkaConsumer consumer = new KafkaConsumer();
        consumer.battleService = battleService;
        consumer.robotService = robotService;
        return consumer;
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

        consumer().listenToChampionshipEvents(json);

        ArgumentCaptor<BattleCreatedEvent> captor =
                ArgumentCaptor.forClass(BattleCreatedEvent.class);
        verify(battleService).handle(captor.capture());
        BattleCreatedEvent event = captor.getValue();
        assertEquals(id, event.getId());
        assertEquals(battleId, event.getBattleId());
        assertEquals(championshipId, event.getChampionshipId());
        assertEquals(robot1, event.getRobot1());
        assertEquals(robot2, event.getRobot2());
        verifyNoInteractions(robotService);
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
                + ",\"robot_1_jar_sha256\":\"" + "a".repeat(64) + "\""
                + ",\"robot_2_jar_sha256\":\"" + "b".repeat(64) + "\""
                + ",\"event\":\"BattleCreated\"}";

        consumer().listenToChampionshipEvents(json);

        ArgumentCaptor<BattleCreatedEvent> captor =
                ArgumentCaptor.forClass(BattleCreatedEvent.class);
        verify(battleService).handle(captor.capture());
        assertEquals("http://robot-service:8080/_uploads/robots/A_0.9.jar",
                captor.getValue().getRobot1Url());
        assertEquals("http://robot-service:8080/_uploads/robots/B_2.0.jar",
                captor.getValue().getRobot2Url());
        assertEquals("A", captor.getValue().getRobot1Name());
        assertEquals(10, captor.getValue().getRounds());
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

        consumer().listenToRobotsEvents(json);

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
        consumer().listenToChampionshipEvents(
                "{\"id\":\"" + UUID.randomUUID() + "\",\"event\":\"BattleFinished\"}");

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void unknownRobotEventIsIgnored() throws Exception {
        consumer().listenToRobotsEvents(
                "{\"id\":\"" + UUID.randomUUID() + "\",\"event\":\"RobotDeleted\"}");

        verifyNoInteractions(battleService, robotService);
    }

    @Test
    void malformedJsonIsSkippedAsPoison() {
        // Poison-message policy: logged and skipped, never thrown
        // into the listener container to stall/redeliver forever.
        assertDoesNotThrow(
                () -> consumer().listenToChampionshipEvents("not json"));
        assertDoesNotThrow(
                () -> consumer().listenToBattleEvents("not json"));
        assertDoesNotThrow(
                () -> consumer().listenToRobotsEvents("not json"));
    }
}
