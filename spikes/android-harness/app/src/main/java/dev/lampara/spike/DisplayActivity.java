package dev.lampara.spike;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The Linux desktop, full screen: the display server's frames on a SurfaceView (its buffer is
 * the desktop's own resolution; the system scales it to the screen), and the phone's input
 * turned into a pointer and keyboard.
 *
 * <p>Touch works as in a phone's browser: a tap clicks where the finger is, a swipe scrolls, two
 * fingers pinch to zoom, a long press is a right click, and moving after a long press drags (a
 * selection, a slider). On the desktop's own window a drag drags at once, and two fingers scroll. A
 * mouse and a hardware keyboard work as on a computer. Small buttons in a corner: the windows,
 * the on-screen keyboard, and the window on screen minimized, maximized or restored, or closed
 * (ADR-0026). Back returns to the terminal; everything keeps running.
 *
 * <p>Also the screen for the windows the terminals' programs open (Chromium, Playwright,
 * Selenium, Firefox; {@link #WINDOWS}): it opens when one comes up and closes when none is
 * left on screen.
 */
public final class DisplayActivity extends Activity implements SurfaceHolder.Callback {
    /** A game screen rather than the desktop: the game's id, name and stick keys (Games). */
    static final String GAME = "game", GAME_NAME = "game_name", GAME_KEYS = "game_keys", GAME_PAD = "game_pad";
    /** Opened for a terminal program's window, not the desktop: without windows it closes. */
    static final String WINDOWS = "windows";
    private boolean forWindows;
    private TextView maximize;
    private LinearLayout question;
    /** Until when the screen stays open with no window on it: a window asked to show is on its way. */
    private long holdUntil;
    private DesktopView view;
    private TextView status;
    private android.widget.ScrollView statusBox;
    private long openedAt;
    float scaleX = 1, scaleY = 1; // desktop pixels per view pixel
    private String game, gameName;
    private GamePad pad;
    private boolean gameShown;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new DesktopView(this);
        view.getHolder().addCallback(this);
        root.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        // Games' hardware frames: their own empty, transparent surface over the desktop's. Its
        // layer coordinates are the view's pixels whatever size the desktop's buffers have (as
        // a child of the desktop's surface, a frame's place followed that buffer's scaling, which
        // Android changes as the surface is made again). Touches go through to the desktop.
        android.view.SurfaceView hw = new android.view.SurfaceView(this);
        hw.setZOrderMediaOverlay(true);
        hw.getHolder().setFormat(android.graphics.PixelFormat.TRANSPARENT);
        hw.setFocusable(false);
        hw.setClickable(false);
        hw.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) { Display.setHwSurface(h.getSurface(), w, hh); }
            @Override public void surfaceDestroyed(SurfaceHolder h) { Display.setHwSurface(null, 0, 0); }
        });
        root.addView(hw, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        game = getIntent().getStringExtra(GAME);
        gameName = getIntent().getStringExtra(GAME_NAME);
        forWindows = getIntent().getBooleanExtra(WINDOWS, false);
        if (game != null) {
            // The game's controls over everything; they take every touch.
            pad = new GamePad(this, getIntent().getStringExtra(GAME_KEYS), getIntent().getBooleanExtra(GAME_PAD, false));
            root.addView(pad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }
        root.addView(statusView(), new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        root.addView(game != null ? gameControls() : controls(), new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                game != null ? Gravity.TOP | Gravity.END : Gravity.BOTTOM | Gravity.END));
        question = Handoff.bar(this, this::finish);
        root.addView(question, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        setContentView(root);
        immersive();
        view.requestFocus();
    }

    private void immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /**
     * What the screen shows until the desktop has a window: that it is starting (with the
     * frames drawn so far, which tell a session still starting from a screen not drawing), or
     * why it stopped, from its logs, as selectable text to copy.
     */
    private View statusView() {
        status = new TextView(this);
        status.setTextColor(Color.rgb(220, 220, 220));
        status.setTypeface(Theme.MONO);
        status.setTextSize(12);
        status.setTextIsSelectable(true);
        int p = Theme.dp(this, 24);
        status.setPadding(p, p, p, p);
        statusBox = new android.widget.ScrollView(this);
        statusBox.addView(status);
        return statusBox;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (game != null) {
                gameTick();
                view.postDelayed(this, 1000);
                return;
            }
            Handoff.refresh(question);
            java.util.List<Display.Window> windows = Display.windows();
            Display.Window shown = Display.shown(windows);
            Display.seenShown = shown == null ? 0 : shown.id;
            long now = android.os.SystemClock.uptimeMillis();
            long secs = (now - openedAt) / 1000;
            if (shown == null && now >= holdUntil && (!windows.isEmpty() || forWindows)) {
                // Every window minimized or closed: back to the terminal, as on a computer
                // with nothing left on its screen.
                finish();
                return;
            }
            if (shown != null) {
                statusBox.setVisibility(View.GONE);
                maximize.setText(shown.maximized ? "\u2750" : "\u25A1");
            } else if (now < holdUntil) {
                statusBox.setVisibility(View.GONE);
            } else {
                statusBox.setVisibility(View.VISIBLE);
                boolean alive = Display.sessionAlive();
                StringBuilder t = new StringBuilder();
                if (alive) {
                    t.append("Starting the desktop\u2026 ").append(secs).append(" s\n");
                    t.append("(the first start takes longest)\n");
                } else {
                    t.append("The desktop stopped. Go back to the terminal and choose Desktop to start it again.\n");
                }
                t.append("frames drawn: ").append(Display.frameCount()).append("\n\n");
                if (!alive || secs >= 40) t.append(Display.logs());
                status.setText(t);
            }
            view.postDelayed(this, 500);
        }
    };

    /** The game screen's status: starting, or why it stopped; it closes when the game quits. */
    private void gameTick() {
        Display.Window w = Display.shown(Display.windows());
        Display.seenShown = w == null ? 0 : w.id; // not a new window for the terminal's watch
        boolean alive = game.equals(Games.running());
        int windows = Display.windowCount();
        if (alive && windows > 0) {
            gameShown = true;
            statusBox.setVisibility(View.GONE);
            return;
        }
        if (!alive && gameShown) { // the player quit from the game's own menu
            finish();
            return;
        }
        long secs = (android.os.SystemClock.uptimeMillis() - openedAt) / 1000;
        statusBox.setVisibility(View.VISIBLE);
        StringBuilder t = new StringBuilder();
        if (alive) t.append("Starting ").append(gameName).append("\u2026 ").append(secs).append(" s\n");
        else t.append(gameName).append(" stopped before showing a window. What it said:\n\n");
        if (!alive || secs >= 20) t.append(Display.logs());
        status.setText(t);
    }

    private void confirmQuit() {
        new Sheet(this, "Quit " + gameName + "?")
                .text("Unsaved progress in the game is lost.")
                .danger("Quit", null, () -> {
                    view.removeCallbacks(tick);
                    Games.stop();
                    finish();
                })
                .row("Keep playing", null, () -> {})
                .show();
    }

    /** The game screen's corner: controls on/off, gyro on/off, keyboard, quit. */
    private View gameControls() {
        LinearLayout bar = new LinearLayout(this);
        int pad0 = Theme.dp(this, 6);
        bar.setPadding(pad0, pad0, pad0, pad0);
        TextView[] gyro = new TextView[1];
        bar.addView(control("\uD83C\uDFAE", "Show or hide the controls", v -> {
            pad.setShown(!pad.shown());
            v.setAlpha(pad.shown() ? 1f : 0.5f);
        }));
        gyro[0] = control("\u29BF", "Gyro aiming on or off", v -> {
            pad.setGyro(!pad.gyro());
            v.setAlpha(pad.gyro() ? 1f : 0.5f);
        });
        gyro[0].setAlpha(pad.gyro() ? 1f : 0.5f);
        bar.addView(gyro[0]);
        bar.addView(control("\u2328", "Keyboard", v -> {
            InputMethodManager im = getSystemService(InputMethodManager.class);
            view.requestFocus();
            im.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
        }));
        bar.addView(control("\u2715", "Quit the game", v -> confirmQuit()));
        return bar;
    }

    /**
     * The close button: the desktop ends completely (its programs with it), or is kept
     * running behind the terminal. The back gesture keeps it running.
     */
    private void confirmClose() {
        new Sheet(this, "Close the desktop?")
                .text("Its programs end; unsaved work in them is lost. Open it again any time from the menu.")
                .danger("Close the desktop", null, () -> {
                    view.removeCallbacks(tick);
                    new Thread(Display::close, "close-desktop").start();
                    finish();
                })
                .row("Keep it running", "Back to the terminal; the desktop stays as it is", this::finish)
                .show();
    }

    @Override
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        if (Sheet.back()) return;
        if (game != null) {
            confirmQuit();
            return;
        }
        super.onBackPressed(); // back to the terminal; the desktop keeps running
    }

    /** Windows, keyboard, minimize, maximize and close, small and see-through in a corner. */
    private View controls() {
        LinearLayout bar = new LinearLayout(this);
        int pad = Theme.dp(this, 6);
        bar.setPadding(pad, pad, pad, pad);
        bar.addView(control("\u2630", "Windows", v -> showWindows()));
        bar.addView(control("⌨", "Keyboard", v -> {
            InputMethodManager im = getSystemService(InputMethodManager.class);
            view.requestFocus();
            im.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
        }));
        bar.addView(control("\u2014", "Minimize: the window keeps running", v -> {
            Display.Window w = Display.shown(Display.windows());
            if (w != null) Display.window(w.id, Display.MINIMIZE);
        }));
        maximize = control("\u25A1", "Maximize or restore", v -> {
            Display.Window w = Display.shown(Display.windows());
            if (w != null) Display.window(w.id, w.maximized ? Display.RESTORE : Display.MAXIMIZE);
        });
        bar.addView(maximize);
        bar.addView(control("✕", "Close the window", v -> {
            Display.Window w = Display.shown(Display.windows());
            if (w == null && !Display.sessionAlive()) finish();
            else if (w == null || w.desktop()) confirmClose();
            else Display.window(w.id, Display.CLOSE);
        }));
        return bar;
    }

    /** The windows, to put one on screen; a minimized one comes back. */
    private void showWindows() {
        Sheet s = new Sheet(this, "Windows");
        for (Display.Window w : Display.windows()) {
            String name = w.desktop() ? "Desktop" : w.title.isEmpty() ? "Window " + w.id : w.title;
            s.row(name, w.shown ? "On screen" : w.hidden ? "Minimized" : null, () -> show(w.id));
        }
        s.row("Back to the terminal", "The windows keep running", this::finish).show();
    }

    private void show(int id) {
        Display.window(id, Display.SHOW);
        holdUntil = android.os.SystemClock.uptimeMillis() + 1500;
    }

    private TextView control(String glyph, String description, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(glyph);
        t.setTextColor(Color.WHITE);
        t.setTextSize(16);
        t.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(110, 0, 0, 0));
        bg.setCornerRadius(Theme.dp(this, 8));
        t.setBackground(bg);
        t.setContentDescription(description);
        t.setOnClickListener(l);
        int s = Theme.dp(this, 40);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(s, s);
        lp.leftMargin = Theme.dp(this, 6);
        t.setLayoutParams(lp);
        t.setFocusable(false);
        return t;
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        scaleX = Display.width / (float) Math.max(1, w);
        scaleY = Display.height / (float) Math.max(1, h);
        Display.setSurface(holder.getSurface(), w, h);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Display.setSurface(null, 0, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Capture.setScreen(this);
        immersive();
        if (openedAt == 0) openedAt = android.os.SystemClock.uptimeMillis();
        if (game == null) {
            // Opened again with every window minimized: the top one comes back.
            java.util.List<Display.Window> ws = Display.windows();
            if (!ws.isEmpty() && Display.shown(ws) == null) show(ws.get(ws.size() - 1).id);
        }
        view.removeCallbacks(tick);
        view.post(tick);
        if (pad != null) pad.sensors(true);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Capture.setScreen(null);
        view.removeCallbacks(tick);
        if (pad != null) {
            pad.sensors(false);
            pad.releaseAll();
        }
    }

    // ------------------------------------------------------------------ touch and mouse

    private float downX, downY;
    private boolean pending, dragging, scrolling;
    /** A program's window, not the desktop: fingers scroll and pinch; held: a long press, until it moves or lifts. */
    private boolean page, held, pinching;
    private float lastScrollY, lastScrollX, span;
    /** Chromium moves a page 12 pixels for each one of finger scrolling it is told. */
    private static final float PAN = 1 / 12f;
    private final Runnable longPress = () -> {
        if (!pending) return;
        pending = false;
        if (page) held = true;
        else rightClick();
        view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    };

    private static void rightClick() {
        Display.button(Display.BTN_RIGHT, true);
        Display.button(Display.BTN_RIGHT, false);
    }

    /** The fingers lifted, or one of two did: what they were doing ends. */
    private void endTouch() {
        view.removeCallbacks(longPress);
        if (dragging) Display.button(Display.BTN_LEFT, false);
        if (pinching) Display.pinch(0);
        else if (scrolling && page) Display.pan(0, 0);
        pending = dragging = scrolling = held = pinching = false;
    }

    void moveTo(float x, float y) {
        Display.motion(x * scaleX, y * scaleY);
    }

    boolean touch(MotionEvent e) {
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) return mouse(e);
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                Display.Window w = Display.shown(Display.windows());
                page = w != null && !w.desktop();
                pending = true;
                dragging = scrolling = held = pinching = false;
                moveTo(downX, downY);
                view.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                // A second finger: scrolling or a pinch, not a click or a drag.
                endTouch();
                scrolling = true;
                lastScrollX = avgX(e);
                lastScrollY = avgY(e);
                span = span(e);
                if (page) moveTo(lastScrollX, lastScrollY); // a pinch zooms between the fingers
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                endTouch();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (page && scrolling && !pinching && e.getPointerCount() > 1 && Math.abs(span(e) - span) > 2 * slop) {
                    Display.pan(0, 0);
                    pinching = true;
                    span = span(e);
                }
                if (pinching) {
                    Display.pinch(span(e) / span);
                    return true;
                }
                if (scrolling) {
                    float x = avgX(e), y = avgY(e);
                    // Content follows the fingers: dragging up scrolls down.
                    float dy = (lastScrollY - y) * scaleY, dx = (lastScrollX - x) * scaleX;
                    if (Math.abs(dy) >= 1 || Math.abs(dx) >= 1) {
                        if (page) Display.pan(dx * PAN, dy * PAN);
                        else Display.axis(dx, dy);
                        lastScrollX = x;
                        lastScrollY = y;
                    }
                    return true;
                }
                if ((pending || held) && Math.hypot(e.getX() - downX, e.getY() - downY) > slop) {
                    view.removeCallbacks(longPress);
                    if (page && pending) {
                        pending = false;
                        scrolling = true;
                        lastScrollX = e.getX();
                        lastScrollY = e.getY();
                        return true;
                    }
                    pending = held = false;
                    dragging = true;
                    Display.button(Display.BTN_LEFT, true);
                }
                if (dragging) moveTo(e.getX(), e.getY());
                return true;
            case MotionEvent.ACTION_UP:
                if (pending) {
                    Display.button(Display.BTN_LEFT, true);
                    Display.button(Display.BTN_LEFT, false);
                } else if (held) {
                    rightClick();
                } else if (dragging) {
                    moveTo(e.getX(), e.getY());
                }
                endTouch();
                return true;
            case MotionEvent.ACTION_CANCEL:
                endTouch();
                return true;
            default:
                return true;
        }
    }

    private static float avgX(MotionEvent e) {
        float s = 0;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getX(i);
        return s / e.getPointerCount();
    }

    private static float avgY(MotionEvent e) {
        float s = 0;
        for (int i = 0; i < e.getPointerCount(); i++) s += e.getY(i);
        return s / e.getPointerCount();
    }

    /** The distance between the first two fingers. */
    private static float span(MotionEvent e) {
        return (float) Math.max(1, Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)));
    }

    private static int buttonCode(int androidButton) {
        switch (androidButton) {
            case MotionEvent.BUTTON_SECONDARY: return Display.BTN_RIGHT;
            case MotionEvent.BUTTON_TERTIARY: return Display.BTN_MIDDLE;
            default: return Display.BTN_LEFT;
        }
    }

    private boolean mouse(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_MOVE:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_UP:
                moveTo(e.getX(), e.getY());
                return true;
            case MotionEvent.ACTION_BUTTON_PRESS:
                moveTo(e.getX(), e.getY());
                Display.button(buttonCode(e.getActionButton()), true);
                return true;
            case MotionEvent.ACTION_BUTTON_RELEASE:
                moveTo(e.getX(), e.getY());
                Display.button(buttonCode(e.getActionButton()), false);
                return true;
            case MotionEvent.ACTION_SCROLL:
                moveTo(e.getX(), e.getY());
                Display.axis(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 15, -e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 15);
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ keyboard

    /**
     * A key to the desktop: a hardware keyboard's scan code is already a Linux key code;
     * the on-screen keyboard's keys are looked up, Shift added where the character needs it.
     */
    boolean keyEvent(KeyEvent e) {
        int action = e.getAction();
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK && e.getScanCode() == 0) return false; // the back gesture
        if (action == KeyEvent.ACTION_MULTIPLE && e.getCharacters() != null) {
            typeText(e.getCharacters());
            return true;
        }
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        boolean down = action == KeyEvent.ACTION_DOWN;
        int code = e.getScanCode() > 0 && e.getDevice() != null && !e.getDevice().isVirtual() ? e.getScanCode() : Keys.linuxKey(e.getKeyCode());
        if (code <= 0) {
            int ch = e.getUnicodeChar();
            if (down && ch > 0) typeText(String.valueOf((char) ch));
            return ch > 0;
        }
        boolean shift = e.isShiftPressed() && e.getScanCode() == 0;
        if (down && shift) Display.key(Keys.SHIFT, true);
        Display.key(code, down);
        if (down && shift) Display.key(Keys.SHIFT, false);
        return true;
    }

    void typeText(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            int[] k = Keys.forChar(s.charAt(i));
            if (k == null) continue;
            if (k[1] != 0) Display.key(Keys.SHIFT, true);
            Display.key(k[0], true);
            Display.key(k[0], false);
            if (k[1] != 0) Display.key(Keys.SHIFT, false);
        }
    }

    /** The surface view, which also takes the keyboard's input. */
    final class DesktopView extends SurfaceView {
        DesktopView(Activity a) {
            super(a);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            return touch(e);
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent e) {
            if (pad != null && pad.motion(e)) return true;
            return (e.isFromSource(InputDevice.SOURCE_MOUSE) && mouse(e)) || super.onGenericMotionEvent(e);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            if (pad != null && pad.key(e)) return true;
            return keyEvent(e) || super.dispatchKeyEvent(e);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo out) {
            // Raw keys, no suggestions: a desktop is not a text field.
            out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
            out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            return new BaseInputConnection(this, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    typeText(text);
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int before, int after) {
                    for (int i = 0; i < Math.max(1, before); i++) {
                        Display.key(Keys.BACKSPACE, true);
                        Display.key(Keys.BACKSPACE, false);
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent e) {
                    return keyEvent(e);
                }
            };
        }
    }

    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        if (request == Capture.REQUEST) Capture.answered(this, result, data);
    }
}
