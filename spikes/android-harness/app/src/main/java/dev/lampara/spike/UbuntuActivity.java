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
    private TextView shiftKey, ctrlKey, altKey;
    private final CodeStrip strip = new CodeStrip(CodeStrip.State.SYSTEM, 1);
    private boolean commandRunning;
    private String cwd = "";

    // ------------------------------------------------------------------ home
    //
    // Home lies over the console: the systems on the phone, and those that can be added
    // (HomeView). The app opens on it; Back from a terminal returns to it.

    private HomeView home;
    private TextView title;
    /** Whether Home was showing: kept across a recreated screen (theme change, rotation). */
    private static boolean homeOpen = true;

    void showHome() {
        Sheet.clear();
        home.refresh();
        home.setVisibility(View.VISIBLE);
        homeOpen = true;
        home.requestFocus(); // the keys go to Home, not the terminal under it
        android.view.inputmethod.InputMethodManager imm = getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(home.getWindowToken(), 0);
    }

    void hideHome() {
        home.setVisibility(View.GONE);
        homeOpen = false;
        term.requestFocus();
    }

    boolean homeShown() {
        return home != null && home.getVisibility() == View.VISIBLE;
    }

    /** Home again shows what changed (an install ended, a session closed, a system removed). */
    private void refreshHome() {
        runOnUiThread(() -> {
            UbuntuActivity a = owner != null ? owner : this;
            if (a.homeShown()) a.home.refresh();
        });
    }

    /**
     * The last two lines with text in `d`'s terminal (the shown session if it is `d`'s, else
     * its first running one), for Home's card: where the user left off. "" when there is none.
     */
    static String recentOutput(Distro d) {
        Tab tab = current != null && current.distro == d && current.session != null ? current : null;
        if (tab == null) for (Tab t : tabs) if (t.distro == d && t.session != null && t.session.running()) { tab = t; break; }
        if (tab == null || tab.session == null) return "";
        String[] lines = tab.session.emulator.screenText().split("\n");
        java.util.List<String> last = new java.util.ArrayList<>();
        for (int i = lines.length - 1; i >= 0 && last.size() < 2; i--) {
            String l = lines[i].replaceAll("\\s+$", "");
            if (!l.trim().isEmpty()) last.add(0, l);
        }
        return String.join("\n", last);
    }

    /** The systems not yet on the phone, each with what it is and its download; restoring a backup at the end. */
    void showAddSystem() {
        String arch = Distro.deviceArch(Build.SUPPORTED_ABIS[0]);
        Sheet sheet = new Sheet(this, "Add a system");
        boolean any = false;
        for (Distro d : Distro.available(arch)) {
            if (installed(d)) continue;
            any = true;
            sheet.row(d.name, installs.containsKey(d.id) ? "Installing\u2026 tap to see its progress" : d.about + "  \u00b7  " + d.size + " download", () -> startInstall(d));
        }
        if (!any) sheet.text("Every system available for this phone is installed.");
        sheet.section("Backup").row("Restore from a backup", "A .tar.gz made by Back up", this::pickBackup).show();
    }

    /** Running shells in `d`, in any session. */
    private static int runningIn(Distro d) {
        int n = 0;
        for (Tab t : tabs) if (t.distro == d && t.session != null && t.session.running()) n++;
        return n;
    }

    /** The terminal of `d`: its session if one is open, else a new one in it. */
    private void openIn(Distro d) {
        hideHome();
        for (Tab t : tabs) {
            if (t.distro == d && t.session != null && t.session.running()) {
                if (t != current) showTab(t);
                return;
            }
        }
        if (distro == d && session != null && session.running()) return;
        if (reusable()) {
            switchTo(d); // the shown session has ended (or never started): reuse it
            return;
        }
        newTabIn(d);
    }

    /** Whether the shown session can be given to another shell: it has none, and no install reports there. */
    private boolean reusable() {
        return session == null || (!session.running() && !installs.containsValue(current));
    }

    private final HomeView.Host homeHost = new HomeView.Host() {
        @Override public java.util.List<Distro> distros() {
            return Distro.available(Distro.deviceArch(Build.SUPPORTED_ABIS[0]));
        }
        @Override public boolean installed(Distro d) { return UbuntuActivity.this.installed(d); }
        @Override public int sessionsIn(Distro d) { return runningIn(d); }
        @Override public String sizeOf(Distro d) { return sizeText(d); }
        @Override public boolean hasDocker(Distro d) { return new File(rootfs(d), "usr/bin/docker").exists(); }
        @Override public boolean installing(Distro d) { return installs.containsKey(d.id); }
        @Override public void openTerminal(Distro d) { openIn(d); }
        @Override public void openDesktop(Distro d) {
            openIn(d);
            UbuntuActivity.this.openDesktop();
        }
        @Override public void distroActions(Distro d) { chooseDistro(d); }
        @Override public void install(Distro d) { startInstall(d); }
        @Override public void menu(View anchor) { showMenu(anchor); }
        @Override public Distro lastUsed() { return chosen(); }
        @Override public String recentOutput(Distro d) { return UbuntuActivity.recentOutput(d); }
        @Override public void addSystem() { showAddSystem(); }
    };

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
        // The theme before anything is drawn: the window's own (its background, Android's
        // widgets) and Lampara's colours.
        boolean dark = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_DARK, true);
        Theme.apply(!dark);
        Theme.init(this);
        setTheme(dark ? android.R.style.Theme_DeviceDefault_NoActionBar : android.R.style.Theme_DeviceDefault_Light_NoActionBar);
        super.onCreate(state);
        installCrashReporter();
        buildUi();
        applySettings();
        owner = this;
        Sheet.clear(); // sheets of an earlier screen are gone with it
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
                if (homeOpen) showHome();
            });
            return;
        }
        session = newSession();
        term.attach(session, this);
        // After the first layout: text printed before the terminal knows its width went into
        // an 80-column grid and was cut when it narrowed to the screen ("Choose a Linux distr").
        whenLaidOut(() -> {
            showLastCrash();
            if (Flavor.SULO) {
                // Sulo's Developer screen: its one Ubuntu, installed and set up for games on
                // the first visit (Set up, on the game library), its shell after that.
                if (installed(Distro.UBUNTU)) {
                    distro = Distro.UBUNTU;
                    startShell();
                    showStatus();
                } else {
                    startInstall(Distro.UBUNTU);
                }
                return;
            }
            Distro d = chosen();
            if (d != null) {
                distro = d;
                startShell();
            } else {
                system("Welcome to Lampara. Choose a Linux distribution to install.");
            }
            showStatus();
            showHome(); // the app opens on Home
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
        if (displayLoaded) Display.close();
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
        /** Running the first-user setup (user-setup.sh): when it ends, the shell starts again as the user. */
        boolean settingUp;
        /** Start the shell without the setup this once (it just ran, or could not finish). */
        boolean skipSetup;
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
    private ProgressLine progress;

    /** The line under the top bar: f 0..1, negative for unknown length, NaN for idle. */
    private void progress(float f) {
        runOnUiThread(() -> {
            if (progress != null) progress.set(f);
        });
    }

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
                if (was) a.startDockerIfNew(tab.distro); // a command may have installed Docker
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
                if (tab.settingUp) {
                    tab.settingUp = false;
                    if (a != null) {
                        a.runOnUiThread(() -> a.afterUserSetup(tab, code));
                        return;
                    }
                }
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
        status.post(windowWatch);
    }

    @Override
    protected void onStop() {
        visible = false;
        status.removeCallbacks(windowWatch);
        super.onStop();
    }

    /**
     * A program in a terminal put a window on screen (a browser Playwright or Selenium opened,
     * one asked to show over the control channel): the window screen opens (ADR-0026), if the
     * user chose so. Otherwise programs' windows run in the background; the menu opens them.
     */
    private final Runnable windowWatch = new Runnable() {
        @Override
        public void run() {
            if (displayLoaded && setting(KEY_SHOW_WINDOWS, false)) {
                Display.Window w = Display.shown(Display.windows());
                if (w != null && w.id != Display.seenShown) {
                    Display.seenShown = w.id;
                    startActivity(new Intent(UbuntuActivity.this, DisplayActivity.class).putExtra(DisplayActivity.WINDOWS, true));
                }
            }
            status.postDelayed(this, 500);
        }
    };

    /**
     * The display server for the terminals' programs (ADR-0026), so their windows come up with
     * no setup: until one connects, only a socket and a waiting thread.
     */
    private void serveWindows(File root) {
        try {
            int[] size = displaySize(this);
            Display.serveIdle(root, size[0], size[1], readAsset("keymap.xkb"));
            displayLoaded = true;
        } catch (Throwable e) {
            // no windows for terminal programs; the terminal works as ever
        }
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
        String dir = tilde(tab.cwd, tab.distro);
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
                hideHome();
                showTab(t);
                break;
            }
        }
    }

    /** Opens another shell in the shown distribution and shows it. */
    void newTab() {
        if (!installed(distro)) {
            toast(distro.name + " is not installed: pick a system on Home");
            return;
        }
        newTabIn(distro);
    }

    /** Opens a shell in `d` and shows it. */
    void newTabIn(Distro d) {
        saveCurrent();
        distro = d;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(DISTRO_KEY, d.id).apply();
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
        refreshHome(); // its card's session count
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
            stopIfIdle();
            return;
        }
        if (tab == current) shellExited(code);
    }

    /** The session chips: shown once there is more than one. */
    private void showTabCount() {
        if (chips == null) return;
        int n = tabs.size();
        chipRow.setVisibility(n > 1 ? View.VISIBLE : View.GONE);
        chipLine.setVisibility(n > 1 ? View.VISIBLE : View.GONE);
        chips.removeAllViews();
        if (n < 2) return;
        for (int i = 0; i < n; i++) {
            Tab t = tabs.get(i);
            TextView chip = new TextView(this);
            chip.setText(chipLabel(i, t));
            Theme.ui(chip, 12.5f, false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(10), 0, dp(10), 0);
            boolean shown = t == current;
            chip.setTextColor(shown ? Theme.INK : Theme.DIM);
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(6));
            g.setColor(shown ? Theme.KEY : 0);
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), g, new ColorDrawable(0xffffffff)));
            chip.setContentDescription(n + " sessions: session " + (i + 1) + ", " + t.distro.name + (shown ? ", shown" : "") + ". Long press for the list");
            chip.setOnClickListener(v -> showTab(t));
            chip.setOnLongClickListener(v -> {
                showTabs();
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28));
            if (i > 0) lp.leftMargin = dp(6);
            chips.addView(chip, lp);
        }
    }

    /** The sessions, each with its distribution, folder and whether a command runs. */
    void showTabs() {
        saveCurrent();
        Sheet sheet = new Sheet(this, "Sessions");
        for (int i = 0; i < tabs.size(); i++) {
            Tab t = tabs.get(i);
            String dir = tilde(t.cwd, t.distro);
            android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder();
            label.append(t.distro.name);
            label.append("   " + dir, new android.text.style.ForegroundColorSpan(Theme.DIM), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            android.text.SpannableStringBuilder detail = new android.text.SpannableStringBuilder();
            if (t.running) {
                detail.append("Running", new android.text.style.ForegroundColorSpan(Theme.CODE_RUNNING), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (!t.command.isEmpty()) detail.append("  " + t.command);
            } else if (!t.session.running()) {
                detail.append("Ended");
            } else {
                detail.append("Idle");
            }
            if (t == current) detail.append("  \u00b7  ").append("Shown", new android.text.style.ForegroundColorSpan(Theme.CODE_SYSTEM_LIGHT), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sheet.row(label, detail, () -> {
                hideHome(); // picked from Home's menu: its terminal
                showTab(t);
            });
        }
        if (installed(distro)) sheet.section(" ").row("New session", "Another shell in " + distro.name, () -> {
            hideHome();
            newTab();
        });
        sheet.show();
    }

    /** Back closes the open sheet first (Android 10-12; 13+ reaches the sheet's own callback). */
    @Override
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        if (Sheet.back()) return;
        if (!homeShown()) {
            showHome(); // Back from a terminal: to Home; the session runs on
            return;
        }
        super.onBackPressed();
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
        getWindow().setStatusBarColor(Theme.SURFACE);
        getWindow().setNavigationBarColor(Theme.SURFACE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.GROUND);
        // The console and Home over it, in one frame.
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Theme.SURFACE);
        // System bars and the keyboard: pad by their insets (edge-to-edge on Android 15+).
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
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

        root.addView(topBar(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
        root.addView(hairline());
        chipRow = sessionStrip();
        root.addView(chipRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));
        chipLine = hairline();
        root.addView(chipLine);
        chipRow.setVisibility(View.GONE);
        chipLine.setVisibility(View.GONE);
        progress = new ProgressLine(this);
        root.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));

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

        frame.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        home = new HomeView(this, homeHost);
        home.setVisibility(View.GONE);
        frame.addView(home, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(frame);
        // Dark icons on the light theme's bars (the window's controller exists once it has content).
        if (Build.VERSION.SDK_INT >= 30) {
            int both = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(Theme.light ? both : 0, both);
        } else {
            @SuppressWarnings("deprecation")
            int flags = Theme.light ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
        term.requestFocus();
    }

    /**
     * The terminal's bar (DESIGN.md, Terminal): Back to Home, the system's name over where the
     * shell is, a new session, and the menu.
     */
    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), 0, dp(4), 0);
        View back = iconButton(Icons.Kind.LEFT, "Back to Home", v -> showHome());
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(dp(4), 0, dp(8), 0);
        title = new TextView(this);
        title.setTextColor(Theme.INK);
        Theme.ui(title, 15, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setOnClickListener(v -> tapTitle());
        names.addView(title);
        status = new TextView(this);
        status.setTextColor(Theme.DIM);
        status.setTypeface(Theme.MONO);
        status.setTextSize(11.5f);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.START); // the end of a path is the part that matters
        names.addView(status);
        bar.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(iconButton(Icons.Kind.PLUS, "New session", v -> newTab()), new LinearLayout.LayoutParams(dp(44), dp(44)));
        bar.addView(iconButton(Icons.Kind.MORE, "More", this::showMenu), new LinearLayout.LayoutParams(dp(44), dp(44)));
        return bar;
    }

    /** The sessions as chips under the bar, once there are two or more: a tap shows one, a long press lists them. */
    private View sessionStrip() {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setPadding(dp(12), 0, dp(12), 0);
        scroll.addView(chips, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return scroll;
    }

    private LinearLayout chips;
    private View chipRow, chipLine;

    /** A session's chip: its number, then what runs in it (or its system, when that is not the shown one). */
    private String chipLabel(int i, Tab t) {
        String what;
        if (t.running && !t.command.isEmpty()) what = t.command.trim().split("\\s+")[0];
        else if (t.session != null && !t.session.running()) what = "ended";
        else if (t.distro != distro) what = HomeView.shortName(t.distro).toLowerCase(java.util.Locale.ROOT);
        else what = "bash";
        return (i + 1) + " \u00b7 " + what;
    }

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

    /**
     * The menu: one sheet in three groups (this session, the Linux system, the app), with
     * developer tools as a fourth only when turned on. Each row says what it does or shows.
     */
    void showMenu(View anchor) {
        int n = tabs.size();
        Sheet m = new Sheet(this, null).anchor(anchor);
        if (homeShown()) {
            // Home: what belongs to the app. A system's own actions are on its card, and a
            // command typed from here would go to a terminal nobody sees.
            if (n > 1) m.section("Sessions").row("Sessions", n + " open", this::showTabs);
            m.section("App");
            if (anyInstalled()) m.row("Phone storage", storageAllowed() ? "~/storage \u00b7 allowed" : "Let Linux use your files", this::showStorage);
            m.row("Settings", null, this::showSettings)
                    .row("Exit", "Ends every session", this::exitApp);
            if (developerMode()) m.section("Developer").row("Hide developer options", null, () -> setDeveloperMode(false));
            m.show();
            return;
        }
        // This session's system is not there (still installing, failed, removed): only what
        // works without it.
        boolean here = installed(distro) && !installs.containsKey(distro.id);
        boolean shell = here && session != null && session.running();
        if (here) {
            m.section("Session").row("New session", "Another shell in " + distro.name, this::newTab);
            if (n > 1) m.row("Sessions", n + " open", this::showTabs);
            m.row("Restart shell", "Ends what runs in this session", this::restartShell);
        } else if (n > 1) {
            m.section("Session").row("Sessions", n + " open", this::showTabs);
        }
        m.section("Linux")
                .row("Distributions", here ? distro.name + (sizeText(distro).isEmpty() ? "" : " \u00b7 " + sizeText(distro)) : "Install or manage systems", () -> showDistros(false));
        int windows = displayLoaded ? Display.windows().size() : 0;
        if (windows > 0) {
            m.row("Windows", windows + " open", () -> startActivity(new Intent(this, DisplayActivity.class).putExtra(DisplayActivity.WINDOWS, true)));
        }
        if (shell) {
            m.row("Desktop", "XFCE, full screen", this::openDesktop)
                    .row("Update packages", distro.update.split(" ")[0] + " update and upgrade", () -> runCommand(asAdmin(distro.update)));
        }
        if (here) m.row("Phone storage", storageAllowed() ? "~/storage \u00b7 allowed" : "Let Linux use your files", this::showStorage);
        m.section("App")
                .row("Settings", null, this::showSettings)
                .row("Exit", "Ends every session", this::exitApp);
        if (developerMode()) {
            m.section("Developer");
            if (shell) for (String[] d : DEVELOPER) m.row(d[0], null, () -> runCommand(d[1]));
            m.row("Hide developer options", null, () -> setDeveloperMode(false));
        }
        m.show();
    }

    private boolean anyInstalled() {
        for (Distro d : Distro.ALL) if (installed(d)) return true;
        return false;
    }

    /**
     * The keys a phone keyboard lacks, as keycaps in two fixed rows of eight (DESIGN.md,
     * Terminal), nothing scrolled out of sight:
     *
     *   esc  tab  shift ctrl  alt   /    |    -
     *   left down  up   right home end  del   ~
     *
     * Arrows repeat while held; every key ticks like the phone's keyboard; shift, ctrl and alt
     * stay armed (filled) for the next key.
     */
    private View extraKeys() {
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setBackgroundColor(Theme.RAISED);
        rows.setPadding(dp(4), dp(4), dp(4), dp(8));
        LinearLayout top = keyRow(), bottom = keyRow();
        top.addView(textKey("esc", "Escape", () -> term.pressKey(KeyEvent.KEYCODE_ESCAPE), false));
        top.addView(textKey("tab", "Tab", () -> term.pressKey(KeyEvent.KEYCODE_TAB), false));
        shiftKey = textKey("shift", "Shift", () -> { term.armShift(); onModifiersUsed(); }, false);
        top.addView(shiftKey);
        ctrlKey = textKey("ctrl", "Control", () -> { term.armCtrl(); onModifiersUsed(); }, false);
        top.addView(ctrlKey);
        altKey = textKey("alt", "Alt", () -> { term.armAlt(); onModifiersUsed(); }, false);
        top.addView(altKey);
        top.addView(textKey("/", "Slash", () -> term.typeText("/"), false));
        top.addView(textKey("|", "Pipe", () -> term.typeText("|"), false));
        top.addView(textKey("-", "Dash", () -> term.typeText("-"), false));
        bottom.addView(drawnKey(Icons.Kind.LEFT, "Left", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_LEFT)));
        bottom.addView(drawnKey(Icons.Kind.DOWN, "Down", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_DOWN)));
        bottom.addView(drawnKey(Icons.Kind.UP, "Up", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_UP)));
        bottom.addView(drawnKey(Icons.Kind.RIGHT, "Right", () -> term.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT)));
        bottom.addView(textKey("home", "Home", () -> term.pressKey(KeyEvent.KEYCODE_MOVE_HOME), false));
        bottom.addView(textKey("end", "End", () -> term.pressKey(KeyEvent.KEYCODE_MOVE_END), false));
        bottom.addView(textKey("del", "Delete", () -> term.pressKey(KeyEvent.KEYCODE_FORWARD_DEL), true));
        bottom.addView(textKey("~", "Tilde", () -> term.typeText("~"), false));
        rows.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(KEY_ROW_DP)));
        rows.addView(bottom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(KEY_ROW_DP)));
        return rows;
    }

    /** A keycap: filled (the accent when armed), its edge inset so neighbours keep a gap. */
    private Drawable keycap(boolean on) {
        GradientDrawable fill = new GradientDrawable();
        fill.setCornerRadius(dp(6));
        fill.setColor(on ? Theme.ACCENT_FILL : Theme.KEY);
        android.graphics.drawable.InsetDrawable inset = new android.graphics.drawable.InsetDrawable(fill, dp(2), dp(2), dp(2), dp(2));
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), inset, null);
    }

    /** Each row 48dp: a 44dp keycap and its gap. */
    private static final int KEY_ROW_DP = 48;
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
     * Armed modifiers: filled in the accent, not just recoloured (colour alone is not a signal
     * everyone sees), and announced as on.
     */
    @Override
    public void onModifiersUsed() {
        if (ctrlKey == null) return;
        showArmed(shiftKey, term.shiftArmed(), "Shift");
        showArmed(ctrlKey, term.ctrlArmed(), "Control");
        showArmed(altKey, term.altArmed(), "Alt");
    }

    private void showArmed(TextView key, boolean on, String name) {
        key.setSelected(on);
        key.setTextColor(on ? Theme.ON_ACCENT : Theme.INK);
        key.setContentDescription(on ? name + ", on" : name);
        key.setBackground(keycap(on));
    }

    private TextView textKey(String label, String description, Runnable action, boolean repeats) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(Theme.INK);
        key.setTypeface(Theme.MONO); // keys as a terminal names them, in its own face
        key.setTextSize(label.length() > 1 ? 12 : 15); // a lone "-" or "/" at text size is a speck
        key.setGravity(Gravity.CENTER);
        key.setSingleLine(true);
        key.setBackground(keycap(false));
        wire(key, action, repeats);
        if (description != null) key.setContentDescription(description);
        key.setLayoutParams(keyCell());
        return key;
    }

    /** Arrow keys: drawn, and they repeat while held. */
    private View drawnKey(Icons.Kind kind, String description, Runnable action) {
        ImageButton b = iconButton(kind, description, null);
        b.setPadding(dp(14), dp(14), dp(14), dp(14));
        b.setBackground(keycap(false));
        wire(b, action, true);
        b.setLayoutParams(keyCell());
        return b;
    }

    private ImageButton iconButton(Icons.Kind kind, String description, View.OnClickListener l) {
        ImageButton b = new ImageButton(this);
        b.setImageDrawable(new Icons(kind, Theme.OUTPUT, dp(2)));
        b.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        int pad = dp(12);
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
        String dir = tilde(cwd, distro);
        // Which distribution, then where in it: with several installed, never in doubt.
        title.setText(HomeView.shortName(distro));
        status.setText(dir.isEmpty() ? "~" : dir);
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
        runOnUiThread(() -> system(session, text));
    }

    /** A message in one session's terminal: work that belongs to it (an install) reports there. */
    private void system(TerminalSession s, String text) {
        // The lamp's amber marks Lampara's own lines (Theme.CODE_SYSTEM).
        int c = Theme.CODE_SYSTEM;
        String lamp = "\033[38;2;" + android.graphics.Color.red(c) + ";" + android.graphics.Color.green(c) + ";" + android.graphics.Color.blue(c) + "m■\033[0m";
        runOnUiThread(() -> s.print(lamp + " \033[1mLampara\033[0m  " + text + "\n"));
    }

    /** Plain text from the app (install progress) in the terminal. */
    void append(String text) {
        runOnUiThread(() -> session.print(text));
    }

    private void append(TerminalSession s, String text) {
        runOnUiThread(() -> s.print(text));
    }

    /** Types a command line into the shell, as if typed. */
    private boolean runCommand(String line) {
        if (session == null || !session.running()) {
            toast("The shell is not running: open the menu and choose Restart shell");
            return false;
        }
        if (commandRunning) {
            // Typed now, it would go to the running program (an editor, a prompt), not the shell.
            toast("A command is running here. Wait for it, or open a new session.");
            return false;
        }
        term.follow();
        session.write(line + "\r");
        return true;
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
        startShellIn(session, distro);
    }

    /** A system's user (/etc/lampara/user, made by user-setup.sh) and what /etc/passwd says of them. */
    static final class User {
        static final User ROOT = new User("root", 0, 0, "/root", "/bin/bash", "0");
        final String name, home, shell;
        final int uid, gid;
        /** The user's groups for the runtime's --ids: the primary one, then those /etc/group lists them in. */
        final String groups;

        User(String name, int uid, int gid, String home, String shell, String groups) {
            this.name = name;
            this.uid = uid;
            this.gid = gid;
            this.home = home;
            this.shell = shell;
            this.groups = groups;
        }
    }

    /** "1000,27,999": the primary group, then every group /etc/group lists `name` in (sudo, docker, ...). */
    static String groupsOf(File root, String name, int gid) {
        StringBuilder out = new StringBuilder().append(gid);
        try {
            for (String line : Files.readAllLines(new File(root, "etc/group").toPath(), StandardCharsets.UTF_8)) {
                String[] f = line.split(":", -1);
                if (f.length < 4 || f[2].isEmpty() || f[2].equals(String.valueOf(gid))) continue;
                for (String member : f[3].split(",")) {
                    if (member.trim().equals(name)) {
                        out.append(',').append(f[2]);
                        break;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // the primary group alone
        }
        return out.toString();
    }

    /** The user a system's terminals start as; null before its first-user setup has run. */
    static User userOf(File root) {
        try {
            File conf = new File(root, "etc/lampara/user");
            if (!conf.isFile()) return null;
            String name = new String(Files.readAllBytes(conf.toPath()), StandardCharsets.UTF_8).trim();
            if (name.isEmpty() || name.equals("root")) return User.ROOT;
            for (String line : Files.readAllLines(new File(root, "etc/passwd").toPath(), StandardCharsets.UTF_8)) {
                String[] f = line.split(":", -1);
                if (f.length >= 7 && f[0].equals(name)) {
                    int gid = Integer.parseInt(f[3]);
                    return new User(name, Integer.parseInt(f[2]), gid, f[5].isEmpty() ? "/" : f[5], f[6].isEmpty() ? "/bin/sh" : f[6], groupsOf(root, name, gid));
                }
            }
            return null; // the user was removed: asked again
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Whether `d`'s terminals run as root (no user made, or root kept). */
    private boolean runsAsRoot(Distro d) {
        User u = userOf(rootfs(d));
        return u == null || u.uid == 0;
    }

    /** A command for the menu that needs root: through sudo when the terminal is a user's. */
    private String asAdmin(String line) {
        if (runsAsRoot(distro)) return line;
        return "sudo sh -c '" + line.replace("'", "'\\''") + "'";
    }

    private static Tab tabOf(TerminalSession s) {
        for (Tab t : tabs) if (t.session == s) return t;
        return null;
    }

    /** Each system's home, for showing paths with ~. */
    private static final java.util.Map<String, String> homes = new java.util.concurrent.ConcurrentHashMap<>();

    /** A path as the shell shows it: ~ for the home of the shown system's user. */
    private String tilde(String path, Distro d) {
        String home = homes.getOrDefault(d.id, "/root");
        if (path.isEmpty() || path.equals(home)) return "~";
        return path.startsWith(home + "/") ? "~" + path.substring(home.length()) : path;
    }

    /** The first-user setup ended: the terminal starts again, as the user it made (or as root). */
    private void afterUserSetup(Tab tab, int code) {
        if (!tabs.contains(tab)) return;
        tab.skipSetup = true; // once: a setup that could not finish asks again next time, not now
        // The setup's screen stays in view above the new shell (its last hints included).
        String before = tab.session == null ? "" : tab.session.emulator.screenText().replaceAll("\\s+$", "");
        TerminalSession s = sessionFor(tab);
        if (!before.isEmpty()) s.print(before + "\n");
        tab.cwd = "";
        tab.running = false;
        if (tab == current) {
            session = s;
            cwd = "";
            commandRunning = false;
            term.attach(s, this);
        }
        User u = userOf(rootfs(tab.distro));
        if (Flavor.SULO && code == 0 && u != null) {
            // Set up: back to the games (the shell stays, on the Developer screen).
            startShellIn(s, tab.distro);
            startActivity(new Intent(this, GamesActivity.class));
            return;
        }
        if (code == 0 && u != null && u.uid != 0) {
            system(s, "Signed in as " + u.name + ". Administrator commands: sudo, with " + u.name + "'s password.");
        } else if (code == 0) {
            system(s, "Using root. sudo works as well.");
        }
        startShellIn(s, tab.distro);
        if (tab == current) showStatus();
        showTabCount();
        refreshHome();
    }

    /** Starts `d`'s shell in `s`, which need not be the session shown. */
    private void startShellIn(TerminalSession s, Distro d) {
        if (s.running()) return; // never a second shell on one terminal
        try {
            File root = rootfs(d);
            installTools(root);
            layout(root);
            ensureHostname(root);
            String loader = loader().getAbsolutePath();
            boolean bash = new File(root, "usr/bin/bash").exists() || new File(root, "bin/bash").exists();
            if (!bash && !new File(root, "bin/sh").exists() && !new File(root, "usr/bin/sh").exists()) {
                system(s, d.name + " is not completely installed. Open the menu, choose Distributions, and install it again.");
                return;
            }
            Tab tab = tabOf(s);
            User user = userOf(root);
            String[] argv;
            String[] env;
            String cwd;
            boolean ownersMissing = user != null && user.uid != 0 && !new File(root, ".lampara/owners").exists();
            if (ownersMissing && tab != null && !tab.skipSetup) {
                // Once, before a user's terminal on a system from before recorded owners (the
                // runtime, ADR-0013): their home is recorded as theirs and recording starts.
                // Without it, the first chown (any package install) turned on recording and
                // every file in the home showed as root's (git: "dubious ownership").
                tab.settingUp = true;
                // With it, what newer setups give the user (user-setup.sh): a `sudo` group
                // everywhere, the user in it, and its rule.
                String n = user.name;
                argv = new String[] {loader, "--root", root.getAbsolutePath(), "/bin/sh", "-c",
                        "echo 'Recording file owners (once)...'; chown -R " + user.uid + ":" + user.gid + " '"
                                + user.home.replace("'", "'\\''") + "' 2>/dev/null; : > /.lampara/owners;"
                                + " grep -q '^sudo:' /etc/group || groupadd -r sudo 2>/dev/null || addgroup -S sudo 2>/dev/null;"
                                + " usermod -aG sudo " + n + " 2>/dev/null || addgroup " + n + " sudo 2>/dev/null;"
                                + " if [ -f /etc/sudoers.d/lampara-user ] && ! grep -Eq '^%sudo[[:space:]]' /etc/sudoers /etc/sudoers.d/lampara-user 2>/dev/null;"
                                + " then chmod 0640 /etc/sudoers.d/lampara-user; printf '%%sudo ALL=(ALL:ALL) ALL\\n' >> /etc/sudoers.d/lampara-user;"
                                + " chmod 0440 /etc/sudoers.d/lampara-user; fi; true"};
                env = linuxEnv(root);
                cwd = new File(root, "root").getAbsolutePath();
            } else if (user == null && bash && tab != null && !tab.skipSetup) {
                // The first time: create the system's user (and install sudo) in this terminal,
                // as a desktop installer does; the shell then starts again as that user.
                tab.settingUp = true;
                if (Flavor.SULO) {
                    // Sulo: set up for games, no questions (sulo-setup.sh); again until it ends well.
                    suloBundle(root);
                    argv = new String[] {loader, "--root", root.getAbsolutePath(), "/bin/sh", "/.lampara/sulo-setup.sh"};
                } else {
                    argv = new String[] {loader, "--root", root.getAbsolutePath(), "/bin/sh", "/.lampara/user-setup.sh", d.name};
                }
                env = linuxEnv(root);
                cwd = new File(root, "root").getAbsolutePath();
            } else {
                if (user == null) user = User.ROOT;
                java.util.List<String> a = new java.util.ArrayList<>(java.util.Arrays.asList(loader, "--root", root.getAbsolutePath()));
                if (user.uid != 0) {
                    // The user's identity, from the shell's start (the runtime's ids, ADR-0013).
                    String u = String.valueOf(user.uid), g = String.valueOf(user.gid);
                    // With the user's groups (sudo, docker): `id` and tools that check them see them.
                    a.addAll(java.util.Arrays.asList("--ids", u + ":" + u + ":" + u + ":" + g + ":" + g + ":" + g + ":" + user.groups));
                }
                a.addAll(bash ? java.util.Arrays.asList("/bin/bash", "--rcfile", "/.lampara/bashrc", "-i") : java.util.Arrays.asList("/bin/sh", "-l"));
                argv = a.toArray(new String[0]);
                env = linuxEnv(root, user);
                File home = new File(root, user.home.replaceFirst("^/+", ""));
                cwd = (home.isDirectory() ? home : new File(root, "root")).getAbsolutePath();
            }
            if (tab != null) tab.skipSetup = false;
            homes.put(d.id, (user == null ? User.ROOT : user).home);
            s.start(loader, argv, env, cwd);
            keepRunning(true);
            serveWindows(root);
            bootServices(root, loader, linuxEnv(root)); // services run as root, with root's environment
            if (s == session) showStatus();
        } catch (Throwable e) { // UnsatisfiedLinkError too: the terminal library is missing
            system(s, "Cannot start the terminal: " + e);
        }
    }

    /** Where starting the enabled services reports: /var/log/lampara/boot.log in the system. */
    private static File bootLog(File root) {
        File dir = new File(root, "var/log/lampara");
        if (!dir.isDirectory() && !dir.mkdirs()) return new File(root, "tmp/lampara-boot.log");
        return new File(dir, "boot.log");
    }

    /** Systems whose enabled services were started in this process. */
    private static final java.util.Set<String> booted = new java.util.HashSet<>();

    /**
     * Services the user enabled (`systemctl enable`) start when their system first opens in
     * this process, as at a boot; once, in the background.
     */
    private void bootServices(File root, String loader, String[] env) {
        // Enabled services, and Docker's engine once its client is installed (lampara-svc).
        if (!new File(root, "etc/lampara/enabled").isFile() && !new File(root, "usr/bin/docker").exists()) return;
        synchronized (booted) {
            if (!booted.add(root.getAbsolutePath())) return;
            if (hasDocker(root)) dockerStarted.add(root.getAbsolutePath()); // the boot starts it
        }
        new Thread(() -> {
            try {
                ProcessBuilder pb = new ProcessBuilder(loader, "--root", root.getAbsolutePath(),
                        "/.lampara/lampara-svc", "--lampara-boot")
                        .directory(root)
                        .redirectErrorStream(true)
                        .redirectOutput(bootLog(root));
                java.util.Map<String, String> e = pb.environment();
                e.clear();
                for (String kv : env) {
                    int eq = kv.indexOf('=');
                    e.put(kv.substring(0, eq), kv.substring(eq + 1));
                }
                pb.start().waitFor();
            } catch (Exception ignored) {
                // a service that does not start says so in its journal
            }
        }, "boot-services").start();
    }

    private static boolean hasDocker(File root) {
        return new File(root, "usr/bin/docker").exists() || new File(root, "bin/docker").exists();
    }

    /** Systems whose Docker engine was started in this process (at boot, or once installed). */
    private static final java.util.Set<String> dockerStarted = new java.util.HashSet<>();

    /**
     * Docker installed during a session (sudo apt install docker.io): its engine starts once
     * the command that installed it ends, as Docker's packages start theirs on other systems.
     * Without this, `docker` said "failed to connect to the docker API at
     * unix:///var/run/docker.sock" until the app was reopened: the engine only started with a
     * system's first terminal. `systemctl disable docker` keeps it off (lampara-svc's is-enabled).
     */
    private void startDockerIfNew(Distro d) {
        File root = rootfs(d);
        if (!hasDocker(root)) return;
        synchronized (booted) {
            if (!dockerStarted.add(root.getAbsolutePath())) return;
        }
        String[] env = linuxEnv(root);
        String loader = loader().getAbsolutePath();
        new Thread(() -> {
            try {
                ProcessBuilder pb = new ProcessBuilder(loader, "--root", root.getAbsolutePath(), "/bin/sh", "-c",
                        "/.lampara/lampara-svc is-enabled docker >/dev/null 2>&1 && exec /.lampara/lampara-svc start docker")
                        .directory(root)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(bootLog(root)));
                java.util.Map<String, String> e = pb.environment();
                e.clear();
                for (String kv : env) {
                    int eq = kv.indexOf('=');
                    e.put(kv.substring(0, eq), kv.substring(eq + 1));
                }
                pb.start().waitFor();
            } catch (Exception ignored) {
                // the engine's own log says why it did not start
            }
        }, "docker-start").start();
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
        return linuxEnv(root, User.ROOT);
    }

    /** The environment for `user`'s programs: their home, names and ~/.local/bin. */
    static String[] linuxEnv(File root, User user) {
        String[] env = rootEnv(root);
        if (user.uid == 0) return env;
        for (int i = 0; i < env.length; i++) {
            if (env[i].startsWith("PATH=")) env[i] = env[i].replace("/root/.local/bin", user.home + "/.local/bin");
            else if (env[i].startsWith("HOME=")) env[i] = "HOME=" + user.home;
            else if (env[i].startsWith("USER=")) env[i] = "USER=" + user.name;
            else if (env[i].startsWith("LOGNAME=")) env[i] = "LOGNAME=" + user.name;
            else if (env[i].startsWith("SHELL=")) env[i] = "SHELL=" + user.shell;
        }
        return env;
    }

    static String[] rootEnv(File root) {
        return new String[] {
                // Nothing of Android's environment leaks into Linux. ~/.local/bin first, as
                // Ubuntu's ~/.profile does: user installers (pipx, uv, Claude Code) put
                // programs there, and they should work without editing PATH.
                // /.lampara/bin last: lampara-open and a fallback xdg-open, after the distro's own.
                // /.lampara/override first: systemctl, journalctl and service (lampara-svc).
                "PATH=/.lampara/override:/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/.lampara/bin",
                "BROWSER=/.lampara/bin/lampara-open", "LAMPARA_TOKEN=" + openToken,
                "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/bash",
                "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=C.UTF-8",
                "TMPDIR=/tmp", "TZ=" + timeZone(root),
                // Root here is the app's user to the kernel: no raw sockets. nmap then picks
                // the scans that work (TCP connect) instead of quitting on a SYN scan.
                "NMAP_UNPRIVILEGED=1",
                // Image decoding without bubblewrap (glycin, GTK's image loader on newer
                // systems such as Kali): Android gives apps no namespaces, and bwrap's own
                // mounts would bypass the runtime's paths anyway. Every icon failed to load and
                // XFCE's panel and desktop died on it (a black desktop).
                "GLYCIN_DISABLE_SANDBOX=i-know-the-risks", // the value glycin requires
                // No systemd runs here, as in a chroot: its tools (systemctl, udevadm, tmpfiles,
                // run by package hooks) then skip what needs a running systemd. Their own check
                // reads /proc/1/root, which Android keeps from apps ("Failed to check for
                // chroot() environment: Permission denied" in every Arch hook).
                "SYSTEMD_IN_CHROOT=1",
                // `docker build` and compose's builds through the engine's own builder
                // (lampara-docker, ADR-0023): BuildKit needs mounts and namespaces, which
                // Android refuses; buildx would start a BuildKit container that cannot run.
                "DOCKER_BUILDKIT=0",
                // /sys/fs/cgroup: the cgroup view Lampara's Docker engine keeps (its memory
                // controller; empty until the engine runs). Android gives apps no cgroups.
                "LAMPARA_CGROUP=/run/lampara-cgroup",
                // Programs' windows on the phone's screen with no setup (ADR-0026): Lampara's
                // display server, which runs while a terminal does. Chromium 140+ (Playwright,
                // Selenium, Puppeteer), Firefox and GTK take Wayland in a Wayland session;
                // Electron before 38 with its hint. Headless programs never connect.
                "WAYLAND_DISPLAY=" + Display.RUN_DIR + "/wayland-0", "XDG_SESSION_TYPE=wayland",
                "ELECTRON_OZONE_PLATFORM_HINT=auto",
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
            if (!setting(KEY_ASKED_BATTERY, false)) askBattery();
        } catch (RuntimeException e) { // e.g. not allowed while in the background
            system("Could not keep running in the background: " + e.getMessage());
        }
    }

    /** Ends the background service once neither a shell nor the desktop runs. */
    private void stopIfIdle() {
        if (tabs.stream().noneMatch(t -> t.session.running()) && !(displayLoaded && Display.sessionAlive())) keepRunning(false);
    }

    private void shellExited(int code) {
        stopIfIdle();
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

    /** Installs in progress, by distribution id, with the session each reports in. */
    private static final java.util.Map<String, Tab> installs = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Installs `d` in a session of its own, so a shell already running carries on; only an
     * ended one (or none, on first launch) is reused. Asked again while it installs, shows that
     * session instead of starting a second install into the same folder.
     */
    void startInstall(Distro d) {
        hideHome();
        Tab busy = installs.get(d.id);
        if (busy != null && tabs.contains(busy)) {
            showTab(busy);
            return;
        }
        if (installed(d)) {
            openIn(d);
            return;
        }
        if (!reusable()) {
            saveCurrent();
            Tab tab = new Tab();
            tabs.add(tab);
            current = tab;
            session = sessionFor(tab);
        } else {
            TerminalSession old = session;
            session = newSession();
            if (old != null) old.close(); // ended already; after the swap its exit is not reported
        }
        Tab tab = current;
        tab.distro = d;
        distro = d;
        cwd = "";
        commandRunning = false;
        strip.state = CodeStrip.State.SYSTEM;
        status.removeCallbacks(pulse);
        term.attach(session, this);
        showTabCount();
        showStatus();
        installs.put(d.id, tab);
        TerminalSession out = session;
        new Thread(() -> install(d, tab, out), "install").start();
    }

    /** An install ended: its session gets the new system's shell, wherever the user is now. */
    private void installEnded(Distro d, Tab tab, TerminalSession out, boolean ok) {
        runOnUiThread(() -> {
            installs.remove(d.id);
            UbuntuActivity a = owner != null ? owner : this;
            if (ok) {
                a.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(DISTRO_KEY, d.id).apply();
                if (tabs.contains(tab) && tab.session == out) {
                    tab.distro = d;
                    if (tab == current) a.distro = d;
                    a.startShellIn(out, d);
                }
            } else if (tab == current) {
                a.setStatus("Install failed");
            }
            a.refreshHome();
        });
    }

    /**
     * Downloads, verifies, unpacks and sets up `d`, then switches to it. The image is checked
     * before anything is unpacked: against the SHA-256 its project lists over HTTPS, or its
     * OpenPGP signature by a project key built into the app. Manjaro ARM publishes neither: its
     * image is trusted as its GitHub release serves it over HTTPS, and the log says so.
     */
    private void install(Distro d, Tab tab, TerminalSession out) {
        String arch = Distro.deviceArch(Build.SUPPORTED_ABIS[0]);
        File root = rootfs(d);
        // Built beside the installed one and swapped in only when complete: a failed install
        // never leaves a broken system behind, nor takes away the one in use.
        File stage = new File(root.getParentFile(), root.getName() + ".installing");
        File archive = new File(getCacheDir(), d.id + "-rootfs.tar");
        try {
            system(out, "Installing " + d.name + " (" + arch + ")");
            setStatus("Finding the latest image…");
            Distro.Image image = d.resolver.resolve(arch, fetcher);
            append(out, "Image: " + image.name + "\n");
            java.security.Signature signed = null;
            if (image.signature != null) {
                signed = image.signature.start(d.signer);
                append(out, "Signed by: " + d.signer.fingerprint + "\n");
            } else if (image.sha256 != null) {
                append(out, "SHA-256 (published): " + image.sha256 + "\n");
            } else {
                append(out, "No checksum published: trusted as served over HTTPS by " + new URL(image.url).getHost() + "\n");
            }
            String got = download(image.url, archive, signed);
            if (signed != null ? !image.signature.finish(signed, d.signer) : image.sha256 != null && !got.equals(image.sha256)) {
                archive.delete();
                throw new IOException(signed != null ? "the signature does not match: not the genuine image" : "checksum mismatch: got " + got);
            }
            if (signed != null || image.sha256 != null) append(out, signed != null ? "Signature verified.\n" : "Checksum verified.\n");
            progress(-1f); // unpacking and setup: length unknown

            setStatus("Unpacking…");
            deleteTree(stage.toPath());
            if (!stage.mkdirs()) throw new IOException("cannot create " + stage);
            // tar runs inside the new rootfs under the runtime, so what Android refuses to apps
            // (hard links, ownership) gets the runtime's answers (ADR-0009). The archive comes
            // in on stdin, since the guest only sees paths inside the rootfs.
            File tools = new File(stage, ".lampara");
            if (!tools.mkdirs()) throw new IOException("cannot create " + tools);
            copyAsset("guest/" + Build.SUPPORTED_ABIS[0] + "/busybox", new File(tools, "busybox"));
            new File(tools, "busybox").setExecutable(true, false);
            long t0 = System.nanoTime();
            // gzip is inflated by the app (TarStream); xz by busybox, which the app cannot.
            String tarOut = untar(stage, new java.io.FileInputStream(archive), archive.length(),
                    image.name.endsWith(".xz") ? "J" : null, "Unpacking");
            if (!tarOut.isEmpty()) append(out, tarOut);
            append(out, "Unpacked in " + (System.nanoTime() - t0) / 1_000_000 + " ms.\n");
            archive.delete();
            if (d.wrapper != null) liftWrapper(stage, d.wrapper.replace("{arch}", arch));

            setup(d, stage);
            if (Flavor.SULO) suloBundle(stage);
            if (d.firstRun != null) {
                setStatus("Setting up " + d.name + "…");
                int rc = runInside(stage, d.firstRun, out);
                if (rc != 0) throw new IOException("setup exited with " + rc);
            }
            write(new File(stage, MARKER), image.name + "\n");
            // The swap: the old tree out of the way, the new one in its place, the old one gone.
            File old = new File(root.getParentFile(), root.getName() + ".old");
            deleteTree(old.toPath());
            if (root.exists()) Files.move(root.toPath(), old.toPath());
            Files.move(stage.toPath(), root.toPath());
            new Thread(() -> {
                try {
                    deleteTree(old.toPath());
                } catch (IOException ignored) {
                    // cleared before the next install
                }
            }, "remove-old").start();
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(DISTRO_KEY, d.id).apply();
            progress(Float.NaN);
            system(out, d.name + " is installed. Type a command below, or open the menu for shortcuts.");
            installEnded(d, tab, out, true);
        } catch (Throwable e) {
            archive.delete();
            try {
                deleteTree(stage.toPath()); // what is installed stays as it was
            } catch (IOException ignored) {
                // cleared by the next install
            }
            progress(Float.NaN);
            system(out, "Install failed. Go back to Home and tap " + d.name + " to try again.");
            append(out, e + "\n");
            installEnded(d, tab, out, false);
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

    /**
     * Unpacks a tar stream into `root` with busybox tar running under the runtime (so what
     * Android refuses to apps, hard links and ownership, gets the runtime's answers, ADR-0009).
     * The app feeds it from its own thread: gzip inflated here (TarStream: native zlib, on a
     * second core) unless busybox must decompress (`flag` "J", xz). The
     * status line shows the percentage of `total` read. Returns tar's messages, less those for
     * device nodes (an app cannot make them, and /dev is the phone's); throws if tar failed.
     */
    private String untar(File root, InputStream source, long total, String flag, String label)
            throws IOException, InterruptedException {
        Process tar = new ProcessBuilder(loader().getAbsolutePath(), "--root", root.getAbsolutePath(),
                "/.lampara/busybox", "tar", "-x" + (flag == null ? "" : flag) + "o", "-f", "-", "-C", "/")
                .directory(root)
                .redirectErrorStream(true)
                .start();
        IOException[] failed = {null};
        Thread feed = new Thread(() -> {
            try (InputStream counted = TarStream.counting(source, total, p -> {
                    progress(p / 100f);
                    setStatus(label + "\u2026 " + p + "%");
                });
                 OutputStream out = new java.io.BufferedOutputStream(tar.getOutputStream(), 1 << 16)) {
                InputStream in = flag != null ? counted : TarStream.gunzipIfNeeded(counted);
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } catch (IOException e) {
                failed[0] = e; // a broken archive, or tar stopped reading: tar's code says which
            }
        }, "untar-feed");
        if (total <= 0) setStatus(label + "\u2026");
        feed.start();
        String out = new String(readAll(tar.getInputStream()), StandardCharsets.UTF_8)
                .replaceAll("(?m)^tar: can't create node [^\n]*\n?", "");
        feed.join();
        int code = tar.waitFor();
        progress(-1f); // what follows (setup) has no length
        // busybox exits 1 when only device nodes failed (dropped above): no other message, no failure.
        if (code != 0 && !out.isEmpty()) throw new IOException("tar exited with " + code + ": " + out.trim());
        if (failed[0] != null) throw new IOException("the archive is damaged: " + failed[0].getMessage());
        return out;
    }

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
        ownerAccess(new File(root, "etc"));
        layout(root);
        configureNetwork(root);
        // A machine ID (D-Bus, systemd tools: "uninitialized /etc/ detected"), as first boot makes.
        // Container images ship it empty or as the word "uninitialized" (linuxcontainers.org):
        // anything but 32 hex digits is replaced.
        File id = new File(root, "etc/machine-id");
        String idText = "";
        try {
            if (Files.isRegularFile(id.toPath())) idText = new String(Files.readAllBytes(id.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException ignored) {
            // unreadable: replaced below
        }
        if (!idText.matches("[0-9a-f]{32}")) {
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
        File conf = new File(root, "etc/pacman.conf");
        if (conf.isFile()) {
            // pacman (Arch, BlackArch, Manjaro) downloads in a sandbox that needs Landlock, which
            // Android gives apps no access to: its documented switch for systems without it.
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
        ownerAccess(root);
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
    private int runInside(File root, String command, TerminalSession out) throws Exception {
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
                String text = new String(buf, 0, n, StandardCharsets.UTF_8);
                if (!text.startsWith("lampara: platform")) append(out, text);
            }
        }
        return p.waitFor();
    }

    // ------------------------------------------------------------------ settings

    static final String KEY_TEXT_SIZE = "text_size", KEY_HAPTICS = "haptics", KEY_EXTRA_KEYS = "extra_keys",
            KEY_SCREEN_ON = "screen_on", KEY_NOTIFY = "notify_finished", KEY_DARK = "dark_theme",
            KEY_SHOW_WINDOWS = "show_windows", KEY_ASKED_BATTERY = "asked_battery";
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
        new Sheet(this, "Settings")
                .section("Terminal")
                .slider("Text size", 8, 32, Math.round(term.textSizeSp()), sp -> {
                    term.setTextSize(sp); // the terminal behind the sheet shows it live
                    onTextSizeChosen(sp);
                })
                .toggle("Show extra keys", setting(KEY_EXTRA_KEYS, true), on -> set(KEY_EXTRA_KEYS, on))
                .toggle("Vibrate on key press", setting(KEY_HAPTICS, true), on -> set(KEY_HAPTICS, on))
                .section("Appearance")
                .toggle("Dark theme", !Theme.light, on -> {
                    put(KEY_DARK, on);
                    recreate(); // the sessions live on: the new screen adopts them
                })
                .section("While you work")
                .toggle("Keep the screen on", setting(KEY_SCREEN_ON, false), on -> set(KEY_SCREEN_ON, on))
                .toggle("Notify when a long command ends", setting(KEY_NOTIFY, true), on -> set(KEY_NOTIFY, on))
                .toggle("Show programs' windows when they open", setting(KEY_SHOW_WINDOWS, false), on -> set(KEY_SHOW_WINDOWS, on))
                .section("In the background and with the screen off")
                .row("Battery limits", batteryFree() ? "Off for this app" : "On: Android may stop Linux. Tap to turn off", this::askBattery)
                .row("Android 12+ program limit", "Android stops apps with more than 32 programs. Tap to copy the fix, run once from a computer", this::copyLimitFix)
                .show();
    }

    /** Whether Android's battery limits leave the app alone (Doze, app standby). */
    private boolean batteryFree() {
        return getSystemService(android.os.PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
    }

    @android.annotation.SuppressLint("BatteryLife") // a terminal runs the user's long jobs with the screen off
    private void askBattery() {
        put(KEY_ASKED_BATTERY, true);
        if (batteryFree()) return;
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) { // no such screen on this phone
            system("Allow Lampara to run in the background in the phone's battery settings.");
        }
    }

    /** The phantom process limit (ADR-0018) can only be lifted over adb. */
    private void copyLimitFix() {
        getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText("adb",
                "adb shell \"device_config set_sync_disabled_for_tests persistent; "
                        + "device_config put activity_manager max_phantom_processes 2147483647\""));
        android.widget.Toast.makeText(this, "Copied", android.widget.Toast.LENGTH_SHORT).show();
    }

    private void set(String key, boolean on) {
        put(key, on);
        applySettings();
    }

    // ------------------------------------------------------------------ desktop

    /**
     * The Linux desktop (Display, DisplayActivity): XFCE on rootful Xwayland, drawn by the
     * app's display server. Installed in the terminal the first time, where its progress shows;
     * then started in the background and shown full screen. It keeps running behind the
     * terminal until the app exits.
     */
    /** Whether the display server's library was loaded (Display used) in this process. */
    private static boolean displayLoaded;

    /** The system whose desktop runs (one at a time), for the question before replacing it. */
    private static Distro desktopOf;

    void openDesktop() {
        File root = rootfs();
        Distro d = distro;
        boolean ready = new File(root, "usr/bin/Xwayland").exists() && new File(root, "usr/bin/startxfce4").exists();
        if (!ready) {
            if (runCommand(asAdmin("sh /.lampara/desktop.sh install"))) {
                system("Installing the desktop (XFCE). When it finishes, choose Desktop in the menu again.");
            }
            return;
        }
        if (displayLoaded && Display.running() && !Display.serving(root) && (Display.sessionAlive() || Display.windowCount() > 0)) {
            // One desktop at a time: opening this one closes the other and its windows.
            String other = desktopOf != null ? desktopOf.name + "'s" : "The other";
            new Sheet(this, "Close " + (desktopOf != null ? desktopOf.name + "'s" : "the other") + " desktop?")
                    .text(other + " desktop is open. One desktop runs at a time: its open windows close, and unsaved work in them is lost.")
                    .danger("Close it and open " + d.name + "'s", null, () -> startDesktop(root, d))
                    .row("Keep it", null, null)
                    .show();
            return;
        }
        startDesktop(root, d);
    }

    /**
     * The display server's output for this phone: landscape, about 720 pixels tall (legible on
     * a phone, sharp on a tablet), the screen less the camera's cutout. The desktop and games
     * share it.
     */
    static int[] displaySize(android.app.Activity a) {
        return displaySize(a, false);
    }

    /**
     * {@code nativePixels}: the screen's own pixels (less the cutout), unscaled: games' size.
     * A game's window then has the size its frames are drawn at (sulo renders at the screen's
     * pixels); at the desktop's smaller size, games that draw into their window's size only
     * (Godot) filled a corner of the frame.
     */
    static int[] displaySize(android.app.Activity a, boolean nativePixels) {
        android.graphics.Rect r;
        int cutW = 0, cutH = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowMetrics m = a.getWindowManager().getMaximumWindowMetrics();
            r = m.getBounds();
            // The desktop screen stays out of the camera's cutout: its view is the display less
            // the cutout, and the desktop has the view's shape (from the whole display, the
            // first phone's desktop was stretched 5%).
            android.graphics.Insets c = m.getWindowInsets().getInsetsIgnoringVisibility(android.view.WindowInsets.Type.displayCutout());
            cutW = c.left + c.right;
            cutH = c.top + c.bottom;
        } else {
            r = new android.graphics.Rect(0, 0, a.getResources().getDisplayMetrics().widthPixels, a.getResources().getDisplayMetrics().heightPixels);
        }
        // In landscape the cutout is on a long side's end: whichever insets the portrait
        // metrics give, the larger is taken off the width.
        int cut = Math.max(cutW, cutH);
        int pw = Math.max(r.width(), r.height()) - cut, ph = Math.min(r.width(), r.height());
        float scale = nativePixels ? 1f : Math.max(1f, Math.round(ph / 720f * 4) / 4f);
        return new int[] {Math.round(pw / scale) & ~1, Math.round(ph / scale) & ~1};
    }

    private void startDesktop(File root, Distro d) {
        desktopOf = d;
        new Thread(() -> {
            try {
                installTools(root);
                displayLoaded = true;
                int[] size = displaySize(this);
                // A server a game started at the screen's own pixels: the desktop's own size
                // instead (no game keeps it then: the desktop takes the display).
                if (Display.serving(root) && !Display.sessionAlive() && (Display.width != size[0] || Display.height != size[1])) {
                    Games.stop();
                    Display.close();
                }
                if (!Display.serving(root)) {
                    Display.serve(root, size[0], size[1], readAsset("keymap.xkb"));
                }
                if (!Display.sessionAlive()) {
                    ProcessBuilder pb = new ProcessBuilder(loader().getAbsolutePath(), "--root", root.getAbsolutePath(),
                            "/bin/sh", "/.lampara/desktop.sh", "start", String.valueOf(Display.width), String.valueOf(Display.height))
                            .directory(new File(root, "root").isDirectory() ? new File(root, "root") : root)
                            .redirectErrorStream(true)
                            // With the session's own logs, where lampara-desktop-log finds it.
                            .redirectOutput(new File(root, Display.RUN_DIR.substring(1) + "/desktop.log"));
                    Display.setAppLog(new File(root, Display.RUN_DIR.substring(1) + "/desktop.log"));
                    java.util.Map<String, String> env = pb.environment();
                    env.clear();
                    for (String kv : linuxEnv(root)) {
                        int eq = kv.indexOf('=');
                        env.put(kv.substring(0, eq), kv.substring(eq + 1));
                    }
                    Process p = pb.start();
                    Display.setSession(p);
                    keepRunning(true);
                    system("Desktop starting. Its logs: lampara-desktop-log (follows them live; -n prints the last lines).");
                    watchDesktop(p);
                }
                runOnUiThread(() -> startActivity(new Intent(this, DisplayActivity.class)));
            } catch (Throwable e) {
                system("Cannot open the desktop: " + e.getMessage());
            }
        }, "desktop").start();
    }

    /**
     * When the desktop ends on its own (it failed to start, the session crashed, the user
     * logged out), its logs' last lines go to the terminal with the exit status, for debugging.
     * Closing it from its screen prints nothing.
     */
    private void watchDesktop(Process p) {
        new Thread(() -> {
            int code;
            try {
                code = p.waitFor();
            } catch (InterruptedException e) {
                return;
            }
            runOnUiThread(this::stopIfIdle);
            if (Display.closedByUser(p)) return;
            system("The desktop ended (status " + code + "). Its last log lines:");
            append(Display.logs());
        }, "desktop-watch").start();
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            return readAll(in);
        }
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
            linkStorageEverywhere();
            new Sheet(this, "Phone storage")
                    .text("Linux can use the phone's files, in ~/storage:")
                    .row("~/storage/shared", "The whole storage (also /sdcard)", null)
                    .row("~/storage/downloads", "Download", null)
                    .row("~/storage/dcim", "Camera photos", null)
                    .row("~/storage/documents", "Documents", null)
                    .show();
            return;
        }
        new Sheet(this, "Let Linux use your files?")
                .text("Programs in Linux can then read and change the files in your phone's storage (Download, DCIM, Documents and the rest), at ~/storage and /sdcard.\n\nAndroid asks with its own switch: turn on \"Allow access to manage all files\" for Lampara, then come back.")
                .row(Build.VERSION.SDK_INT >= 30 ? "Open the setting" : "Allow", null, () -> {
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
                .row("Not now", null, null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (storageAllowed()) linkStorageEverywhere();
        refreshHome(); // sessions may have ended, or a system been added, while away
        if (session != null && session.running()) serveWindows(rootfs()); // closing a desktop stops it
    }

    /** ~/storage in every installed system: allowing it is the app's switch, not one system's. */
    private void linkStorageEverywhere() {
        for (Distro d : Distro.ALL) {
            if (!installed(d)) continue;
            try {
                storageLinks(rootfs(d));
                User u = userOf(rootfs(d));
                if (u != null && u.uid != 0) storageLinks(rootfs(d), u.home);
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
        storageLinks(root, "/root");
    }

    /** ~/storage in the home at `home` (a path inside the system). */
    static void storageLinks(File root, String home) {
        File homeDir = new File(root, home.replaceFirst("^/+", ""));
        File dir = new File(homeDir, "storage");
        if (!homeDir.isDirectory()) return;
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
    /**
     * The distributions: installed ones first (the one in use marked), then those to install,
     * each with what it is and its size; restoring a backup at the end. On first launch it is
     * a required choice.
     */
    void showDistros(boolean firstRun) {
        String arch = Distro.deviceArch(Build.SUPPORTED_ABIS[0]);
        java.util.List<Distro> list = Distro.available(arch);
        refreshSizes(list);
        Sheet sheet = new Sheet(this, firstRun ? "Choose a Linux distribution" : "Distributions");
        if (firstRun) sheet.required();
        boolean anyInstalled = false;
        for (Distro d : list) {
            if (!installed(d)) continue;
            if (!anyInstalled) sheet.section("Installed");
            anyInstalled = true;
            boolean inUse = d == distro && session != null && session.running();
            android.text.SpannableStringBuilder detail = new android.text.SpannableStringBuilder();
            if (inUse) detail.append("In use", new android.text.style.ForegroundColorSpan(Theme.CODE_SYSTEM_LIGHT), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE).append("  \u00b7  ");
            detail.append(sizeText(d).isEmpty() ? d.about : sizeText(d) + "  \u00b7  " + d.about);
            sheet.row(d.name, detail, () -> chooseDistro(d));
        }
        boolean anyMore = false;
        for (Distro d : list) {
            if (installed(d)) continue;
            if (!anyMore) sheet.section(anyInstalled ? "Install" : "Available");
            anyMore = true;
            sheet.row(d.name, installs.containsKey(d.id) ? "Installing\u2026 tap to see its progress" : d.about + "  \u00b7  " + d.size + " download", () -> chooseDistro(d));
        }
        if (!firstRun) sheet.section("Backup").row("Restore from a backup", "A .tar.gz made by Back up", this::pickBackup);
        sheet.show();
    }

    /** An installed distribution's actions: switch, back up, remove (behind a confirmation). */
    private void chooseDistro(Distro d) {
        if (!installed(d)) {
            startInstall(d); // in its own session: a running shell is never closed for it
            return;
        }
        Sheet sheet = new Sheet(this, d.name + (sizeText(d).isEmpty() ? "" : "  \u00b7  " + sizeText(d)));
        // From Home its card opens it; from a terminal, it opens beside this one, which keeps running.
        if (!homeShown() && d != distro) {
            sheet.row("Open " + d.name, runningIn(d) > 0 ? "Its open session" : "In a new session; this one keeps running", () -> openIn(d));
        }
        sheet.row("Back up to Downloads", "Download/Lampara, as .tar.gz", () -> new Thread(() -> backup(d), "backup").start());
        int open = runningIn(d);
        if (open == 0) {
            sheet.danger("Remove " + d.name, "Deletes it and every file in it", () -> confirmRemove(d));
        } else {
            // Deleting a system under its running shells would break them mid-command.
            sheet.text("To remove " + d.name + ", first end its " + (open == 1 ? "session" : open + " sessions") + ": type exit in each.");
        }
        sheet.show();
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
            toast("Backing up " + d.name + "\u2026"); // seen on Home too, where the terminal is hidden
            progress(-1f);
            write(new File(root, BACKUP_MARK), d.id + "\n");
            installTools(root);
            java.util.List<String> argv = new java.util.ArrayList<>(java.util.Arrays.asList(
                    loader().getAbsolutePath(), "--root", root.getAbsolutePath(), "/.lampara/busybox", "tar", "-cf", "-"));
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
            // gzip by the app (native zlib, its fastest level, on its own core): busybox tar -z
            // would exec a separate gzip program, which not every distribution has.
            OutputStream dest = getContentResolver().openOutputStream(uri);
            if (dest == null) throw new IOException("cannot write to Downloads");
            long[] written = {0};
            OutputStream file = new java.io.FilterOutputStream(dest) {
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    written[0] += len;
                }
                @Override public void write(int b) throws IOException {
                    out.write(b);
                    written[0]++;
                }
            };
            try (InputStream in = tar.getInputStream();
                 OutputStream out = new java.util.zip.GZIPOutputStream(file, 1 << 16) {
                     { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
                 }) {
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
            system(d.name + " backed up: Download/Lampara/" + name + " (" + bytes(written[0]) + ")");
            toast(d.name + " backed up to Download/Lampara");
        } catch (Exception e) {
            if (uri != null) getContentResolver().delete(uri, null, null);
            system("Backup failed: " + e.getMessage());
            toast("Backup failed: " + e.getMessage());
        } finally {
            new File(root, BACKUP_MARK).delete();
            progress(Float.NaN);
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
            hideHome(); // the restore's progress shows in the terminal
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
            progress(-1f);
            deleteTree(tmp.toPath());
            File tools = new File(tmp, ".lampara");
            if (!tools.mkdirs()) throw new IOException("cannot create " + tools);
            copyAsset("guest/" + Build.SUPPORTED_ABIS[0] + "/busybox", new File(tools, "busybox"));
            new File(tools, "busybox").setExecutable(true, false);
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) throw new IOException("cannot open the backup");
            long size = -1;
            try (android.content.res.AssetFileDescriptor fd = getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (fd != null) size = fd.getLength();
            } catch (IOException | RuntimeException ignored) {
                // size unknown: no percentage
            }
            try {
                untar(tmp, in, size, null, "Restoring");
            } catch (IOException e) {
                throw new IOException("not a Lampara backup, or damaged (" + e.getMessage() + ")");
            }
            File mark = new File(tmp, BACKUP_MARK);
            Distro d = mark.isFile() ? Distro.byId(new String(Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8).trim()) : null;
            if (d == null || !new File(tmp, MARKER).isFile()) throw new IOException("not a Lampara backup");
            mark.delete();
            chmod(tmp, 0755); // the archive holds the tree's contents, not its top folder's mode
            progress(Float.NaN);
            runOnUiThread(() -> {
                if (installs.containsKey(d.id)) {
                    discardRestore(tmp);
                    system("Restore stopped: " + d.name + " is being installed. Try again when it finishes.");
                    return;
                }
                if (!installed(d)) {
                    finishRestore(d, tmp);
                    return;
                }
                Runnable discard = () -> new Thread(() -> {
                    try {
                        deleteTree(tmp.toPath());
                    } catch (IOException ignored) {
                        // left for the next restore to clear
                    }
                }).start();
                boolean[] chose = {false};
                int open = runningIn(d);
                new Sheet(this, "Replace " + d.name + "?")
                        .text("The installed " + d.name + " and everything in it is replaced by the backup."
                                + (open == 0 ? "" : open == 1 ? " Its open session is closed." : " Its " + open + " open sessions are closed."))
                        .danger("Replace with the backup", null, () -> {
                            chose[0] = true;
                            finishRestore(d, tmp);
                        })
                        .row("Keep the installed one", null, null)
                        .onDismiss(() -> {
                            if (!chose[0]) discard.run();
                        })
                        .show();
            });
        } catch (Exception e) {
            progress(Float.NaN);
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

    private void discardRestore(File tmp) {
        new Thread(() -> {
            try {
                deleteTree(tmp.toPath());
            } catch (IOException ignored) {
                // left for the next restore to clear
            }
        }).start();
    }

    /**
     * Puts a restored tree in place (one rename) and opens it. Shells running in the system it
     * replaces are ended first (the user agreed to that); other systems' shells carry on.
     */
    private void finishRestore(Distro d, File tmp) {
        try {
            File target = rootfs(d);
            if (displayLoaded && Display.serving(target)) Display.close();
            for (Tab t : new java.util.ArrayList<>(tabs)) {
                if (t != current && t.distro == d && t.session.running()) t.session.close();
            }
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
            progress(Float.NaN);
            system(d.name + " restored from the backup.");
            if (d == distro) startShell();
            else openIn(d); // beside the shown session, which keeps running
            refreshHome();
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
        new Sheet(this, "Remove " + d.name + "?")
                .text("Everything inside it is deleted: installed programs, and the files in its home folders. This cannot be undone.")
                .danger("Remove " + d.name, null, () -> {
                    if (runningIn(d) > 0) { // a session opened since the question
                        toast("End " + d.name + "'s sessions first");
                        return;
                    }
                    if (displayLoaded && Display.serving(rootfs(d))) Display.close(); // its desktop goes with it
                    new Thread(() -> {
                        try {
                            // Deleting a removed distribution's marker first: a half-deleted one is
                            // never offered as installed.
                            Files.deleteIfExists(new File(rootfs(d), MARKER).toPath());
                            deleteTree(rootfs(d).toPath());
                            sizes.remove(d.id);
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove("size_" + d.id).apply();
                            toast(d.name + " was removed");
                        } catch (IOException e) {
                            toast("Could not remove " + d.name + ": " + e.getMessage());
                        }
                        refreshHome();
                    }, "remove").start();
                })
                .row("Keep it", null, null)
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
                    progress(total > 0 ? (float) done / total : -1f);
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
        ownerAccess(new File(root, "etc"));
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
            ownerAccess(hosts);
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
    /**
     * Sulo's bundle (sulo/scripts/bundle.sh, in the APK) where sulo-setup.sh takes it from:
     * /.lampara/sulo-bundle.tar, unless it is there already (a setup that did not finish).
     */
    void suloBundle(File root) throws IOException {
        File f = new File(root, ".lampara/sulo-bundle.tar");
        if (f.isFile()) return;
        File part = new File(f.getPath() + ".part"); // whole or not at all
        copyAsset("sulo-bundle.tar", part);
        if (!part.renameTo(f)) throw new IOException("cannot place " + f);
    }

    private void installTools(File root) throws IOException {
        File tools = new File(root, ".lampara");
        ownerAccess(root);
        if (!tools.isDirectory() && !tools.mkdirs()) throw new IOException("cannot create " + tools);
        String abi = Build.SUPPORTED_ABIS[0];
        for (String prog : new String[] {"busybox", "lampara-tests", "lampara-svc", "lampara-docker"}) {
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
        copyAsset("desktop.sh", new File(tools, "desktop.sh"));
        copyAsset("bashrc", new File(tools, "bashrc"));
        copyAsset("user-setup.sh", new File(tools, "user-setup.sh")); // the first user, made in the terminal
        if (Flavor.SULO) copyAsset("sulo-setup.sh", new File(tools, "sulo-setup.sh")); // Sulo's, in its place
        File bin = new File(tools, "bin");
        if (!bin.isDirectory() && !bin.mkdirs()) throw new IOException("cannot create " + bin);
        for (String name : new String[] {"lampara-open", "xdg-open"}) {
            File f = new File(bin, name);
            copyAsset("lampara-open", f);
            f.setExecutable(true, false);
        }
        // The control channel from scripts: lampara-ctl windows, lampara-ctl window ID minimize
        // (Control.java).
        File ctl = new File(bin, "lampara-ctl");
        copyAsset("guest/" + abi + "/lampara-ctl", ctl);
        ctl.setExecutable(true, false);
        // The browser helper and the page it opens (lampara-browser check).
        File browser = new File(bin, "lampara-browser");
        copyAsset("lampara-browser", browser);
        browser.setExecutable(true, false);
        copyAsset("browser-check.html", new File(tools, "browser-check.html"));
        File log = new File(bin, "lampara-desktop-log");
        copyAsset("lampara-desktop-log", log);
        log.setExecutable(true, false);
        // sudo, as on a desktop Linux (assets/sudo): the terminal runs as root already, so it
        // runs the command. Last in PATH: a real sudo, once installed, is used instead.
        File sudo = new File(bin, "sudo");
        copyAsset("sudo", sudo);
        sudo.setExecutable(true, false);
        // systemctl, journalctl and service (lampara-svc), ahead of the system's own in PATH:
        // no systemd runs here, so its systemctl could only say so.
        File override = new File(tools, "override");
        if (!override.isDirectory() && !override.mkdirs()) throw new IOException("cannot create " + override);
        for (String name : new String[] {"systemctl", "journalctl", "service"}) {
            Path link = new File(override, name).toPath();
            Files.deleteIfExists(link);
            Files.createSymbolicLink(link, java.nio.file.Paths.get("../lampara-svc"));
        }
        // sudo searches its own path (secure_path), where the system's systemctl comes first.
        File sudoers = new File(root, "etc/sudoers.d");
        if (sudoers.isDirectory()) {
            File f = new File(sudoers, "lampara");
            write(f, "# Lampara: its systemctl, journalctl and service first (no systemd runs here).\n"
                    + "Defaults secure_path=\"/.lampara/override:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin\"\n"
                    + "# Docker builds through Lampara's engine (BuildKit cannot run on Android).\n"
                    + "Defaults env_keep += \"DOCKER_BUILDKIT\"\n");
            chmod(f, 0440);
        }
        // Login shells (su -, ssh) start with a clean environment: the same setting there.
        File profile = new File(root, "etc/profile.d");
        if (profile.isDirectory()) {
            write(new File(profile, "lampara-docker.sh"),
                    "# Lampara: docker build through its engine's builder (BuildKit cannot run on Android).\n"
                    + "export DOCKER_BUILDKIT=0\n");
            // Lampara's own tools (sudo, lampara-open) in login shells too, after the system's.
            write(new File(profile, "lampara-path.sh"),
                    "# Lampara: its tools (sudo when the real one is not installed, lampara-open), last in PATH.\n"
                    + "case \":$PATH:\" in *:/.lampara/bin:*) ;; *) PATH=\"$PATH:/.lampara/bin\"; export PATH ;; esac\n");
            // Windows on the phone's screen (ADR-0026), unless a desktop's display is set.
            write(new File(profile, "lampara-display.sh"),
                    "# Lampara: programs' windows on the phone's screen, unless a desktop's display is set.\n"
                    + "if [ -z \"$DISPLAY\" ] && [ -z \"$WAYLAND_DISPLAY\" ]; then\n"
                    + "    export WAYLAND_DISPLAY=" + Display.RUN_DIR + "/wayland-0 XDG_SESSION_TYPE=wayland ELECTRON_OZONE_PLATFORM_HINT=auto\n"
                    + "fi\n");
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

    /**
     * Lets the app itself into a file or folder of a root filesystem that the image made
     * read-only: Arch's / is 0555, Fedora's /root 0550 and /etc/shadow 0000. Linux programs get
     * root's override from the runtime (ADR-0013); the app's own writes (setup, deleting a
     * tree) are an ordinary user's, so the owner bits are added here. Links are left alone.
     */
    static void ownerAccess(File f) {
        try {
            android.system.StructStat st = android.system.Os.lstat(f.getAbsolutePath());
            if (android.system.OsConstants.S_ISLNK(st.st_mode)) return;
            int need = android.system.OsConstants.S_ISDIR(st.st_mode) ? 0700 : 0600;
            if ((st.st_mode & need) != need) android.system.Os.chmod(f.getAbsolutePath(), (st.st_mode & 07777) | need);
        } catch (android.system.ErrnoException | RuntimeException e) {
            // missing, or not ours: the write that follows reports it
        }
    }

    private static void write(File f, String s) throws IOException {
        ownerAccess(f.getParentFile());
        if (f.exists()) ownerAccess(f);
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Deletes a tree without following symlinks (Ubuntu's absolute links point at Android's /). */
    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            ownerAccess(p.toFile()); // a read-only folder's entries cannot be removed
            try (Stream<Path> children = Files.list(p)) {
                for (Path c : (Iterable<Path>) children::iterator) deleteTree(c);
            }
        }
        Files.delete(p);
    }
}
