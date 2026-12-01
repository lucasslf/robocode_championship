package robocode;

/** Fired when a custom condition (see {@link Condition}) becomes true. */
public class CustomEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final Condition condition;

    public CustomEvent(Condition condition) {
        this(condition, condition.getPriority());
    }

    public CustomEvent(Condition condition, int priority) {
        this.condition = condition;
        setPriority(priority);
    }

    public Condition getCondition() {
        return condition;
    }

    @Override
    int getDefaultPriority() {
        return 80;
    }

    @Override
    public final int compareTo(Event event) {
        return super.compareTo(event);
    }

    @Override
    boolean isCriticalEvent() {
        return true;
    }

    @Override
    public final int getPriority() {
        return super.getPriority();
    }
}
