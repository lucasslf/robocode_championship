package lucasslf.battle_service.service;

import lucasslf.battle_service.core.BattleManager;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.event.BattleCreatedEvent;
import org.springframework.stereotype.Component;

@Component
@lucasslf.battle_service.RunnerRole
public class BattleService {

    private final BattleManager battleManager;

    public BattleService(BattleManager battleManager) {
        this.battleManager = battleManager;
    }

    public void handle(BattleCreatedEvent event) {
        handle(event, () -> { });
    }

    /**
     * {@code onTerminalSignalSent} runs only after the battle's
     * BattleFinished/BattleFailed event is durably sent; the Kafka
     * consumer passes the BattleCreated ack there so a runner
     * recreated by a deploy gets unacked battles redelivered
     * instead of losing them as phantom pendings.
     */
    public void handle(BattleCreatedEvent event,
                       Runnable onTerminalSignalSent) {
        Battle battle = new Battle(event.getBattleId(), event.getChampionshipId(), event.getRobot1(), event.getRobot2(),
                event.getRobot1Url(), event.getRobot2Url(), event.getRobot1Name(), event.getRobot2Name(),
                event.getRounds(), event.getRobot1JarSha256(),
                event.getRobot2JarSha256(), event.getAttempt());
        battleManager.runBattle(battle, onTerminalSignalSent);
    }
}
