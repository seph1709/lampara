package dev.lampara.spike;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.text.InputType;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.OverScroller;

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
 *   <li>Selection: long press selects the word (a path or URL whole) with Android's drag
 *       handles and floating toolbar (Copy, Paste, Select all). Dragging a handle past the top
 *       or bottom edge scrolls the history. The selection is anchored to absolute lines, so it
 *       stays on its text while output keeps arriving; tap to dismiss. Paste is bracketed when
 *       the program asked for it.</li>
 * </ul>
 */
final class TerminalView extends View {
    interface Listener {
        /** Whether the view is showing the newest output (false: reading back). */
        void onFollowingChanged(boolean following);

        /** The view's grid size changed. */
        void onGridChanged(int rows, int cols);

        /** A tap on a link (a URL in the output). */
        default void onLinkTapped(String url) {}

        /** A hardware-keyboard shortcut for the app: "new", "next" or "prev" session. */
        default void onShortcut(String what) {}

        /** The user pinched the text to a new size (sp), to be remembered. */
        default void onTextSizeChosen(float sp) {}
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

    // Selection, in absolute lines (TerminalEmulator.firstLine..lastLine); start <= end.
    private boolean selecting;
    private long selL0, selL1;
    private int selC0, selC1;
    private ActionMode actionMode;
    /** 0: no handle held; 1: the start handle; 2: the end handle. */
    private int dragging;
    private float dragOffsetY;
    private float dragX, dragY;
    private final Drawable handleLeft, handleRight;

    // Modifiers armed from the extra-keys row, applied to the next key.
    private boolean ctrlArmed, altArmed, shiftArmed;

    TerminalView(Context c) {
        super(c);
        setFocusable(true);
        setFocusableInTouchMode(true);
        flinger = new OverScroller(c);
        TypedArray ta = c.obtainStyledAttributes(new int[] {android.R.attr.textSelectHandleLeft, android.R.attr.textSelectHandleRight});
        handleLeft = tinted(ta.getDrawable(0));
        handleRight = tinted(ta.getDrawable(1));
        ta.recycle();
        paint.setTypeface(Theme.MONO); // JetBrains Mono once Theme.init has run
        setTextSize(13);
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                flinger.forceFinished(true);
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (selecting) {
                    endSelection();
                    return true;
                }
                // A program that asked for the mouse (htop, mc, vim with mouse=a, tmux) gets
                // the tap as a click where the finger was, as a mouse click in a desktop terminal.
                if (session != null && session.emulator.mouseMode() != 0) {
                    click(e.getX(), e.getY());
                } else if (session != null && listener != null && cellW > 0) {
                    // A link under the finger opens; anywhere else the tap brings the keyboard.
                    String url = session.emulator.urlAt(lineAtY(e.getY()), colAt(e.getX()));
                    if (url != null) {
                        listener.onLinkTapped(url);
                        return true;
                    }
                }
                performClick();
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
                if (dragging == 0) selectWordAt(e.getX(), e.getY());
            }
        });
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public void onScaleEnd(ScaleGestureDetector d) {
                if (listener != null) listener.onTextSizeChosen(textSizeSp());
            }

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

    float textSizeSp() {
        return textSizePx / getResources().getDisplayMetrics().scaledDensity;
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
        if (back > 0 && !touching && !selecting && sinceLift > 600 && (flinger.isFinished() || sinceLift > 1500)) {
            flinger.forceFinished(true);
            setBack(0); // new output returns to the newest line unless the reader holds the screen
        }
        back = Math.min(back, session == null ? 0 : session.emulator.scrollbackSize());
        if (selecting && session != null && session.emulator.lineAt(selL1) == null) endSelection(); // scrolled away or cleared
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
        if (selecting && handleTouch(e)) return true;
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

    private final char[] glyphBuf = new char[2];
    private static final int[] PALETTE = new int[256];

    static {
        // 0-15 come from the theme (Theme.ANSI, light or dark); the cube and greys are fixed.
        int[] steps = {0, 95, 135, 175, 215, 255};
        for (int i = 0; i < 216; i++) PALETTE[16 + i] = Color.rgb(steps[i / 36], steps[(i / 6) % 6], steps[i % 6]);
        for (int i = 0; i < 24; i++) { int v = 8 + i * 10; PALETTE[232 + i] = Color.rgb(v, v, v); }
    }

    private static int color(int c, boolean fg, boolean bold) {
        if (c == TerminalEmulator.DEFAULT) return fg ? Theme.OUTPUT : Theme.GROUND;
        if ((c & TerminalEmulator.RGB) != 0) return 0xff000000 | (c & 0xffffff);
        if (bold && fg && c < 8) c += 8; // bold shows the bright colour, as xterm does
        c &= 0xff;
        return c < 16 ? Theme.ANSI[c] : PALETTE[c];
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Theme.GROUND);
        if (session == null) return;
        TerminalEmulator t = session.emulator;
        int rows = t.rows(), cols = t.cols();
        float left = getPaddingLeft(), top = getPaddingTop();
        char[] buf = glyphBuf;
        for (int r = 0; r < rows; r++) {
            TerminalEmulator.Row row = t.line(r - back);
            if (row == null) continue;
            float y = top + r * cellH;
            int n = Math.min(cols, row.cp.length);
            if (selecting) {
                long abs = t.scrolledTotal() + r - back;
                if (abs >= selL0 && abs <= selL1) {
                    int c0 = abs == selL0 ? selC0 : 0, c1 = abs == selL1 ? selC1 : cols - 1;
                    paint.setColor(Theme.SELECTION);
                    canvas.drawRect(left + c0 * cellW, y, left + (c1 + 1) * cellW, y + cellH, paint);
                }
            }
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
                if (bg != Theme.GROUND && !(selecting && selected(t.scrolledTotal() + r - back, c))) {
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
        if (selecting) drawHandles(canvas);
    }

    // ---------------------------------------------------------------- keyboard

    @Override
    public boolean performClick() {
        super.performClick();
        showKeyboard(); // a tap (or an accessibility click) brings up the keyboard
        return true;
    }

    void showKeyboard() {
        requestFocus();
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
    }

    void armCtrl() { ctrlArmed = !ctrlArmed; }
    void armAlt() { altArmed = !altArmed; }
    void armShift() { shiftArmed = !shiftArmed; }
    boolean ctrlArmed() { return ctrlArmed; }
    boolean altArmed() { return altArmed; }
    boolean shiftArmed() { return shiftArmed; }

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
            if (shiftArmed) {
                cp = Keys.shifted(cp);
                shiftArmed = false;
            }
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
        // Hardware keyboard shortcuts, as desktop terminals have them: Ctrl+Shift+C/V/T,
        // Ctrl+PgUp/PgDn between sessions. Everything else goes to the program.
        if (e != null && e.isCtrlPressed() && e.isShiftPressed()) {
            ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
            if (code == KeyEvent.KEYCODE_C) {
                if (cm != null && selecting) cm.setPrimaryClip(ClipData.newPlainText("terminal", selectedText()));
                endSelection();
                return true;
            }
            if (code == KeyEvent.KEYCODE_V) {
                pasteClipboard();
                return true;
            }
            if (code == KeyEvent.KEYCODE_T) {
                if (listener != null) listener.onShortcut("new");
                return true;
            }
        }
        if (e != null && e.isCtrlPressed() && (code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN)) {
            if (listener != null) listener.onShortcut(code == KeyEvent.KEYCODE_PAGE_UP ? "prev" : "next");
            return true;
        }
        String seq = sequence(code, e);
        if (seq != null) {
            if (shiftArmed || (e != null && e.isShiftPressed())) { seq = shifted(seq); shiftArmed = false; }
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
            case KeyEvent.KEYCODE_TAB: return "\t";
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

    /** A key's sequence with Shift, as xterm sends it; Enter, Backspace and Escape have none of their own. */
    static String shifted(String seq) {
        if (seq.equals("\t")) return "\033[Z";
        if (seq.length() < 3) return seq;
        String key = seq.substring(2);
        return key.endsWith("~") ? "\033[" + key.replace("~", ";2~") : "\033[1;2" + key;
    }

    /** Sends a named key from the extra-keys row (same encoding as the keyboard). */
    void pressKey(int keyCode) {
        sendKey(keyCode, 0);
    }

    // ---------------------------------------------------------------- clipboard

    /** A left-button press and release at the cell under (x, y), in the program's encoding. */
    private void click(float x, float y) {
        TerminalEmulator t = session.emulator;
        int col = Math.max(0, Math.min(t.cols() - 1, (int) ((x - getPaddingLeft()) / cellW))) + 1;
        int row = Math.max(0, Math.min(t.rows() - 1, (int) ((y - getPaddingTop()) / cellH))) + 1;
        session.write(TerminalEmulator.mouseClick(t.mouseSgr(), col, row));
    }

    // ---------------------------------------------------------------- selection

    private static final int ID_COPY = 1, ID_PASTE = 2, ID_ALL = 3;
    private final Rect startBounds = new Rect(), endBounds = new Rect();
    /** The drag began as the long press that started the selection (the gesture detector saw its down). */
    private boolean dragFromLongPress;
    private float dragOffsetX;

    private static Drawable tinted(Drawable d) {
        if (d == null) return null;
        d = d.mutate();
        d.setTint(Theme.CODE_SYSTEM);
        return d;
    }

    boolean selecting() { return selecting; }

    float cellWidth() { return cellW; }

    float cellHeight() { return cellH; }

    /** Screen row of absolute line {@code abs} (may be off screen). */
    private long screenRow(long abs) {
        return abs - (session.emulator.scrolledTotal() - back);
    }

    private int colAt(float x) {
        int cols = session.emulator.cols();
        return Math.max(0, Math.min(cols - 1, (int) ((x - getPaddingLeft()) / cellW)));
    }

    private long lineAtY(float y) {
        int rows = session.emulator.rows();
        int r = Math.max(0, Math.min(rows - 1, (int) Math.floor((y - getPaddingTop()) / cellH)));
        return session.emulator.scrolledTotal() - back + r;
    }

    private boolean selected(long abs, int c) {
        if (abs < selL0 || abs > selL1) return false;
        if (abs == selL0 && c < selC0) return false;
        return !(abs == selL1 && c > selC1);
    }

    private void selectWordAt(float x, float y) {
        if (session == null || cellW <= 0) return;
        TerminalEmulator t = session.emulator;
        long abs = lineAtY(y);
        TerminalEmulator.Row row = t.lineAt(abs);
        if (row == null) return;
        int[] w = TerminalEmulator.wordAt(row, colAt(x));
        selL0 = selL1 = abs;
        selC0 = w[0];
        selC1 = w[1];
        selecting = true;
        flinger.forceFinished(true);
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        // Keep moving the finger to extend the selection, as in Android's text fields.
        dragging = 2;
        dragFromLongPress = true;
        dragOffsetX = 0;
        dragOffsetY = 0;
        if (actionMode == null) actionMode = startActionMode(actionCallback, ActionMode.TYPE_FLOATING);
        else actionMode.invalidateContentRect();
        invalidate();
    }

    void endSelection() {
        if (!selecting) return;
        selecting = false;
        dragging = 0;
        removeCallbacks(edgeScroll);
        if (actionMode != null) {
            ActionMode m = actionMode;
            actionMode = null;
            m.finish();
        }
        invalidate();
    }

    /** Touches while a selection is shown: handle drags. True when consumed. */
    private boolean handleTouch(MotionEvent e) {
        int a = e.getActionMasked();
        float x = e.getX(), y = e.getY();
        if (a == MotionEvent.ACTION_DOWN) {
            int slop = (int) (16 * getResources().getDisplayMetrics().density);
            Rect s = new Rect(startBounds), en = new Rect(endBounds);
            s.inset(-slop, -slop);
            en.inset(-slop, -slop);
            // The end handle wins where both are close (a one-cell selection).
            int hit = !endBounds.isEmpty() && en.contains((int) x, (int) y) ? 2
                    : !startBounds.isEmpty() && s.contains((int) x, (int) y) ? 1 : 0;
            if (hit == 0) return false;
            dragging = hit;
            dragFromLongPress = false;
            // Where the finger is relative to the handle's point (the selection edge, mid-line).
            long line = hit == 1 ? selL0 : selL1;
            float edgeX = getPaddingLeft() + (hit == 1 ? selC0 : selC1 + 1) * cellW;
            float midY = getPaddingTop() + (screenRow(line) + 0.5f) * cellH;
            dragOffsetX = x - edgeX;
            dragOffsetY = y - midY;
            touching = true;
            flinger.forceFinished(true);
            if (actionMode != null) actionMode.hide(3000);
            return true;
        }
        if (dragging == 0) return false;
        switch (a) {
            case MotionEvent.ACTION_MOVE:
                dragX = x;
                dragY = y;
                moveHandle(x - dragOffsetX, y - dragOffsetY);
                if (actionMode != null) actionMode.hide(3000);
                removeCallbacks(edgeScroll);
                if (nearEdge(y) != 0) postDelayed(edgeScroll, 60);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragFromLongPress) gestures.onTouchEvent(e); // close the detector's gesture
                dragging = 0;
                touching = false;
                liftedAt = SystemClock.uptimeMillis();
                removeCallbacks(edgeScroll);
                if (actionMode != null) {
                    actionMode.invalidateContentRect();
                    actionMode.hide(0); // show it again
                }
                return true;
            default:
                return true; // second fingers etc. do not start other gestures mid-drag
        }
    }

    /** -1 above the top row, 1 below the bottom row, 0 inside. */
    private int nearEdge(float y) {
        if (y < getPaddingTop() + cellH * 0.75f) return -1;
        if (y > getHeight() - getPaddingBottom() - cellH * 0.75f) return 1;
        return 0;
    }

    /** While a handle is held at an edge: scroll the history and follow with the handle. */
    private final Runnable edgeScroll = new Runnable() {
        @Override
        public void run() {
            if (dragging == 0 || session == null) return;
            int edge = nearEdge(dragY);
            if (edge == 0) return;
            if (!session.emulator.onAltScreen()) setBack(back - edge);
            moveHandle(dragX - dragOffsetX, dragY - dragOffsetY);
            postDelayed(this, 60);
        }
    };

    /** Moves the held handle to the cell boundary nearest (x, y); handles may cross. */
    private void moveHandle(float x, float y) {
        if (session == null) return;
        int cols = session.emulator.cols();
        long line = lineAtY(y);
        // The boundary between cells nearest the point: a start handle selects from the cell
        // after it, an end handle up to the cell before it.
        int b = Math.max(0, Math.min(cols, Math.round((x - getPaddingLeft()) / cellW)));
        if (dragging == 1) {
            long l = line;
            int c = Math.min(b, cols - 1);
            if (l > selL1 || (l == selL1 && c > selC1)) { // crossed the end: now dragging the end
                selL0 = selL1;
                selC0 = selC1;
                selL1 = l;
                selC1 = Math.max(0, b - 1);
                dragging = 2;
            } else {
                selL0 = l;
                selC0 = c;
            }
        } else {
            long l = line;
            int c = Math.max(0, b - 1);
            if (l < selL0 || (l == selL0 && c < selC0)) { // crossed the start
                selL1 = selL0;
                selC1 = selC0;
                selL0 = l;
                selC0 = Math.min(b, cols - 1);
                dragging = 1;
            } else {
                selL1 = l;
                selC1 = c;
            }
        }
        invalidate();
    }

    private void drawHandles(Canvas canvas) {
        startBounds.setEmpty();
        endBounds.setEmpty();
        if (session == null) return;
        int rows = session.emulator.rows();
        float left = getPaddingLeft(), top = getPaddingTop();
        long r0 = screenRow(selL0), r1 = screenRow(selL1);
        // Android's handles: the left one points up-right at the start, the right one up-left
        // at the end; their tips sit 1/4 and 3/4 across (as TextView places them).
        if (handleLeft != null && r0 >= 0 && r0 < rows) {
            int w = handleLeft.getIntrinsicWidth(), h = handleLeft.getIntrinsicHeight();
            int x = (int) (left + selC0 * cellW), y = (int) (top + (r0 + 1) * cellH);
            startBounds.set(x - w * 3 / 4, y, x + w / 4, y + h);
            handleLeft.setBounds(startBounds);
            handleLeft.draw(canvas);
        }
        if (handleRight != null && r1 >= 0 && r1 < rows) {
            int w = handleRight.getIntrinsicWidth(), h = handleRight.getIntrinsicHeight();
            int x = (int) (left + (selC1 + 1) * cellW), y = (int) (top + (r1 + 1) * cellH);
            endBounds.set(x - w / 4, y, x + w * 3 / 4, y + h);
            handleRight.setBounds(endBounds);
            handleRight.draw(canvas);
        }
    }

    /** The selected text (what Copy copies). */
    String selectedText() {
        if (!selecting || session == null) return "";
        return session.emulator.textBetween(selL0, selC0, selL1, selC1);
    }

    /** Everything held: the scrollback and the screen, up to the last line with text. */
    void selectAll() {
        if (session == null) return;
        TerminalEmulator t = session.emulator;
        long last = t.lastLine();
        while (last > t.firstLine()) {
            TerminalEmulator.Row r = t.lineAt(last);
            if (r != null && !r.text().isEmpty()) break;
            last--;
        }
        selL0 = t.firstLine();
        selC0 = 0;
        selL1 = last;
        selC1 = t.cols() - 1;
        selecting = true;
        if (actionMode != null) actionMode.invalidateContentRect();
        invalidate();
    }

    private final ActionMode.Callback2 actionCallback = new ActionMode.Callback2() {
        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            menu.add(0, ID_COPY, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            menu.add(0, ID_PASTE, 1, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            menu.add(0, ID_ALL, 2, android.R.string.selectAll).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
            switch (item.getItemId()) {
                case ID_COPY:
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("terminal", selectedText()));
                    endSelection();
                    return true;
                case ID_PASTE:
                    endSelection();
                    if (cm != null) {
                        ClipData clip = cm.getPrimaryClip();
                        if (clip != null && clip.getItemCount() > 0) {
                            CharSequence text = clip.getItemAt(0).coerceToText(getContext());
                            if (text != null) paste(text.toString());
                        }
                    }
                    return true;
                case ID_ALL:
                    selectAll();
                    return true;
                default:
                    return false;
            }
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            if (actionMode != mode) return;
            actionMode = null;
            endSelection(); // dismissed by the system (Back, another app)
        }

        @Override
        public void onGetContentRect(ActionMode mode, View view, Rect out) {
            if (session == null) {
                out.set(0, 0, getWidth(), getHeight());
                return;
            }
            int rows = session.emulator.rows();
            long r0 = Math.max(0, Math.min(rows - 1, screenRow(selL0)));
            long r1 = Math.max(0, Math.min(rows - 1, screenRow(selL1)));
            int top = (int) (getPaddingTop() + r0 * cellH), bottom = (int) (getPaddingTop() + (r1 + 1) * cellH);
            int l = 0, r = getWidth();
            if (selL0 == selL1) {
                l = (int) (getPaddingLeft() + selC0 * cellW);
                r = (int) (getPaddingLeft() + (selC1 + 1) * cellW);
            }
            out.set(l, top, r, bottom);
        }
    };

    private void pasteClipboard() {
        ClipboardManager cm = getContext().getSystemService(ClipboardManager.class);
        if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
        CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(getContext());
        if (text != null) paste(text.toString());
    }

    /** A mouse: the wheel scrolls (or reaches programs that asked for it), a right click pastes. */
    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        if (session != null && e.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)) {
            if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                scrollLines(-v * 3 * cellH);
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS && e.getActionButton() == MotionEvent.BUTTON_SECONDARY) {
                pasteClipboard();
                return true;
            }
        }
        return super.onGenericMotionEvent(e);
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
