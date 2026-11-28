package dev.lampara.spike;

import android.app.Activity;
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
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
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
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The Lampara console: real Ubuntu on the phone.
 *
 * <p>First run downloads Ubuntu Base 24.04 for the device's ABI from cdimage.ubuntu.com over
 * HTTPS, checks it against Canonical's SHA256SUMS, and unpacks it with Ubuntu's busybox tar
 * (bundled), run inside the new rootfs under the runtime. Then it runs Ubuntu's bash under the
 * runtime ({@code libgloader.so --root <rootfs>}).
 *
 * <p>The console shows each command as a numbered entry: a five-block code strip (yellow block
 * travelling = running, white = done, red = failed, blue = Lampara's own messages), the command,
 * its output, and an "exit N · T s" line. bash reports each command's status and directory with
 * a marker (see assets/bashrc). I/O is pipes, not a terminal: line-based programs work (bash,
 * apt, gcc, git); full-screen ones (vim, top) need the terminal engine (M3).
 */
public final class UbuntuActivity extends Activity {
    private static final String RELEASE_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/";
    private static final String MARKER = ".lampara-installed";
    private static final int MAX_CHARS = 200_000;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*(\u0007|\u001B\\\\)|\u001B[()][0-9A-B]");
    private static final char RS = '\u001e', US = '\u001f';
    private static final long PULSE_MS = 140;

    private TextView status;
    private TextView output;
    private TerminalScroll scroll;
    private View latest;
    private EditText input;
    private volatile Process shell;
    private volatile OutputStream shellIn;

    private File rootfs() {
        return new File(getFilesDir(), "ubuntu");
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        installCrashReporter();
        buildUi();
        showLastCrash();
        if (new File(rootfs(), MARKER).exists()) {
            startShell();
        } else {
            new Thread(this::install, "install").start();
        }
    }

    @Override
    protected void onDestroy() {
        Process p = shell;
        if (p != null) p.destroy();
        output.removeCallbacks(pulse);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ layout
    //
    // Familiar terminal layout (output fills the screen; input and an extra-keys row above the
    // keyboard; everything else in one menu) in Lampara's own look: see Theme and DESIGN.md.

    private final List<String> history = new ArrayList<>();
    private int historyPos;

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

        // Output: one selectable text, appended in place, so scrolled-up text never moves.
        output = new TextView(this);
        output.setTextColor(Theme.OUTPUT);
        output.setTypeface(Theme.MONO);
        output.setTextSize(13);
        output.setLineSpacing(0, 1.15f);
        output.setPadding(dp(16), dp(12), dp(16), dp(20));
        // Selection first: turning it on re-sets the buffer as non-editable text. Output is
        // added with TextView.append, which keeps the buffer editable (a null editable buffer
        // crashed the app at launch on a phone).
        output.setTextIsSelectable(true);
        output.setText("", TextView.BufferType.EDITABLE);
        output.setHighlightColor(0x5534_62D6);
        scroll = new TerminalScroll(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.addView(output);
        scroll.setListener(following -> latest.setVisibility(following ? View.GONE : View.VISIBLE));

        // Shown while the reader is scrolled up: back to the newest output.
        latest = iconButton(Icons.Kind.LATEST, "Jump to latest output", v -> scroll.follow());
        GradientDrawable box = new GradientDrawable();
        box.setColor(Theme.SURFACE);
        box.setStroke(dp(1), Theme.HAIRLINE_STRONG);
        latest.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), box, null));
        latest.setVisibility(View.GONE);

        FrameLayout stage = new FrameLayout(this);
        stage.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, dp(16), dp(16));
        stage.addView(latest, lp);
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        root.addView(hairline());
        root.addView(inputRow());
        root.addView(hairline());
        root.addView(extraKeys(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        setContentView(root);
        input.requestFocus();
    }

    /** LAMPARA, the current directory, and the one menu. */
    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(4), 0);
        TextView mark = new TextView(this);
        mark.setText("Lampara");
        mark.setTextColor(Theme.INK);
        Theme.caps(mark, this, 13);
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

    private static final String[][] ACTIONS = {
        {"Health check", "sh /.lampara/diagnose.sh"},
        {"System info", "head -2 /etc/os-release; uname -srm; id"},
        {"Update package lists", "apt-get update"},
        {"Try: install hello", "apt-get install -y hello && hello"},
        {"Try: compile C", "apt-get install -y gcc libc6-dev && printf '#include <stdio.h>\\nint main(){puts(\"C compiled on Android\");}' > /tmp/t.c && gcc /tmp/t.c -o /tmp/t && /tmp/t"},
        {"Benchmark: 100 processes", "time (for i in $(seq 100); do /bin/true; done)"},
        {"Clear screen", null},
        {"Restart shell", null},
    };

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        for (int i = 0; i < ACTIONS.length; i++) menu.getMenu().add(0, i, i, ACTIONS[i][0]);
        menu.setOnMenuItemClickListener(item -> {
            String[] a = ACTIONS[item.getItemId()];
            if (a[1] != null) runCommand(a[1]);
            else if (a[0].startsWith("Clear")) clear();
            else restartShell();
            return true;
        });
        menu.show();
    }

    private View inputRow() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), 0, dp(4), 0);
        row.setMinimumHeight(dp(52));
        TextView prompt = new TextView(this);
        prompt.setText("#"); // root's prompt, as on any Linux machine
        prompt.setTextColor(Theme.DIM);
        prompt.setTypeface(Theme.MONO);
        prompt.setTextSize(15);
        row.addView(prompt);
        input = new EditText(this);
        input.setBackground(null);
        input.setTextColor(Theme.INK);
        input.setHintTextColor(Theme.DIM);
        input.setHint("command");
        input.setTypeface(Theme.MONO);
        input.setTextSize(15);
        input.setPadding(dp(12), dp(12), dp(8), dp(12));
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                submit();
                return true;
            }
            return false;
        });
        tintCursor(input);
        row.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(iconButton(Icons.Kind.SEND, "Run", v -> submit()), new LinearLayout.LayoutParams(dp(48), dp(48)));
        return row;
    }

    private void tintCursor(EditText e) {
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable caret = new GradientDrawable();
            caret.setColor(Theme.INK);
            caret.setSize(dp(2), dp(20));
            e.setTextCursorDrawable(caret);
        }
        e.setHighlightColor(0x5534_62D6);
    }

    /** The keys a phone keyboard hides. Arrows are drawn; the rest are the characters they type. */
    private View extraKeys() {
        LinearLayout keys = new LinearLayout(this);
        keys.setGravity(Gravity.CENTER_VERTICAL);
        keys.setPadding(dp(4), 0, dp(4), 0);
        keys.addView(textKey("^C", "Interrupt", v -> interrupt()));
        keys.addView(drawnKey(Icons.Kind.UP, "Previous command", v -> historyStep(-1)));
        keys.addView(drawnKey(Icons.Kind.DOWN, "Next command", v -> historyStep(1)));
        keys.addView(drawnKey(Icons.Kind.LEFT, "Cursor left", v -> input.setSelection(Math.max(0, input.getSelectionStart() - 1))));
        keys.addView(drawnKey(Icons.Kind.RIGHT, "Cursor right", v -> input.setSelection(Math.min(input.length(), input.getSelectionStart() + 1))));
        for (String k : new String[] {"-", "/", "|", "~", ">", "&", ";", "$", "*", "'", "\""}) {
            keys.addView(textKey(k, null, v -> insert(k)));
        }
        HorizontalScrollView sv = new HorizontalScrollView(this);
        sv.setHorizontalScrollBarEnabled(false);
        sv.setBackgroundColor(Theme.SURFACE);
        sv.addView(keys, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return sv;
    }

    private View textKey(String label, String description, View.OnClickListener l) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(Theme.INK);
        key.setTypeface(Theme.MONO);
        key.setTextSize(15);
        key.setGravity(Gravity.CENTER);
        key.setMinWidth(dp(44));
        key.setPadding(dp(8), 0, dp(8), 0);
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

    // ------------------------------------------------------------------ input

    private void submit() {
        String line = input.getText().toString();
        input.setText("");
        if (!line.trim().isEmpty() && (history.isEmpty() || !history.get(history.size() - 1).equals(line))) history.add(line);
        historyPos = history.size();
        runCommand(line);
    }

    private void historyStep(int d) {
        if (d < 0 && historyPos > 0) setInput(history.get(--historyPos));
        else if (d > 0 && historyPos < history.size() - 1) setInput(history.get(++historyPos));
        else if (d > 0) {
            historyPos = history.size();
            setInput("");
        }
    }

    private void insert(String k) {
        int at = Math.max(0, input.getSelectionStart());
        input.getText().insert(at, k);
    }

    private void setInput(String s) {
        input.setText(s);
        input.setSelection(s.length());
    }

    private void setStatus(String s) {
        runOnUiThread(() -> status.setText(s));
    }

    // ------------------------------------------------------------------ entries
    //
    // Everything shown goes through one ordered queue of events (text, entry starts, bash's
    // status markers), drained once per frame on the UI thread, so output and entry state can
    // never be shown out of order and a fast producer costs one layout per frame.

    /** A running command, or a block of Lampara's own messages. */
    private static final class Entry {
        final CodeStrip strip;
        final long started = System.nanoTime();

        Entry(CodeStrip strip) {
            this.strip = strip;
        }
    }

    private static final class Start {
        final String command; // null: a system entry, titled by `title`
        final String title;

        Start(String command, String title) {
            this.command = command;
            this.title = title;
        }
    }

    private static final class Mark {
        final int status;
        final String cwd;

        Mark(int status, String cwd) {
            this.status = status;
            this.cwd = cwd;
        }
    }

    private final List<Object> events = new ArrayList<>();
    private boolean drainScheduled;
    /** UI thread only. */
    private Entry running;
    private int entryCount;
    private boolean lineOpen; // the last text appended did not end with a newline
    private String cwd = "";

    private void post(Object event) {
        synchronized (events) {
            int last = events.size() - 1;
            if (event instanceof String && last >= 0 && events.get(last) instanceof String) {
                events.set(last, events.get(last) + (String) event);
            } else {
                events.add(event);
            }
            if (drainScheduled) return;
            drainScheduled = true;
        }
        runOnUiThread(() -> output.postOnAnimation(this::drain));
    }

    /** Output text, under the current entry. */
    void append(String s) {
        if (!s.isEmpty()) post(s);
    }

    /** Opens a command's entry without a shell behind it (tests, previews). */
    void showCommand(String line) {
        post(new Start(line, null));
    }

    /** Opens a block of Lampara's own messages (blue strip). */
    void system(String title) {
        post(new Start(null, title));
    }

    void drain() {
        List<Object> batch;
        synchronized (events) {
            batch = new ArrayList<>(events);
            events.clear();
            drainScheduled = false;
        }
        if (batch.isEmpty()) return;
        for (Object e : batch) {
            if (e instanceof String) text((String) e);
            else if (e instanceof Start) start((Start) e);
            else if (e instanceof Mark) mark((Mark) e);
        }
        Editable buf = output.getEditableText();
        if (buf != null && buf.length() > MAX_CHARS) {
            // Cut at a line boundary so no entry header is left half drawn.
            int cut = buf.length() - MAX_CHARS;
            int nl = TextUtils.indexOf(buf, '\n', cut);
            buf.delete(0, nl < 0 ? cut : nl + 1);
        }
        scroll.onContentAdded();
    }

    private void text(String s) {
        output.append(s);
        lineOpen = !s.endsWith("\n");
    }

    private void start(Start s) {
        finishRunning(-1);
        CodeStrip strip = new CodeStrip(s.command == null ? CodeStrip.State.SYSTEM : CodeStrip.State.RUNNING, dp(6));
        String label = s.command == null ? "Lampara" : String.format(Locale.ROOT, "%03d", ++entryCount);
        header(strip, label, s.command == null ? s.title : s.command);
        if (s.command != null) {
            running = new Entry(strip);
            if (animations()) {
                output.removeCallbacks(pulse);
                output.postDelayed(pulse, PULSE_MS);
            }
        }
    }

    /** An entry's first line: code strip, number (wide caps), then the command in full ink. */
    private void header(CodeStrip strip, String label, String title) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (output.length() > 0) b.append(lineOpen ? "\n\n" : "\n");
        int at = b.length();
        b.append('\u2007');
        b.setSpan(strip, at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append("   ");
        at = b.length();
        b.append(label.toUpperCase(Locale.ROOT));
        b.setSpan(new TypefaceSpan(Theme.wide(this)), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(new android.text.style.RelativeSizeSpan(0.85f), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(new ForegroundColorSpan(Theme.DIM), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append("   ");
        at = b.length();
        b.append(title);
        b.setSpan(new ForegroundColorSpan(Theme.INK), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append('\n');
        output.append(b);
        lineOpen = false;
    }

    /** bash finished a command (or started): its status and directory. */
    private void mark(Mark m) {
        if (!m.cwd.equals(cwd)) {
            cwd = m.cwd;
            status.setText(cwd.equals("/root") ? "~" : cwd.startsWith("/root/") ? "~" + cwd.substring(5) : cwd);
        }
        finishRunning(m.status);
    }

    /** Closes the running entry: strip state and its exit line (status < 0: superseded). */
    private void finishRunning(int code) {
        Entry e = running;
        if (e == null) return;
        running = null;
        output.removeCallbacks(pulse);
        if (code < 0) {
            e.strip.state = CodeStrip.State.OK;
            output.invalidate();
            return;
        }
        e.strip.state = code == 0 ? CodeStrip.State.OK : CodeStrip.State.FAILED;
        double secs = (System.nanoTime() - e.started) / 1e9;
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (lineOpen) b.append('\n');
        int at = b.length();
        b.append(String.format(Locale.ROOT, "exit %d · %.2f s", code, secs));
        b.setSpan(new ForegroundColorSpan(code == 0 ? Theme.DIM : Theme.CODE_FAILED), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append('\n');
        output.append(b);
        lineOpen = false;
        output.invalidate();
    }

    /** The signature move: a yellow block travelling the running entry's strip. */
    private final Runnable pulse = new Runnable() {
        @Override
        public void run() {
            Entry e = running;
            if (e == null) return;
            e.strip.phase++;
            output.invalidate();
            output.postDelayed(this, PULSE_MS);
        }
    };

    /** Off when the system's animator scale is 0 (reduced motion): the strip then stays lit. */
    private boolean animations() {
        return Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    void clear() {
        drain();
        output.setText("", TextView.BufferType.EDITABLE);
        lineOpen = false;
        // A command still going keeps its entry: same strip, same number, still pulsing.
        if (running != null) header(running.strip, String.format(Locale.ROOT, "%03d", entryCount), "(running)");
        scroll.follow();
    }

    /** Runs a command line as a new entry, or, while a command runs, sends it to that command. */
    private void runCommand(String line) {
        OutputStream in = shellIn;
        if (in == null || line == null) return;
        drain(); // `running` must reflect everything bash has reported so far
        if (running == null) {
            if (line.trim().isEmpty()) return;
            post(new Start(line, null));
        } else {
            append(line + "\n"); // no terminal echo over pipes: show what was typed to the program
        }
        scroll.follow();
        new Thread(() -> {
            try {
                in.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                in.flush();
            } catch (IOException e) {
                append("[cannot write to bash: " + e.getMessage() + "]\n");
            }
        }, "shell-in").start();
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
            startShell();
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

    // ------------------------------------------------------------------ shell

    private void startShell() {
        setStatus("ubuntu 24.04");
        try {
            File root = rootfs();
            installTools(root);
            ensureHostname(root);
            List<String> cmd = new ArrayList<>();
            cmd.add(loader().getAbsolutePath());
            cmd.add("--root");
            cmd.add(root.getAbsolutePath());
            cmd.add("/bin/bash");
            cmd.add("--noediting"); // the line editor echoes each command back over a pipe
            cmd.add("--rcfile");
            cmd.add("/.lampara/bashrc");
            cmd.add("-i");
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).directory(new File(root, "root"));
            Map<String, String> env = pb.environment();
            env.clear(); // nothing of Android's environment leaks into Ubuntu
            // ~/.local/bin first, as Ubuntu's ~/.profile does: user installers (Claude Code, pipx) put
            // programs there, and they should work without editing PATH.
            env.put("PATH", "/root/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            env.put("HOME", "/root");
            env.put("USER", "root");
            env.put("SHELL", "/bin/bash");
            env.put("TERM", "dumb");
            env.put("LANG", "C.UTF-8");
            env.put("TMPDIR", "/tmp");
            env.put("DEBIAN_FRONTEND", "noninteractive");
            // Output is a pipe, so programs buffer it in blocks; Python then shows a script's
            // progress only when it ends. (Every program prints as it goes once the terminal
            // engine gives it a real terminal.)
            env.put("PYTHONUNBUFFERED", "1");
            Process p = pb.start();
            shell = p;
            shellIn = p.getOutputStream();
            new Thread(() -> pump(p), "shell-out").start();
        } catch (Exception e) {
            system("Cannot start bash");
            append(e + "\n");
        }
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
        for (String prog : new String[] {"busybox", "path_coverage", "renameat_garbage", "dontneed_image"}) {
            File f = new File(tools, prog);
            copyAsset("guest/" + abi + "/" + prog, f);
            f.setExecutable(true, false);
        }
        copyAsset("diagnose.sh", new File(tools, "diagnose.sh"));
        copyAsset("bashrc", new File(tools, "bashrc"));
    }

    private void pump(Process p) {
        StringBuilder carry = new StringBuilder();
        try (Reader r = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) {
                carry.append(buf, 0, n);
                parse(carry);
            }
            if (carry.length() > 0) append(clean(carry.toString()));
            int code = p.waitFor();
            system("bash exited with status " + code + ". Open the menu and choose Restart shell.");
        } catch (Throwable e) {
            system("Shell output closed: " + e);
        }
    }

    /**
     * Splits bash's output into text and status markers (RS status US cwd RS, from
     * assets/bashrc). A marker cut across reads stays in {@code carry} for the next read.
     */
    void parse(StringBuilder carry) {
        int from = 0;
        while (true) {
            int open = carry.indexOf(String.valueOf(RS), from);
            if (open < 0) {
                emit(carry, from, carry.length());
                carry.setLength(0);
                return;
            }
            emit(carry, from, open);
            int sep = carry.indexOf(String.valueOf(US), open + 1);
            int close = sep < 0 ? -1 : carry.indexOf(String.valueOf(RS), sep + 1);
            if (close < 0) {
                if (carry.length() - open > 8192) { // not a marker after all: show it as text
                    emit(carry, open, carry.length());
                    carry.setLength(0);
                } else {
                    carry.delete(0, open);
                }
                return;
            }
            int code;
            try {
                code = Integer.parseInt(carry.substring(open + 1, sep));
            } catch (NumberFormatException e) {
                emit(carry, open, close + 1);
                from = close + 1;
                continue;
            }
            post(new Mark(code, carry.substring(sep + 1, close)));
            from = close + 1;
        }
    }

    private void emit(CharSequence s, int from, int to) {
        if (to > from) append(clean(s.subSequence(from, to).toString()));
    }

    private static String clean(String s) {
        s = ANSI.matcher(s).replaceAll("").replace("\r\n", "\n").replace("\r", "");
        // bash's job-control warnings without a terminal are expected noise
        return s.replaceAll("bash: cannot set terminal process group[^\n]*\n|bash: no job control in this shell\n", "");
    }

    /** Ctrl-C: SIGINT to every process under the shell (the running command), not the shell. */
    private void interrupt() {
        int shellPid = pidOf(shell);
        if (shellPid <= 0) return;
        int sent = 0;
        for (int pid : descendants(shellPid)) {
            android.os.Process.sendSignal(pid, 2);
            sent++;
        }
        if (sent > 0) append("^C\n");
    }

    /** Android's Process implementation prints "pid=N" in toString. */
    private static int pidOf(Process p) {
        if (p == null) return -1;
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(p.toString());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** Every process whose parent chain leads to `ancestor` (from /proc/N/stat). */
    private static List<Integer> descendants(int ancestor) {
        java.util.Map<Integer, Integer> parent = new java.util.HashMap<>();
        File[] procs = new File("/proc").listFiles();
        if (procs != null) for (File f : procs) {
            String n = f.getName();
            if (!n.matches("\\d+")) continue;
            try {
                String stat = new String(readAll(new java.io.FileInputStream(new File(f, "stat"))), StandardCharsets.UTF_8);
                String[] after = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                parent.put(Integer.parseInt(n), Integer.parseInt(after[1]));
            } catch (Exception ignored) {
                // process gone or not readable
            }
        }
        List<Integer> out = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : parent.entrySet()) {
            int p = e.getValue();
            for (int hops = 0; p > 1 && hops < 64; hops++) {
                if (p == ancestor) { out.add(e.getKey()); break; }
                Integer next = parent.get(p);
                if (next == null) break;
                p = next;
            }
        }
        return out;
    }

    private void restartShell() {
        Process p = shell;
        if (p != null) p.destroy();
        drain();
        finishRunning(-1);
        system("Restarting bash");
        startShell();
    }

    // ------------------------------------------------------------------ helpers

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
