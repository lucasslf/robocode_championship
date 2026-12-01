package robocode.robotinterfaces;

import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;

/** Interactive event callbacks (keyboard/mouse). Headless engine: never fired. */
public interface IInteractiveEvents {
    void onKeyPressed(KeyEvent event);

    void onKeyReleased(KeyEvent event);

    void onKeyTyped(KeyEvent event);

    void onMouseClicked(MouseEvent event);

    void onMouseEntered(MouseEvent event);

    void onMouseExited(MouseEvent event);

    void onMousePressed(MouseEvent event);

    void onMouseReleased(MouseEvent event);

    void onMouseMoved(MouseEvent event);

    void onMouseDragged(MouseEvent event);

    void onMouseWheelMoved(MouseWheelEvent event);
}
