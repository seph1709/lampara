package dev.lampara.spike;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.TextView;

/**
 * Lampara's look: a modern developer tool lit by a lamp. Neutral surfaces (the dark theme with a
 * trace of warmth), subtle borders, one accent, the lamp's amber, the system sans for the interface and monospace for the terminal
 * and its keys. Two palettes, light (the default) and dark, chosen in Settings and applied
 * before the screen is built ({@link #apply}). The code colours carry state: running, done,
 * failed, Lampara's own.
 */
final class Theme {
    private Theme() {}

    static boolean light;

    /** The terminal's background. */
    static int GROUND;
    /** Bars and the extra keys. */
    static int SURFACE;
    /** Panels over the terminal (menus, dialogs). */
    static int RAISED;
    static int HAIRLINE;
    /** Outlines of floating controls, which need to hold their edge over text. */
    static int HAIRLINE_STRONG;
    /** Pressed state. */
    static int PRESS;
    static int INK;
    /** Program output: one step quieter than what the user typed. */
    static int OUTPUT;
    /** Secondary text: 4.5:1 or more on every surface. */
    static int DIM;
    /** Text selection in the terminal, see-through. */
    static int SELECTION;
    /** Behind a panel. */
    static int SCRIM;

    // The code colours. Each means one thing, everywhere.
    static int CODE_IDLE, CODE_RUNNING, CODE_OK, CODE_FAILED, CODE_SYSTEM;
    /** The accent as text and controls (links, "In use", switches): 4.5:1 or more. */
    static int CODE_SYSTEM_LIGHT;
    /** The failure colour as text (destructive actions): 4.5:1 or more. */
    static int CODE_FAILED_TEXT;
    /** A filled control in the accent (an armed Ctrl), and the text on it. */
    static int ACCENT_FILL, ON_ACCENT;

    /** The 16 ANSI colours, readable on this theme's ground. */
    static int[] ANSI;

    static {
        apply(true);
    }

    /** Sets every colour above for the light or the dark theme. */
    static void apply(boolean isLight) {
        light = isLight;
        if (isLight) {
            GROUND = Color.rgb(255, 255, 255);
            SURFACE = Color.rgb(246, 247, 249);
            RAISED = Color.rgb(255, 255, 255);
            HAIRLINE = Color.rgb(222, 225, 230);
            HAIRLINE_STRONG = Color.rgb(196, 201, 208);
            PRESS = Color.argb(20, 0, 0, 0);
            INK = Color.rgb(31, 35, 40);
            OUTPUT = Color.rgb(36, 41, 47);
            DIM = Color.rgb(97, 105, 114); // 5.4:1 on SURFACE
            SELECTION = Color.argb(80, 245, 165, 36);
            SCRIM = Color.argb(40, 0, 0, 0);
            CODE_IDLE = Color.rgb(208, 213, 219);
            CODE_RUNNING = Color.rgb(9, 105, 218); // blue: amber is the lamp's (Lampara's accent)
            CODE_OK = Color.rgb(26, 127, 55);
            CODE_FAILED = Color.rgb(207, 34, 46);
            // The lamp: Lampara's one accent (its messages, buttons, selection, the armed key).
            CODE_SYSTEM = Color.rgb(245, 165, 36);
            CODE_SYSTEM_LIGHT = Color.rgb(154, 88, 0); // the lamp as text: 5.7:1 on white
            CODE_FAILED_TEXT = Color.rgb(207, 34, 46); // 5.4:1 on white
            ACCENT_FILL = CODE_SYSTEM;
            ON_ACCENT = Color.rgb(31, 35, 40); // dark text on amber: 9.5:1
            ANSI = new int[] {
                Color.rgb(36, 41, 47), Color.rgb(207, 34, 46), Color.rgb(17, 99, 41), Color.rgb(125, 78, 0),
                Color.rgb(9, 105, 218), Color.rgb(130, 80, 223), Color.rgb(27, 124, 131), Color.rgb(110, 119, 129),
                Color.rgb(87, 96, 106), Color.rgb(164, 14, 38), Color.rgb(26, 127, 55), Color.rgb(99, 60, 1),
                Color.rgb(33, 139, 255), Color.rgb(164, 117, 249), Color.rgb(49, 146, 170), Color.rgb(140, 149, 159),
            };
        } else {
            // The lamp's night: dark surfaces with a trace of warmth.
            GROUND = Color.rgb(18, 17, 15);
            SURFACE = Color.rgb(26, 24, 21);
            RAISED = Color.rgb(35, 32, 28);
            HAIRLINE = Color.rgb(47, 43, 38);
            HAIRLINE_STRONG = Color.rgb(72, 66, 58);
            PRESS = Color.argb(28, 255, 255, 255);
            INK = Color.rgb(238, 232, 223);
            OUTPUT = Color.rgb(211, 204, 193);
            DIM = Color.rgb(154, 146, 135); // 6.1:1 on SURFACE
            SELECTION = Color.argb(90, 245, 165, 36);
            SCRIM = Color.argb(90, 0, 0, 0);
            CODE_IDLE = Color.rgb(62, 57, 50);
            CODE_RUNNING = Color.rgb(76, 155, 255);
            CODE_OK = Color.rgb(63, 185, 80);
            CODE_FAILED = Color.rgb(248, 81, 73);
            CODE_SYSTEM = Color.rgb(245, 165, 36);
            CODE_SYSTEM_LIGHT = Color.rgb(245, 165, 36); // 9.4:1 on SURFACE
            CODE_FAILED_TEXT = Color.rgb(255, 123, 114);
            ACCENT_FILL = CODE_SYSTEM;
            ON_ACCENT = Color.rgb(31, 35, 40);
            ANSI = new int[] {
                Color.rgb(72, 79, 88), Color.rgb(255, 123, 114), Color.rgb(63, 185, 80), Color.rgb(210, 153, 34),
                Color.rgb(88, 166, 255), Color.rgb(188, 140, 255), Color.rgb(57, 197, 207), Color.rgb(177, 186, 196),
                Color.rgb(110, 118, 129), Color.rgb(255, 161, 152), Color.rgb(86, 211, 100), Color.rgb(227, 179, 65),
                Color.rgb(121, 192, 255), Color.rgb(210, 168, 255), Color.rgb(86, 212, 221), Color.rgb(240, 246, 252),
            };
        }
    }

    /** The terminal's type: JetBrains Mono (assets/fonts, OFL), set by {@link #init}; the system
     * monospace until then (tests, previews). */
    static Typeface MONO = Typeface.MONOSPACE;
    static Typeface MONO_BOLD = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);

    /** Loads the bundled fonts once. */
    static void init(Context c) {
        if (MONO != Typeface.MONOSPACE) return;
        try {
            MONO = Typeface.createFromAsset(c.getAssets(), "fonts/JetBrainsMono-Regular.ttf");
            MONO_BOLD = Typeface.createFromAsset(c.getAssets(), "fonts/JetBrainsMono-Bold.ttf");
        } catch (RuntimeException e) {
            MONO = Typeface.MONOSPACE; // a missing asset keeps the system's
        }
    }
    static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface SANS_MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    /** Interface text: the system sans, plain case. */
    static void ui(TextView t, float sp, boolean medium) {
        t.setTypeface(medium ? SANS_MEDIUM : SANS);
        t.setTextSize(sp);
        t.setLetterSpacing(0f);
        t.setAllCaps(false);
    }

    /** A group heading in a panel: small, medium weight, secondary colour. */
    static void heading(TextView t) {
        ui(t, 12, true);
        t.setTextColor(DIM);
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
