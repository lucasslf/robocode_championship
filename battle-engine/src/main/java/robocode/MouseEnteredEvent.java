package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseEnteredEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseEnteredEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
