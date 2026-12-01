package robocode.robotinterfaces;

import robocode.CustomEvent;
import robocode.SkippedTurnEvent;

/** Advanced event callbacks. */
public interface IAdvancedEvents {
    void onSkippedTurn(SkippedTurnEvent event);

    void onCustomEvent(CustomEvent event);
}
