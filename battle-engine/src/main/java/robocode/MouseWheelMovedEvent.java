package robocode;

/** Interactive mouse event (headless engine: never fired). */
public final class MouseWheelMovedEvent extends MouseEvent {

    private static final long serialVersionUID = 1L;

    public MouseWheelMovedEvent(java.awt.event.MouseEvent sourceEvent) {
        super(sourceEvent);
    }
}
