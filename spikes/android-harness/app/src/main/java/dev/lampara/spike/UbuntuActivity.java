package dev.lampara.spike;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Lampara console: real Ubuntu on the phone, in a real terminal.
 *
 * <p>First run downloads Ubuntu Base 24.04 for the device's ABI from cdimage.ubuntu.com over
 * HTTPS, checks it against Canonical's SHA256SUMS, and unpacks it with Ubuntu's busybox tar
 * (bundled), run inside the new rootfs under the runtime. Then Ubuntu's bash runs under the
 * runtime ({@code libgloader.so --root <rootfs>}) on a pseudo-terminal (Pty), drawn by
 * TerminalView from an xterm-compatible TerminalEmulator: line programs and full-screen ones
 * (vim, htop, nano, less, tmux, Claude Code) work as in any Linux terminal.
 *
 * <p>The shell reports each command's start, exit status and directory with invisible
 * terminal marks (OSC 133 and OSC 7, from assets/bashrc): the top bar's code strip shows the
 * command state (yellow block travelling: running; white: done; red: failed) and the directory.
 */
public final class UbuntuActivity extends Activity implements TerminalView.Listener, TerminalView.ModifierListener {
    private static final String RELEASE_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/";
    private static final String MARKER = ".lampara-installed";
    private static final long PULSE_MS = 140;

    private TextView status;
    private TerminalView term;
    private TerminalSession session;
    private View latest;
    private TextView ctrlKey, altKey;
    private final CodeStrip strip = new CodeStrip(CodeStrip.State.SYSTEM, 1);
    private boolean commandRunning;
    private String cwd = "";

    private File rootfs() {
        return new File(getFilesDir(), "ubuntu");
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        installCrashReporter();
        buildUi();
        session = newSession();
        term.attach(session, this);
        showLastCrash();
        if (new File(rootfs(), MARKER).exists()) {
            runOnUiThread(this::startShell); // the terminal and the top bar belong to the main thread
        } else {
            new Thread(this::install, "install").start();
        }
    }

    @Override
    protected void onDestroy() {
        if (session != null) session.close();
        keepRunning(false);
        status.removeCallbacks(pulse);
        super.onDestroy();
    }

    /** For tests and previews. */
    TerminalView terminalView() {
        return term;
    }

    TerminalSession session() {
        return session;
    }

    private TerminalSession newSession() {
        return new TerminalSession(24, 80, new TerminalEmulator.Client() {
            @Override public void reply(byte[] b) { }
            @Override public void onDirectory(String path) { setDirectory(path); }
            @Override public void onCommandStart() { commandStarted(); }
            @Override public void onCommandDone(int code) { commandDone(code); }
        }, new TerminalSession.Listener() {
            @Override public void onScreenChanged() { term.onScreenChanged(); }
            @Override public void onExit(int code) { shellExited(code); }
        });
    }

    // ------------------------------------------------------------------ layout
    //
    // Familiar terminal layout (the terminal fills the screen; an extra-keys row above the
    // keyboard; everything else in one menu) in Lampara's own look: see Theme and DESIGN.md.

    private void buildUi() {
        getWindow().setStatusBarColor(Theme.GROUND);
        getWindow().setNavigationBarColor(Theme.GROUND);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.GROUND);
        // System bars and the keyboard: pad by their insets (edge-to-edge on Android 15+).
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            }
            // Android 10: system window insets include the keyboard under adjustResize.
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });

        root.addView(topBar(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        root.addView(hairline());

        term = new TerminalView(this);
        term.setPadding(dp(8), dp(6), dp(8), dp(6));

        // Shown while the reader is scrolled back: return to the newest output.
        latest = iconButton(Icons.Kind.LATEST, "Jump to latest output", v -> term.follow());
        GradientDrawable box = new GradientDrawable();
        box.setColor(Theme.SURFACE);
        box.setStroke(dp(1), Theme.HAIRLINE_STRONG);
        latest.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), box, null));
        latest.setVisibility(View.GONE);

        FrameLayout stage = new FrameLayout(this);
        stage.addView(term, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, dp(16), dp(16));
        stage.addView(latest, lp);
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        root.addView(hairline());
        root.addView(extraKeys(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        setContentView(root);
        term.requestFocus();
    }

    /** LAMPARA, the command state strip and directory, and the one menu. */
    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(4), 0);
        TextView mark = new TextView(this);
        mark.setText("Lampara");
        mark.setTextColor(Theme.INK);
        Theme.caps(mark, this, 13);
        mark.setOnClickListener(v -> tapTitle());
        bar.addView(mark);
        status = new TextView(this);
        status.setTextColor(Theme.DIM);
        status.setTypeface(Theme.MONO);
        status.setTextSize(13);
        status.setPadding(dp(16), 0, dp(8), 0);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.START); // the end of a path is the part that matters
        bar.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View menu = iconButton(Icons.Kind.MENU, "Menu", this::showMenu);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    /** The menu everyone sees. */
    private static final String[] ACTIONS = {"Paste", "Clear screen", "Update packages", "Restart shell"};

    /**
     * Development and debugging, hidden until developer options are on (tap LAMPARA seven
     * times, as Android's own build number).
     */
    private static final String[][] DEVELOPER = {
        {"Health check", "sh /.lampara/diagnose.sh"},
        {"System info", "head -2 /etc/os-release; uname -srm; id"},
        {"Benchmark: 100 processes", "time (for i in $(seq 100); do /bin/true; done)"},
    };

    private static final String PREFS = "lampara", DEV_KEY = "developer";
    private int titleTaps;
    private long lastTitleTap;

    boolean developerMode() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(DEV_KEY, false);
    }

    void setDeveloperMode(boolean on) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(DEV_KEY, on).apply();
    }

    private void tapTitle() {
        long now = android.os.SystemClock.uptimeMillis();
        titleTaps = now - lastTitleTap < 600 ? titleTaps + 1 : 1;
        lastTitleTap = now;
        if (titleTaps < 7 || developerMode()) return;
        titleTaps = 0;
        setDeveloperMode(true);
        android.widget.Toast.makeText(this, "Developer options are on (in the menu)", android.widget.Toast.LENGTH_SHORT).show();
    }

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        for (int i = 0; i < ACTIONS.length; i++) menu.getMenu().add(0, i, i, ACTIONS[i]);
        if (developerMode()) {
            android.view.SubMenu dev = menu.getMenu().addSubMenu(1, 100, 100, "Developer");
            for (int i = 0; i < DEVELOPER.length; i++) dev.add(1, 200 + i, i, DEVELOPER[i][0]);
            dev.add(1, 299, DEVELOPER.length, "Hide developer options");
        }
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 100) return false; // opens the submenu
            if (id == 299) {
                setDeveloperMode(false);
            } else if (id >= 200) {
                runCommand(DEVELOPER[id - 200][1]);
            } else {
                switch (ACTIONS[id]) {
                    case "Paste": pasteClipboard(); break;
                    case "Clear screen": clear(); break;
                    case "Update packages": runCommand("apt-get update && apt-get upgrade -y"); break;
                    default: restartShell();
                }
            }
            return true;
        });
        menu.show();
    }

    /** The keys a phone keyboard lacks. Modifiers stay armed (highlighted) for the next key. */
    private View extraKeys() {
        LinearLayout keys = new LinearLayout(this);
        keys.setGravity(Gravity.CENTER_VERTICAL);
        keys.setPadding(dp(4), 0, dp(4), 0);
        keys.addView(textKey("ESC", "Escape", v -> term.pressKey(KeyEvent.KEYCODE_ESCAPE)));
        ctrlKey = textKey("CTRL", "Control (applies to the next key)", v -> { term.armCtrl(); onModifiersUsed(); });
        keys.addView(ctrlKey);
        altKey = textKey("ALT", "Alt (applies to the next key)", v -> { term.armAlt(); onModifiersUsed(); });
        keys.addView(altKey);
        keys.addView(textKey("TAB", "Tab", v -> term.pressKey(KeyEvent.KEYCODE_TAB)));
        keys.addView(drawnKey(Icons.Kind.LEFT, "Left", v -> term.pressKey(KeyEvent.KEYCODE_DPAD_LEFT)));
        keys.addView(drawnKey(Icons.Kind.DOWN, "Down", v -> term.pressKey(KeyEvent.KEYCODE_DPAD_DOWN)));
        keys.addView(drawnKey(Icons.Kind.UP, "Up", v -> term.pressKey(KeyEvent.KEYCODE_DPAD_UP)));
        keys.addView(drawnKey(Icons.Kind.RIGHT, "Right", v -> term.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)));
        for (String k : new String[] {"-", "/", "|", "~", ">", "&", ";", "$", "*", "'", "\""}) {
            keys.addView(textKey(k, null, v -> term.typeText(k)));
        }
        keys.addView(textKey("HOME", "Home", v -> term.pressKey(KeyEvent.KEYCODE_MOVE_HOME)));
        keys.addView(textKey("END", "End", v -> term.pressKey(KeyEvent.KEYCODE_MOVE_END)));
        keys.addView(textKey("PGUP", "Page up", v -> term.pressKey(KeyEvent.KEYCODE_PAGE_UP)));
        keys.addView(textKey("PGDN", "Page down", v -> term.pressKey(KeyEvent.KEYCODE_PAGE_DOWN)));
        HorizontalScrollView sv = new HorizontalScrollView(this);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setBackgroundColor(Theme.SURFACE);
        sv.addView(keys, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return sv;
    }

    /** Armed modifiers are shown in the running colour; used up, back to ink. */
    @Override
    public void onModifiersUsed() {
        if (ctrlKey == null) return;
        ctrlKey.setTextColor(term.ctrlArmed() ? Theme.CODE_RUNNING : Theme.INK);
        altKey.setTextColor(term.altArmed() ? Theme.CODE_RUNNING : Theme.INK);
    }

    private TextView textKey(String label, String description, View.OnClickListener l) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(Theme.INK);
        if (label.length() > 1) {
            Theme.caps(key, this, 11); // named keys in the wide caps; symbols in mono
        } else {
            key.setTypeface(Theme.MONO);
            key.setTextSize(15);
        }
        key.setGravity(Gravity.CENTER);
        key.setMinWidth(dp(44));
        key.setPadding(dp(10), 0, dp(10), 0);
        key.setBackground(ripple());
        key.setOnClickListener(l);
        if (description != null) key.setContentDescription(description);
        key.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)));
        return key;
    }

    private View drawnKey(Icons.Kind kind, String description, View.OnClickListener l) {
        View b = iconButton(kind, description, l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return b;
    }

    private ImageButton iconButton(Icons.Kind kind, String description, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageDrawable(new Icons(kind, Theme.INK, dp(1) * 1.5f));
        b.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(13);
        b.setPadding(pad, pad, pad, pad);
        b.setBackground(ripple());
        b.setContentDescription(description);
        b.setOnClickListener(l);
        return b;
    }

    private Drawable ripple() {
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, new ColorDrawable(0xffffffff));
    }

    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(Theme.HAIRLINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        return v;
    }

    private int dp(int v) {
        return Theme.dp(this, v);
    }

    // ------------------------------------------------------------------ terminal events

    @Override
    public void onFollowingChanged(boolean following) {
        latest.setVisibility(following ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onGridChanged(int rows, int cols) {
        // the session already told the program its new size
    }

    private void setDirectory(String path) {
        cwd = path;
        showStatus();
    }

    private void commandStarted() {
        commandRunning = true;
        strip.state = CodeStrip.State.RUNNING;
        status.removeCallbacks(pulse);
        if (animations()) status.postDelayed(pulse, PULSE_MS);
        showStatus();
    }

    private void commandDone(int code) {
        if (!commandRunning) return; // the first prompt: nothing ran yet
        commandRunning = false;
        status.removeCallbacks(pulse);
        strip.state = code == 0 ? CodeStrip.State.OK : CodeStrip.State.FAILED;
        showStatus();
    }

    /** The code strip (command state) followed by the directory, ~ for /root. */
    private void showStatus() {
        String dir = cwd.equals("/root") ? "~" : cwd.startsWith("/root/") ? "~" + cwd.substring(5) : cwd;
        SpannableString s = new SpannableString("   " + dir);
        if (strip.blockPx() == 1) strip.setBlockPx(dp(5));
        s.setSpan(strip, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        status.setText(s);
    }

    private void setStatus(String s) {
        runOnUiThread(() -> status.setText(s));
    }

    /** The signature move: a yellow block travelling the strip while a command runs. */
    private final Runnable pulse = new Runnable() {
        @Override
        public void run() {
            if (!commandRunning) return;
            strip.phase++;
            status.invalidate();
            status.postDelayed(this, PULSE_MS);
        }
    };

    /** Off when the system's animator scale is 0 (reduced motion): the strip then stays lit. */
    private boolean animations() {
        return Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    /** Lampara's own messages in the terminal: a blue block, then the text. */
    void system(String text) {
        runOnUiThread(() -> session.print("\033[38;2;52;98;214m■\033[0m \033[1mLampara\033[0m  " + text + "\n"));
    }

    /** Plain text from the app (install progress) in the terminal. */
    void append(String text) {
        runOnUiThread(() -> session.print(text));
    }

    /** Types a command line into the shell, as if typed. */
    private void runCommand(String line) {
        if (session == null || !session.running()) return;
        term.follow();
        session.write(line + "\r");
    }

    private void pasteClipboard() {
        android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
        if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return;
        term.paste(cm.getPrimaryClip().getItemAt(0).coerceToText(this).toString());
    }

    /** Clears the screen and scrollback; the shell redraws its prompt (Ctrl-L). */
    void clear() {
        session.emulator.append("\033[H\033[2J\033[3J");
        term.onScreenChanged();
        if (session.running()) session.write("\f");
    }

    // ------------------------------------------------------------------ crash reports

    /** Saves any crash's stack trace; the next launch shows it, so a crash explains itself. */
    private void installCrashReporter() {
        File report = new File(getFilesDir(), "last-crash.txt");
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try (java.io.PrintWriter w = new java.io.PrintWriter(new FileOutputStream(report))) {
                w.println("Lampara " + Build.MODEL + " Android " + Build.VERSION.RELEASE + " thread " + t.getName());
                e.printStackTrace(w);
            } catch (Throwable ignored) {
                // nothing more we can do while crashing
            }
            if (previous != null) previous.uncaughtException(t, e);
        });
    }

    private void showLastCrash() {
        File report = new File(getFilesDir(), "last-crash.txt");
        if (!report.exists()) return;
        try (InputStream in = new java.io.FileInputStream(report)) {
            system("The app crashed last time. Copy this report and send it in:");
            append(new String(readAll(in), StandardCharsets.UTF_8) + "\n");
        } catch (IOException ignored) {
            // unreadable report: drop it
        }
        report.delete();
    }

    // ------------------------------------------------------------------ shell

    private void startShell() {
        try {
            File root = rootfs();
            installTools(root);
            ensureHostname(root);
            String loader = loader().getAbsolutePath();
            String[] argv = {loader, "--root", root.getAbsolutePath(), "/bin/bash", "--rcfile", "/.lampara/bashrc", "-i"};
            String[] env = {
                // Nothing of Android's environment leaks into Ubuntu. ~/.local/bin first, as
                // Ubuntu's ~/.profile does: user installers (pipx, uv, Claude Code) put
                // programs there, and they should work without editing PATH.
                "PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/bash",
                "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=C.UTF-8",
                "TMPDIR=/tmp", "TZ=" + timeZone(root),
            };
            session.start(loader, argv, env, new File(root, "root").getAbsolutePath());
            keepRunning(true);
            showStatus();
        } catch (Throwable e) { // UnsatisfiedLinkError too: the terminal library is missing
            system("Cannot start the terminal: " + e);
        }
    }

    /**
     * The phone's time zone for Ubuntu: its name when tzdata is installed (DST rules and all),
     * else the current offset in POSIX form ({@code <+08>-8}), which needs no files. Without
     * this, Ubuntu Base (no tzdata) showed every time in UTC.
     */
    static String timeZone(File root) {
        java.util.TimeZone tz = java.util.TimeZone.getDefault();
        if (new File(root, "usr/share/zoneinfo/" + tz.getID()).isFile()) return tz.getID();
        int minutes = tz.getOffset(System.currentTimeMillis()) / 60000;
        String sign = minutes >= 0 ? "+" : "-";
        int abs = Math.abs(minutes), h = abs / 60, m = abs % 60;
        String name = String.format(java.util.Locale.ROOT, "%s%02d%s", sign, h, m == 0 ? "" : String.format(java.util.Locale.ROOT, "%02d", m));
        // POSIX TZ offsets are west-positive: UTC+8 is written -8.
        String posix = (minutes >= 0 ? "-" : "") + h + (m == 0 ? "" : ":" + String.format(java.util.Locale.ROOT, "%02d", m));
        return "<" + name + ">" + posix;
    }

    /**
     * The foreground service that keeps Ubuntu running in the background (SessionService);
     * notifications need the user's permission on Android 13+ (asked once).
     */
    private void keepRunning(boolean on) {
        Intent i = new Intent(this, SessionService.class);
        if (!on) {
            stopService(i);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        try {
            startForegroundService(i);
        } catch (RuntimeException e) { // e.g. not allowed while in the background
            system("Could not keep running in the background: " + e.getMessage());
        }
    }

    private void shellExited(int code) {
        keepRunning(false);
        commandRunning = false;
        status.removeCallbacks(pulse);
        system("The shell exited (status " + code + "). Open the menu and choose Restart shell.");
    }

    private void restartShell() {
        if (session != null) session.close();
        session = newSession();
        term.attach(session, this);
        system("Restarting bash");
        startShell();
    }

    // ------------------------------------------------------------------ install

    private void install() {
        String arch = Build.SUPPORTED_ABIS[0].equals("x86_64") ? "amd64" : "arm64";
        File root = rootfs();
        File archive = new File(getCacheDir(), "ubuntu-base.tar.gz");
        try {
            system("Installing Ubuntu 24.04 (" + arch + ")");
            setStatus("Fetching checksums…");
            String sums = fetchText(RELEASE_URL + "SHA256SUMS");
            Matcher m = Pattern.compile("([0-9a-f]{64}) [ *]?(ubuntu-base-24\\.04(\\.\\d+)?-base-" + arch + "\\.tar\\.gz)").matcher(sums);
            String name = null, want = null;
            int best = -1;
            while (m.find()) {
                int point = m.group(3) == null ? 0 : Integer.parseInt(m.group(3).substring(1));
                if (point > best) {
                    best = point;
                    want = m.group(1);
                    name = m.group(2);
                }
            }
            if (name == null) throw new IOException("no " + arch + " image listed in SHA256SUMS");
            append("Image: " + name + "\nSHA-256 (Canonical): " + want + "\n");

            String got = download(RELEASE_URL + name, archive);
            if (!got.equals(want)) {
                archive.delete();
                throw new IOException("checksum mismatch: got " + got);
            }
            append("Checksum verified.\n");

            setStatus("Unpacking…");
            deleteTree(root.toPath());
            if (!root.mkdirs()) throw new IOException("cannot create " + root);
            // tar runs inside the new rootfs under the runtime, so what Android refuses to apps
            // (hard links, ownership) gets the runtime's answers (ADR-0009). The archive comes
            // in on stdin, since the guest only sees paths inside the rootfs.
            File tools = new File(root, ".lampara");
            if (!tools.mkdirs()) throw new IOException("cannot create " + tools);
            copyAsset("guest/" + Build.SUPPORTED_ABIS[0] + "/busybox", new File(tools, "busybox"));
            long t0 = System.nanoTime();
            Process tar = new ProcessBuilder(loader().getAbsolutePath(), "--root", root.getAbsolutePath(),
                    "/.lampara/busybox", "tar", "-xzo", "-f", "-", "-C", "/")
                    .directory(root)
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(archive))
                    .start();
            String tarOut = new String(readAll(tar.getInputStream()), StandardCharsets.UTF_8);
            if (!tarOut.isEmpty()) append(tarOut);
            int code = tar.waitFor();
            if (code != 0) throw new IOException("tar exited with " + code);
            append("Unpacked in " + (System.nanoTime() - t0) / 1_000_000 + " ms.\n");
            archive.delete();

            configureNetwork(root);
            write(new File(root, MARKER), name + "\n");
            system("Ubuntu is installed. Type a command below, or open the menu for shortcuts.");
            runOnUiThread(this::startShell); // the terminal and the top bar belong to the main thread
        } catch (Throwable e) {
            system("Install failed. Close and reopen the app to retry.");
            append(e + "\n");
            setStatus("Install failed");
        }
    }

    private String fetchText(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try (InputStream in = c.getInputStream()) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Downloads to {@code dest}, returning the file's SHA-256 in hex. */
    private String download(String url, File dest) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        long total = c.getContentLengthLong(), done = 0, lastShown = -1;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                done += n;
                long mb = done >> 20;
                if (mb != lastShown) {
                    lastShown = mb;
                    setStatus("Downloading " + mb + " / " + (total > 0 ? (total >> 20) : "?") + " MB");
                }
            }
        } finally {
            c.disconnect();
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    /** DNS servers from Android into Ubuntu's resolv.conf; a minimal hosts file. */
    private void configureNetwork(File root) throws IOException {
        StringBuilder resolv = new StringBuilder();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            LinkProperties lp = cm.getLinkProperties(cm.getActiveNetwork());
            if (lp != null) for (InetAddress a : lp.getDnsServers()) resolv.append("nameserver ").append(a.getHostAddress()).append('\n');
        } catch (Exception ignored) {
            // fall back below
        }
        if (resolv.length() == 0) resolv.append("nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        Files.deleteIfExists(new File(root, "etc/resolv.conf").toPath()); // may be a dangling link
        write(new File(root, "etc/resolv.conf"), resolv.toString());
        write(new File(root, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost ip6-localhost\n");
        ensureHostname(root);
    }

    /**
     * The machine's own name resolves, as on any Ubuntu install: sudo and others look it up
     * ("sudo: unable to resolve host"). Added once, keeping whatever else /etc/hosts holds.
     */
    private static void ensureHostname(File root) {
        try {
            String name = android.system.Os.uname().nodename;
            File hosts = new File(root, "etc/hosts");
            String text = hosts.exists() ? new String(Files.readAllBytes(hosts.toPath()), StandardCharsets.UTF_8) : "";
            if (name == null || name.isEmpty() || text.matches("(?s).*\\s" + Pattern.quote(name) + "(\\s.*)?")) return;
            try (OutputStream out = new FileOutputStream(hosts, true)) {
                out.write(((text.isEmpty() || text.endsWith("\n") ? "" : "\n") + "127.0.1.1 " + name + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
            // name resolution of the hostname is a convenience; never block the shell on it
        }
    }

    /** Refreshes Lampara's own tools inside the rootfs (they ship with the APK). */
    private void installTools(File root) throws IOException {
        File tools = new File(root, ".lampara");
        if (!tools.isDirectory() && !tools.mkdirs()) throw new IOException("cannot create " + tools);
        String abi = Build.SUPPORTED_ABIS[0];
        for (String prog : new String[] {"busybox", "path_coverage", "renameat_garbage", "dontneed_image", "sigmask", "spawn_stack", "io_uring_refused", "small_stack", "altstack_nested"}) {
            File f = new File(tools, prog);
            copyAsset("guest/" + abi + "/" + prog, f);
            f.setExecutable(true, false);
        }
        copyAsset("diagnose.sh", new File(tools, "diagnose.sh"));
        copyAsset("bashrc", new File(tools, "bashrc"));
        // POSIX shared memory and semaphores: Android has no /dev/shm; the runtime maps it here.
        File shm = new File(root, "dev/shm");
        if (!shm.isDirectory() && !shm.mkdirs()) throw new IOException("cannot create " + shm);
        try {
            android.system.Os.chmod(shm.getAbsolutePath(), 01777);
        } catch (android.system.ErrnoException e) {
            throw new IOException("cannot set the mode of " + shm, e);
        }
    }

    private File loader() {
        return new File(getApplicationInfo().nativeLibraryDir, "libgloader.so");
    }

    /** Reads a stream to the end (InputStream.readAllBytes needs API 33; minSdk is 29). */
    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[1 << 14];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private void copyAsset(String name, File dest) throws IOException {
        try (InputStream in = getAssets().open(name); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void write(File f, String s) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Deletes a tree without following symlinks (Ubuntu's absolute links point at Android's /). */
    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> children = Files.list(p)) {
                for (Path c : (Iterable<Path>) children::iterator) deleteTree(c);
            }
        }
        Files.delete(p);
    }
}
