package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseExitedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseExitedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
