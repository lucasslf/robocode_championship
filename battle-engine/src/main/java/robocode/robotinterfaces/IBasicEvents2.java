package robocode.robotinterfaces;

import robocode.BattleEndedEvent;

/** Basic events, level 2: battle ended. */
public interface IBasicEvents2 extends IBasicEvents {
    void onBattleEnded(BattleEndedEvent event);
}
