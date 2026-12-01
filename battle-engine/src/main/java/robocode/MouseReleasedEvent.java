package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseReleasedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseReleasedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
