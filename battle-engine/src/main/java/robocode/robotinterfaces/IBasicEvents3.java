package robocode.robotinterfaces;

import robocode.RoundEndedEvent;

/** Basic events, level 3: round ended. */
public interface IBasicEvents3 extends IBasicEvents2 {
    void onRoundEnded(RoundEndedEvent event);
}
