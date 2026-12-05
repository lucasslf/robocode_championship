package lucasslf.battle_engine.test;

import java.awt.Graphics2D;
import robocode.AdvancedRobot;

/**
 * Issue #152 probe: floods console capture (empty lines, or lines
 * crossing the per-battle budget) and paints out-of-bound ops.
 * Capture must clip/drop at exactly the validator's bounds
 * instead of recording a battle the validator then rejects.
 */
public class CaptureFloodRobot extends AdvancedRobot {

    public enum Mode { EMPTY_LINES, CLIP_AND_PAINT }

    private final Mode mode;

    public CaptureFloodRobot(Mode mode) {
        this.mode = mode;
    }

    @Override
    public void run() {
        if (mode == Mode.EMPTY_LINES) {
            for (int i = 0; i < 40_000; i++) {
                out.println();
            }
        } else {
            // 63 * (512 + newline) = 32,319 of the 32,768 budget;
            // the next 512-char line must clip to 448 chars.
            for (int i = 0; i < 63; i++) {
                out.println("x".repeat(512));
            }
            out.println("y".repeat(512));
            for (int i = 0; i < 100; i++) {
                out.println();
            }
        }
        while (true) {
            execute();
        }
    }

    @Override
    public void onPaint(Graphics2D g) {
        if (mode != Mode.CLIP_AND_PAINT) {
            return;
        }
        g.drawLine(0, 0, 20_000, 0);
        g.drawOval(-20_000, -20_000, 40_000, 40_000);
        g.drawPolygon(new int[] {0, 20_000, 10},
                new int[] {0, 10, 10}, 3);
        g.drawString("far", 20_000, 10);
        g.drawLine(0, 0, 100, 100);
    }
}
