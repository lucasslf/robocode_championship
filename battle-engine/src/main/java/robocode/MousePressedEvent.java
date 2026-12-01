package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MousePressedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MousePressedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
