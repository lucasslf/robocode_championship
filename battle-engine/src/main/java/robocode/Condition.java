package robocode;

/**
 * A condition an AdvancedRobot can wait on (see
 * {@link AdvancedRobot#waitFor(Condition)} and
 * {@link AdvancedRobot#addCustomEvent(Condition)}).
 */
public abstract class Condition {

    public int priority;
    public String name;

    public Condition() {
        this("Condition", 80);
    }

    public Condition(String name) {
        this(name, 80);
    }

    public Condition(String name, int priority) {
        this.name = name;
        this.priority = priority;
    }

    public String getName() {
        return name;
    }

    public final int getPriority() {
        return priority;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setPriority(int priority) {
        this.priority = priority;
    }

    public abstract boolean test();

    public void cleanup() {
    }
}
