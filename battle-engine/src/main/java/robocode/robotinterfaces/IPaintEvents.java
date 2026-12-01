package robocode.robotinterfaces;

import java.awt.Graphics2D;

/** Paint event callback. Headless engine: never fired (getGraphics() is null). */
public interface IPaintEvents {
    void onPaint(Graphics2D g);
}
