package lucasslf.battle_engine.test;

import java.util.List;

import robocode.AdvancedRobot;
import robocode.Condition;
import robocode.CustomEvent;
import robocode.Event;
import robocode.ScannedRobotEvent;
import robocode.StatusEvent;

/**
 * Pins getAllEvents() contents (real-bot-compat fix): polled from
 * onStatus on the original engine it returns the current turn's
 * events — scans, custom events, hits — but never the StatusEvent
 * itself, ordered by priority (AllEventsProbe: with
 * ScannedRobotEvent raised to 90, [ScannedRobotEvent, CustomEvent]).
 * jrm.Test0 polls it every turn for its scan + gunCool trigger;
 * ours listed the status and never the custom events, so it never
 * fired. Custom conditions are therefore tested at dispatch start
 * and satisfied ones join the batch.
 */
public class AllEventsRobot extends AdvancedRobot {

    public boolean sawStatus;
    public boolean sawCustom;
    public boolean sawScanAndCustom;
    public boolean scanBeforeCustom = true;
    public boolean sawSelfInAllEvents;
    public boolean sawDuplicateCustomTime;
    private final java.util.Set<Long> customTimes = new java.util.HashSet<>();
    private boolean setupDone;

    @Override
    public void run() {
        // Return immediately, like Test0; setup in first onStatus.
    }

    @Override
    public void onStatus(StatusEvent e) {
        if (!setupDone) {
            setupDone = true;
            setEventPriority("ScannedRobotEvent", 90);
            addCustomEvent(new Condition("gunCool") {
                @Override
                public boolean test() {
                    return getGunHeat() == 0;
                }
            });
            setTurnRadarRight(360);
        }
        List<Event> events = getAllEvents();
        int scanIndex = -1;
        int customIndex = -1;
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            if (event instanceof StatusEvent) {
                sawStatus = true;
            } else if (event instanceof ScannedRobotEvent) {
                scanIndex = i;
            } else if (event instanceof CustomEvent) {
                sawCustom = true;
                customIndex = i;
            }
        }
        if (scanIndex >= 0 && customIndex >= 0) {
            sawScanAndCustom = true;
            if (scanIndex > customIndex) {
                scanBeforeCustom = false;
            }
        }
        setInterruptible(false);
        execute();
        setTurnRadarRight(360);
    }

    @Override
    public void onScannedRobot(ScannedRobotEvent e) {
        // getAllEvents is the remaining queue: the event being
        // dispatched is no longer listed (probe-proven 2026-12-02).
        for (Event event : getAllEvents()) {
            if (event == e) {
                sawSelfInAllEvents = true;
            }
        }
    }

    @Override
    public void onCustomEvent(CustomEvent e) {
        for (Event event : getAllEvents()) {
            if (event == e) {
                sawSelfInAllEvents = true;
            }
        }
        if (!customTimes.add(e.getTime())) {
            sawDuplicateCustomTime = true;
        }
    }
}
