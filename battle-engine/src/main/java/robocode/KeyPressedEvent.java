package robocode;

/** Interactive key event (headless engine: never fired). */
public final class KeyPressedEvent extends KeyEvent {

    private static final long serialVersionUID = 1L;

    public KeyPressedEvent(java.awt.event.KeyEvent sourceEvent) {
        super(sourceEvent);
    }
}
