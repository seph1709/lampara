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
 *   type TEXT                     the text as key presses (the US layout)
 *   shot                          the phone's screen to /tmp/.lampara-display/screen.png
 *                                 (Android asks the user to allow capture, once a session)
 *   windows                       the windows, bottom to top: "ok", then for each a tab and
 *                                 "ID FLAGS TITLE"; FLAGS s on screen, h minimized, m maximized
 *                                 ('-' where not)
 *   window ID show|minimize|maximize|restore|close
 *                                 one window put on screen, hidden (it runs on), filling the
 *                                 screen or three quarters of it, or asked to close
 *
 * Each command is answered with one line: "ok ...", or "error ...".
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
                    return;   // stopped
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
                    reply = run(line.trim());
                } catch (RuntimeException e) {
                    reply = "error " + e;
                }
                out.write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException ignored) {
        }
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

    private static String run(String line) {
        if (line.isEmpty()) return "ok";
        String[] a = line.split("\\s+");
        switch (a[0]) {
            case "size":
                return "ok " + Display.width + " " + Display.height;
            case "move":
                Display.motion(Float.parseFloat(a[1]), Float.parseFloat(a[2]));
                return "ok";
            case "tap":
                Display.motion(Float.parseFloat(a[1]), Float.parseFloat(a[2]));
                pause(20);
                Display.button(Display.BTN_LEFT, true);
                pause(40);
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
                Display.motion(x1, y1);
                pause(20);
                Display.button(Display.BTN_LEFT, true);
                for (int i = 1; i <= steps; i++) {
                    pause(ms / steps);
                    Display.motion(x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps);
                }
                Display.button(Display.BTN_LEFT, false);
                return "ok";
            }
            case "scroll":
                Display.axis(0, Float.parseFloat(a[1]));
                return "ok";
            case "key":
                Display.key(Integer.parseInt(a[1]), true);
                pause(30);
                Display.key(Integer.parseInt(a[1]), false);
                return "ok";
            case "keydown":
                Display.key(Integer.parseInt(a[1]), true);
                return "ok";
            case "keyup":
                Display.key(Integer.parseInt(a[1]), false);
                return "ok";
            case "type": {
                String text = line.length() > 5 ? line.substring(5) : "";
                for (char ch : text.toCharArray()) {
                    int[] k = Keys.forChar(ch);
                    if (k == null) continue;
                    if (k[1] != 0) Display.key(Keys.SHIFT, true);
                    Display.key(k[0], true);
                    pause(15);
                    Display.key(k[0], false);
                    if (k[1] != 0) Display.key(Keys.SHIFT, false);
                    pause(15);
                }
                return "ok";
            }
            case "shot":
                return Capture.shot(new File(dir, "screen.png"));
            case "windows": {
                StringBuilder b = new StringBuilder("ok");
                for (Display.Window w : Display.windows()) b.append('\t').append(w.line);
                return b.toString();
            }
            case "window": {
                int action = Display.ACTIONS.indexOf(a[2]);
                if (action < 0) return "error unknown action: " + a[2] + " (" + String.join(", ", Display.ACTIONS) + ")";
                Display.window(Integer.parseInt(a[1]), action);
                return "ok";
            }
            default:
                return "error unknown command: " + a[0];
        }
    }
}
