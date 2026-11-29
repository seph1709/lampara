package dev.lampara.spike;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/**
 * The hairline under the top bar, which doubles as the progress of long work: it fills for a
 * download (whose size is known), and a short segment travels along it for work of unknown
 * length (backup, restore). Idle, it is just the hairline. No numbers to read at a glance.
 */
final class ProgressLine extends View {
    /** Idle (NaN), indeterminate (negative), or a fraction 0..1. */
    private float fraction = Float.NaN;
    private final Paint line = new Paint();
    private final Paint fill = new Paint();

    ProgressLine(Context c) {
        super(c);
        line.setColor(Theme.HAIRLINE);
        fill.setColor(Theme.CODE_SYSTEM_LIGHT);
    }

    /** f in 0..1 fills; f < 0 shows work of unknown length; NaN returns to the hairline. */
    void set(float f) {
        fraction = f;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawRect(0, h - Math.max(1, h / 4f), w, h, line);
        if (Float.isNaN(fraction)) return;
        if (fraction >= 0) {
            c.drawRect(0, 0, w * Math.min(1f, fraction), h, fill);
            return;
        }
        // A segment a quarter of the width, crossing in 1.2 s, linear (constant motion).
        float seg = w / 4f;
        float t = (SystemClock.uptimeMillis() % 1200) / 1200f;
        float x = -seg + (w + seg) * t;
        c.drawRect(Math.max(0, x), 0, Math.min(w, x + seg), h, fill);
        postInvalidateOnAnimation();
    }
}
