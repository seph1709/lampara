package dev.lampara.spike;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.TextView;

/**
 * Lampara's look (DESIGN.md): quiet and neutral, a developer tool with no brand colour. Zinc
 * greys, cards a step lighter than the ground, the primary button in the ink colour, the
 * system sans for the interface and JetBrains Mono for the terminal and its keys. Two
 * palettes, dark (the default) and light, chosen in Settings and applied before the screen is
 * built ({@link #apply}). Green says running; red says failed or destructive.
 */
final class Theme {
    private Theme() {}

    static boolean light;

    /** The terminal's and Home's background. */
    static int GROUND;
    /** Bars. */
    static int SURFACE;
    /** Cards, panels over the terminal (menus, dialogs) and the keys' row. */
    static int RAISED;
    /** A key, a secondary button, the shown session's chip: a step above RAISED. */
    static int KEY;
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
    /** Quieter still: prompts in a preview, chevrons (3:1, never body text). */
    static int FAINT;
    /** Text selection in the terminal, see-through. */
    static int SELECTION;
    /** Behind a panel. */
    static int SCRIM;

    // The code colours. Each means one thing, everywhere.
    static int CODE_IDLE, CODE_RUNNING, CODE_OK, CODE_FAILED, CODE_SYSTEM;
    /** Links and Lampara's own notes as text ("In use"): 4.5:1 or more. */
    static int CODE_SYSTEM_LIGHT;
    /** The failure colour as text (destructive actions): 4.5:1 or more. */
    static int CODE_FAILED_TEXT;
    /** The primary control (Open terminal, an armed Ctrl), and the text on it. */
    static int ACCENT_FILL, ON_ACCENT;
    /** The "Running" pill: its text and its fill. */
    static int RUNNING_TEXT, RUNNING_FILL;

    /** The 16 ANSI colours, readable on this theme's ground. */
    static int[] ANSI;

    static {
        apply(false);
    }

    /** Sets every colour above for the light or the dark theme. */
    static void apply(boolean isLight) {
        light = isLight;
        if (isLight) {
            GROUND = Color.rgb(255, 255, 255);
            SURFACE = Color.rgb(255, 255, 255);
            RAISED = Color.rgb(244, 244, 245); // zinc-100
            KEY = Color.rgb(228, 228, 231); // zinc-200
            HAIRLINE = Color.rgb(228, 228, 231);
            HAIRLINE_STRONG = Color.rgb(212, 212, 216);
            PRESS = Color.argb(20, 0, 0, 0);
            INK = Color.rgb(24, 24, 27); // zinc-900
            OUTPUT = Color.rgb(39, 39, 42);
            DIM = Color.rgb(82, 82, 91); // zinc-600: 7.0:1 on RAISED
            FAINT = Color.rgb(113, 113, 122);
            SELECTION = Color.argb(70, 37, 99, 235);
            SCRIM = Color.argb(60, 0, 0, 0);
            CODE_IDLE = Color.rgb(212, 212, 216);
            CODE_RUNNING = Color.rgb(22, 163, 74);
            CODE_OK = Color.rgb(22, 163, 74);
            CODE_FAILED = Color.rgb(220, 38, 38);
            CODE_SYSTEM = Color.rgb(37, 99, 235);
            CODE_SYSTEM_LIGHT = Color.rgb(37, 99, 235); // 5.2:1 on white
            CODE_FAILED_TEXT = Color.rgb(185, 28, 28); // 6.5:1 on white
            ACCENT_FILL = INK;
            ON_ACCENT = Color.rgb(255, 255, 255);
            RUNNING_TEXT = Color.rgb(21, 128, 61); // 5.0:1 on its fill
            RUNNING_FILL = Color.rgb(220, 252, 231);
            ANSI = new int[] {
                Color.rgb(39, 39, 42), Color.rgb(207, 34, 46), Color.rgb(17, 99, 41), Color.rgb(125, 78, 0),
                Color.rgb(9, 105, 218), Color.rgb(130, 80, 223), Color.rgb(27, 124, 131), Color.rgb(113, 113, 122),
                Color.rgb(82, 82, 91), Color.rgb(164, 14, 38), Color.rgb(26, 127, 55), Color.rgb(99, 60, 1),
                Color.rgb(33, 139, 255), Color.rgb(164, 117, 249), Color.rgb(49, 146, 170), Color.rgb(161, 161, 170),
            };
        } else {
            GROUND = Color.rgb(15, 15, 16);
            SURFACE = Color.rgb(15, 15, 16);
            RAISED = Color.rgb(24, 24, 27); // zinc-900
            KEY = Color.rgb(39, 39, 42); // zinc-800
            HAIRLINE = Color.rgb(39, 39, 42);
            HAIRLINE_STRONG = Color.rgb(63, 63, 70);
            PRESS = Color.argb(28, 255, 255, 255);
            INK = Color.rgb(237, 237, 239);
            OUTPUT = Color.rgb(212, 212, 216);
            DIM = Color.rgb(161, 161, 170); // zinc-400: 7.0:1 on RAISED
            FAINT = Color.rgb(113, 113, 122);
            SELECTION = Color.argb(90, 147, 197, 253);
            SCRIM = Color.argb(110, 0, 0, 0);
            CODE_IDLE = Color.rgb(63, 63, 70);
            CODE_RUNNING = Color.rgb(74, 222, 128);
            CODE_OK = Color.rgb(74, 222, 128);
            CODE_FAILED = Color.rgb(248, 113, 113);
            CODE_SYSTEM = Color.rgb(147, 197, 253);
            CODE_SYSTEM_LIGHT = Color.rgb(147, 197, 253); // 10:1 on RAISED
            CODE_FAILED_TEXT = Color.rgb(252, 165, 165);
            ACCENT_FILL = INK;
            ON_ACCENT = GROUND;
            RUNNING_TEXT = Color.rgb(74, 222, 128);
            RUNNING_FILL = Color.rgb(20, 40, 28);
            ANSI = new int[] {
                Color.rgb(82, 82, 91), Color.rgb(255, 123, 114), Color.rgb(63, 185, 80), Color.rgb(210, 153, 34),
                Color.rgb(88, 166, 255), Color.rgb(188, 140, 255), Color.rgb(57, 197, 207), Color.rgb(212, 212, 216),
                Color.rgb(113, 113, 122), Color.rgb(255, 161, 152), Color.rgb(86, 211, 100), Color.rgb(227, 179, 65),
                Color.rgb(121, 192, 255), Color.rgb(210, 168, 255), Color.rgb(86, 212, 221), Color.rgb(250, 250, 250),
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
