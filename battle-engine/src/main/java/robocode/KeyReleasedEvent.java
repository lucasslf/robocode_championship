package robocode;

/** Interactive key event (headless engine: never fired). */
public final class KeyReleasedEvent extends KeyEvent {

    private static final long serialVersionUID = 1L;

    public KeyReleasedEvent(java.awt.event.KeyEvent sourceEvent) {
        super(sourceEvent);
    }
}
