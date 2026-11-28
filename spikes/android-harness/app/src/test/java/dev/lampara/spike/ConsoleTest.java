package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.time.Duration;

/**
 * The console on the real Android UI framework: launch, the top bar following the shell's
 * marks, scrolling and following, and renders of real recorded programs to PNGs
 * (build/console-shots/) for review. (The native terminal library is absent here, so the
 * shell itself does not start; the app must say so, not crash.)
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w393dp-h852dp-xxhdpi")
public class ConsoleTest {

    private UbuntuActivity launch() throws Exception {
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        File root = new File(c.get().getFilesDir(), "ubuntu");
        assertTrue(root.mkdirs() || root.isDirectory());
        new File(root, ".lampara-installed").createNewFile();
        c.setup().visible();
        idle();
        return c.get();
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    private static byte[] recording(String name) throws Exception {
        try (InputStream in = ConsoleTest.class.getResourceAsStream("/terminal/" + name + ".bin")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void feed(UbuntuActivity a, byte[] bytes) {
        a.session().emulator.append(bytes, 0, bytes.length);
        a.terminalView().onScreenChanged();
        idle();
    }

    private static void feed(UbuntuActivity a, String s) {
        feed(a, s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    public void launchesAndExplainsAMissingTerminalLibrary() throws Exception {
        UbuntuActivity a = launch();
        String screen = a.session().emulator.screenText();
        assertTrue(screen, screen.contains("Cannot start the terminal"));
    }

    @Test
    public void topBarFollowsTheShellsMarks() throws Exception {
        UbuntuActivity a = launch();
        feed(a, "\033]7;file://localhost/root/src\007\033]133;C\007");
        TextView status = find(a.getWindow().getDecorView(), "~/src");
        assertTrue("directory shown", status != null);
        feed(a, "\033]133;D;1\007");
        assertTrue("still shown after the command", find(a.getWindow().getDecorView(), "~/src") != null);
    }

    @Test
    public void readingBackPausesUntilNewOutput() throws Exception {
        UbuntuActivity a = launch();
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 300; i++) many.append("line ").append(i).append("\r\n");
        feed(a, many.toString());
        TerminalView v = a.terminalView();
        layout(a);
        assertTrue(v.following());

        // A finger drags the text down: reading back.
        long t = SystemClock.uptimeMillis();
        v.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100, 200, 0));
        for (int i = 1; i <= 10; i++) v.dispatchTouchEvent(MotionEvent.obtain(t, t + i * 16, MotionEvent.ACTION_MOVE, 100, 200 + i * 60, 0));
        assertFalse("dragging back pauses following", v.following());

        // New output while the finger holds the screen: still reading.
        feed(a, "while holding\r\n");
        assertFalse("holding keeps the place", v.following());
        v.dispatchTouchEvent(MotionEvent.obtain(t, t + 200, MotionEvent.ACTION_UP, 100, 800, 0));
        shot(a, "2-reading-back");

        // Lifted, and a moment later new output: back to the newest line.
        ShadowSystemClock.advanceBy(Duration.ofMillis(1600));
        feed(a, "newest\r\n");
        assertTrue("new output follows again", v.following());
    }

    @Test
    public void rendersRealPrograms() throws Exception {
        UbuntuActivity a = launch();
        a.clear();
        // The recordings are 80 columns wide: a text size (as after pinching out) that gives
        // the view at least that many, as the program would have been told by the terminal.
        a.terminalView().setTextSize(7.5f);
        layout(a);
        assertTrue("grid is " + a.session().emulator.cols() + " wide", a.session().emulator.cols() >= 80);
        for (String scene : new String[] {"htop", "vim", "colors", "less"}) {
            feed(a, "\033c"); // a fresh screen for each program
            feed(a, recording(scene));
            shot(a, "1-" + scene);
        }
    }

    /** Robolectric runs no traversals on its own: lay out the window as a frame would. */
    private static void layout(UbuntuActivity a) {
        View root = a.getWindow().getDecorView();
        forceAll(root);
        root.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
        idle();
    }

    private static void forceAll(View v) {
        v.forceLayout();
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) forceAll(((ViewGroup) v).getChildAt(i));
    }

    private static void shot(UbuntuActivity a, String name) throws Exception {
        layout(a);
        View root = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        root.draw(new android.graphics.Canvas(b));
        File dir = new File("build/console-shots");
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static TextView find(View v, String suffix) {
        if (v instanceof TextView && ((TextView) v).getText().toString().endsWith(suffix)) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), suffix);
                if (t != null) return t;
            }
        }
        return null;
    }
}
