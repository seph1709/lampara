package dev.lampara.spike;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.InputType;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.OverScroller;
import android.widget.PopupMenu;

/**
 * Draws a {@link TerminalSession}'s screen and turns touch and keys into terminal input.
 *
 * <ul>
 *   <li>The grid in the system monospace font, colours from Lampara's palette (Theme).</li>
 *   <li>Keyboard: text, Enter, Backspace, arrows (application mode aware), Home/End,
 *       PgUp/PgDn, F-keys, Ctrl and Alt combinations (also from the extra-keys row).</li>
 *   <li>Scrolling: a drag reads back through scrollback; in full-screen programs it sends arrow
 *       keys (or mouse-wheel events when the program asked for the mouse), as terminals do.
 *       New output follows to the bottom unless a finger is on the screen; two fingers scroll
 *       four times as fast; pinch changes the text size.</li>
 *   <li>Long press: copy the screen, paste (bracketed when the program asked for it).</li>
 * </ul>
 */
final class TerminalView extends View {
    interface Listener {
        /** Whether the view is showing the newest output (false: reading back). */
        void onFollowingChanged(boolean following);

        /** The view's grid size changed. */
        void onGridChanged(int rows, int cols);
    }

    private TerminalSession session;
    private Listener listener;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float textSizePx;
    private float cellW, cellH, baseline;

    /** Lines scrolled back from the live screen (0: following the newest output). */
    private int back;
    private boolean touching;
    private long liftedAt;
    private float dragRemainder;
    private final OverScroller flinger;
    private final GestureDetector gestures;
    private final ScaleGestureDetector scaler;

    // Modifiers armed from the extra-keys row, applied to the next key.
    private boolean ctrlArmed, altArmed;

    TerminalView(Context c) {
        super(c);
        setFocusable(true);
        setFocusableInTouchMode(true);
        flinger = new OverScroller(c);
        paint.setTypeface(Typeface.MONOSPACE);
        setTextSize(13);
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                flinger.forceFinished(true);
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                showKeyboard();
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                float speed = b.getPointerCount() >= 2 ? 4f : 1f;
                scrollLines(dy * speed);
                return true;
            }

            @Override
            public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (session == null || session.emulator.onAltScreen()) return false;
                flinger.fling(0, 0, 0, (int) -vy, 0, 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
                lastFlingY = 0;
                postInvalidateOnAnimation();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                showClipboardMenu(e);
            }
        });
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                float sp = textSizePx / getResources().getDisplayMetrics().scaledDensity * d.getScaleFactor();
                setTextSize(Math.max(8, Math.min(32, sp)));
                return true;
            }
        });
    }

    void attach(TerminalSession s, Listener l) {
        session = s;
        listener = l;
        back = 0;
        resizeGrid();
        invalidate();
    }

    void setTextSize(float sp) {
        textSizePx = sp * getResources().getDisplayMetrics().scaledDensity;
        paint.setTextSize(textSizePx);
        cellW = paint.measureText("M");
        Paint.FontMetrics fm = paint.getFontMetrics();
        cellH = (float) Math.ceil(fm.descent - fm.ascent);
        baseline = -fm.ascent;
        resizeGrid();
        invalidate();
    }

    // ---------------------------------------------------------------- size

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        resizeGrid();
    }

    private void resizeGrid() {
        if (session == null || getWidth() == 0 || cellW <= 0) return;
        int cols = Math.max(4, (int) ((getWidth() - getPaddingLeft() - getPaddingRight()) / cellW));
        int rows = Math.max(2, (int) ((getHeight() - getPaddingTop() - getPaddingBottom()) / cellH));
        if (rows != session.emulator.rows() || cols != session.emulator.cols()) {
            session.resize(rows, cols);
            if (listener != null) listener.onGridChanged(rows, cols);
        }
    }

    // ---------------------------------------------------------------- following

    /** New output arrived (from the session listener). */
    void onScreenChanged() {
        long sinceLift = SystemClock.uptimeMillis() - liftedAt;
        // Not while a finger holds the screen, nor during a fling (at most 1.5 s after lifting).
        if (back > 0 && !touching && sinceLift > 600 && (flinger.isFinished() || sinceLift > 1500)) {
            flinger.forceFinished(true);
            setBack(0); // new output returns to the newest line unless the reader holds the screen
        }
        back = Math.min(back, session == null ? 0 : session.emulator.scrollbackSize());
        invalidate();
    }

    void follow() {
        flinger.forceFinished(true);
        setBack(0);
    }

    boolean following() {
        return back == 0;
    }

    private void setBack(int b) {
        int max = session == null ? 0 : session.emulator.scrollbackSize();
        b = Math.max(0, Math.min(max, b));
        boolean was = back == 0;
        back = b;
        if (listener != null && was != (b == 0)) listener.onFollowingChanged(b == 0);
        invalidate();
    }

    private int lastFlingY;

    @Override
    public void computeScroll() {
        if (!flinger.isFinished() && flinger.computeScrollOffset()) {
            int y = flinger.getCurrY();
            scrollLines(y - lastFlingY);
            lastFlingY = y;
            postInvalidateOnAnimation();
        }
    }

    /** A drag of {@code dy} pixels (positive: finger up, towards newer lines). */
    private void scrollLines(float dy) {
        if (session == null || cellH <= 0) return;
        dragRemainder += dy;
        int lines = (int) (dragRemainder / cellH);
        if (lines == 0) return;
        dragRemainder -= lines * cellH;
        TerminalEmulator t = session.emulator;
        if (t.onAltScreen()) {
            // Full-screen programs scroll themselves: wheel events if they asked for the mouse,
            // else arrow keys (less, man, vim without mouse).
            for (int i = 0; i < Math.abs(lines); i++) {
                if (t.mouseMode() != 0) {
                    int button = lines < 0 ? 64 : 65;
                    session.write(t.mouseSgr() ? "\033[<" + button + ";1;1M" : "\033[M" + (char) (32 + button) + "!!");
                } else {
                    session.write(t.cursorKey(lines < 0 ? 'A' : 'B'));
                }
            }
            return;
        }
        setBack(back - lines);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) touching = true;
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            touching = false;
            liftedAt = SystemClock.uptimeMillis();
            dragRemainder = 0;
        }
        scaler.onTouchEvent(e);
        if (!scaler.isInProgress()) gestures.onTouchEvent(e);
        return true;
    }

    // ---------------------------------------------------------------- drawing

    private static final int[] PALETTE = new int[256];

    static {
        int[] base = {
            Color.rgb(28, 28, 28), Theme.CODE_FAILED, Color.rgb(95, 184, 106), Theme.CODE_RUNNING,
            Color.rgb(79, 127, 232), Color.rgb(184, 102, 201), Color.rgb(63, 184, 194), Theme.OUTPUT,
            Color.rgb(110, 110, 110), Color.rgb(255, 106, 92), Color.rgb(138, 216, 142), Color.rgb(245, 217, 90),
            Color.rgb(127, 162, 245), Color.rgb(215, 154, 229), Color.rgb(119, 217, 224), Theme.INK,
        };
        System.arraycopy(base, 0, PALETTE, 0, 16);
        int[] steps = {0, 95, 135, 175, 215, 255};
        for (int i = 0; i < 216; i++) PALETTE[16 + i] = Color.rgb(steps[i / 36], steps[(i / 6) % 6], steps[i % 6]);
        for (int i = 0; i < 24; i++) { int v = 8 + i * 10; PALETTE[232 + i] = Color.rgb(v, v, v); }
    }

    private static int color(int c, boolean fg, boolean bold) {
        if (c == TerminalEmulator.DEFAULT) return fg ? Theme.OUTPUT : Theme.GROUND;
        if ((c & TerminalEmulator.RGB) != 0) return 0xff000000 | (c & 0xffffff);
        if (bold && fg && c < 8) c += 8; // bold shows the bright colour, as xterm does
        return PALETTE[c & 0xff];
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Theme.GROUND);
        if (session == null) return;
        TerminalEmulator t = session.emulator;
        int rows = t.rows(), cols = t.cols();
        float left = getPaddingLeft(), top = getPaddingTop();
        char[] buf = new char[2];
        for (int r = 0; r < rows; r++) {
            TerminalEmulator.Row row = t.line(r - back);
            if (row == null) continue;
            float y = top + r * cellH;
            int n = Math.min(cols, row.cp.length);
            for (int c = 0; c < n; c++) {
                int cp = row.cp[c];
                if (cp == TerminalEmulator.WIDE_TAIL) continue;
                long st = row.st[c];
                boolean wide = c + 1 < n && row.cp[c + 1] == TerminalEmulator.WIDE_TAIL;
                long attrs = TerminalEmulator.attrs(st);
                boolean bold = (attrs & TerminalEmulator.BOLD) != 0;
                int fg = color(TerminalEmulator.fg(st), true, bold);
                int bg = color(TerminalEmulator.bg(st), false, false);
                boolean inverse = ((attrs & TerminalEmulator.INVERSE) != 0) != t.reverseVideo();
                boolean cursorHere = back == 0 && t.cursorVisible() && r == t.cursorY() && c == t.cursorX();
                if (inverse) { int s = fg; fg = bg; bg = s; }
                if (cursorHere) { fg = Theme.GROUND; bg = Theme.INK; } // a solid block, its character dark
                float x = left + c * cellW, w = cellW * (wide ? 2 : 1);
                if (bg != Theme.GROUND) {
                    paint.setColor(bg);
                    canvas.drawRect(x, y, x + w, y + cellH, paint);
                }
                if (cp == 0 || cp == ' ' || (attrs & TerminalEmulator.INVISIBLE) != 0) continue;
                if ((attrs & TerminalEmulator.DIM) != 0) fg = (fg & 0x00ffffff) | 0x99000000;
                paint.setColor(fg);
                paint.setFakeBoldText(bold);
                paint.setTextSkewX((attrs & TerminalEmulator.ITALIC) != 0 ? -0.2f : 0f);
                paint.setUnderlineText((attrs & TerminalEmulator.UNDERLINE) != 0);
                paint.setStrikeThruText((attrs & TerminalEmulator.STRIKE) != 0);
                int len = Character.toChars(cp, buf, 0);
                float glyph = paint.measureText(buf, 0, len);
                // Scale glyphs wider than their cells (some symbols in the system font) to fit.
                if (glyph > w * 1.05f) {
                    paint.setTextScaleX(w / glyph);
                    canvas.drawText(buf, 0, len, x, y + baseline, paint);
                    paint.setTextScaleX(1f);
                } else {
                    canvas.drawText(buf, 0, len, x + (w - glyph) / 2f, y + baseline, paint);
                }
            }
        }
        paint.setFakeBoldText(false);
        paint.setTextSkewX(0f);
        paint.setUnderlineText(false);
        paint.setStrikeThruText(false);
    }

    // ---------------------------------------------------------------- keyboard

    void showKeyboard() {
        requestFocus();
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
    }

    void armCtrl() { ctrlArmed = !ctrlArmed; }
    void armAlt() { altArmed = !altArmed; }
    boolean ctrlArmed() { return ctrlArmed; }
    boolean altArmed() { return altArmed; }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
        // No suggestions or autocorrect: a terminal takes keys literally.
        out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        out.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnection(this, true) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                super.commitText(text, newCursorPosition);
                flushEditable();
                return true;
            }

            @Override
            public boolean finishComposingText() {
                super.finishComposingText();
                flushEditable();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int before, int after) {
                for (int i = 0; i < before; i++) sendKey(KeyEvent.KEYCODE_DEL, 0);
                for (int i = 0; i < after; i++) sendKey(KeyEvent.KEYCODE_FORWARD_DEL, 0);
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent e) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) onKeyDown(e.getKeyCode(), e);
                return true;
            }

            private void flushEditable() {
                android.text.Editable ed = getEditable();
                if (ed == null || ed.length() == 0) return;
                String s = ed.toString();
                ed.clear();
                typeText(s);
            }
        };
    }

    /** Text from the keyboard or extra keys, with armed modifiers applied. */
    void typeText(String s) {
        if (session == null) return;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\n') cp = '\r';
            if (ctrlArmed) {
                cp = ctrl(cp);
                ctrlArmed = false;
            }
            if (altArmed) {
                b.append('\033');
                altArmed = false;
            }
            b.appendCodePoint(cp);
        }
        follow();
        session.write(b.toString());
        if (listener instanceof ModifierListener) ((ModifierListener) listener).onModifiersUsed();
    }

    /** Ctrl applied to a key: letters and @[\]^_ map to C0 controls, Space to NUL, ? to DEL. */
    private static int ctrl(int cp) {
        if (cp >= 'a' && cp <= 'z') return cp - 'a' + 1;
        if (cp >= '@' && cp <= '_') return cp - '@';
        if (cp == ' ') return 0;
        if (cp == '?') return 0x7f;
        return cp;
    }

    /** Notified when an armed extra-key modifier was used up. */
    interface ModifierListener {
        void onModifiersUsed();
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (session == null) return super.onKeyDown(code, e);
        if (code == KeyEvent.KEYCODE_BACK) return super.onKeyDown(code, e);
        String seq = sequence(code, e);
        if (seq != null) {
            if (altArmed || (e != null && e.isAltPressed())) { seq = "\033" + seq; altArmed = false; }
            ctrlArmed = false;
            follow();
            session.write(seq);
            if (listener instanceof ModifierListener) ((ModifierListener) listener).onModifiersUsed();
            return true;
        }
        if (e != null) {
            int meta = e.getMetaState();
            int cp = e.getUnicodeChar(meta & ~(KeyEvent.META_CTRL_MASK | KeyEvent.META_ALT_MASK));
            if (cp > 0) {
                if (e.isCtrlPressed()) cp = ctrl(cp);
                if (e.isAltPressed()) altArmed = true;
                typeText(new String(Character.toChars(cp)));
                return true;
            }
        }
        return super.onKeyDown(code, e);
    }

    private void sendKey(int code, int meta) {
        onKeyDown(code, new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta));
    }

    /** Escape sequences for special keys (xterm's), null for printable keys. */
    private String sequence(int code, KeyEvent e) {
        TerminalEmulator t = session.emulator;
        switch (code) {
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: return "\r";
            case KeyEvent.KEYCODE_DEL: return ctrlArmed || (e != null && e.isCtrlPressed()) ? "\b" : "\u007f";
            case KeyEvent.KEYCODE_FORWARD_DEL: return "\033[3~";
            case KeyEvent.KEYCODE_TAB: return e != null && e.isShiftPressed() ? "\033[Z" : "\t";
            case KeyEvent.KEYCODE_ESCAPE: return "\033";
            case KeyEvent.KEYCODE_DPAD_UP: return t.cursorKey('A');
            case KeyEvent.KEYCODE_DPAD_DOWN: return t.cursorKey('B');
            case KeyEvent.KEYCODE_DPAD_RIGHT: return t.cursorKey('C');
            case KeyEvent.KEYCODE_DPAD_LEFT: return t.cursorKey('D');
            case KeyEvent.KEYCODE_MOVE_HOME: return t.cursorKey('H');
            case KeyEvent.KEYCODE_MOVE_END: return t.cursorKey('F');
            case KeyEvent.KEYCODE_PAGE_UP: return "\033[5~";
            case KeyEvent.KEYCODE_PAGE_DOWN: return "\033[6~";
            case KeyEvent.KEYCODE_INSERT: return "\033[2~";
            case KeyEvent.KEYCODE_F1: return "\033OP";
            case KeyEvent.KEYCODE_F2: return "\033OQ";
            case KeyEvent.KEYCODE_F3: return "\033OR";
            case KeyEvent.KEYCODE_F4: return "\033OS";
            case KeyEvent.KEYCODE_F5: return "\033[15~";
            case KeyEvent.KEYCODE_F6: return "\033[17~";
            case KeyEvent.KEYCODE_F7: return "\033[18~";
            case KeyEvent.KEYCODE_F8: return "\033[19~";
            case KeyEvent.KEYCODE_F9: return "\033[20~";
            case KeyEvent.KEYCODE_F10: return "\033[21~";
            case KeyEvent.KEYCODE_F11: return "\033[23~";
            case KeyEvent.KEYCODE_F12: return "\033[24~";
            default: return null;
        }
    }

    /** Sends a named key from the extra-keys row (same encoding as the keyboard). */
    void pressKey(int keyCode) {
        sendKey(keyCode, 0);
    }

    // ---------------------------------------------------------------- clipboard

    private void showClipboardMenu(MotionEvent e) {
        PopupMenu m = new PopupMenu(getContext(), this);
        m.getMenu().add(0, 1, 0, "Copy screen");
        m.getMenu().add(0, 2, 1, "Paste");
        m.setOnMenuItemClickListener(item -> {
            ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
            if (cm == null || session == null) return true;
            if (item.getItemId() == 1) {
                cm.setPrimaryClip(ClipData.newPlainText("terminal", visibleText()));
            } else {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence text = clip.getItemAt(0).coerceToText(getContext());
                    paste(text.toString());
                }
            }
            return true;
        });
        m.show();
    }

    void paste(String text) {
        if (session == null) return;
        String s = text.replace("\r\n", "\r").replace('\n', '\r');
        if (session.emulator.bracketedPaste()) s = "\033[200~" + s.replace("\033", "") + "\033[201~";
        follow();
        session.write(s);
    }

    /** The lines on screen as text (what "Copy screen" copies). */
    String visibleText() {
        if (session == null) return "";
        StringBuilder b = new StringBuilder();
        TerminalEmulator t = session.emulator;
        for (int r = 0; r < t.rows(); r++) {
            TerminalEmulator.Row row = t.line(r - back);
            if (row == null) continue;
            b.append(row.text());
            if (!row.wrapped) b.append('\n');
        }
        return b.toString().replaceAll("\n+$", "\n");
    }
}
