package robocode;

import java.io.Serializable;

/**
 * Base class of all robot events. Events sort by time first, then
 * by priority (higher priority first) — exactly as Robocode's
 * {@code Event.compareTo} does.
 */
public abstract class Event implements Comparable<Event>, Serializable {

    private static final long serialVersionUID = 1L;

    private long time;
    private int priority = getDefaultPriority();

    public Event() {
    }

    @Override
    public int compareTo(Event event) {
        long timeDiff = time - event.time;
        if (timeDiff != 0) {
            return timeDiff < 0 ? -1 : 1;
        }
        return event.getPriority() - getPriority();
    }

    public long getTime() {
        return time;
    }

    public void setTime(long time) {
        this.time = time;
    }

    public int getPriority() {
        return priority;
    }

    public final void setPriority(int priority) {
        this.priority = priority;
    }

    /** Default priority for this event type (from Robocode 1.9.3.9). */
    int getDefaultPriority() {
        return 0;
    }

    /** Critical events (death/win/round end) end the robot's turn. */
    boolean isCriticalEvent() {
        return false;
    }
}
