package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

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

    @org.junit.Before
    public void freshApp() {
        UbuntuActivity.resetSessions(); // sessions are the process's: none from an earlier test
    }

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

    /** The view position of the middle of cell (row, col). */
    private static float[] cell(TerminalView v, int row, int col) {
        return new float[] {v.getPaddingLeft() + (col + 0.5f) * v.cellWidth(), v.getPaddingTop() + (row + 0.5f) * v.cellHeight()};
    }

    private static int rowOf(UbuntuActivity a, String text) {
        TerminalEmulator t = a.session().emulator;
        for (int r = 0; r < t.rows(); r++) if (t.line(r).text().contains(text)) return r;
        throw new AssertionError(text + " not on screen");
    }

    @Test
    public void longPressSelectsAndHandlesExtendIt() throws Exception {
        UbuntuActivity a = launch();
        a.clear();
        layout(a);
        feed(a, "$ cat /etc/apt/sources.list\r\ndeb http://ports.ubuntu.com/ noble main\r\n");
        TerminalView v = a.terminalView();
        int row = rowOf(a, "cat /etc");
        int col = a.session().emulator.line(row).text().indexOf("/etc") + 3;
        float[] p = cell(v, row, col);

        // Long press on the path: the whole path is selected.
        long t = SystemClock.uptimeMillis();
        v.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, p[0], p[1], 0));
        ShadowSystemClock.advanceBy(Duration.ofMillis(700));
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(700));
        assertTrue("long press starts a selection", v.selecting());
        assertEquals("/etc/apt/sources.list", v.selectedText());

        // Still holding, the finger moves down a line: the selection follows it.
        int end = a.session().emulator.line(row + 1).text().indexOf("noble") + 5;
        float[] q = cell(v, row + 1, end);
        long t2 = SystemClock.uptimeMillis();
        v.dispatchTouchEvent(MotionEvent.obtain(t, t2, MotionEvent.ACTION_MOVE, q[0] + v.cellWidth() / 2, q[1], 0));
        v.dispatchTouchEvent(MotionEvent.obtain(t, t2 + 16, MotionEvent.ACTION_UP, q[0] + v.cellWidth() / 2, q[1], 0));
        assertEquals("/etc/apt/sources.list\ndeb http://ports.ubuntu.com/ noble", v.selectedText());
        shot(a, "3-selection");

        // Output keeps arriving: the selection stays on its text.
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 5; i++) many.append("more ").append(i).append("\r\n");
        feed(a, many.toString());
        assertEquals("/etc/apt/sources.list\ndeb http://ports.ubuntu.com/ noble", v.selectedText());

        // Select all, then a tap dismisses.
        v.selectAll();
        assertTrue(v.selectedText(), v.selectedText().contains("more 4"));
        long t3 = SystemClock.uptimeMillis();
        float mx = v.getWidth() / 2f, my = v.getHeight() / 2f; // away from the handles
        v.dispatchTouchEvent(MotionEvent.obtain(t3, t3, MotionEvent.ACTION_DOWN, mx, my, 0));
        v.dispatchTouchEvent(MotionEvent.obtain(t3, t3 + 50, MotionEvent.ACTION_UP, mx, my, 0));
        idle();
        assertFalse("a tap dismisses the selection", v.selecting());
    }

    @Test
    public void developerOptionsAreHiddenUntilTheTitleIsTappedSevenTimes() throws Exception {
        UbuntuActivity a = launch();
        a.hideHome(); // the terminal, as opened from Home
        assertFalse(a.developerMode());
        TextView title = findText(a.getWindow().getDecorView(), "Ubuntu"); // the system's name, in the top bar
        assertTrue("title shown", title != null);
        openMenu(a);
        assertTrue("no developer entries for users", textView(a, "Health check") == null);
        assertTrue("the menu's first group", textView(a, "New session") != null);
        a.onBackPressed(); // Back closes the sheet
        idle();
        for (int i = 0; i < 7; i++) title.performClick();
        assertTrue("seven taps turn developer options on", a.developerMode());
        openMenu(a);
        assertTrue("developer group", textView(a, "Hide developer options") != null);
    }

    private static void openMenu(UbuntuActivity a) {
        // Home's settings button, or the terminal's More.
        View b = findByDescription(a.getWindow().getDecorView(), a.homeShown() ? "Settings and more" : "More");
        assertTrue("menu button", b != null);
        b.performClick();
        idle();
    }

    /** A sheet's text with exactly this text (or starting with it), or null. */
    private static TextView textView(UbuntuActivity a, String text) {
        return findText(a.getWindow().getDecorView(), text);
    }

    private static TextView findText(View v, String text) {
        if (v instanceof TextView && v.isShown() && ((TextView) v).getText().toString().startsWith(text)) return (TextView) v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView f = findText(g.getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    /** Taps the sheet row whose label starts with `text`. */
    private static void tapRow(UbuntuActivity a, String text) {
        TextView t = textView(a, text);
        assertTrue("row " + text, t != null);
        ((View) t.getParent()).performClick();
        idle();
    }

    private static View findByDescription(View v, String d) {
        if (d.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription())) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findByDescription(g.getChildAt(i), d);
                if (f != null) return f;
            }
        }
        return null;
    }

    @Test
    public void aSecondSessionShowsTheCountAndTheList() throws Exception {
        UbuntuActivity a = launch();
        a.hideHome(); // the terminal, as opened from Home
        assertTrue("no count with one session", find(a.getWindow().getDecorView(), "2") == null
                || find(a.getWindow().getDecorView(), "2").getVisibility() != View.VISIBLE);
        TerminalSession first = a.session();
        a.newTab();
        idle();
        assertTrue("a new session is shown", a.session() != first);
        TextView chip = findByDescriptionPrefix(a.getWindow().getDecorView(), "2 sessions");
        assertTrue("session chips shown", chip != null && chip.isShown());
        chip.performLongClick(); // a long press lists them
        idle();
        assertTrue("a sheet lists the sessions", textView(a, "Sessions") != null);
        tapRow(a, "Ubuntu 24.04 LTS"); // the first session's row
        assertTrue("the first session is shown again", a.session() == first);
    }

    @Test
    public void theAppOpensOnHomeAndBackFromATerminalReturnsThere() throws Exception {
        UbuntuActivity a = launch();
        assertTrue("Home first", a.homeShown());
        assertTrue("its installed system", textView(a, "Ubuntu 24.04 LTS") != null);
        assertTrue("adding a system", textView(a, "Add a system") != null);
        TextView open = textView(a, "Open terminal");
        if (open == null) open = textView(a, "Start");
        assertTrue("open its terminal", open != null);
        open.performClick();
        idle();
        assertFalse("the terminal", a.homeShown());
        a.onBackPressed();
        idle();
        assertTrue("Back returns to Home", a.homeShown());
        assertTrue("the session runs on", a.session() != null);
    }

    @Test
    public void homesMenuHoldsOnlyTheAppsOwnActions() throws Exception {
        UbuntuActivity a = launch();
        assertTrue("Home first", a.homeShown());
        openMenu(a);
        assertTrue("no command typed into a hidden terminal", textView(a, "Update packages") == null);
        assertTrue("no session actions on Home", textView(a, "Restart shell") == null && textView(a, "New session") == null);
        assertTrue("the app's own", textView(a, "Settings") != null && textView(a, "Exit") != null);
    }

    @Test
    public void theTerminalsMenuOffersCommandsOnlyToARunningShell() throws Exception {
        UbuntuActivity a = launch(); // no terminal library here: the shell does not start
        a.hideHome();
        openMenu(a);
        assertTrue("session actions", textView(a, "New session") != null);
        assertTrue("nothing to type a command into", textView(a, "Update packages") == null && textView(a, "Desktop") == null);
    }

    @Test
    public void eachSystemWithDockerHasItsOwnCard() throws Exception {
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        java.util.List<Distro> list = Distro.available(Distro.deviceArch(android.os.Build.SUPPORTED_ABIS[0]));
        Distro other = null;
        for (Distro d : list) if (d != Distro.UBUNTU) { other = d; break; }
        assertTrue("a second system", other != null);
        for (Distro d : new Distro[] {Distro.UBUNTU, other}) {
            File bin = new File(c.get().getFilesDir(), d.dir + "/usr/bin");
            assertTrue(bin.mkdirs() || bin.isDirectory());
            new File(bin, "docker").createNewFile();
            new File(c.get().getFilesDir(), d.dir + "/.lampara-installed").createNewFile();
        }
        c.setup().visible();
        idle();
        UbuntuActivity a = c.get();
        assertTrue("Ubuntu's", textView(a, "Docker \u00b7 " + HomeView.shortName(Distro.UBUNTU)) != null);
        assertTrue("the other's", textView(a, "Docker \u00b7 " + HomeView.shortName(other)) != null);
    }

    private static TextView findByDescriptionPrefix(View v, String prefix) {
        CharSequence d = v.getContentDescription();
        if (v instanceof TextView && d != null && d.toString().startsWith(prefix)) return (TextView) v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView f = findByDescriptionPrefix(g.getChildAt(i), prefix);
                if (f != null) return f;
            }
        }
        return null;
    }

    @Test
    public void settingsComeBackAfterARelaunch() throws Exception {
        UbuntuActivity a = launch();
        a.onTextSizeChosen(18f); // as a pinch or the slider would
        a.getSharedPreferences("lampara", android.content.Context.MODE_PRIVATE).edit()
                .putBoolean(UbuntuActivity.KEY_EXTRA_KEYS, false).apply();
        UbuntuActivity b = launch(); // a new launch of the app
        assertEquals(18f, b.terminalView().textSizeSp(), 0.1f);
        View esc = findByDescription(b.getWindow().getDecorView(), "Escape");
        assertTrue("extra keys hidden", esc == null || !esc.isShown());
    }

    @Test
    public void lampara_openReachesTheBrowserOnlyWithTheToken() throws Exception {
        UbuntuActivity a = launch();
        feed(a, "\033]7701;open;forged;https://evil.example\007");
        assertTrue("a forged request opens nothing", shadowOf(a).getNextStartedActivity() == null);
        feed(a, "\033]7701;open;" + a.openToken() + ";https://claude.ai/login\007");
        android.content.Intent i = shadowOf(a).getNextStartedActivity();
        assertTrue("the browser is asked", i != null);
        assertEquals(android.content.Intent.ACTION_VIEW, i.getAction());
        assertEquals("https://claude.ai/login", i.getDataString());
    }

    @Test
    public void aLongCommandFinishingInTheBackgroundIsNotified() throws Exception {
        UbuntuActivity a = launch();
        TerminalSession first = a.session();
        byte[] start = "\033]133;C;apt install nmap\007".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        first.emulator.append(start, 0, start.length);
        a.newTab(); // the user looks at another session meanwhile
        idle();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30));
        byte[] done = "\033]133;D;0\007".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        first.emulator.append(done, 0, done.length);
        idle();
        android.app.NotificationManager nm = a.getSystemService(android.app.NotificationManager.class);
        java.util.List<android.app.Notification> all = shadowOf(nm).getAllNotifications();
        boolean found = false;
        for (android.app.Notification n : all) {
            CharSequence title = n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
            if (title != null && title.toString().contains("apt install nmap") && title.toString().startsWith("\u2713")) found = true;
        }
        assertTrue("notified: " + all.size() + " notifications", found);
    }

    @Test
    public void reopeningFromTheNotificationKeepsTheRunningSession() throws Exception {
        ActivityController<UbuntuActivity> first = Robolectric.buildActivity(UbuntuActivity.class);
        File root = new File(first.get().getFilesDir(), "ubuntu");
        assertTrue(root.mkdirs() || root.isDirectory());
        new File(root, ".lampara-installed").createNewFile();
        first.setup().visible();
        idle();
        UbuntuActivity a = first.get();
        feed(a, "\033]133;C;npm install\007downloading packages...\r\n");
        TerminalSession running = a.session();
        // In the background Android destroys the screen; the notification opens a new one.
        first.pause().stop().destroy();
        ActivityController<UbuntuActivity> again = Robolectric.buildActivity(UbuntuActivity.class);
        again.setup().visible();
        idle();
        UbuntuActivity b = again.get();
        assertTrue("the same session, not a new one", b.session() == running);
        assertTrue(b.session().emulator.screenText(), b.session().emulator.screenText().contains("downloading packages"));
    }

    @Test
    public void sheetsLookRight() throws Exception {
        UbuntuActivity a = launch();
        layout(a);
        feed(a, "root@localhost:~# ls\r\nbin  etc  home  usr\r\nroot@localhost:~# ");
        openMenu(a);
        layout(a);
        shot(a, "4-menu");
        a.onBackPressed();
        idle();
        a.showSettings();
        idle();
        layout(a);
        shot(a, "5-settings");
        a.onBackPressed();
        idle();
        a.showDistros(false);
        idle();
        layout(a);
        shot(a, "6-distributions");
    }

    @Test
    public void lightThemeIsChosenInSettingsAndKeepsTheSession() throws Exception {
        UbuntuActivity a = launch();
        assertFalse("dark by default", Theme.light);
        TerminalSession before = a.session();
        a.getSharedPreferences("lampara", android.content.Context.MODE_PRIVATE).edit()
                .putBoolean(UbuntuActivity.KEY_DARK, false).commit();
        // As the Settings switch does: a new screen, which adopts the running session.
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        c.setup().visible();
        idle();
        UbuntuActivity b = c.get();
        assertTrue("light after the switch", Theme.light);
        assertTrue("the same shell, not a new one", b.session() == before);
        layout(b);
        feed(b, "root@localhost:~# ls --color\r\n\033[1;34mbin\033[0m  \033[32mrun.sh\033[0m  \033[31merr.log\033[0m\r\nroot@localhost:~# ");
        shot(b, "7-light");
        openMenu(b);
        shot(b, "8-light-menu");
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
