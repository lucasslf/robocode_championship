package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseClickedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseClickedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
