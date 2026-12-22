package dev.lampara.spike;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The desktop's control channel: a Unix socket beside the display server's
 * (/tmp/.lampara-display/control inside the distribution). One command per line, in the
 * desktop's own pixels, entering exactly as the phone's touches and keys do; it drives
 * lampara's Linux desktop only, never Android:
 *
 *   size                          the desktop's width and height
 *   tap X Y | move X Y            a click, or the pointer moved
 *   down [left|right|middle] | up [left|right|middle]
 *   drag X1 Y1 X2 Y2 [MS]         pressed at the first point, moved, released at the second
 *   scroll DY                     pixels, positive down
 *   key CODE | keydown CODE | keyup CODE    Linux key codes (KEY_ENTER 28, KEY_ESC 1, ...)
 *   type TEXT                     the text as key presses (the US layout; the character 0x1e
 *                                 stands for a new line, as lampara-ctl sends it)
 *   shot [ID]                     the window on screen, or window ID (minimized too), to
 *                                 /tmp/.lampara-display/screen.png. Works in the background and
 *                                 with the phone locked. A window drawn by the GPU needs the
 *                                 phone's screen instead: Android asks the user to allow capture
 *   windows                       the windows, bottom to top: "ok", then for each a tab and
 *                                 "ID FLAGS TITLE"; FLAGS s on screen, h minimized, m maximized
 *                                 ('-' where not)
 *   window ID show|minimize|maximize|restore|close
 *                                 one window put on screen, hidden (it runs on), filling the
 *                                 screen or three quarters of it, or asked to close
 *
 *   ask SECONDS MESSAGE           the person at the phone is asked to do a step in the window on
 *                                 screen (Handoff.java): "ok done", or an error
 *   natural COMMAND               tap, move, drag, scroll, key and type as a hand does them
 *                                 (Hand.java): the pointer travels, scrolls slow down, keys take
 *                                 their time; other commands are unchanged. Long texts take long,
 *                                 and other commands wait for them
 *
 * Each command is answered with one line, "ok ..." or "error ...", once it is done. Commands
 * from several programs run one at a time.
 */
final class Control {
    private Control() {}

    private static LocalServerSocket server;
    // The bound socket the server listens on: held, or the collector closes it (it did: the
    // channel answered once, then refused connections).
    private static LocalSocket bound;
    private static File dir;

    static synchronized void start(File runDir) {
        stop();
        dir = runDir;
        try {
            File path = new File(runDir, "control");
            path.delete();
            LocalSocket s = new LocalSocket(LocalSocket.SOCKET_STREAM);
            s.bind(new LocalSocketAddress(path.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            server = new LocalServerSocket(s.getFileDescriptor());
            bound = s;
            UbuntuActivity.ownerAccess(path);
        } catch (IOException e) {
            server = null;
            return;
        }
        LocalServerSocket mine = server;
        Thread t = new Thread(() -> {
            while (true) {
                LocalSocket c;
                try {
                    c = mine.accept();
                } catch (IOException e) {
                    synchronized (Control.class) {
                        if (server != mine) return;   // stopped
                    }
                    pause(200);   // e.g. out of descriptors: the channel lives on
                    continue;
                }
                Thread w = new Thread(() -> serve(c), "lampara-control-client");
                w.setDaemon(true);
                w.start();
            }
        }, "lampara-control");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void stop() {
        if (server == null) return;
        try {
            server.close();
            bound.close();
        } catch (IOException ignored) {
        }
        server = null;
        bound = null;
    }

    private static void serve(LocalSocket c) {
        try (LocalSocket sock = c;
             BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
             OutputStream out = sock.getOutputStream()) {
            String line;
            while ((line = in.readLine()) != null) {
                String reply;
                try {
                    reply = run(line);
                } catch (RuntimeException e) {
                    reply = "error " + e;
                }
                out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static String shot(int id) {
        int[] r = Display.capture(id);
        File out = new File(dir, "screen.png");
        if (r[0] == -android.system.OsConstants.ENOTSUP) return Capture.shot(out);
        if (r[0] == -android.system.OsConstants.ENOENT) return id == 0 ? "error no window on screen" : "error no window " + id;
        if (r[0] < 0) return "error capture failed (errno " + -r[0] + ")";
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(r, 2, r[0], r[0], r[1], android.graphics.Bitmap.Config.ARGB_8888);
        File tmp = new File(out.getPath() + ".part");
        try (OutputStream f = new java.io.FileOutputStream(tmp)) {
            b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, f);
        } catch (IOException e) {
            return "error " + e;
        }
        if (!tmp.renameTo(out)) return "error cannot write " + out;
        UbuntuActivity.ownerAccess(out);
        return "ok " + r[0] + " " + r[1] + " " + Display.RUN_DIR + "/screen.png";
    }

    private static int button(String[] a, int i) {
        if (a.length <= i) return Display.BTN_LEFT;
        switch (a[i]) {
            case "right": return Display.BTN_RIGHT;
            case "middle": return Display.BTN_MIDDLE;
            default: return Display.BTN_LEFT;
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static final Object ONE = new Object();
    private static final java.util.Random RANDOM = new java.util.Random();

    /** The pointer to a point: at once, or the way a hand moves it. */
    private static void move(float x, float y, boolean natural) {
        if (natural && Display.running()) {
            float[] from = Display.pointer();
            for (float[] p : Hand.path(from[0], from[1], x, y, RANDOM)) {
                pause((long) p[2]);
                Display.motion(p[0], p[1]);
            }
        } else {
            Display.motion(x, y);
        }
    }

    private static String run(String line) {
        String[] a = line.trim().split("\\s+");
        if (a[0].isEmpty()) return "ok";
        // Not under the lock: other commands go on while the person is asked.
        if (a[0].equals("ask")) {
            String[] q = line.trim().split("\\s+", 3);
            return Handoff.ask(q.length > 2 ? q[2].replace('\u001e', ' ') : "", Long.parseLong(q[1]));
        }
        boolean natural = a[0].equals("natural") && a.length > 1;
        String[] command = natural ? java.util.Arrays.copyOfRange(a, 1, a.length) : a;
        synchronized (ONE) {
            String reply = run(command, line, natural);
            return Display.running() && Display.sync() != 0 ? "error the display server does not answer" : reply;
        }
    }

    private static String run(String[] a, String line, boolean natural) {
        switch (a[0]) {
            case "size":
                return "ok " + Display.width + " " + Display.height;
            case "move":
                move(Float.parseFloat(a[1]), Float.parseFloat(a[2]), natural);
                return "ok";
            case "tap":
                move(Float.parseFloat(a[1]), Float.parseFloat(a[2]), natural);
                pause(natural ? Hand.hold(RANDOM) : 20);
                Display.button(Display.BTN_LEFT, true);
                pause(natural ? Hand.hold(RANDOM) : 40);
                Display.button(Display.BTN_LEFT, false);
                return "ok";
            case "down":
                Display.button(button(a, 1), true);
                return "ok";
            case "up":
                Display.button(button(a, 1), false);
                return "ok";
            case "drag": {
                float x1 = Float.parseFloat(a[1]), y1 = Float.parseFloat(a[2]);
                float x2 = Float.parseFloat(a[3]), y2 = Float.parseFloat(a[4]);
                long ms = a.length > 5 ? Long.parseLong(a[5]) : 300;
                int steps = (int) Math.max(2, ms / 16);
                move(x1, y1, natural);
                pause(natural ? Hand.hold(RANDOM) : 20);
                Display.button(Display.BTN_LEFT, true);
                if (natural) {
                    move(x2, y2, true);
                    pause(Hand.hold(RANDOM));
                    Display.button(Display.BTN_LEFT, false);
                    return "ok";
                }
                for (int i = 1; i <= steps; i++) {
                    pause(ms / steps);
                    Display.motion(x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps);
                }
                Display.button(Display.BTN_LEFT, false);
                return "ok";
            }
            case "scroll":
                if (!natural) {
                    Display.axis(0, Float.parseFloat(a[1]));
                    return "ok";
                }
                for (float[] p : Hand.scroll(Float.parseFloat(a[1]), RANDOM)) {
                    pause((long) p[1]);
                    Display.axis(0, p[0]);
                }
                return "ok";
            case "key":
                Display.key(Integer.parseInt(a[1]), true);
                pause(natural ? Hand.hold(RANDOM) : 30);
                Display.key(Integer.parseInt(a[1]), false);
                return "ok";
            case "keydown":
                Display.key(Integer.parseInt(a[1]), true);
                return "ok";
            case "keyup":
                Display.key(Integer.parseInt(a[1]), false);
                return "ok";
            case "type": {
                String text = line.substring(Math.min(line.length(), line.indexOf("type") + 5)).replace('\u001e', '\n');
                for (char ch : text.toCharArray()) {
                    if (Keys.forChar(ch) == null) return "error no key for '" + ch + "' (US layout); nothing was typed";
                }
                int n = 0;
                for (char ch : text.toCharArray()) {
                    int[] k = Keys.forChar(ch);
                    if (k[1] != 0) Display.key(Keys.SHIFT, true);
                    Display.key(k[0], true);
                    if (natural) pause(Hand.hold(RANDOM));
                    Display.key(k[0], false);
                    if (k[1] != 0) Display.key(Keys.SHIFT, false);
                    if (natural) pause(Hand.gap(ch, RANDOM));
                    // The server's queue holds 1024 events; programs get time to keep up.
                    if (++n % 32 == 0) {
                        Display.sync();
                        pause(16);
                    }
                }
                return "ok";
            }
            case "shot":
                return shot(a.length > 1 ? Integer.parseInt(a[1]) : 0);
            case "windows": {
                StringBuilder b = new StringBuilder("ok");
                for (Display.Window w : Display.windows()) b.append('\t').append(w.line);
                return b.toString();
            }
            case "window": {
                int action = Display.ACTIONS.indexOf(a[2]);
                if (action < 0) return "error unknown action: " + a[2] + " (" + String.join(", ", Display.ACTIONS) + ")";
                int id = Integer.parseInt(a[1]);
                if (Display.windows().stream().noneMatch(w -> w.id == id)) return "error no window " + id;
                Display.window(id, action);
                return "ok";
            }
            default:
                return "error unknown command: " + a[0];
        }
    }
}
