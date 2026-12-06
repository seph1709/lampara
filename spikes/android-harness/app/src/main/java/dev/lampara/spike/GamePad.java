package dev.lampara.spike;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * The game screen's controls, drawn by lampara over the game (the game's frames are on their
 * own surface below; this view is redrawn only when a control moves). Everything here becomes
 * keyboard and mouse input on the display server:
 *
 * <p>Two modes, per game. As a game controller (ADR-0025): the stick, A B X Y, LB RB, Start and
 * Back are the virtual gamepad's (/dev/input/event200), and so is a Bluetooth gamepad, whole.
 * As keyboard and mouse:
 *
 * <ul>
 *   <li>Left: a stick that appears where the thumb lands; it presses the arrow keys (or WASD).
 *   <li>Right: A (Space), B (Enter), X (left click), Y (right click); Esc at the top left.
 *   <li>Anywhere else: the camera. While the game holds the mouse (its mouse look: pointer
 *       lock), a drag turns the camera (relative motion) and a tap clicks; otherwise a tap
 *       clicks where it lands and a drag drags, for menus.
 *   <li>Gyro: while the game holds the mouse, turning the phone turns the camera.
 *   <li>A Bluetooth gamepad: sticks, buttons, triggers and the d-pad, the same way.
 * </ul>
 */
final class GamePad extends View implements SensorEventListener {
    private static final int UP = 0, LEFT = 1, DOWN = 2, RIGHT = 3;
    private static final int[] ARROWS = {103, 105, 108, 106}, WASD = {17, 30, 31, 32};
    private static final int KEY_ESC = 1, KEY_ENTER = 28, KEY_SPACE = 57, KEY_TAB = 15, KEY_LSHIFT = 42, KEY_LCTRL = 29;
    /** Camera: desktop pixels per pixel dragged, per radian turned, per frame of full right stick. */
    private static final float DRAG = 1.6f, GYRO = 700f, RSTICK = 22f;

    private final DisplayActivity a;
    private final float slop;
    private final Paint base = new Paint(Paint.ANTI_ALIAS_FLAG), knob = new Paint(Paint.ANTI_ALIAS_FLAG),
            pressed = new Paint(Paint.ANTI_ALIAS_FLAG), label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean shown = true, gyro;
    private int rotation = Surface.ROTATION_90;

    /** A held direction set: which of up, left, down, right are pressed, as keys. */
    private static final class Dir {
        final int[] keys;
        final boolean[] on = new boolean[4];

        Dir(int[] keys) {
            this.keys = keys;
        }

        void set(float x, float y) {
            put(UP, y < -0.4f);
            put(DOWN, y > 0.4f);
            put(LEFT, x < -0.4f);
            put(RIGHT, x > 0.4f);
        }

        private void put(int d, boolean v) {
            if (on[d] == v) return;
            on[d] = v;
            Display.key(keys[d], v);
        }
    }

    private final Dir stick, padStick, hat = new Dir(ARROWS);

    /** A round button: a key, a mouse button (key 0), or a gamepad button (pad not 0). */
    private static final class Btn {
        final String name;
        final int key, mouse, pad;
        float x, y, r;
        int pointer = -1;

        Btn(String name, int key, int mouse) {
            this(name, key, mouse, 0);
        }

        Btn(String name, int key, int mouse, int pad) {
            this.name = name;
            this.key = key;
            this.mouse = mouse;
            this.pad = pad;
        }
    }

    // Linux's gamepad codes (the xpad layout the device reports, gamepad.rs).
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int BTN_A = 0x130, BTN_B = 0x131, BTN_X = 0x133, BTN_Y = 0x134, BTN_TL = 0x136, BTN_TR = 0x137,
            BTN_SELECT = 0x13a, BTN_START = 0x13b, BTN_MODE = 0x13c, BTN_THUMBL = 0x13d, BTN_THUMBR = 0x13e;
    private static final int ABS_X = 0, ABS_Y = 1, ABS_Z = 2, ABS_RX = 3, ABS_RY = 4, ABS_RZ = 5, ABS_HAT0X = 0x10, ABS_HAT0Y = 0x11;

    /** Whether the controls are the game controller's (else keyboard and mouse). */
    private final boolean asPad;
    private final Btn[] btns;
    /** The axis values last sent, so only changes go out. */
    private final int[] axisSent = new int[0x12];

    // The stick: its finger, where it landed (the centre) and where it is.
    private int stickId = -1;
    private float restX, restY, cx, cy, kx, ky, radius;
    // The camera finger.
    private int lookId = -1;
    private float lx, ly, downX, downY;
    private boolean moved, dragging;

    GamePad(DisplayActivity a, String keys, boolean asPad) {
        super(a);
        this.a = a;
        this.asPad = asPad;
        btns = asPad
                ? new Btn[] {new Btn("A", 0, 0, BTN_A), new Btn("B", 0, 0, BTN_B), new Btn("X", 0, 0, BTN_X), new Btn("Y", 0, 0, BTN_Y),
                    new Btn("Start", 0, 0, BTN_START), new Btn("Back", 0, 0, BTN_SELECT), new Btn("LB", 0, 0, BTN_TL), new Btn("RB", 0, 0, BTN_TR)}
                : new Btn[] {new Btn("A", KEY_SPACE, 0), new Btn("B", KEY_ENTER, 0), new Btn("X", 0, Display.BTN_LEFT), new Btn("Y", 0, Display.BTN_RIGHT),
                    new Btn("Esc", KEY_ESC, 0)};
        stick = new Dir("wasd".equals(keys) ? WASD : ARROWS);
        padStick = new Dir("wasd".equals(keys) ? WASD : ARROWS);
        slop = ViewConfiguration.get(a).getScaledTouchSlop();
        base.setColor(Color.argb(46, 255, 255, 255));
        knob.setColor(Color.argb(110, 255, 255, 255));
        pressed.setColor(Color.argb(130, 250, 190, 60));
        label.setColor(Color.argb(200, 255, 255, 255));
        label.setTextAlign(Paint.Align.CENTER);
        label.setTypeface(Theme.SANS_MEDIUM);
        gyro = a.getSharedPreferences("games", Context.MODE_PRIVATE).getBoolean("gyro", true);
        setFocusable(false);
    }

    boolean shown() {
        return shown;
    }

    void setShown(boolean on) {
        shown = on;
        invalidate();
    }

    boolean gyro() {
        return gyro;
    }

    void setGyro(boolean on) {
        gyro = on;
        a.getSharedPreferences("games", Context.MODE_PRIVATE).edit().putBoolean("gyro", on).apply();
        sensors(true);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float u = Math.min(w, h);
        radius = u * 0.15f;
        restX = u * 0.30f;
        restY = h - u * 0.30f;
        cx = kx = restX;
        cy = ky = restY;
        float r = u * 0.085f, d = r * 1.6f, bx = w - u * 0.30f, by = h - u * 0.30f;
        place(btns[0], bx, by + d, r);
        place(btns[1], bx + d, by, r);
        place(btns[2], bx - d, by, r);
        place(btns[3], bx, by - d, r);
        place(btns[4], u * 0.10f, u * 0.10f, r * 0.7f);
        if (asPad) {
            place(btns[5], u * 0.10f + r * 1.7f, u * 0.10f, r * 0.7f);
            place(btns[6], bx - d * 1.4f, by - d * 2.0f, r * 0.75f);
            place(btns[7], bx + d * 1.4f, by - d * 2.0f, r * 0.75f);
        }
        label.setTextSize(r * 0.6f);
        android.view.Display d0 = a.getWindowManager().getDefaultDisplay();
        rotation = d0 == null ? Surface.ROTATION_90 : d0.getRotation();
    }

    private static void place(Btn b, float x, float y, float r) {
        b.x = x;
        b.y = y;
        b.r = r;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (!shown) return;
        c.drawCircle(cx, cy, radius, base);
        c.drawCircle(kx, ky, radius * 0.45f, knob);
        for (Btn b : btns) {
            c.drawCircle(b.x, b.y, b.r, b.pointer >= 0 ? pressed : base);
            c.drawText(b.name, b.x, b.y - (label.descent() + label.ascent()) / 2, label);
        }
    }

    // ------------------------------------------------------------------ touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                down(e.getPointerId(i), e.getX(i), e.getY(i));
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) move(e.getPointerId(i), e.getX(i), e.getY(i));
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                up(e.getPointerId(i), false);
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); i++) up(e.getPointerId(i), true);
                break;
            default:
                break;
        }
        return true;
    }

    private void down(int id, float x, float y) {
        if (shown) {
            for (Btn b : btns) {
                if (b.pointer < 0 && Math.hypot(x - b.x, y - b.y) < b.r * 1.25f) {
                    b.pointer = id;
                    press(b, true);
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    invalidate();
                    return;
                }
            }
            if (stickId < 0 && x < getWidth() * 0.45f && y > getHeight() * 0.35f) {
                stickId = id;
                cx = kx = x;
                cy = ky = y;
                invalidate();
                return;
            }
        }
        if (lookId < 0) {
            lookId = id;
            lx = downX = x;
            ly = downY = y;
            moved = dragging = false;
            if (!Display.pointerLocked()) a.moveTo(x, y);
        }
    }

    private void move(int id, float x, float y) {
        if (id == stickId) {
            float dx = (x - cx) / radius, dy = (y - cy) / radius;
            float len = (float) Math.hypot(dx, dy);
            if (len > 1) {
                dx /= len;
                dy /= len;
            }
            kx = cx + dx * radius;
            ky = cy + dy * radius;
            if (asPad) {
                axis(ABS_X, dx);
                axis(ABS_Y, dy);
                sync();
            } else {
                stick.set(dx, dy);
            }
            invalidate();
        } else if (id == lookId) {
            float dx = x - lx, dy = y - ly;
            lx = x;
            ly = y;
            if (!moved && Math.hypot(x - downX, y - downY) > slop) moved = true;
            if (Display.pointerLocked()) {
                if (dx != 0 || dy != 0) Display.relative(dx * a.scaleX * DRAG, dy * a.scaleY * DRAG);
            } else if (moved) {
                if (!dragging) {
                    dragging = true;
                    Display.button(Display.BTN_LEFT, true);
                }
                a.moveTo(x, y);
            }
        }
    }

    private void up(int id, boolean cancel) {
        for (Btn b : btns) {
            if (b.pointer == id) {
                b.pointer = -1;
                press(b, false);
                invalidate();
                return;
            }
        }
        if (id == stickId) {
            stickId = -1;
            stick.set(0, 0);
            if (asPad) {
                axis(ABS_X, 0);
                axis(ABS_Y, 0);
                sync();
            }
            cx = kx = restX;
            cy = ky = restY;
            invalidate();
        } else if (id == lookId) {
            lookId = -1;
            if (dragging) Display.button(Display.BTN_LEFT, false);
            else if (!moved && !cancel) {
                Display.button(Display.BTN_LEFT, true);
                Display.button(Display.BTN_LEFT, false);
            }
            moved = dragging = false;
        }
    }

    private static void press(Btn b, boolean down) {
        if (b.pad != 0) {
            Display.pad(EV_KEY, b.pad, down ? 1 : 0);
            Display.pad(EV_SYN, 0, 0);
        } else if (b.key != 0) {
            Display.key(b.key, down);
        } else {
            Display.button(b.mouse, down);
        }
    }

    /** A gamepad axis from -1..1 (sticks), 0..1 (triggers, `trigger`) or -1, 0, 1 (hat). */
    private void axis(int code, float v) {
        int value;
        if (code == ABS_Z || code == ABS_RZ) value = Math.round(Math.max(0, Math.min(1, v)) * 255);
        else if (code >= ABS_HAT0X) value = v < -0.5f ? -1 : v > 0.5f ? 1 : 0;
        else value = Math.round(Math.max(-1, Math.min(1, v)) * 32767);
        if (axisSent[code] == value) return;
        axisSent[code] = value;
        Display.pad(EV_ABS, code, value);
    }

    private static void sync() {
        Display.pad(EV_SYN, 0, 0);
    }

    /** Everything let go (the screen left): no key stays held in the game. */
    void releaseAll() {
        for (Btn b : btns) {
            if (b.pointer >= 0) press(b, false);
            b.pointer = -1;
        }
        if (dragging) Display.button(Display.BTN_LEFT, false);
        stickId = lookId = -1;
        moved = dragging = false;
        stick.set(0, 0);
        padStick.set(0, 0);
        hat.set(0, 0);
        rsx = rsy = 0;
        if (asPad) {
            for (int c : new int[] {ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ, ABS_HAT0X, ABS_HAT0Y}) axis(c, 0);
            for (int c : new int[] {BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR, BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR}) Display.pad(EV_KEY, c, 0);
            sync();
        }
        trigger(true, false);
        trigger(false, false);
        cx = kx = restX;
        cy = ky = restY;
        invalidate();
    }

    // ------------------------------------------------------------------ gyro

    private long lastGyro;

    void sensors(boolean on) {
        SensorManager sm = a.getSystemService(SensorManager.class);
        if (sm == null) return;
        sm.unregisterListener(this);
        lastGyro = 0;
        Sensor g = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (on && gyro && g != null) sm.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        long t = e.timestamp;
        long last = lastGyro;
        lastGyro = t;
        if (last == 0 || !Display.pointerLocked()) return;
        float dt = (t - last) * 1e-9f;
        if (dt <= 0 || dt > 0.1f) return;
        float wx = e.values[0], wy = e.values[1];
        // Rotation about the screen's vertical axis turns the camera sideways, about its
        // horizontal axis up and down; which device axis that is depends on how it is held.
        float yaw, pitch;
        switch (rotation) {
            case Surface.ROTATION_270: yaw = -wx; pitch = wy; break;
            case Surface.ROTATION_90: yaw = wx; pitch = -wy; break;
            case Surface.ROTATION_180: yaw = -wy; pitch = -wx; break;
            default: yaw = wy; pitch = wx; break;
        }
        if (Math.abs(yaw) < 0.02f) yaw = 0; // the sensor's noise at rest
        if (Math.abs(pitch) < 0.02f) pitch = 0;
        if (yaw == 0 && pitch == 0) return;
        Display.relative(-yaw * dt * GYRO, -pitch * dt * GYRO);
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {}

    // ------------------------------------------------------------------ gamepads

    private static boolean isPad(int source) {
        return (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    /** A gamepad button; false for anything else (it goes on as a keyboard key). */
    boolean key(KeyEvent e) {
        if (!isPad(e.getSource())) return false;
        int act = e.getAction();
        if (act != KeyEvent.ACTION_DOWN && act != KeyEvent.ACTION_UP) return false;
        if (e.getRepeatCount() > 0) return true;
        boolean down = act == KeyEvent.ACTION_DOWN;
        if (asPad) return padKey(e.getKeyCode(), down);
        int key = 0, mouse = 0;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A: key = KEY_SPACE; break;
            case KeyEvent.KEYCODE_BUTTON_B: key = KEY_ESC; break;
            case KeyEvent.KEYCODE_BUTTON_X: mouse = Display.BTN_LEFT; break;
            case KeyEvent.KEYCODE_BUTTON_Y: key = KEY_ENTER; break;
            case KeyEvent.KEYCODE_BUTTON_L1: mouse = Display.BTN_RIGHT; break;
            case KeyEvent.KEYCODE_BUTTON_R1: mouse = Display.BTN_LEFT; break;
            case KeyEvent.KEYCODE_BUTTON_START: key = KEY_ESC; break;
            case KeyEvent.KEYCODE_BUTTON_SELECT: key = KEY_TAB; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: key = KEY_LSHIFT; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: key = KEY_LCTRL; break;
            case KeyEvent.KEYCODE_DPAD_UP: key = ARROWS[UP]; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: key = ARROWS[LEFT]; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: key = ARROWS[DOWN]; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: key = ARROWS[RIGHT]; break;
            case KeyEvent.KEYCODE_DPAD_CENTER: key = KEY_ENTER; break;
            case KeyEvent.KEYCODE_BUTTON_L2: case KeyEvent.KEYCODE_BUTTON_R2: return true; // the triggers' axes do it
            default: return false;
        }
        if (key != 0) Display.key(key, down);
        else Display.button(mouse, down);
        return true;
    }

    /** A gamepad's button, as the game controller's. */
    private boolean padKey(int keyCode, boolean down) {
        int code;
        switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A: code = BTN_A; break;
            case KeyEvent.KEYCODE_BUTTON_B: code = BTN_B; break;
            case KeyEvent.KEYCODE_BUTTON_X: code = BTN_X; break;
            case KeyEvent.KEYCODE_BUTTON_Y: code = BTN_Y; break;
            case KeyEvent.KEYCODE_BUTTON_L1: code = BTN_TL; break;
            case KeyEvent.KEYCODE_BUTTON_R1: code = BTN_TR; break;
            case KeyEvent.KEYCODE_BUTTON_SELECT: code = BTN_SELECT; break;
            case KeyEvent.KEYCODE_BUTTON_START: code = BTN_START; break;
            case KeyEvent.KEYCODE_BUTTON_MODE: code = BTN_MODE; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: code = BTN_THUMBL; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: code = BTN_THUMBR; break;
            // A d-pad that comes as keys: the hat, as xpad reports it.
            case KeyEvent.KEYCODE_DPAD_UP: axis(ABS_HAT0Y, down ? -1 : 0); sync(); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: axis(ABS_HAT0Y, down ? 1 : 0); sync(); return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: axis(ABS_HAT0X, down ? -1 : 0); sync(); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: axis(ABS_HAT0X, down ? 1 : 0); sync(); return true;
            case KeyEvent.KEYCODE_BUTTON_L2: case KeyEvent.KEYCODE_BUTTON_R2: return true; // their axes
            default: return false;
        }
        Display.pad(EV_KEY, code, down ? 1 : 0);
        sync();
        return true;
    }

    private float rsx, rsy;
    private boolean framing, rightHeld, leftHeld;

    /** The right stick turns the camera every frame it is pushed. */
    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long t) {
            if (Math.abs(rsx) < 0.15f && Math.abs(rsy) < 0.15f) {
                framing = false;
                return;
            }
            // Squared response: fine aim near the centre, fast turns at the edge.
            Display.relative(rsx * Math.abs(rsx) * RSTICK, rsy * Math.abs(rsy) * RSTICK);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /** A gamepad's sticks, triggers and hat; false for other motion. */
    boolean motion(MotionEvent e) {
        if (!isPad(e.getSource()) || e.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        if (asPad) {
            axis(ABS_X, e.getAxisValue(MotionEvent.AXIS_X));
            axis(ABS_Y, e.getAxisValue(MotionEvent.AXIS_Y));
            axis(ABS_RX, e.getAxisValue(MotionEvent.AXIS_Z));
            axis(ABS_RY, e.getAxisValue(MotionEvent.AXIS_RZ));
            axis(ABS_Z, Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)));
            axis(ABS_RZ, Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)));
            axis(ABS_HAT0X, e.getAxisValue(MotionEvent.AXIS_HAT_X));
            axis(ABS_HAT0Y, e.getAxisValue(MotionEvent.AXIS_HAT_Y));
            sync();
            return true;
        }
        padStick.set(e.getAxisValue(MotionEvent.AXIS_X), e.getAxisValue(MotionEvent.AXIS_Y));
        hat.set(e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_HAT_Y));
        rsx = e.getAxisValue(MotionEvent.AXIS_Z);
        rsy = e.getAxisValue(MotionEvent.AXIS_RZ);
        if (!framing && (Math.abs(rsx) >= 0.15f || Math.abs(rsy) >= 0.15f)) {
            framing = true;
            Choreographer.getInstance().postFrameCallback(frame);
        }
        float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
        float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
        trigger(true, rt > 0.5f);
        trigger(false, lt > 0.5f);
        return true;
    }

    /** Right trigger: fire (left button); left trigger: aim (right button). */
    private void trigger(boolean right, boolean on) {
        if (right) {
            if (on != leftHeld) Display.button(Display.BTN_LEFT, leftHeld = on);
        } else if (on != rightHeld) {
            Display.button(Display.BTN_RIGHT, rightHeld = on);
        }
    }
}
