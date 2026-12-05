package lucasslf.battle_engine;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.Image;
import java.awt.Paint;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.Stroke;
import java.awt.font.FontRenderContext;
import java.awt.font.GlyphVector;
import java.awt.geom.AffineTransform;
import java.awt.geom.Arc2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.BufferedImageOp;
import java.awt.image.ImageObserver;
import java.awt.image.RenderedImage;
import java.awt.image.renderable.RenderableImage;
import java.text.AttributedCharacterIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Graphics2D handed to robots (getGraphics() and onPaint). Common
 * drawing operations are captured as bounded JSON paint ops in
 * battlefield coordinates (origin bottom-left, y up — the same
 * coordinates robots use for positions) for the recording schema
 * v2 paint event; everything else delegates to a throwaway image
 * so arbitrary Graphics2D calls keep working. See
 * docs/recording-schema.md.
 */
final class CapturingGraphics2D extends Graphics2D {

    static final int MAX_OPS_PER_EVENT = 100;
    static final int MAX_TEXT_CHARS = 128;
    static final int MAX_POINTS = 64;
    // Issue #152: exactly the bound RecordingValidator enforces on
    // every numeric paint field (points included). Ops outside it
    // are dropped at capture instead of invalidating the battle.
    static final double MAX_COORD = 10_000;

    /** Shared op sink for one robot; flushed by RobotHost. */
    static final class PaintBuffer {
        final List<String> ops = new ArrayList<>();
        long totalOps;

        synchronized boolean add(String op) {
            if (ops.size() >= MAX_OPS_PER_EVENT
                    || totalOps >= RobotHost.MAX_PAINT_OPS_PER_BATTLE) {
                return false;
            }
            ops.add(op);
            totalOps++;
            return true;
        }

        synchronized List<String> drain() {
            if (ops.isEmpty()) {
                return List.of();
            }
            List<String> out = List.copyOf(ops);
            ops.clear();
            return out;
        }

        synchronized boolean exhausted() {
            return totalOps >= RobotHost.MAX_PAINT_OPS_PER_BATTLE;
        }
    }

    private final Graphics2D delegate;
    private final PaintBuffer buffer;

    CapturingGraphics2D(PaintBuffer buffer) {
        this.buffer = buffer;
        this.delegate = new BufferedImage(1, 1,
                BufferedImage.TYPE_INT_ARGB).createGraphics();
    }

    private CapturingGraphics2D(PaintBuffer buffer, Graphics2D delegate) {
        this.buffer = buffer;
        this.delegate = delegate;
    }

    static String colorJson(Color color) {
        if (color == null) {
            return null;
        }
        return String.format("#%02x%02x%02x",
                color.getRed(), color.getGreen(), color.getBlue());
    }

    private String style() {
        StringBuilder sb = new StringBuilder();
        String color = colorJson(delegate.getColor());
        if (color != null) {
            sb.append(",\"color\":").append(Json.string(color));
        }
        if (delegate.getStroke() instanceof BasicStroke stroke
                && stroke.getLineWidth() != 1.0f
                && Float.isFinite(stroke.getLineWidth())) {
            sb.append(",\"width\":").append(Json.number(
                    Math.min(stroke.getLineWidth(), MAX_COORD)));
        }
        return sb.toString();
    }

    private static boolean inBounds(double... values) {
        for (double value : values) {
            if (!Double.isFinite(value)
                    || Math.abs(value) > MAX_COORD) {
                return false;
            }
        }
        return true;
    }

    private Point2D point(double x, double y) {
        return delegate.getTransform().transform(
                new Point2D.Double(x, y), null);
    }

    private void line(double x1, double y1, double x2, double y2) {
        Point2D a = point(x1, y1);
        Point2D b = point(x2, y2);
        if (!inBounds(a.getX(), a.getY(), b.getX(), b.getY())) {
            return;
        }
        buffer.add("{\"op\":\"line\",\"x1\":" + Json.number(a.getX())
                + ",\"y1\":" + Json.number(a.getY())
                + ",\"x2\":" + Json.number(b.getX())
                + ",\"y2\":" + Json.number(b.getY()) + style() + "}");
    }

    private void box(String op, double x, double y, double w, double h,
                     boolean fill, double start, double extent) {
        Point2D a = point(x, y);
        Point2D b = point(x + w, y + h);
        double nx = Math.min(a.getX(), b.getX());
        double ny = Math.min(a.getY(), b.getY());
        if (!inBounds(nx, ny, Math.abs(b.getX() - a.getX()),
                Math.abs(b.getY() - a.getY()), start, extent)) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"op\":").append(Json.string(op));
        sb.append(",\"x\":").append(Json.number(nx));
        sb.append(",\"y\":").append(Json.number(ny));
        sb.append(",\"w\":").append(Json.number(Math.abs(b.getX() - a.getX())));
        sb.append(",\"h\":").append(Json.number(Math.abs(b.getY() - a.getY())));
        if (fill) {
            sb.append(",\"fill\":true");
        }
        if ("arc".equals(op)) {
            sb.append(",\"start\":").append(Json.number(start));
            sb.append(",\"extent\":").append(Json.number(extent));
        }
        sb.append(style()).append('}');
        buffer.add(sb.toString());
    }

    private void points(String op, int[] xs, int[] ys, int n, boolean fill) {
        int count = Math.min(n, Math.min(xs.length, ys.length));
        count = Math.min(count, MAX_POINTS);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"op\":").append(Json.string(op)).append(",\"points\":[");
        for (int i = 0; i < count; i++) {
            Point2D p = point(xs[i], ys[i]);
            if (!inBounds(p.getX(), p.getY())) {
                return;
            }
            if (i > 0) {
                sb.append(',');
            }
            sb.append('[').append(Json.number(p.getX())).append(',')
                    .append(Json.number(p.getY())).append(']');
        }
        sb.append(']');
        if (fill) {
            sb.append(",\"fill\":true");
        }
        sb.append(style()).append('}');
        buffer.add(sb.toString());
    }

    private void text(String text, double x, double y) {
        if (text == null) {
            return;
        }
        String clipped = text.length() > MAX_TEXT_CHARS
                ? text.substring(0, MAX_TEXT_CHARS) : text;
        Point2D p = point(x, y);
        if (!inBounds(p.getX(), p.getY())) {
            return;
        }
        buffer.add("{\"op\":\"text\",\"x\":" + Json.number(p.getX())
                + ",\"y\":" + Json.number(p.getY())
                + ",\"text\":" + Json.string(clipped) + style() + "}");
    }

    private void shape(Shape shape, boolean fill) {
        if (shape instanceof Line2D line) {
            line(line.getX1(), line.getY1(), line.getX2(), line.getY2());
        } else if (shape instanceof Rectangle2D rect) {
            box("rect", rect.getX(), rect.getY(),
                    rect.getWidth(), rect.getHeight(), fill, 0, 0);
        } else if (shape instanceof Ellipse2D ellipse) {
            box("oval", ellipse.getX(), ellipse.getY(),
                    ellipse.getWidth(), ellipse.getHeight(), fill, 0, 0);
        } else if (shape instanceof Arc2D arc) {
            box("arc", arc.getX(), arc.getY(), arc.getWidth(),
                    arc.getHeight(), fill, arc.getAngleStart(),
                    arc.getAngleExtent());
        } else if (shape instanceof Polygon polygon) {
            points("polygon", polygon.xpoints, polygon.ypoints,
                    polygon.npoints, fill);
        }
        // Other shapes are not captured (documented in the schema).
    }

    // --- captured drawing ---
    @Override public void draw(Shape s) { shape(s, false); delegate.draw(s); }
    @Override public void fill(Shape s) { shape(s, true); delegate.fill(s); }
    @Override public void drawLine(int x1, int y1, int x2, int y2) {
        line(x1, y1, x2, y2); delegate.drawLine(x1, y1, x2, y2);
    }
    @Override public void drawRect(int x, int y, int w, int h) {
        box("rect", x, y, w, h, false, 0, 0); delegate.drawRect(x, y, w, h);
    }
    @Override public void fillRect(int x, int y, int w, int h) {
        box("rect", x, y, w, h, true, 0, 0); delegate.fillRect(x, y, w, h);
    }
    @Override public void clearRect(int x, int y, int w, int h) {
        delegate.clearRect(x, y, w, h);
    }
    @Override public void drawRoundRect(int x, int y, int w, int h, int aw, int ah) {
        box("rect", x, y, w, h, false, 0, 0);
        delegate.drawRoundRect(x, y, w, h, aw, ah);
    }
    @Override public void fillRoundRect(int x, int y, int w, int h, int aw, int ah) {
        box("rect", x, y, w, h, true, 0, 0);
        delegate.fillRoundRect(x, y, w, h, aw, ah);
    }
    @Override public void drawOval(int x, int y, int w, int h) {
        box("oval", x, y, w, h, false, 0, 0); delegate.drawOval(x, y, w, h);
    }
    @Override public void fillOval(int x, int y, int w, int h) {
        box("oval", x, y, w, h, true, 0, 0); delegate.fillOval(x, y, w, h);
    }
    @Override public void drawArc(int x, int y, int w, int h, int start, int extent) {
        box("arc", x, y, w, h, false, start, extent);
        delegate.drawArc(x, y, w, h, start, extent);
    }
    @Override public void fillArc(int x, int y, int w, int h, int start, int extent) {
        box("arc", x, y, w, h, true, start, extent);
        delegate.fillArc(x, y, w, h, start, extent);
    }
    @Override public void drawPolyline(int[] xs, int[] ys, int n) {
        points("polyline", xs, ys, n, false); delegate.drawPolyline(xs, ys, n);
    }
    @Override public void drawPolygon(int[] xs, int[] ys, int n) {
        points("polygon", xs, ys, n, false); delegate.drawPolygon(xs, ys, n);
    }
    @Override public void fillPolygon(int[] xs, int[] ys, int n) {
        points("polygon", xs, ys, n, true); delegate.fillPolygon(xs, ys, n);
    }
    @Override public void drawString(String s, int x, int y) {
        text(s, x, y); delegate.drawString(s, x, y);
    }
    @Override public void drawString(String s, float x, float y) {
        text(s, x, y); delegate.drawString(s, x, y);
    }
    @Override public void drawString(AttributedCharacterIterator it, int x, int y) {
        delegate.drawString(it, x, y);
    }
    @Override public void drawString(AttributedCharacterIterator it, float x, float y) {
        delegate.drawString(it, x, y);
    }
    @Override public void drawGlyphVector(GlyphVector v, float x, float y) {
        delegate.drawGlyphVector(v, x, y);
    }

    // --- delegated state / everything else ---
    @Override public Graphics create() {
        return new CapturingGraphics2D(buffer,
                (Graphics2D) delegate.create());
    }
    @Override public void translate(int x, int y) { delegate.translate(x, y); }
    @Override public void translate(double x, double y) { delegate.translate(x, y); }
    @Override public void rotate(double theta) { delegate.rotate(theta); }
    @Override public void rotate(double theta, double x, double y) {
        delegate.rotate(theta, x, y);
    }
    @Override public void scale(double sx, double sy) { delegate.scale(sx, sy); }
    @Override public void shear(double sx, double sy) { delegate.shear(sx, sy); }
    @Override public void transform(AffineTransform tx) { delegate.transform(tx); }
    @Override public void setTransform(AffineTransform tx) { delegate.setTransform(tx); }
    @Override public AffineTransform getTransform() { return delegate.getTransform(); }
    @Override public Color getColor() { return delegate.getColor(); }
    @Override public void setColor(Color c) { delegate.setColor(c); }
    @Override public void setPaintMode() { delegate.setPaintMode(); }
    @Override public void setXORMode(Color c) { delegate.setXORMode(c); }
    @Override public Font getFont() { return delegate.getFont(); }
    @Override public void setFont(Font f) { delegate.setFont(f); }
    @Override public FontMetrics getFontMetrics(Font f) {
        return delegate.getFontMetrics(f);
    }
    @Override public Rectangle getClipBounds() { return delegate.getClipBounds(); }
    @Override public void clipRect(int x, int y, int w, int h) {
        delegate.clipRect(x, y, w, h);
    }
    @Override public void setClip(int x, int y, int w, int h) {
        delegate.setClip(x, y, w, h);
    }
    @Override public Shape getClip() { return delegate.getClip(); }
    @Override public void setClip(Shape clip) { delegate.setClip(clip); }
    @Override public void clip(Shape s) { delegate.clip(s); }
    @Override public void copyArea(int x, int y, int w, int h, int dx, int dy) {
        delegate.copyArea(x, y, w, h, dx, dy);
    }
    @Override public void dispose() { delegate.dispose(); }
    @Override public boolean drawImage(Image img, AffineTransform xform,
                                       ImageObserver obs) {
        return delegate.drawImage(img, xform, obs);
    }
    @Override public void drawImage(BufferedImage img, BufferedImageOp op,
                                    int x, int y) {
        delegate.drawImage(img, op, x, y);
    }
    @Override public void drawRenderedImage(RenderedImage img,
                                            AffineTransform xform) {
        delegate.drawRenderedImage(img, xform);
    }
    @Override public void drawRenderableImage(RenderableImage img,
                                              AffineTransform xform) {
        delegate.drawRenderableImage(img, xform);
    }
    @Override public boolean hit(Rectangle rect, Shape s, boolean onStroke) {
        return delegate.hit(rect, s, onStroke);
    }
    @Override public GraphicsConfiguration getDeviceConfiguration() {
        return delegate.getDeviceConfiguration();
    }
    @Override public void setComposite(Composite comp) {
        delegate.setComposite(comp);
    }
    @Override public void setPaint(Paint paint) { delegate.setPaint(paint); }
    @Override public Paint getPaint() { return delegate.getPaint(); }
    @Override public Composite getComposite() { return delegate.getComposite(); }
    @Override public void setStroke(Stroke s) { delegate.setStroke(s); }
    @Override public Stroke getStroke() { return delegate.getStroke(); }
    @Override public void setRenderingHint(RenderingHints.Key key, Object value) {
        delegate.setRenderingHint(key, value);
    }
    @Override public Object getRenderingHint(RenderingHints.Key key) {
        return delegate.getRenderingHint(key);
    }
    @Override public void setRenderingHints(Map<?, ?> hints) {
        delegate.setRenderingHints(hints);
    }
    @Override public void addRenderingHints(Map<?, ?> hints) {
        delegate.addRenderingHints(hints);
    }
    @Override public RenderingHints getRenderingHints() {
        return delegate.getRenderingHints();
    }
    @Override public void setBackground(Color color) {
        delegate.setBackground(color);
    }
    @Override public Color getBackground() { return delegate.getBackground(); }
    @Override public FontRenderContext getFontRenderContext() {
        return delegate.getFontRenderContext();
    }
    @Override public boolean drawImage(Image img, int x, int y,
                                       ImageObserver obs) {
        return delegate.drawImage(img, x, y, obs);
    }
    @Override public boolean drawImage(Image img, int x, int y, int w, int h,
                                       ImageObserver obs) {
        return delegate.drawImage(img, x, y, w, h, obs);
    }
    @Override public boolean drawImage(Image img, int x, int y, Color bg,
                                       ImageObserver obs) {
        return delegate.drawImage(img, x, y, bg, obs);
    }
    @Override public boolean drawImage(Image img, int x, int y, int w, int h,
                                       Color bg, ImageObserver obs) {
        return delegate.drawImage(img, x, y, w, h, bg, obs);
    }
    @Override public boolean drawImage(Image img, int dx1, int dy1, int dx2,
                                       int dy2, int sx1, int sy1, int sx2,
                                       int sy2, ImageObserver obs) {
        return delegate.drawImage(img, dx1, dy1, dx2, dy2,
                sx1, sy1, sx2, sy2, obs);
    }
    @Override public boolean drawImage(Image img, int dx1, int dy1, int dx2,
                                       int dy2, int sx1, int sy1, int sx2,
                                       int sy2, Color bg, ImageObserver obs) {
        return delegate.drawImage(img, dx1, dy1, dx2, dy2,
                sx1, sy1, sx2, sy2, bg, obs);
    }
}
