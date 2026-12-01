package robocode;

/** Interactive mouse event (headless engine: never fired). */
public abstract class MouseEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final java.awt.event.MouseEvent sourceEvent;

    public MouseEvent(java.awt.event.MouseEvent sourceEvent) {
        this.sourceEvent = sourceEvent;
    }

    public java.awt.event.MouseEvent getSourceEvent() {
        return sourceEvent;
    }
}
