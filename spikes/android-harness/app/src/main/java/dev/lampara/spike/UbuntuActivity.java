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
import android.view.MotionEvent;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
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

    /** The distribution the terminal runs; each is installed in its own folder. */
    private Distro distro = Distro.UBUNTU;

    private File rootfs() {
        return rootfs(distro);
    }

    private File rootfs(Distro d) {
        return new File(getFilesDir(), d.dir);
    }

    boolean installed(Distro d) {
        return new File(rootfs(d), MARKER).exists();
    }

    /** The one chosen last, else any installed one (Ubuntu first), else null. */
    private Distro chosen() {
        Distro d = Distro.byId(getSharedPreferences(PREFS, MODE_PRIVATE).getString(DISTRO_KEY, ""));
        if (d != null && installed(d)) return d;
        for (Distro o : Distro.ALL) if (installed(o)) return o;
        return null;
    }

    Distro distro() {
        return distro;
    }

    private static final String DISTRO_KEY = "distro";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        installCrashReporter();
        buildUi();
        applySettings();
        owner = this;
        if (current != null && tabs.contains(current)) {
            // Shells from before this screen existed (a notification, a recreated activity):
            // shown again as they are, not restarted.
            session = current.session;
            distro = current.distro;
            cwd = current.cwd;
            commandRunning = current.running;
            strip.state = current.state;
            term.attach(session, this);
            whenLaidOut(() -> {
                showStatus();
                showTabCount();
                if (commandRunning && animations()) status.postDelayed(pulse, PULSE_MS);
            });
            return;
        }
        session = newSession();
        term.attach(session, this);
        // After the first layout: text printed before the terminal knows its width went into
        // an 80-column grid and was cut when it narrowed to the screen ("Choose a Linux distr").
        whenLaidOut(() -> {
            showLastCrash();
            Distro d = chosen();
            if (d != null) {
                distro = d;
                startShell();
            } else {
                system("Welcome to Lampara. Choose a Linux distribution to install.");
                showDistros(true);
            }
        });
    }

    /** Runs `r` once the terminal has been laid out (its grid sized to the screen). */
    private void whenLaidOut(Runnable r) {
        if (term.getWidth() > 0) {
            r.run();
            return;
        }
        term.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int ri, int b, int ol, int ot, int or, int ob) {
                if (v.getWidth() == 0) return;
                v.removeOnLayoutChangeListener(this);
                v.post(r); // after this layout pass, which resizes the grid
            }
        });
    }

    @Override
    protected void onDestroy() {
        // The shells keep running (SessionService): the next screen adopts them. Only Exit
        // (menu) ends them.
        saveCurrent();
        if (owner == this) owner = null;
        status.removeCallbacks(pulse);
        super.onDestroy();
    }

    /** Exit (menu): ends every session and the background service, and closes the app. */
    private void exitApp() {
        for (Tab t : tabs) t.session.close();
        tabs.clear();
        current = null;
        keepRunning(false);
        finishAndRemoveTask();
    }

    /** For tests and previews. */
    TerminalView terminalView() {
        return term;
    }

    TerminalSession session() {
        return session;
    }

    // ------------------------------------------------------------------ sessions
    //
    // Several shells, one shown. The activity's fields (session, distro, cwd, commandRunning,
    // the strip) describe the shown one; each Tab keeps its own, saved and restored on a
    // switch. A tab's events update the tab; only the shown tab's reach the top bar.

    /** One terminal session and what the top bar shows for it. */
    private static final class Tab {
        TerminalSession session;
        Distro distro;
        String cwd = "";
        boolean running;
        CodeStrip.State state = CodeStrip.State.SYSTEM;
        /** The running command's text (from the shell) and when it started. */
        String command = "";
        long startedAt;
        /** A stable number for notifications about this session. */
        final int id = ++tabIds;
    }

    private static int tabIds;

    // The sessions belong to the app's process, not to this screen: Android recreates the
    // activity (from a notification, after reclaiming memory in the background) while the
    // shells keep running under SessionService. A new activity adopts them (owner); session
    // events always go to the current owner, never to a destroyed screen.
    private static final java.util.List<Tab> tabs = new java.util.ArrayList<>();
    private static Tab current;
    @android.annotation.SuppressLint("StaticFieldLeak") // cleared in onDestroy: never a destroyed screen
    private static UbuntuActivity owner;

    /** For tests: forget the sessions of an earlier test's app. */
    static void resetSessions() {
        for (Tab t : tabs) t.session.close();
        tabs.clear();
        current = null;
        owner = null;
    }
    private TextView tabCount;

    /** A new session for `tab` (or a new tab when null), not started. */
    private TerminalSession newSession() {
        Tab tab = current != null ? current : new Tab();
        if (current == null) {
            tab.distro = distro;
            tabs.add(tab);
            current = tab;
        }
        return sessionFor(tab);
    }

    private TerminalSession sessionFor(Tab tab) {
        TerminalSession[] self = new TerminalSession[1];
        self[0] = new TerminalSession(24, 80, new TerminalEmulator.Client() {
            @Override public void reply(byte[] b) { }
            @Override public void onDirectory(String path) {
                tab.cwd = path;
                UbuntuActivity a = owner;
                if (a != null && tab == current) a.setDirectory(path);
            }
            @Override public void onCommandStart(String command) {
                tab.command = command;
                tab.startedAt = android.os.SystemClock.elapsedRealtime();
                tab.running = true;
                tab.state = CodeStrip.State.RUNNING;
                UbuntuActivity a = owner;
                if (a == null) return;
                if (tab == current) a.commandStarted();
                a.showTabCount();
            }
            @Override public void onCommandDone(int code) {
                boolean was = tab.running;
                tab.running = false;
                if (was) tab.state = code == 0 ? CodeStrip.State.OK : CodeStrip.State.FAILED;
                UbuntuActivity a = owner;
                if (a == null) return;
                if (was) a.maybeNotifyFinished(tab, code);
                if (tab == current) a.commandDone(code);
                a.showTabCount();
            }
            @Override public void onOpenRequest(String target) {
                UbuntuActivity a = owner;
                if (a != null) a.openTarget(target);
            }
        }, new TerminalSession.Listener() {
            @Override public void onScreenChanged() {
                UbuntuActivity a = owner;
                if (a != null && tab == current) a.term.onScreenChanged();
            }
            // A session closed on purpose (switching distribution, restarting) is not news.
            @Override public void onExit(int code) {
                UbuntuActivity a = owner;
                if (self[0] != tab.session) return;
                if (a != null) a.tabExited(tab, code);
                else tabs.remove(tab); // no screen: the session just ends
            }
        });
        self[0].emulator.setOpenToken(openToken);
        tab.session = self[0];
        return self[0];
    }

    // ------------------------------------------------------------------ finished commands

    private static final long NOTIFY_AFTER_MS = 10_000;
    private static final String FINISHED_CHANNEL = "finished";
    private boolean visible;

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        visible = false;
        super.onStop();
    }

    /**
     * A command that ran 10 s or more ended where the user was not looking (Lampara in the
     * background, or another session shown): a notification says how it went. Tapping it
     * opens that session.
     */
    private void maybeNotifyFinished(Tab tab, int code) {
        long took = android.os.SystemClock.elapsedRealtime() - tab.startedAt;
        if (took < NOTIFY_AFTER_MS || !setting(KEY_NOTIFY, true)) return;
        if (visible && tab == current) return;
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(FINISHED_CHANNEL) == null) {
            android.app.NotificationChannel ch = new android.app.NotificationChannel(FINISHED_CHANNEL,
                    "Finished commands", android.app.NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("When a long command ends while you are elsewhere");
            nm.createNotificationChannel(ch);
        }
        String what = tab.command.isEmpty() ? "Command" : tab.command;
        String title = code == 0 ? "\u2713 " + what : "\u2717 Failed (exit " + code + "): " + what;
        String dir = tab.cwd.equals("/root") || tab.cwd.isEmpty() ? "~" : tab.cwd.startsWith("/root/") ? "~" + tab.cwd.substring(5) : tab.cwd;
        String text = tab.distro.id + " \u00b7 " + dir + " \u00b7 " + duration(took);
        Intent open = new Intent(this, UbuntuActivity.class).putExtra(EXTRA_TAB, tab.id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, tab.id, open,
                android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
        android.app.Notification n = new android.app.Notification.Builder(this, FINISHED_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(1000 + tab.id, n);
        } catch (SecurityException ignored) {
            // notifications not allowed: nothing to say
        }
    }

    static String duration(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + " s";
        if (s < 3600) return (s / 60) + "m " + (s % 60) + "s";
        return (s / 3600) + "h " + (s / 60 % 60) + "m";
    }

    static final String EXTRA_TAB = "tab";

    /** A notification's tap: show the session it was about. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        int id = intent.getIntExtra(EXTRA_TAB, 0);
        for (Tab t : tabs) {
            if (t.id == id) {
                showTab(t);
                break;
            }
        }
    }

    /** Opens another shell in the shown distribution and shows it. */
    void newTab() {
        saveCurrent();
        Tab tab = new Tab();
        tab.distro = distro;
        tabs.add(tab);
        current = tab;
        session = sessionFor(tab);
        cwd = "";
        commandRunning = false;
        strip.state = CodeStrip.State.SYSTEM;
        term.attach(session, this);
        startShell();
        showTabCount();
    }

    private void saveCurrent() {
        if (current == null) return;
        current.cwd = cwd;
        current.running = commandRunning;
        current.state = strip.state;
        current.distro = distro;
    }

    /** Shows `tab`'s session and its state in the top bar. */
    void showTab(Tab tab) {
        if (tab == current) return;
        saveCurrent();
        current = tab;
        session = tab.session;
        distro = tab.distro;
        cwd = tab.cwd;
        commandRunning = tab.running;
        strip.state = tab.state;
        status.removeCallbacks(pulse);
        if (commandRunning && animations()) status.postDelayed(pulse, PULSE_MS);
        term.attach(session, this);
        term.follow();
        showStatus();
        showTabCount();
    }

    /** A shell ended: its tab closes and another is shown; the last one waits for a restart. */
    private void tabExited(Tab tab, int code) {
        if (tabs.size() > 1) {
            int i = tabs.indexOf(tab);
            tabs.remove(tab);
            if (tab == current) {
                current = null; // nothing of the closed tab to save
                Tab next = tabs.get(Math.max(0, i - 1));
                current = tab; // let showTab switch away from it
                showTab(next);
            }
            showTabCount();
            if (tabs.stream().noneMatch(t -> t.session.running())) keepRunning(false);
            return;
        }
        if (tab == current) shellExited(code);
    }

    /** The session count beside the menu: shown once there is more than one. */
    private void showTabCount() {
        if (tabCount == null) return;
        int n = tabs.size();
        tabCount.setVisibility(n > 1 ? View.VISIBLE : View.GONE);
        tabCount.setText(String.valueOf(n));
        tabCount.setContentDescription(n + " sessions: show the list");
    }

    /** The sessions, each with its distribution, folder and whether a command runs. */
    void showTabs() {
        saveCurrent();
        CharSequence[] items = new CharSequence[tabs.size() + 1];
        for (int i = 0; i < tabs.size(); i++) {
            Tab t = tabs.get(i);
            String dir = t.cwd.equals("/root") || t.cwd.isEmpty() ? "~" : t.cwd.startsWith("/root/") ? "~" + t.cwd.substring(5) : t.cwd;
            String state = t.running ? "running" : t.session.running() ? "" : "ended";
            android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder();
            b.append((i + 1) + "  ");
            b.append(t.distro.id, new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append("  " + dir);
            if (!state.isEmpty()) {
                b.append("   ");
                b.append(state, new android.text.style.ForegroundColorSpan(t.running ? Theme.CODE_RUNNING : Theme.DIM), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (t == current) {
                b.append("   ");
                b.append("shown", new android.text.style.ForegroundColorSpan(Theme.CODE_SYSTEM_LIGHT), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            items[i] = b;
        }
        items[tabs.size()] = "+  New session";
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Sessions")
                .setItems(items, (d, which) -> {
                    if (which == tabs.size()) newTab();
                    else showTab(tabs.get(which));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Hardware-keyboard shortcuts: a new session, or the next or previous one. */
    @Override
    public void onShortcut(String what) {
        if (what.equals("new")) {
            newTab();
            return;
        }
        if (tabs.size() < 2) return;
        int i = tabs.indexOf(current);
        int n = tabs.size();
        showTab(tabs.get(what.equals("next") ? (i + 1) % n : (i - 1 + n) % n));
    }

    /** A tap on a link in the terminal. */
    @Override
    public void onLinkTapped(String url) {
        openTarget(url);
    }

    /**
     * Opens a URL, or a Linux file (a guest path), in the app Android picks for it. Files are
     * served read-only through LinuxFiles; /storage and /sdcard are the phone's own.
     */
    void openTarget(String target) {
        try {
            Intent i;
            if (target.contains("://") || target.matches("(mailto|tel|geo):.*")) {
                i = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(target));
            } else {
                File f = target.startsWith("/storage/") || target.startsWith("/sdcard/")
                        ? new File(target) : new File(rootfs(), target.replaceFirst("^/+", ""));
                if (!f.isFile()) {
                    toast("Cannot open " + target + ": not a file");
                    return;
                }
                i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(LinuxFiles.uriFor(f), LinuxFiles.mimeOf(f.getName()));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i = Intent.createChooser(i, "Open " + f.getName());
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (android.content.ActivityNotFoundException e) {
            toast("No app can open " + target);
        } catch (RuntimeException e) {
            toast("Cannot open " + target);
        }
    }

    private void toast(String text) {
        runOnUiThread(() -> android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show());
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
        keysRow = extraKeys();
        root.addView(keysRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        // Sessions: a count in a small outlined box, shown once there are two or more.
        tabCount = new TextView(this);
        tabCount.setTypeface(Theme.MONO);
        tabCount.setTextSize(12);
        tabCount.setTextColor(Theme.INK);
        tabCount.setGravity(Gravity.CENTER);
        GradientDrawable outline = new GradientDrawable();
        outline.setCornerRadius(dp(5));
        outline.setStroke(dp(1), Theme.HAIRLINE_STRONG);
        android.graphics.drawable.InsetDrawable boxed = new android.graphics.drawable.InsetDrawable(outline, dp(12), dp(14), dp(12), dp(14));
        tabCount.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), boxed, null));
        tabCount.setOnClickListener(v -> showTabs());
        tabCount.setVisibility(View.GONE);
        bar.addView(tabCount, new LinearLayout.LayoutParams(dp(48), dp(48)));
        View menu = iconButton(Icons.Kind.MENU, "Menu", this::showMenu);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    /** The menu everyone sees. */
    private static final String[] ACTIONS = {"New session", "Paste", "Clear screen", "Update packages", "Switch distribution…", "Phone storage…", "Settings…", "Restart shell", "Exit"};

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
                    case "New session": newTab(); break;
                    case "Paste": pasteClipboard(); break;
                    case "Clear screen": clear(); break;
                    case "Update packages": runCommand(distro.update); break;
                    case "Switch distribution…": showDistros(false); break;
                    case "Phone storage…": showStorage(); break;
                    case "Settings…": showSettings(); break;
                    case "Exit": exitApp(); break;
                    default: restartShell();
                }
            }
            return true;
        });
        menu.show();
    }

    /**
     * The keys a phone keyboard lacks, in two fixed rows (nothing scrolled out of sight), laid
     * out as Termux users know them: the arrows as a cross, up above down.
     *
     *   ESC   /    -    HOME  UP   END   PGUP
     *   TAB  CTRL ALT   LEFT DOWN RIGHT  PGDN
     *
     * Movement keys repeat while held; every key ticks like the phone's keyboard; CTRL and ALT
     * stay armed (filled) for the next key.
     */
    private View extraKeys() {
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setBackgroundColor(Theme.SURFACE);
        rows.setPadding(dp(4), dp(2), dp(4), dp(2));
        LinearLayout top = keyRow(), bottom = keyRow();
        top.addView(textKey("ESC", "Escape", () -> term.pressKey(KeyEvent.KEYCODE_ESCAPE), false));
        top.addView(textKey("/", "Slash", () -> term.typeText("/"), false));
        top.addView(textKey("-", "Dash", () -> term.typeText("-"), false));
        top.addView(textKey("HOME", "Home", () -> term.pressKey(KeyEvent.KEYCODE_MOVE_HOME), false));
        top.addView(drawnKey(Icons.Kind.UP, "Up", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_UP)));
        top.addView(textKey("END", "End", () -> term.pressKey(KeyEvent.KEYCODE_MOVE_END), false));
        top.addView(textKey("PGUP", "Page up", () -> term.pressKey(KeyEvent.KEYCODE_PAGE_UP), true));
        bottom.addView(textKey("TAB", "Tab", () -> term.pressKey(KeyEvent.KEYCODE_TAB), false));
        ctrlKey = textKey("CTRL", "Control", () -> { term.armCtrl(); onModifiersUsed(); }, false);
        bottom.addView(ctrlKey);
        altKey = textKey("ALT", "Alt", () -> { term.armAlt(); onModifiersUsed(); }, false);
        bottom.addView(altKey);
        bottom.addView(drawnKey(Icons.Kind.LEFT, "Left", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_LEFT)));
        bottom.addView(drawnKey(Icons.Kind.DOWN, "Down", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_DOWN)));
        bottom.addView(drawnKey(Icons.Kind.RIGHT, "Right", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)));
        bottom.addView(textKey("PGDN", "Page down", () -> term.pressKey(KeyEvent.KEYCODE_PAGE_DOWN), true));
        rows.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(KEY_ROW_DP)));
        rows.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(KEY_ROW_DP)));
        return rows;
    }

    /** Each row 44dp: two rows of Android's 48dp would take a tenth of a phone's height. */
    private static final int KEY_ROW_DP = 44;
    private static final long REPEAT_DELAY_MS = 400, REPEAT_EVERY_MS = 50;

    private LinearLayout keyRow() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    /** A key's place in its row: equal widths, so the rows line up as a grid. */
    private static LinearLayout.LayoutParams keyCell() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
    }

    /**
     * Wires a key: a keyboard tick on press; a repeating key acts at once and again while held
     * (as a hardware key does), others act on release. TalkBack's double tap (a click without a
     * touch) acts once either way.
     */
    private void wire(View key, Runnable action, boolean repeats) {
        key.setClickable(true);
        boolean[] firedOnTouch = {false};
        Runnable[] repeat = new Runnable[1];
        repeat[0] = () -> {
            action.run();
            key.postDelayed(repeat[0], REPEAT_EVERY_MS);
        };
        key.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (setting(KEY_HAPTICS, true)) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (repeats) {
                        action.run();
                        firedOnTouch[0] = true;
                        v.postDelayed(repeat[0], REPEAT_DELAY_MS);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.removeCallbacks(repeat[0]);
                    break;
                default:
                    break;
            }
            return false; // the view keeps its ripple and click handling
        });
        key.setOnClickListener(v -> {
            if (firedOnTouch[0]) {
                firedOnTouch[0] = false; // already acted on the press
                return;
            }
            action.run();
        });
    }

    /**
     * Armed modifiers: filled in the running colour, not just recoloured (colour alone is not
     * a signal everyone sees), and announced as on.
     */
    @Override
    public void onModifiersUsed() {
        if (ctrlKey == null) return;
        showArmed(ctrlKey, term.ctrlArmed(), "Control");
        showArmed(altKey, term.altArmed(), "Alt");
    }

    private void showArmed(TextView key, boolean on, String name) {
        key.setSelected(on);
        key.setTextColor(on ? Theme.GROUND : Theme.INK);
        key.setContentDescription(on ? name + ", on" : name);
        GradientDrawable fill = new GradientDrawable();
        fill.setCornerRadius(dp(6));
        fill.setColor(on ? Theme.CODE_RUNNING : 0);
        android.graphics.drawable.InsetDrawable inset = new android.graphics.drawable.InsetDrawable(fill, dp(3), dp(6), dp(3), dp(6));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), inset, new ColorDrawable(0xffffffff)));
    }

    private TextView textKey(String label, String description, Runnable action, boolean repeats) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(Theme.INK);
        if (label.length() > 1) {
            Theme.caps(key, this, 11); // named keys in the brand caps; symbols in mono
            // Tighter than the wordmark's tracking: four-letter keys (HOME, PGUP) fit their cell.
            key.setLetterSpacing(0.08f);
        } else {
            key.setTypeface(Theme.MONO);
            key.setTextSize(18); // a lone "-" or "/" at text size is a speck
        }
        key.setGravity(Gravity.CENTER);
        key.setSingleLine(true);
        key.setBackground(ripple());
        wire(key, action, repeats);
        if (description != null) key.setContentDescription(description);
        key.setLayoutParams(keyCell());
        return key;
    }

    /** Arrow keys: drawn, and they repeat while held. */
    private View drawnKey(Icons.Kind kind, String description, Runnable action) {
        View b = iconButton(kind, description, null);
        wire(b, action, true);
        b.setLayoutParams(keyCell());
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
        // Which distribution, then where in it: with several installed, never in doubt.
        String name = distro.id;
        SpannableString s = new SpannableString("   " + name + "  " + dir);
        if (strip.blockPx() == 1) strip.setBlockPx(dp(5));
        s.setSpan(strip, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new android.text.style.ForegroundColorSpan(Theme.OUTPUT), 3, 3 + name.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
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
            layout(root);
            ensureHostname(root);
            String loader = loader().getAbsolutePath();
            boolean bash = new File(root, "usr/bin/bash").exists() || new File(root, "bin/bash").exists();
            String[] argv = bash
                    ? new String[] {loader, "--root", root.getAbsolutePath(), "/bin/bash", "--rcfile", "/.lampara/bashrc", "-i"}
                    : new String[] {loader, "--root", root.getAbsolutePath(), "/bin/sh", "-l"};
            String[] env = linuxEnv(root);
            session.start(loader, argv, env, new File(root, "root").getAbsolutePath());
            keepRunning(true);
            showStatus();
        } catch (Throwable e) { // UnsatisfiedLinkError too: the terminal library is missing
            system("Cannot start the terminal: " + e);
        }
    }

    /**
     * The environment every Linux program here starts with (the shell, first-time setup).
     * Nothing of Android's leaks in: its PATH names /system/bin and /apex, which do not exist
     * inside the distribution ("apk: not found").
     */
    /**
     * The secret lampara-open presents to the terminal (TerminalEmulator.onOpenRequest), new
     * each launch: only programs started in these sessions know it.
     */
    private static final String openToken = randomHex(16); // the running shells were given it

    private static String randomHex(int bytes) {
        byte[] r = new byte[bytes];
        new java.security.SecureRandom().nextBytes(r);
        StringBuilder b = new StringBuilder();
        for (byte x : r) b.append(String.format(java.util.Locale.ROOT, "%02x", x));
        return b.toString();
    }

    /** For tests: the token lampara-open presents. */
    String openToken() {
        return openToken;
    }

    private String[] linuxEnv(File root) {
        return new String[] {
                // Nothing of Android's environment leaks into Linux. ~/.local/bin first, as
                // Ubuntu's ~/.profile does: user installers (pipx, uv, Claude Code) put
                // programs there, and they should work without editing PATH.
                // /.lampara/bin last: lampara-open and a fallback xdg-open, after the distro's own.
                "PATH=/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/.lampara/bin",
                "BROWSER=/.lampara/bin/lampara-open", "LAMPARA_TOKEN=" + openToken,
                "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/bash",
                "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=C.UTF-8",
                "TMPDIR=/tmp", "TZ=" + timeZone(root),
                // Root here is the app's user to the kernel: no raw sockets. nmap then picks
                // the scans that work (TCP connect) instead of quitting on a SYN scan.
                "NMAP_UNPRIVILEGED=1",
            };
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
        TerminalSession old = session;
        session = newSession();
        if (old != null) old.close(); // after the swap: its exit is then not reported
        term.attach(session, this);
        system("Restarting the shell");
        startShell();
    }

    // ------------------------------------------------------------------ install

    /**
     * Downloads, verifies, unpacks and sets up `d`, then switches to it. The image is checked
     * before anything is unpacked: against the SHA-256 its project lists over HTTPS, or its
     * OpenPGP signature by the project's key built into the app (Arch Linux ARM).
     */
    private void install(Distro d) {
        String arch = Distro.deviceArch(Build.SUPPORTED_ABIS[0]);
        File root = rootfs(d);
        File archive = new File(getCacheDir(), d.id + "-rootfs.tar");
        try {
            system("Installing " + d.name + " (" + arch + ")");
            setStatus("Finding the latest image…");
            Distro.Image image = d.resolver.resolve(arch, fetcher);
            append("Image: " + image.name + "\n");
            java.security.Signature signed = null;
            if (image.signature != null) {
                signed = image.signature.start(d.signer);
                append("Signed by: " + d.signer.fingerprint + "\n");
            } else {
                append("SHA-256 (published): " + image.sha256 + "\n");
            }
            String got = download(image.url, archive, signed);
            if (signed != null ? !image.signature.finish(signed, d.signer) : !got.equals(image.sha256)) {
                archive.delete();
                throw new IOException(signed != null ? "the signature does not match: not the genuine image" : "checksum mismatch: got " + got);
            }
            append(signed != null ? "Signature verified.\n" : "Checksum verified.\n");

            setStatus("Unpacking…");
            deleteTree(root.toPath());
            if (!root.mkdirs()) throw new IOException("cannot create " + root);
            // tar runs inside the new rootfs under the runtime, so what Android refuses to apps
            // (hard links, ownership) gets the runtime's answers (ADR-0009). The archive comes
            // in on stdin, since the guest only sees paths inside the rootfs.
            File tools = new File(root, ".lampara");
            if (!tools.mkdirs()) throw new IOException("cannot create " + tools);
            copyAsset("guest/" + Build.SUPPORTED_ABIS[0] + "/busybox", new File(tools, "busybox"));
            new File(tools, "busybox").setExecutable(true, false);
            long t0 = System.nanoTime();
            Process tar = new ProcessBuilder(loader().getAbsolutePath(), "--root", root.getAbsolutePath(),
                    "/.lampara/busybox", "tar", "-x" + d.compression + "o", "-f", "-", "-C", "/")
                    .directory(root)
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(archive))
                    .start();
            String tarOut = new String(readAll(tar.getInputStream()), StandardCharsets.UTF_8);
            // Device nodes cannot be made by an app, and are not needed: /dev is the phone's.
            tarOut = tarOut.replaceAll("(?m)^tar: can't create node [^\n]*\n?", "");
            if (!tarOut.isEmpty()) append(tarOut);
            int code = tar.waitFor();
            if (code != 0 && !tarOut.isEmpty()) throw new IOException("tar exited with " + code);
            append("Unpacked in " + (System.nanoTime() - t0) / 1_000_000 + " ms.\n");
            archive.delete();
            if (d.wrapper != null) liftWrapper(root, d.wrapper.replace("{arch}", arch));

            setup(d, root);
            if (d.firstRun != null) {
                setStatus("Setting up " + d.name + "…");
                int rc = runInside(root, d.firstRun);
                if (rc != 0) throw new IOException("setup exited with " + rc);
            }
            write(new File(root, MARKER), image.name + "\n");
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(DISTRO_KEY, d.id).apply();
            system(d.name + " is installed. Type a command below, or open the menu for shortcuts.");
            runOnUiThread(() -> {
                distro = d;
                startShell();
            });
        } catch (Throwable e) {
            archive.delete();
            system("Install failed. Open the menu and choose Switch distribution… to try again.");
            append(e + "\n");
            setStatus("Install failed");
        }
    }

    private final Distro.Fetch fetcher = new Distro.Fetch() {
        @Override
        public String text(String url) throws IOException {
            return fetchText(url);
        }

        @Override
        public byte[] bytes(String url) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try (InputStream in = c.getInputStream()) {
                return readAll(in);
            } finally {
                c.disconnect();
            }
        }
    };

    /** Moves everything out of the folder an archive wraps its root in (Kali: kali-arm64/). */
    private static void liftWrapper(File root, String wrapper) throws IOException {
        File w = new File(root, wrapper);
        if (!w.isDirectory()) return;
        File[] children = w.listFiles();
        if (children != null) {
            for (File c : children) {
                Path target = new File(root, c.getName()).toPath();
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) deleteTree(target);
                Files.move(c.toPath(), target);
            }
        }
        deleteTree(w.toPath());
    }

    /** What every distribution needs here, and the few things particular to one. */
    private void setup(Distro d, File root) throws IOException {
        layout(root);
        configureNetwork(root);
        // A machine ID (D-Bus, systemd tools: "uninitialized /etc/ detected"), as first boot makes.
        File id = new File(root, "etc/machine-id");
        if (!id.exists() || id.length() == 0) {
            byte[] r = new byte[16];
            new java.security.SecureRandom().nextBytes(r);
            StringBuilder hex = new StringBuilder();
            for (byte b : r) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
            Files.deleteIfExists(id.toPath());
            write(id, hex + "\n");
        }
        // The phone's time zone as the system's own, as an installed system has it: tzdata (and
        // others) then keeps it instead of stopping apt to ask "Geographic area:".
        String zone = java.util.TimeZone.getDefault().getID();
        if (new File(root, "usr/share/zoneinfo/" + zone).isFile() || zone.contains("/")) {
            File localtime = new File(root, "etc/localtime");
            if (!Files.exists(localtime.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.createSymbolicLink(localtime.toPath(), new File("/usr/share/zoneinfo/" + zone).toPath());
            }
            File tz = new File(root, "etc/timezone");
            if (!tz.exists()) write(tz, zone + "\n");
        }
        if (d == Distro.ARCH) {
            // pacman downloads in a sandbox that needs Landlock, which Android gives apps no
            // access to: its documented switch for kernels and containers without it.
            File conf = new File(root, "etc/pacman.conf");
            String text = new String(Files.readAllBytes(conf.toPath()), StandardCharsets.UTF_8);
            if (!text.contains("\nDisableSandbox")) {
                write(conf, text.replaceFirst("(?m)^\\[options\\]$", "[options]\n# Lampara: Android gives apps no Landlock, which the download sandbox needs\nDisableSandbox"));
            }
        }
    }

    /**
     * The layout every rootfs gets (ADR-0020): dev, proc and sys empty and read-only, as in a
     * container image (paths reaching them go to the phone's own trees); dev/shm the distro's
     * own, since Android has none. Also mends installs from before (stray files in dev).
     */
    static void layout(File root) throws IOException {
        for (String t : new String[] {"dev", "proc", "sys", "storage", "sdcard"}) {
            File dir = new File(root, t);
            Path p = dir.toPath();
            if (Files.isSymbolicLink(p)) Files.delete(p);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            chmod(dir, 0755);
            File[] children = dir.listFiles();
            if (children != null) {
                for (File c : children) if (!(t.equals("dev") && c.getName().equals("shm"))) deleteTree(c.toPath());
            }
        }
        File shm = new File(root, "dev/shm");
        if (!shm.isDirectory() && !shm.mkdirs()) throw new IOException("cannot create " + shm);
        chmod(shm, 01777);
        for (String t : new String[] {"dev", "proc", "sys", "storage", "sdcard"}) chmod(new File(root, t), 0555);
    }

    private static void chmod(File f, int mode) throws IOException {
        try {
            android.system.Os.chmod(f.getAbsolutePath(), mode);
        } catch (android.system.ErrnoException e) {
            throw new IOException("cannot set the mode of " + f, e);
        }
    }

    /** Runs a shell command inside `root` as its root user, its output in the terminal. */
    private int runInside(File root, String command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(loader().getAbsolutePath(), "--root", root.getAbsolutePath(), "/bin/sh", "-c", command)
                .directory(new File(root, "root").isDirectory() ? new File(root, "root") : root)
                .redirectErrorStream(true);
        java.util.Map<String, String> env = pb.environment();
        env.clear();
        for (String kv : linuxEnv(root)) {
            int eq = kv.indexOf('=');
            env.put(kv.substring(0, eq), kv.substring(eq + 1));
        }
        Process p = pb.start();
        p.getOutputStream().close();
        byte[] buf = new byte[4096];
        int n;
        try (InputStream in = p.getInputStream()) {
            while ((n = in.read(buf)) > 0) {
                String out = new String(buf, 0, n, StandardCharsets.UTF_8);
                if (!out.startsWith("lampara: platform")) append(out);
            }
        }
        return p.waitFor();
    }

    // ------------------------------------------------------------------ settings

    static final String KEY_TEXT_SIZE = "text_size", KEY_HAPTICS = "haptics", KEY_EXTRA_KEYS = "extra_keys",
            KEY_SCREEN_ON = "screen_on", KEY_NOTIFY = "notify_finished";
    private View keysRow;

    boolean setting(String key, boolean dflt) {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(key, dflt);
    }

    private void put(String key, boolean v) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(key, v).apply();
    }

    /** The saved settings, applied at launch and after each change. */
    void applySettings() {
        float sp = getSharedPreferences(PREFS, MODE_PRIVATE).getFloat(KEY_TEXT_SIZE, 13f);
        if (Math.abs(term.textSizeSp() - sp) > 0.05f) term.setTextSize(sp);
        if (keysRow != null) keysRow.setVisibility(setting(KEY_EXTRA_KEYS, true) ? View.VISIBLE : View.GONE);
        if (setting(KEY_SCREEN_ON, false)) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    /** Pinch-zoom picked a size: remembered for the next launch. */
    @Override
    public void onTextSizeChosen(float sp) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putFloat(KEY_TEXT_SIZE, sp).apply();
    }

    /** Text size, key vibration, the extra keys, keeping the screen on, finished-command alerts. */
    void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);

        TextView sizeLabel = new TextView(this);
        sizeLabel.setTextColor(Theme.INK);
        sizeLabel.setTextSize(15);
        box.addView(sizeLabel);
        android.widget.SeekBar size = new android.widget.SeekBar(this);
        size.setMax(32 - 8); // 8..32 sp
        float now = term.textSizeSp();
        size.setProgress(Math.round(now) - 8);
        sizeLabel.setText("Text size  " + Math.round(now));
        size.setContentDescription("Text size");
        size.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar b, int p, boolean user) {
                if (!user) return;
                term.setTextSize(8 + p); // the terminal behind the dialog shows the size live
                sizeLabel.setText("Text size  " + (8 + p));
                onTextSizeChosen(8 + p);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar b) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar b) { }
        });
        box.addView(size, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        String[][] switches = {
            {KEY_HAPTICS, "Vibrate on key press", "true"},
            {KEY_EXTRA_KEYS, "Show extra keys (ESC, CTRL, arrows…)", "true"},
            {KEY_SCREEN_ON, "Keep the screen on while Lampara is open", "false"},
            {KEY_NOTIFY, "Notify when a long command finishes", "true"},
        };
        for (String[] sw : switches) {
            android.widget.Switch toggle = new android.widget.Switch(this);
            toggle.setText(sw[1]);
            toggle.setTextColor(Theme.INK);
            toggle.setTextSize(15);
            toggle.setChecked(setting(sw[0], Boolean.parseBoolean(sw[2])));
            toggle.setMinHeight(dp(48));
            toggle.setOnCheckedChangeListener((b, on) -> {
                put(sw[0], on);
                applySettings();
            });
            box.addView(toggle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Settings")
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    // ------------------------------------------------------------------ phone storage

    /** Whether Linux can reach the phone's shared storage (Android's "All files access"). */
    private boolean storageAllowed() {
        try {
            if (Build.VERSION.SDK_INT >= 30) return android.os.Environment.isExternalStorageManager();
            // Android 10: the storage permission, with legacy storage (manifest).
            return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false; // no shared storage on this device (or in a test): treated as not allowed
        }
    }

    /** Explains, then opens Android's switch for this app; ~/storage is made on return. */
    private void showStorage() {
        if (storageAllowed()) {
            storageLinks(rootfs());
            new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Phone storage")
                    .setMessage("Linux can use the phone's files.\n\n~/storage/shared   the whole storage (/sdcard)\n~/storage/downloads   Download\n~/storage/dcim   camera photos\n~/storage/documents   Documents")
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            return;
        }
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Let Linux use your files?")
                .setMessage("Programs in Linux will be able to read and change the files in your phone's storage (Download, DCIM, Documents and the rest), at ~/storage and /sdcard.\n\nAndroid asks this with its own switch: turn on \"Allow access to manage all files\" for Lampara, then come back.")
                .setPositiveButton(Build.VERSION.SDK_INT >= 30 ? "Open setting" : "Allow", (d, w) -> {
                    if (Build.VERSION.SDK_INT < 30) {
                        requestPermissions(new String[] {android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 2);
                        return;
                    }
                    try {
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                android.net.Uri.parse("package:" + getPackageName())));
                    } catch (RuntimeException e) {
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (storageAllowed()) {
            try {
                storageLinks(rootfs());
            } catch (RuntimeException ignored) {
                // links are a convenience; /sdcard works without them
            }
        }
    }

    /**
     * ~/storage in the distribution's home: names for the usual places, as Termux's
     * termux-setup-storage makes them. Links to /storage, which the runtime sends to the
     * phone's own (ADR-0020); made once, kept if the user changed them.
     */
    static void storageLinks(File root) {
        File dir = new File(root, "root/storage");
        if (!new File(root, "root").isDirectory()) return;
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        String base = "/storage/emulated/0";
        String[][] links = {
            {"shared", base}, {"downloads", base + "/Download"}, {"dcim", base + "/DCIM"},
            {"documents", base + "/Documents"}, {"pictures", base + "/Pictures"},
            {"music", base + "/Music"}, {"movies", base + "/Movies"},
        };
        for (String[] l : links) {
            Path link = new File(dir, l[0]).toPath();
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                Files.createSymbolicLink(link, java.nio.file.Paths.get(l[1]));
            } catch (IOException ignored) {
                // one missing name is no reason to stop the others
            }
        }
    }

    // ------------------------------------------------------------------ distributions

    /** The list of distributions: switch to an installed one, install another, or remove one. */
    void showDistros(boolean firstRun) {
        String arch = Distro.deviceArch(Build.SUPPORTED_ABIS[0]);
        java.util.List<Distro> list = Distro.available(arch);
        CharSequence[] items = new CharSequence[list.size() + (firstRun ? 0 : 1)];
        refreshSizes(list);
        for (int i = 0; i < list.size(); i++) {
            Distro d = list.get(i);
            boolean inUse = d == distro && installed(d) && session != null && session.running();
            String size = sizeText(d);
            String state = (inUse ? "In use" : installed(d) ? "Installed" : d.size + " download")
                    + (installed(d) && !size.isEmpty() ? " \u00b7 " + size : "");
            int stateColor = inUse ? Theme.CODE_SYSTEM_LIGHT : installed(d) ? Theme.INK : Theme.DIM;
            // Name first and strongest; its state in its own colour; what it is, smaller.
            android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder();
            b.append(d.name, new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append("   ");
            b.append(state, new android.text.style.ForegroundColorSpan(stateColor), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append("\n");
            int from = b.length();
            b.append(d.about);
            b.setSpan(new android.text.style.ForegroundColorSpan(Theme.DIM), from, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new android.text.style.RelativeSizeSpan(0.85f), from, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            items[i] = b;
        }
        if (!firstRun) items[list.size()] = "Restore from a backup\u2026";
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(firstRun ? "Choose a Linux distribution" : "Distributions")
                .setItems(items, (dlg, which) -> {
                    if (which == list.size()) pickBackup();
                    else chooseDistro(list.get(which));
                });
        if (!firstRun) b.setNegativeButton(android.R.string.cancel, null);
        android.app.AlertDialog dialog = b.create();
        dialog.setCancelable(!firstRun);
        dialog.setCanceledOnTouchOutside(!firstRun);
        dialog.show();
    }

    private void chooseDistro(Distro d) {
        if (!installed(d)) {
            TerminalSession old = session;
            session = newSession();
            if (old != null) old.close(); // after the swap: its exit is then not reported
            term.attach(session, this);
            new Thread(() -> install(d), "install").start();
            return;
        }
        boolean shown = d == distro;
        String[] options = shown
                ? new String[] {"Back up to Downloads"}
                : new String[] {"Switch to " + d.name, "Back up to Downloads", "Remove " + d.name + " and all its files"};
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(d.name + (sizeText(d).isEmpty() ? "" : "  \u00b7  " + sizeText(d)))
                .setItems(options, (dlg, which) -> {
                    String o = options[which];
                    if (o.startsWith("Switch")) switchTo(d);
                    else if (o.startsWith("Back up")) new Thread(() -> backup(d), "backup").start();
                    else confirmRemove(d);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------------ sizes, backup, restore

    /** Each installed distribution's size on disk, measured in the background (shown next time). */
    private final java.util.Map<String, Long> sizes = new java.util.concurrent.ConcurrentHashMap<>();

    private String sizeText(Distro d) {
        Long n = sizes.get(d.id);
        if (n == null) {
            long saved = getSharedPreferences(PREFS, MODE_PRIVATE).getLong("size_" + d.id, -1);
            if (saved < 0) return "";
            n = saved;
        }
        return bytes(n);
    }

    static String bytes(long n) {
        if (n < 1024L * 1024) return Math.max(1, n / 1024) + " KB";
        if (n < 1024L * 1024 * 1024) return n / (1024 * 1024) + " MB";
        return String.format(java.util.Locale.ROOT, "%.1f GB", n / (1024.0 * 1024 * 1024));
    }

    private void refreshSizes(java.util.List<Distro> list) {
        new Thread(() -> {
            for (Distro d : list) {
                if (!installed(d)) continue;
                long n = treeSize(rootfs(d).toPath());
                sizes.put(d.id, n);
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putLong("size_" + d.id, n).apply();
            }
        }, "sizes").start();
    }

    /** Bytes in a tree, not following links (a distribution's absolute links point at Android's /). */
    static long treeSize(Path root) {
        long[] total = {0};
        try {
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) {
                    if (a.isRegularFile()) total[0] += a.size();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path f, IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE; // unreadable: skipped
                }
            });
        } catch (IOException ignored) {
            // partial total is still useful
        }
        return total[0];
    }

    /** Names at the top of a rootfs that a backup leaves out: the phone's trees, Lampara's tools. */
    private static final java.util.Set<String> NOT_BACKED_UP = new java.util.HashSet<>(java.util.Arrays.asList(
            "dev", "proc", "sys", "storage", "sdcard", ".lampara"));
    private static final String BACKUP_MARK = ".lampara-backup";

    /**
     * Packs a distribution into Download/Lampara/lampara-<id>-<date>.tar.gz. busybox tar runs
     * inside it under the runtime, so links, modes and owners are kept as the distribution sees
     * them; the phone's trees are left out.
     */
    private void backup(Distro d) {
        File root = rootfs(d);
        String name = "lampara-" + d.id + "-" + new java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.ROOT).format(new java.util.Date()) + ".tar.gz";
        android.net.Uri uri = null;
        try {
            system("Backing up " + d.name + " to Download/Lampara/" + name);
            write(new File(root, BACKUP_MARK), d.id + "\n");
            installTools(root);
            java.util.List<String> argv = new java.util.ArrayList<>(java.util.Arrays.asList(
                    loader().getAbsolutePath(), "--root", root.getAbsolutePath(), "/.lampara/busybox", "tar", "-czf", "-"));
            String[] top = root.list();
            if (top == null) throw new IOException("cannot list " + root);
            java.util.Arrays.sort(top);
            for (String t : top) if (!NOT_BACKED_UP.contains(t)) argv.add(t);
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/gzip");
            v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Lampara");
            v.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
            uri = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("cannot create the file in Downloads");
            ProcessBuilder pb = new ProcessBuilder(argv).directory(root);
            File errors = new File(getCacheDir(), "backup-errors.txt");
            pb.redirectError(errors);
            Process tar = pb.start();
            tar.getOutputStream().close();
            long done = 0, shown = -1;
            try (InputStream in = tar.getInputStream(); OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IOException("cannot write to Downloads");
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    done += n;
                    if (done >> 20 != shown) {
                        shown = done >> 20;
                        setStatus("Backing up\u2026 " + bytes(done));
                    }
                }
            }
            int code = tar.waitFor();
            if (code != 0) {
                String why = errors.isFile() ? new String(Files.readAllBytes(errors.toPath()), StandardCharsets.UTF_8).trim() : "";
                throw new IOException("tar exited with " + code + (why.isEmpty() ? "" : ": " + why));
            }
            v.clear();
            v.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
            getContentResolver().update(uri, v, null, null);
            system(d.name + " backed up: Download/Lampara/" + name + " (" + bytes(done) + ")");
        } catch (Exception e) {
            if (uri != null) getContentResolver().delete(uri, null, null);
            system("Backup failed: " + e.getMessage());
        } finally {
            new File(root, BACKUP_MARK).delete();
            runOnUiThread(this::showStatus);
        }
    }

    private static final int PICK_BACKUP = 7;

    private void pickBackup() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/gzip", "application/x-gzip", "application/x-tar", "application/octet-stream"});
        startActivityForResult(i, PICK_BACKUP);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_BACKUP && result == RESULT_OK && data != null && data.getData() != null) {
            android.net.Uri uri = data.getData();
            new Thread(() -> restore(uri), "restore").start();
        }
    }

    /**
     * Unpacks a backup into a fresh folder first (the runtime's tar, as for an install), reads
     * which distribution it is, and only then puts it in place: a failed or cancelled restore
     * never touches an installed one. Replacing one asks first.
     */
    private void restore(android.net.Uri uri) {
        File tmp = new File(getFilesDir(), "restore-tmp");
        try {
            system("Restoring a backup\u2026");
            deleteTree(tmp.toPath());
            File tools = new File(tmp, ".lampara");
            if (!tools.mkdirs()) throw new IOException("cannot create " + tools);
            copyAsset("guest/" + Build.SUPPORTED_ABIS[0] + "/busybox", new File(tools, "busybox"));
            new File(tools, "busybox").setExecutable(true, false);
            Process tar = new ProcessBuilder(loader().getAbsolutePath(), "--root", tmp.getAbsolutePath(),
                    "/.lampara/busybox", "tar", "-xzo", "-f", "-", "-C", "/")
                    .directory(tmp).redirectErrorStream(true).start();
            Thread pump = new Thread(() -> {
                try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = tar.getOutputStream()) {
                    if (in == null) return;
                    byte[] buf = new byte[1 << 16];
                    long done = 0, shown = -1;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (done >> 20 != shown) {
                            shown = done >> 20;
                            setStatus("Restoring\u2026 " + bytes(done));
                        }
                    }
                } catch (IOException ignored) {
                    // tar reports the broken stream
                }
            }, "restore-input");
            pump.start();
            String out = new String(readAll(tar.getInputStream()), StandardCharsets.UTF_8)
                    .replaceAll("(?m)^tar: can't create node [^\\n]*\\n?", "");
            pump.join();
            int code = tar.waitFor();
            if (code != 0) throw new IOException("not a Lampara backup, or damaged (tar: " + out.trim() + ")");
            File mark = new File(tmp, BACKUP_MARK);
            Distro d = mark.isFile() ? Distro.byId(new String(Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8).trim()) : null;
            if (d == null || !new File(tmp, MARKER).isFile()) throw new IOException("not a Lampara backup");
            mark.delete();
            chmod(tmp, 0755); // the archive holds the tree's contents, not its top folder's mode
            runOnUiThread(() -> {
                if (!installed(d)) {
                    finishRestore(d, tmp);
                    return;
                }
                new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Replace " + d.name + "?")
                        .setMessage("The installed " + d.name + " and everything in it is replaced by the backup.")
                        .setPositiveButton("Replace", (x, y) -> finishRestore(d, tmp))
                        .setNegativeButton(android.R.string.cancel, (x, y) -> new Thread(() -> {
                            try {
                                deleteTree(tmp.toPath());
                            } catch (IOException ignored) {
                                // left for the next restore to clear
                            }
                        }).start())
                        .show();
            });
        } catch (Exception e) {
            system("Restore failed: " + e.getMessage());
            try {
                deleteTree(tmp.toPath());
            } catch (IOException ignored) {
                // left for the next restore to clear
            }
        } finally {
            runOnUiThread(this::showStatus);
        }
    }

    /** Puts a restored tree in place (one rename) and switches to it. */
    private void finishRestore(Distro d, File tmp) {
        try {
            File target = rootfs(d);
            if (d == distro) {
                TerminalSession old = session;
                session = newSession();
                if (old != null) old.close();
                term.attach(session, this);
            }
            File old = new File(getFilesDir(), "restore-old");
            deleteTree(old.toPath());
            if (target.exists()) Files.move(target.toPath(), old.toPath());
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
            Files.move(tmp.toPath(), target.toPath());
            new Thread(() -> {
                try {
                    deleteTree(old.toPath());
                } catch (IOException ignored) {
                    // removed on the next restore
                }
            }, "restore-cleanup").start();
            layout(target);
            system(d.name + " restored from the backup.");
            switchTo(d);
        } catch (IOException e) {
            system("Restore failed: " + e.getMessage());
        }
    }

    private void switchTo(Distro d) {
        distro = d;
        if (current != null) current.distro = d;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(DISTRO_KEY, d.id).apply();
        TerminalSession old = session;
        session = newSession();
        if (old != null) old.close(); // after the swap: its exit is then not reported
        term.attach(session, this);
        system("Switched to " + d.name);
        startShell();
    }

    private void confirmRemove(Distro d) {
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Remove " + d.name + "?")
                .setMessage("Everything inside it is deleted: installed programs, and the files in its home folders. This cannot be undone.")
                .setPositiveButton("Remove", (dlg, w) -> new Thread(() -> {
                    try {
                        // Deleting a removed distribution's marker first: a half-deleted one is
                        // never offered as installed.
                        Files.deleteIfExists(new File(rootfs(d), MARKER).toPath());
                        deleteTree(rootfs(d).toPath());
                        system(d.name + " was removed.");
                    } catch (IOException e) {
                        system("Could not remove " + d.name + ": " + e.getMessage());
                    }
                }, "remove").start())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String fetchText(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try (InputStream in = c.getInputStream()) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Downloads to {@code dest}, returning the file's SHA-256 in hex; feeds `signed` too. */
    private String download(String url, File dest, java.security.Signature signed) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        long total = c.getContentLengthLong(), done = 0, lastShown = -1;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                if (signed != null) signed.update(buf, 0, n);
                done += n;
                long mb = done >> 20;
                if (mb != lastShown) {
                    lastShown = mb;
                    setStatus(total > 0
                            ? "Downloading " + mb + " of " + (total >> 20) + " MB · " + (done * 100 / total) + "%"
                            : "Downloading " + mb + " MB");
                }
            }
        } finally {
            c.disconnect();
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    /** DNS servers from Android into the distribution's resolv.conf; a minimal hosts file. */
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
     * The machine's own name resolves, as on any Linux install: sudo and others look it up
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
        for (String prog : new String[] {"busybox", "lampara-tests"}) {
            File f = new File(tools, prog);
            copyAsset("guest/" + abi + "/" + prog, f);
            f.setExecutable(true, false);
        }
        // The health check's tests: names for the one multi-call binary (lampara_tests.c).
        for (String test : new String[] {"path_coverage", "renameat_garbage", "dontneed_image", "sigmask", "spawn_stack", "io_uring_refused", "small_stack", "altstack_nested"}) {
            Path link = new File(tools, test).toPath();
            Files.deleteIfExists(link); // a separate program in older installs
            Files.createSymbolicLink(link, java.nio.file.Paths.get("lampara-tests"));
        }
        copyAsset("diagnose.sh", new File(tools, "diagnose.sh"));
        copyAsset("bashrc", new File(tools, "bashrc"));
        File bin = new File(tools, "bin");
        if (!bin.isDirectory() && !bin.mkdirs()) throw new IOException("cannot create " + bin);
        for (String name : new String[] {"lampara-open", "xdg-open"}) {
            File f = new File(bin, name);
            copyAsset("lampara-open", f);
            f.setExecutable(true, false);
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
