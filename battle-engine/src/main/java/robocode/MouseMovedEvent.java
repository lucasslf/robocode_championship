package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseMovedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseMovedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
