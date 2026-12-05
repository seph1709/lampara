package dev.lampara.spike;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/**
 * Hairline icons drawn as paths on a 24-unit grid, one stroke weight throughout, in the world's
 * white plot ink. No glyphs stand in for icons.
 */
final class Icons extends Drawable {
    enum Kind { MENU, SEND, UP, DOWN, LEFT, RIGHT, LATEST, MORE, PLUS, SETTINGS }

    private final Kind kind;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    Icons(Kind kind, int color, float strokePx) {
        this.kind = kind;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(strokePx);
        paint.setStrokeCap(Paint.Cap.ROUND); // as the design's stroke icons
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(color);
    }

    void setColor(int color) {
        paint.setColor(color);
        invalidateSelf();
    }

    @Override
    protected void onBoundsChange(Rect b) {
        float s = Math.min(b.width(), b.height()) / 24f;
        float ox = b.left + (b.width() - 24 * s) / 2f, oy = b.top + (b.height() - 24 * s) / 2f;
        path.reset();
        switch (kind) {
            case MENU: // three ruled lines, as on the catalog's index buttons
                line(ox, oy, s, 5, 7, 19, 7);
                line(ox, oy, s, 5, 12, 19, 12);
                line(ox, oy, s, 5, 17, 19, 17);
                break;
            case SEND: // arrow pointing right, into the shell
                line(ox, oy, s, 5, 12, 18, 12);
                line(ox, oy, s, 13, 7, 18, 12);
                line(ox, oy, s, 13, 17, 18, 12);
                break;
            case UP:
                chevron(ox, oy, s, 7, 14, 12, 9, 17, 14);
                break;
            case DOWN:
                chevron(ox, oy, s, 7, 10, 12, 15, 17, 10);
                break;
            case LEFT:
                chevron(ox, oy, s, 14, 7, 9, 12, 14, 17);
                break;
            case RIGHT:
                chevron(ox, oy, s, 10, 7, 15, 12, 10, 17);
                break;
            case LATEST: // down arrow onto a baseline: back to the newest output
                line(ox, oy, s, 12, 5, 12, 15);
                chevron(ox, oy, s, 8, 11, 12, 15, 16, 11);
                line(ox, oy, s, 6, 19, 18, 19);
                break;
            case MORE: // three dots, one above the other
                for (float y : new float[] {5, 12, 19}) path.addCircle(ox + 12 * s, oy + y * s, s, Path.Direction.CW);
                break;
            case PLUS:
                line(ox, oy, s, 12, 5, 12, 19);
                line(ox, oy, s, 5, 12, 19, 12);
                break;
            case SETTINGS: // two sliders
                line(ox, oy, s, 4, 7, 20, 7);
                line(ox, oy, s, 4, 17, 20, 17);
                path.addCircle(ox + 9 * s, oy + 7 * s, 2 * s, Path.Direction.CW);
                path.addCircle(ox + 15 * s, oy + 17 * s, 2 * s, Path.Direction.CW);
                break;
        }
    }

    private void line(float ox, float oy, float s, float x1, float y1, float x2, float y2) {
        path.moveTo(ox + x1 * s, oy + y1 * s);
        path.lineTo(ox + x2 * s, oy + y2 * s);
    }

    private void chevron(float ox, float oy, float s, float x1, float y1, float x2, float y2, float x3, float y3) {
        path.moveTo(ox + x1 * s, oy + y1 * s);
        path.lineTo(ox + x2 * s, oy + y2 * s);
        path.lineTo(ox + x3 * s, oy + y3 * s);
    }

    @Override
    public void draw(Canvas canvas) {
        canvas.drawPath(path, paint);
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        paint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
