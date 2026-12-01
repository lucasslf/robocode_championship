package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseDraggedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseDraggedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
