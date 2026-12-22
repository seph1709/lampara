package dev.lampara.spike;

import android.view.KeyEvent;

/**
 * Linux input key codes (linux/input-event-codes.h) for the desktop: from Android key codes
 * (the on-screen keyboard sends no scan codes) and from characters, on the US layout the
 * display server's keymap describes.
 */
final class Keys {
    private Keys() {}

    static final int SHIFT = 42, BACKSPACE = 14;

    private static final String LOWER = "1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./ \n\t";
    private static final String UPPER = "!@#$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>?";
    private static final int[] CODES = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25,
        26, 27, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 57, 28, 15};

    /** {key code, needs Shift} for a character, or null when the layout has none. */
    static int[] forChar(char c) {
        int i = LOWER.indexOf(c);
        if (i >= 0) return new int[] {CODES[i], 0};
        i = UPPER.indexOf(c);
        if (i >= 0) return new int[] {CODES[i], 1};
        return null;
    }

    /** What Shift makes of a character on the US layout: a to A, / to ?; others stay. */
    static int shifted(int cp) {
        int i = LOWER.indexOf(cp);
        return i >= 0 && i < UPPER.length() ? UPPER.charAt(i) : Character.toUpperCase(cp);
    }

    /** The Linux key code for an Android key code, or 0. */
    static int linuxKey(int k) {
        if (k >= KeyEvent.KEYCODE_A && k <= KeyEvent.KEYCODE_Z) return forChar((char) ('a' + k - KeyEvent.KEYCODE_A))[0];
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) return forChar((char) ('0' + k - KeyEvent.KEYCODE_0))[0];
        if (k >= KeyEvent.KEYCODE_F1 && k <= KeyEvent.KEYCODE_F10) return 59 + k - KeyEvent.KEYCODE_F1;
        switch (k) {
            case KeyEvent.KEYCODE_F11: return 87;
            case KeyEvent.KEYCODE_F12: return 88;
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: return 28;
            case KeyEvent.KEYCODE_DEL: return BACKSPACE;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 111;
            case KeyEvent.KEYCODE_TAB: return 15;
            case KeyEvent.KEYCODE_SPACE: return 57;
            case KeyEvent.KEYCODE_ESCAPE: return 1;
            case KeyEvent.KEYCODE_DPAD_UP: return 103;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 108;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 105;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 106;
            case KeyEvent.KEYCODE_MOVE_HOME: return 102;
            case KeyEvent.KEYCODE_MOVE_END: return 107;
            case KeyEvent.KEYCODE_PAGE_UP: return 104;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 109;
            case KeyEvent.KEYCODE_INSERT: return 110;
            case KeyEvent.KEYCODE_MINUS: return 12;
            case KeyEvent.KEYCODE_EQUALS: return 13;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 26;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 27;
            case KeyEvent.KEYCODE_SEMICOLON: return 39;
            case KeyEvent.KEYCODE_APOSTROPHE: return 40;
            case KeyEvent.KEYCODE_GRAVE: return 41;
            case KeyEvent.KEYCODE_BACKSLASH: return 43;
            case KeyEvent.KEYCODE_COMMA: return 51;
            case KeyEvent.KEYCODE_PERIOD: return 52;
            case KeyEvent.KEYCODE_SLASH: return 53;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return SHIFT;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 54;
            case KeyEvent.KEYCODE_CTRL_LEFT: return 29;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 97;
            case KeyEvent.KEYCODE_ALT_LEFT: return 56;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 100;
            case KeyEvent.KEYCODE_META_LEFT: return 125;
            case KeyEvent.KEYCODE_META_RIGHT: return 126;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 58;
            default: return 0;
        }
    }
}
