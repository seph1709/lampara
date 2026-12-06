package dev.lampara.spike;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The game library's plumbing: sulo-games (sulo's tool inside Ubuntu, sulo/launch) run as the
 * system's user, and a game started on the display server with the game screen over it.
 * Ubuntu is where games live (sulo's drivers are built for it).
 */
final class Games {
    private Games() {}

    /** A library entry: `sulo-games list` gives id|name|icon|arch|translator|controls. */
    static final class Game {
        final String id, name, icon, arch, translator;
        /** "pad": the game controller (ADR-0025); "keys": keyboard and mouse. */
        final String controls;

        Game(String[] f) {
            id = f[0];
            name = f.length > 1 ? f[1] : f[0];
            icon = f.length > 2 ? f[2] : "";
            arch = f.length > 3 ? f[3] : "aarch64";
            translator = f.length > 4 ? f[4] : "native";
            controls = f.length > 5 && !f[5].isEmpty() ? f[5] : "pad";
        }
    }

    /** A catalog entry: `sulo-games catalog` gives id|name|icon|about|installed. */
    static final class Offer {
        final String id, name, icon, about;
        final boolean installed;

        Offer(String[] f) {
            id = f[0];
            name = f.length > 1 ? f[1] : f[0];
            icon = f.length > 2 ? f[2] : "";
            about = f.length > 3 ? f[3] : "";
            installed = f.length > 4 && f[4].equals("1");
        }
    }

    static File root(Context c) {
        return new File(c.getFilesDir(), Distro.UBUNTU.dir);
    }

    static UbuntuActivity.User user(File root) {
        UbuntuActivity.User u = UbuntuActivity.userOf(root);
        return u == null ? UbuntuActivity.User.ROOT : u;
    }

    /** A path inside Linux as the app sees it. */
    static File inLinux(File root, String path) {
        return new File(root, path.replaceFirst("^/+", ""));
    }

    /** Whether sulo (its game tool) is installed for the system's user. */
    static boolean ready(Context c) {
        File root = root(c);
        return inLinux(root, user(root).home + "/.local/bin/sulo-games").isFile();
    }

    /** `sulo-games args...` as the user, its output and errors together. */
    static ProcessBuilder tool(Context c, String... args) {
        File root = root(c);
        String[] a = new String[args.length + 2];
        a[0] = "/bin/bash";
        a[1] = user(root).home + "/.local/bin/sulo-games";
        System.arraycopy(args, 0, a, 2, args.length);
        return linux(c, a);
    }

    /** A Linux program in the app's Ubuntu, as its user, output and errors together. */
    static ProcessBuilder linux(Context c, String... argv) {
        File root = root(c);
        UbuntuActivity.User user = user(root);
        List<String> a = new ArrayList<>();
        a.add(new File(c.getApplicationInfo().nativeLibraryDir, "libgloader.so").getAbsolutePath());
        a.add("--root");
        a.add(root.getAbsolutePath());
        if (user.uid != 0) {
            String u = String.valueOf(user.uid), g = String.valueOf(user.gid);
            a.add("--ids");
            a.add(u + ":" + u + ":" + u + ":" + g + ":" + g + ":" + g + ":" + user.groups);
        }
        for (String s : argv) a.add(s);
        File home = inLinux(root, user.home);
        ProcessBuilder pb = new ProcessBuilder(a).directory(home.isDirectory() ? home : root).redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        env.clear();
        for (String kv : UbuntuActivity.linuxEnv(root, user)) {
            int eq = kv.indexOf('=');
            env.put(kv.substring(0, eq), kv.substring(eq + 1));
        }
        return pb;
    }

    /** Runs sulo-games to the end: its output lines (each also to `line`, when given). */
    static List<String> run(Context c, Consumer<String> line, String... args) throws IOException {
        Process p = tool(c, args).start();
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                out.add(l);
                if (line != null) line.accept(l);
            }
        }
        try {
            p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    static List<Game> list(Context c) throws IOException {
        List<Game> g = new ArrayList<>();
        for (String l : run(c, null, "list")) if (l.contains("|")) g.add(new Game(l.split("\\|", -1)));
        return g;
    }

    static List<Offer> catalog(Context c) throws IOException {
        List<Offer> o = new ArrayList<>();
        for (String l : run(c, null, "catalog")) if (l.contains("|")) o.add(new Offer(l.split("\\|", -1)));
        return o;
    }

    /** The keys the left stick presses: WASD for shooters, the arrows for the rest. */
    static String stickKeys(String id) {
        return id.equals("openarena") || id.contains("quake") || id.contains("xonotic") ? "wasd" : "arrows";
    }

    // ------------------------------------------------------------------ developer: a PC's shell

    private static Process pc;

    static synchronized boolean connected() {
        return pc != null && pc.isAlive();
    }

    /**
     * A shell for a PC (Developer, Connect to PC): bash in the app's Ubuntu, as its user, its
     * input and output a TCP connection to host:port, where the PC listens. Ends when the PC
     * closes it or on Disconnect.
     */
    static synchronized void connect(Context c, String host, int port) throws IOException {
        disconnect();
        if (!inLinux(root(c), "bin/bash").exists()) throw new IOException("Ubuntu is not set up yet");
        File run = new File(root(c), Display.RUN_DIR.substring(1));
        if (!run.isDirectory() && !run.mkdirs()) throw new IOException("cannot create " + run);
        pc = linux(c, "/bin/bash", "-c", "exec /bin/bash -i >& /dev/tcp/\"$0\"/\"$1\" 0>&1", host, String.valueOf(port))
                .redirectOutput(new File(root(c), Display.RUN_DIR.substring(1) + "/pc.log")).start();
        // Kept running while Sulo is not on screen (the PC's shell is how it is debugged then).
        c.startForegroundService(new Intent(c, SessionService.class));
    }

    static synchronized void disconnect() {
        if (pc != null) pc.destroy();
        pc = null;
    }

    // ------------------------------------------------------------------ the running game

    private static Process game;
    private static String gameId;

    static synchronized boolean alive() {
        return game != null && game.isAlive();
    }

    static synchronized String running() {
        return alive() ? gameId : null;
    }

    static synchronized void stop() {
        if (game != null) game.destroy();
        game = null;
        gameId = null;
    }

    /**
     * Starts a game: the display server (shared with the desktop, when one runs), then
     * `sulo-games play ID` as the user, then the game screen. The same game already running
     * is shown again rather than started twice.
     */
    static void play(Activity a, String id, String name) {
        new Thread(() -> {
            try {
                File root = root(a);
                String found = "pad";
                for (Game g : list(a)) if (g.id.equals(id)) found = g.controls;
                final String controls = found;
                synchronized (Games.class) {
                    if (!(id.equals(gameId) && alive())) {
                        stop();
                        // Games at the screen's own pixels (UbuntuActivity.displaySize); a
                        // server left at another size by an earlier session is started again,
                        // unless the desktop is open on it.
                        int[] size = UbuntuActivity.displaySize(a, true);
                        if (Display.serving(root) && !Display.sessionAlive() && (Display.width != size[0] || Display.height != size[1])) {
                            Display.close();
                        }
                        if (!Display.serving(root)) {
                            Display.serve(root, size[0], size[1], asset(a, "keymap.xkb"));
                        }
                        File log = new File(root, Display.RUN_DIR.substring(1) + "/game.log");
                        ProcessBuilder pb = tool(a, "play", id).redirectOutput(log);
                        pb.environment().put("LAMPARA_W", String.valueOf(Display.width));
                        pb.environment().put("LAMPARA_H", String.valueOf(Display.height));
                        Display.setAppLog(log);
                        game = pb.start();
                        gameId = id;
                    }
                }
                try {
                    a.startForegroundService(new Intent(a, SessionService.class));
                } catch (RuntimeException ignored) {
                    // the game runs; only the background notification is missing
                }
                a.runOnUiThread(() -> a.startActivity(new Intent(a, DisplayActivity.class)
                        .putExtra(DisplayActivity.GAME, id)
                        .putExtra(DisplayActivity.GAME_NAME, name)
                        .putExtra(DisplayActivity.GAME_KEYS, stickKeys(id))
                        .putExtra(DisplayActivity.GAME_PAD, controls.equals("pad"))));
            } catch (Throwable e) {
                a.runOnUiThread(() -> android.widget.Toast.makeText(a, "Cannot start " + name + ": " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show());
            }
        }, "game").start();
    }

    private static byte[] asset(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 14];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
