package robocode;

import java.io.Serializable;

/** Fired when a teammate sends this robot a message. */
public final class MessageEvent extends Event {

    private static final long serialVersionUID = 1L;

    private final String sender;
    private final Serializable message;

    public MessageEvent(String sender, Serializable message) {
        this.sender = sender;
        this.message = message;
    }

    public String getSender() {
        return sender;
    }

    public Serializable getMessage() {
        return message;
    }

    @Override
    int getDefaultPriority() {
        return 75;
    }
}
