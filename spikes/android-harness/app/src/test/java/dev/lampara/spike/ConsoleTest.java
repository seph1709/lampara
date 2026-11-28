package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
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

import java.io.File;
import java.io.FileOutputStream;

/**
 * The console's entry model and bash's status markers, on the real Android UI framework; and
 * renders the key states to PNGs (build/console-shots/) for review.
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
        UbuntuActivity a = c.get();
        a.clear(); // no shell under Robolectric: drop the "cannot start bash" entry
        idle();
        return a;
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    private static String text(UbuntuActivity a) {
        return find(a.getWindow().getDecorView()).getText().toString();
    }

    @Test
    public void markerClosesTheEntryWithStatusAndTime() throws Exception {
        UbuntuActivity a = launch();
        a.showCommand("false");
        a.parse(new StringBuilder("\u001e1\u001f/root/src\u001e"));
        idle();
        String t = text(a);
        assertTrue(t, t.contains("001"));
        assertTrue(t, t.contains("false"));
        assertTrue(t, t.matches("(?s).*exit 1 · \\d+\\.\\d\\d s.*"));
        assertFalse("markers never reach the screen", t.contains("\u001e"));
        TextView cwd = findText(a.getWindow().getDecorView(), "~/src");
        assertTrue("top bar shows the directory", cwd != null);
    }

    @Test
    public void markerSplitAcrossReadsIsReassembled() throws Exception {
        UbuntuActivity a = launch();
        a.showCommand("echo hi");
        StringBuilder carry = new StringBuilder("hi\n\u001e0\u001f/ro");
        a.parse(carry);
        assertEquals("\u001e0\u001f/ro", carry.toString());
        carry.append("ot\u001e");
        a.parse(carry);
        idle();
        String t = text(a);
        assertTrue(t, t.contains("hi\nexit 0"));
        assertEquals(0, carry.length());
    }

    @Test
    public void rendersKeyStates() throws Exception {
        UbuntuActivity a = launch();
        a.system("Ubuntu is installed. Type a command below, or open the menu for shortcuts.");
        a.showCommand("head -2 /etc/os-release; uname -srm");
        a.append("PRETTY_NAME=\"Ubuntu 24.04.3 LTS\"\nNAME=\"Ubuntu\"\nLinux 5.10.43 aarch64\n");
        a.parse(new StringBuilder("\u001e0\u001f/root\u001e"));
        a.showCommand("cat /nonexistent");
        a.append("cat: /nonexistent: No such file or directory\n");
        a.parse(new StringBuilder("\u001e1\u001f/root\u001e"));
        a.showCommand("apt-get update");
        a.append("Hit:1 http://ports.ubuntu.com/ubuntu-ports noble InRelease\nGet:2 http://ports.ubuntu.com/ubuntu-ports noble-updates InRelease [126 kB]\nGet:3 http://ports.ubuntu.com/ubuntu-ports noble-security InRelease [126 kB]\n");
        idle();
        shot(a, "1-entries");

        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 200; i++) many.append("Get:").append(i).append(" http://ports.ubuntu.com/ubuntu-ports noble/main arm64 Packages\n");
        a.append(many.toString());
        a.drain();
        idle();
        shot(a, "0-following"); // also lays out the grown text
        View scroll = (View) find(a.getWindow().getDecorView()).getParent();
        layout(a);
        int bottom = ((android.view.ViewGroup) scroll).getChildAt(0).getHeight() - scroll.getHeight();
        assertEquals("new output is followed to the very last line", bottom, scroll.getScrollY());
        assertTrue("follows at the bottom", ((TerminalScroll) scroll).isFollowing());

        // More output arrives: still pinned to the last line once it is laid out.
        a.append("Reading package lists... Done\n");
        a.drain();
        layout(a);
        int bottom2 = ((android.view.ViewGroup) scroll).getChildAt(0).getHeight() - scroll.getHeight();
        assertTrue(bottom2 > bottom);
        assertEquals("keeps following new lines", bottom2, scroll.getScrollY());

        // A program asking to show the top (the text's cursor) does not pull the view away.
        scroll.scrollTo(0, 0);
        idle();
        assertTrue("only a finger pauses following", ((TerminalScroll) scroll).isFollowing());
        layout(a);
        assertEquals(bottom2, scroll.getScrollY());

        // The reader drags up with a finger: following pauses.
        long now = android.os.SystemClock.uptimeMillis();
        scroll.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 100, 300, 0));
        scroll.scrollTo(0, bottom2 - 1500);
        scroll.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now + 50, android.view.MotionEvent.ACTION_UP, 100, 300, 0));
        idle();
        layout(a);
        assertFalse("scrolling up pauses following", ((TerminalScroll) scroll).isFollowing());
        shot(a, "2-scrolled-up");
        int reading = scroll.getScrollY();

        // New output while the reader holds the screen: the view stays where it is.
        scroll.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now + 2000, android.view.MotionEvent.ACTION_DOWN, 100, 300, 0));
        a.append("Get:300 held\n");
        a.drain();
        layout(a);
        assertEquals("holding the screen keeps the text still", reading, scroll.getScrollY());

        // The finger lifts; once a fling would be over, new output returns to the newest line.
        scroll.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now + 2050, android.view.MotionEvent.ACTION_UP, 100, 300, 0));
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(700));
        a.append("Get:301 newest\n");
        a.drain();
        layout(a);
        int end = ((android.view.ViewGroup) scroll).getChildAt(0).getHeight() - scroll.getHeight();
        assertTrue("new output resumes following", ((TerminalScroll) scroll).isFollowing());
        assertEquals("and shows the newest line", end, scroll.getScrollY());
    }

    /** Robolectric runs no traversals on its own: lay out the window as a frame would. */
    private static void layout(UbuntuActivity a) {
        View root = a.getWindow().getDecorView();
        root.forceLayout();
        forceAll(root);
        root.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
    }

    private static void forceAll(View v) {
        v.forceLayout();
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) forceAll(((ViewGroup) v).getChildAt(i));
    }

    private static void shot(UbuntuActivity a, String name) throws Exception {
        layout(a);
        idle();
        View root = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        root.draw(new android.graphics.Canvas(b));
        File dir = new File("build/console-shots");
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    private static TextView find(View v) {
        if (v instanceof TextView && ((TextView) v).isTextSelectable()) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i));
                if (t != null) return t;
            }
        }
        return null;
    }

    private static TextView findText(View v, String s) {
        if (v instanceof TextView && ((TextView) v).getText().toString().equals(s)) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = findText(g.getChildAt(i), s);
                if (t != null) return t;
            }
        }
        return null;
    }
}
