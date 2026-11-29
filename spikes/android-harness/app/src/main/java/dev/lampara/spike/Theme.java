package dev.lampara.spike;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.TextView;

/**
 * Lampara's console look (DESIGN: catalog sleeve): matte black, white hairlines, wide light
 * tracked caps for names and numbers, mono for terminal text, and five code colours that carry
 * state instead of words.
 */
final class Theme {
    private Theme() {}

    static final int GROUND = Color.rgb(9, 9, 9);
    static final int SURFACE = Color.rgb(17, 17, 17);
    static final int HAIRLINE = Color.argb(46, 255, 255, 255);
    /** Outlines of floating controls, which need to hold their edge over text. */
    static final int HAIRLINE_STRONG = Color.argb(110, 255, 255, 255);
    /** Pressed-state ripple. */
    static final int PRESS = Color.argb(40, 255, 255, 255);
    static final int INK = Color.rgb(242, 242, 242);
    /** Program output: one step quieter than what the developer typed. */
    static final int OUTPUT = Color.rgb(206, 206, 206);
    /** Secondary text: 6.4:1 on the ground. */
    static final int DIM = Color.rgb(140, 140, 140);

    // The code colours. Each means one thing, everywhere.
    static final int CODE_IDLE = Color.rgb(64, 64, 64);
    static final int CODE_RUNNING = Color.rgb(232, 194, 27);
    static final int CODE_OK = INK;
    static final int CODE_FAILED = Color.rgb(222, 64, 48);
    static final int CODE_SYSTEM = Color.rgb(52, 98, 214);
    /** CODE_FAILED lifted for text on the surface (6.9:1; the code colour is 4.4:1). */
    static final int CODE_FAILED_TEXT = Color.rgb(255, 110, 96);
    /** CODE_SYSTEM lifted for text on dark surfaces (4.5:1 and above on SURFACE). */
    static final int CODE_SYSTEM_LIGHT = Color.rgb(122, 160, 255);

    private static Typeface wide;

    /** Archivo at its widest, light: the catalog's engraved caps (bundled, SIL OFL). */
    static Typeface wide(Context c) {
        if (wide == null) {
            try {
                wide = new Typeface.Builder(c.getAssets(), "fonts/archivo-variable.ttf")
                        .setFontVariationSettings("'wdth' 125, 'wght' 380")
                        .build();
            } catch (RuntimeException e) {
                wide = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL);
            }
        }
        return wide;
    }

    static final Typeface MONO = Typeface.MONOSPACE;

    /** Small tracked caps: wordmark, entry numbers, labels. */
    static void caps(TextView t, Context c, float sp) {
        t.setTypeface(wide(c));
        t.setTextSize(sp);
        t.setLetterSpacing(0.22f);
        t.setAllCaps(true);
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
