package dev.lampara.spike;

import android.view.Surface;

import java.io.File;

/**
 * Lampara's display server (src/main/cpp/display): a Wayland compositor in the app's process,
 * listening inside the distribution at /tmp/.lampara-display/wayland-0, and the desktop session
 * drawn through it (desktop.sh: XFCE on rootful Xwayland), and the windows the terminals'
 * programs open (ADR-0026). Both belong to the process, as the shells do: leaving the desktop
 * screen keeps the desktop running.
 */
final class Display {
    static {
        System.loadLibrary("lampara_display");
    }

    private Display() {}

    /** Inside the distribution. */
    static final String RUN_DIR = "/tmp/.lampara-display";

    static native int start(String socketPath, int width, int height, byte[] keymap);
    private static native void stop();
    // The surface and its size in the view's own pixels (the frames' buffers are sized apart).
    static native void setSurface(Surface surface, int width, int height);
    // The surface games' hardware frames are layered on (an empty one over the desktop's).
    static native void setHwSurface(Surface surface, int width, int height);
    static native void resize(int width, int height);
    static native void motion(float x, float y);
    // Where the pointer is: {x, y}.
    static native float[] pointer();
    static native void button(int code, boolean down);
    static native void axis(float dx, float dy);
    // Fingers scrolling, the page following them; 0, 0: lifted.
    static native void pan(float dx, float dy);
    // Two fingers' distance over the first one, zooming where the pointer is; 0: lifted.
    static native void pinch(float scale);
    // Raw motion in desktop pixels: a game's mouse look (relative pointer), the pointer too.
    static native void relative(float dx, float dy);
    // Whether a game locked the pointer (mouse look on).
    static native boolean pointerLocked();
    // The game controller (ADR-0025): a Linux input event; EV_SYN (0, 0, 0) sends the report.
    static native void pad(int type, int code, int value);
    static native void key(int code, boolean down);
    static native void closeFocused();
    static native int windowCount();
    static native long frameCount();
    // The windows (ld_windows): "ID FLAGS TITLE" lines, UTF-8.
    private static native byte[] windowList();
    // The output with window `id` on it (0: the one on screen), without a screen: {width,
    // height, ARGB pixels...}, or {-errno}.
    static native int[] capture(int id);
    // Waits until the input and window changes sent before are done: 0, or -errno.
    static native int sync();
    // Acts on a window (ld_window): one of SHOW .. CLOSE.
    static native void window(int id, int action);

    /** window()'s actions, in ld_window's order (also the control channel's words). */
    static final int SHOW = 0, MINIMIZE = 1, MAXIMIZE = 2, RESTORE = 3, CLOSE = 4;
    static final java.util.List<String> ACTIONS = java.util.Arrays.asList("show", "minimize", "maximize", "restore", "close");

    /** Linux input codes. */
    static final int BTN_LEFT = 0x110, BTN_RIGHT = 0x111, BTN_MIDDLE = 0x112;

    /** A window on the display server: one line of windowList(). */
    static final class Window {
        final int id;
        final boolean shown, hidden, maximized;
        final String title, line;

        Window(String line) {
            this.line = line;
            String[] p = line.split(" ", 3);
            id = Integer.parseInt(p[0]);
            shown = p[1].charAt(0) == 's';
            hidden = p[1].charAt(1) == 'h';
            maximized = p[1].charAt(2) == 'm';
            title = p.length > 2 ? p[2] : "";
        }

        /** The desktop's own window: rootful Xwayland, titled "Xwayland on :1". */
        boolean desktop() {
            return sessionAlive() && (title.isEmpty() || title.startsWith("Xwayland"));
        }
    }

    /** The windows, bottom to top; none while no server runs. */
    static java.util.List<Window> windows() {
        java.util.List<Window> out = new java.util.ArrayList<>();
        if (!running()) return out;
        for (String l : new String(windowList(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
            if (!l.isEmpty()) out.add(new Window(l));
        }
        return out;
    }

    /** The window on screen, or null. */
    static Window shown(java.util.List<Window> ws) {
        for (Window w : ws) if (w.shown) return w;
        return null;
    }

    /** The window the user last had on screen (0: none): another one coming up opens the screen. */
    static volatile int seenShown;

    // The running server and session (one per process).
    private static File serverRoot;
    static int width, height;
    private static Process session;
    /** The session the user closed (not one that ended by itself). */
    private static Process closed;

    static synchronized boolean closedByUser(Process p) {
        return p == closed;
    }

    /**
     * Closes the desktop completely: the session (XFCE), the display server, and with the
     * server Xwayland, which ends when its compositor goes, taking every X program with it.
     * The desktop can be opened again afterwards, in this distribution or another.
     */
    static synchronized void close() {
        if (session != null) {
            closed = session;
            session.destroy();
            session = null;
        }
        if (serverRoot != null) {
            Control.stop();
            stop();
            serverRoot = null;
        }
    }

    static synchronized boolean running() {
        return serverRoot != null;
    }

    /** Whether the server is listening inside `root`. */
    static synchronized boolean serving(File root) {
        return root.equals(serverRoot);
    }

    /**
     * Starts the server in `root` for a width x height output, if not already there. A desktop
     * open in another distribution is closed first: one desktop at a time.
     */
    static synchronized void serve(File root, int w, int h, byte[] keymap) throws java.io.IOException {
        if (root.equals(serverRoot)) return;
        close();
        File dir = new File(root, RUN_DIR.substring(1));
        if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("cannot create " + dir);
        UbuntuActivity.ownerAccess(dir);
        int r = start(new File(dir, "wayland-0").getAbsolutePath(), w, h, keymap);
        if (r < 0) throw new java.io.IOException("display server: error " + -r);
        serverRoot = root;
        width = w;
        height = h;
        Control.start(dir);
    }

    /**
     * The server for the terminals' programs (ADR-0026), unless one runs: a desktop open in
     * another system keeps its own.
     */
    static synchronized void serveIdle(File root, int w, int h, byte[] keymap) throws java.io.IOException {
        // A server whose socket was removed (/tmp cleaned) takes no new programs: started again,
        // unless something still uses it.
        if (serverRoot != null && !new File(serverRoot, RUN_DIR.substring(1) + "/wayland-0").exists()
                && windowCount() == 0 && !sessionAlive()) close();
        if (serverRoot == null) serve(root, w, h, keymap);
    }

    /** Where the desktop's logs are: the app's (desktop.sh's output) and the session's own. */
    private static java.io.File appLog;

    static synchronized void setAppLog(java.io.File f) {
        appLog = f;
    }

    /**
     * The last lines of the desktop's logs, for the screen to show when it did not start:
     * desktop.sh's output, then Xwayland's and the session's.
     */
    static synchronized String logs() {
        StringBuilder out = new StringBuilder();
        java.io.File run = serverRoot == null ? null : new java.io.File(serverRoot, RUN_DIR.substring(1));
        java.io.File[] files = {appLog, run == null ? null : new java.io.File(run, "xwayland.log"), run == null ? null : new java.io.File(run, "session.log")};
        for (java.io.File f : files) {
            if (f == null || !f.isFile()) continue;
            try {
                java.util.List<String> lines = java.nio.file.Files.readAllLines(f.toPath(), java.nio.charset.StandardCharsets.UTF_8);
                out.append("== ").append(f.getName()).append('\n');
                for (String l : lines.subList(Math.max(0, lines.size() - 15), lines.size())) out.append(l).append('\n');
            } catch (java.io.IOException | RuntimeException e) {
                out.append("== ").append(f.getName()).append(": ").append(e.getMessage()).append('\n');
            }
        }
        return out.length() == 0 ? "(no logs yet)" : out.toString();
    }

    static synchronized boolean sessionAlive() {
        return session != null && session.isAlive();
    }

    static synchronized void setSession(Process p) {
        session = p;
    }
}
