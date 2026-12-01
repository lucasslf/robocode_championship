package robocode;

/** Interactive key event (headless engine: never fired). */
public abstract class KeyEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final java.awt.event.KeyEvent sourceEvent;

    public KeyEvent(java.awt.event.KeyEvent sourceEvent) {
        this.sourceEvent = sourceEvent;
    }

    public java.awt.event.KeyEvent getSourceEvent() {
        return sourceEvent;
    }
}
