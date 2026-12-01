package lucasslf.battle_service.service;

import lucasslf.battle_service.core.BattleManager;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.event.BattleCreatedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BattleServiceTest {

    @Mock
    BattleManager battleManager;

    @Test
    void handleRunsBattleWithTheEventRobots() {
        BattleService service = new BattleService();
        service.battleManager = battleManager;
        UUID battleId = UUID.randomUUID();
        UUID championshipId = UUID.randomUUID();
        UUID robot1 = UUID.randomUUID();
        UUID robot2 = UUID.randomUUID();

        service.handle(new BattleCreatedEvent(
                UUID.randomUUID(), battleId, championshipId, robot1, robot2));

        ArgumentCaptor<Battle> captor = ArgumentCaptor.forClass(Battle.class);
        verify(battleManager).runBattle(captor.capture());
        Battle battle = captor.getValue();
        assertEquals(battleId, battle.getId());
        assertEquals(championshipId, battle.getChampionshipId());
        assertEquals(robot1, battle.getRobot1());
        assertEquals(robot2, battle.getRobot2());
    }
}
