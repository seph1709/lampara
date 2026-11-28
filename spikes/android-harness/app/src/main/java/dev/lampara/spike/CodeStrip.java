package dev.lampara.spike;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.style.ReplacementSpan;

/**
 * An entry's state as a strip of five code blocks (the catalog's coded colour strip):
 * running is a yellow block travelling the strip; done lights the first block white, failed red,
 * a system message blue. One look tells the state; nothing is spelled out twice.
 */
final class CodeStrip extends ReplacementSpan {
    enum State { RUNNING, OK, FAILED, SYSTEM }

    private static final int BLOCKS = 5;

    volatile State state;
    /** Advanced by the console's animation tick while running. */
    volatile int phase;

    private float block;
    private float gap;

    CodeStrip(State state, float blockPx) {
        this.state = state;
        this.block = blockPx;
        this.gap = Math.max(1f, blockPx * 0.45f);
    }

    float blockPx() {
        return block;
    }

    void setBlockPx(float px) {
        block = px;
        gap = Math.max(1f, px * 0.45f);
    }

    @Override
    public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
        return Math.round(BLOCKS * block + (BLOCKS - 1) * gap);
    }

    @Override
    public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
        int saved = paint.getColor();
        Paint.Style style = paint.getStyle();
        paint.setStyle(Paint.Style.FILL);
        // Centred on the x-height of the line it sits in.
        Paint.FontMetrics fm = paint.getFontMetrics();
        float cy = y + (fm.ascent + fm.descent) / 2f;
        float t = cy - block / 2f;
        State s = state;
        int lit = s == State.RUNNING ? phase % BLOCKS : 0;
        for (int i = 0; i < BLOCKS; i++) {
            float l = x + i * (block + gap);
            paint.setColor(colour(s, i, lit));
            canvas.drawRect(l, t, l + block, t + block, paint);
        }
        paint.setColor(saved);
        paint.setStyle(style);
    }

    private static int colour(State s, int i, int lit) {
        switch (s) {
            case RUNNING: return i == lit ? Theme.CODE_RUNNING : Theme.CODE_IDLE;
            case OK: return i == 0 ? Theme.CODE_OK : Theme.CODE_IDLE;
            case FAILED: return i == 0 ? Theme.CODE_FAILED : Theme.CODE_IDLE;
            default: return i == 0 ? Theme.CODE_SYSTEM : Theme.CODE_IDLE;
        }
    }
}
