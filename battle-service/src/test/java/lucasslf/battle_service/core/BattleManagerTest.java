package lucasslf.battle_service.core;

import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.infra.KafkaSender;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BattleManagerTest {

    @Mock
    RobotRepository robotRepository;

    @Mock
    KafkaSender messageSender;

    private BattleManager manager() {
        BattleManager manager = new BattleManager();
        manager.robotRepository = robotRepository;
        manager.messageSender = messageSender;
        return manager;
    }

    @Test
    @Disabled("BUG: runBattle throws NullPointerException when a robot is "
            + "missing from the repository instead of failing the battle "
            + "cleanly. Remove @Disabled to see this test fail with the NPE. "
            + "Seen in production in CI run #38 on PR #24: the consumer "
            + "joined after the RobotCreated events, the Mongo lookup came "
            + "back empty, and runBattle NPE'd on every Kafka retry. "
            + "Deliberately not fixed here; this branch is tests and CI only.")
    void missingRobotFailsCleanlyInsteadOfThrowing() {
        when(robotRepository.findAllById(any())).thenReturn(Collections.emptyList());
        Battle battle = new Battle(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID());

        assertDoesNotThrow(() -> manager().runBattle(battle));
        verifyNoInteractions(messageSender);
    }
}
