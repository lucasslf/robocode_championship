package robocode;

/** Interactive key event (headless engine: never fired). */
public final class KeyTypedEvent extends KeyEvent {

    private static final long serialVersionUID = 1L;

    public KeyTypedEvent(java.awt.event.KeyEvent sourceEvent) {
        super(sourceEvent);
    }
}
