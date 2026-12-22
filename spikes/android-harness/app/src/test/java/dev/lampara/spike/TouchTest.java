package dev.lampara.spike;

import static org.junit.Assert.assertEquals;

import android.os.Looper;
import android.view.MotionEvent;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** What fingers on a window tell the program in it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = TouchTest.FakeDisplay.class)
public class TouchTest {
    static final List<String> sent = new ArrayList<>();
    static boolean desktop;

    /** The display server, noting what it is told. */
    @Implements(value = Display.class, isInAndroidSdk = false)
    public static class FakeDisplay {
        @Implementation protected static void __staticInitializer__() {}
        @Implementation protected static List<Display.Window> windows() { return List.of(new Display.Window("1 s-m " + (desktop ? "Xwayland on :1" : "Page"))); }
        @Implementation protected static boolean sessionAlive() { return desktop; }
        @Implementation protected static void motion(float x, float y) { note("move " + (int) x + " " + (int) y); }
        @Implementation protected static void button(int code, boolean down) { note((code == Display.BTN_LEFT ? "left " : "right ") + (down ? "down" : "up")); }
        @Implementation protected static void axis(float dx, float dy) { note("wheel"); }
        @Implementation protected static void pan(float dx, float dy) { note("pan " + Math.round(dy * 12)); }
        @Implementation protected static void pinch(float scale) { note("pinch " + scale); }
        private static void note(String s) { sent.add(s); }
    }

    private DisplayActivity a;

    @Before
    public void setUp() {
        sent.clear();
        desktop = false;
        a = Robolectric.buildActivity(DisplayActivity.class).setup().get();
    }

    /** One event with fingers at x1, y1, x2, y2... */
    private void touch(int action, float... at) {
        int n = at.length / 2;
        MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] c = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            p[i] = new MotionEvent.PointerProperties();
            p[i].id = i;
            c[i] = new MotionEvent.PointerCoords();
            c[i].x = at[2 * i];
            c[i].y = at[2 * i + 1];
        }
        a.touch(MotionEvent.obtain(0, 0, action, n, p, c, 0, 0, 1, 1, 0, 0, 0, 0));
    }

    private static final int DOWN = MotionEvent.ACTION_DOWN, MOVE = MotionEvent.ACTION_MOVE, UP = MotionEvent.ACTION_UP,
            DOWN2 = MotionEvent.ACTION_POINTER_DOWN | 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT,
            UP2 = MotionEvent.ACTION_POINTER_UP | 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;

    private void hold() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
    }

    @Test
    public void aSwipeScrollsWithNoClick() {
        touch(DOWN, 300, 300);
        touch(MOVE, 300, 250);
        touch(MOVE, 300, 200);
        touch(UP, 300, 200);
        assertEquals(List.of("move 300 300", "pan 50", "pan 0"), sent);
    }

    @Test
    public void aTapClicksAndALongPressRightClicks() {
        touch(DOWN, 300, 300);
        touch(UP, 300, 300);
        assertEquals(List.of("move 300 300", "left down", "left up"), sent);
        sent.clear();
        touch(DOWN, 300, 300);
        hold();
        touch(UP, 300, 300);
        assertEquals(List.of("move 300 300", "right down", "right up"), sent);
    }

    @Test
    public void movingAfterALongPressDrags() {
        touch(DOWN, 300, 300);
        hold();
        touch(MOVE, 400, 300);
        touch(UP, 400, 300);
        assertEquals(List.of("move 300 300", "left down", "move 400 300", "move 400 300", "left up"), sent);
    }

    @Test
    public void twoFingersPinchAndTheOneLeftDoesNothing() {
        touch(DOWN, 200, 300);
        touch(DOWN2, 200, 300, 300, 300);
        touch(MOVE, 150, 300, 350, 300);
        touch(MOVE, 100, 300, 500, 300);
        touch(UP2, 100, 300, 500, 300);
        touch(MOVE, 100, 100);
        touch(UP, 100, 100);
        assertEquals(List.of("move 200 300", "move 250 300", "pan 0", "pinch 1.0", "pinch 2.0", "pinch 0.0"), sent);
    }

    @Test
    public void onTheDesktopADragDragsAndTwoFingersScroll() {
        desktop = true;
        touch(DOWN, 300, 300);
        touch(MOVE, 400, 300);
        touch(UP, 400, 300);
        assertEquals(List.of("move 300 300", "left down", "move 400 300", "move 400 300", "left up"), sent);
        sent.clear();
        touch(DOWN, 200, 300);
        touch(DOWN2, 200, 300, 300, 300);
        touch(MOVE, 200, 200, 300, 200);
        touch(UP2, 200, 200, 300, 200);
        touch(UP, 200, 200);
        assertEquals(List.of("move 200 300", "wheel"), sent);
    }
}
