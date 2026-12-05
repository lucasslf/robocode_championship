package lucasslf.battle_engine.test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import robocode.AdvancedRobot;

/**
 * Pins the no-op getGraphics() (real-bot-compat fix): the old engine
 * always hands the bot a non-null Graphics2D, and real bots paint
 * into it every turn — HariSeldon died 50 times on a null one. This
 * robot calls the usual Graphics2D operations (setColor, fillRect,
 * drawString, drawOval, getFontMetrics) and records whether it got
 * through them; on the pre-fix engine the first call throws and the
 * robot thread dies, so paintedOk() stays false.
 */
public class GraphicsProbeRobot extends AdvancedRobot {

    private boolean sawNonNullGraphics;
    private boolean paintedOk;

    @Override
    public void run() {
        Graphics2D g = getGraphics();
        sawNonNullGraphics = g != null;
        if (g != null) {
            g.setColor(Color.RED);
            g.fillRect(0, 0, 10, 10);
            g.drawString("probe", 1, 1);
            g.drawOval(0, 0, 5, 5);
            g.getFontMetrics();
            g.dispose();
            paintedOk = true;
        }
        setBodyColor(Color.BLUE);
        setGunColor(Color.GREEN);
        out.println("probe-console-line");
        setDebugProperty("probe-key", "probe-value");
        while (true) {
            execute();
        }
    }

    @Override
    public void onPaint(Graphics2D g) {
        g.setColor(Color.MAGENTA);
        g.drawLine(0, 0, 100, 100);
        // Alpha + font size capture (F6).
        g.setColor(new Color(255, 0, 0, 128));
        g.setFont(new Font("SansSerif", Font.PLAIN, 20));
        g.drawString("paint-text", 10, 10);
        // Paint-phase guard (F7): gameplay calls are no-ops, so
        // this must not produce a shot.
        setFireBullet(1);
        setAhead(100);
    }

    @Override
    public void onRoundEnded(robocode.RoundEndedEvent event) {
        // Debug snapshot is after end handlers (F9); a null key
        // must not crash the round.
        setDebugProperty("end-key", "end-value");
        setDebugProperty(null, "ignored");
    }

    /** True if getGraphics() returned a non-null Graphics2D. */
    public boolean sawNonNullGraphics() {
        return sawNonNullGraphics;
    }

    /** True if the Graphics2D calls above ran without throwing. */
    public boolean paintedOk() {
        return paintedOk;
    }
}
