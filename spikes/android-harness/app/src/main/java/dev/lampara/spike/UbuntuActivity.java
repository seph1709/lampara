package dev.lampara.spike;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * M1 spike: real Ubuntu on the phone.
 *
 * <p>First run downloads Ubuntu Base 24.04 for the device's ABI from cdimage.ubuntu.com over
 * HTTPS, checks it against Canonical's SHA256SUMS, and unpacks it with Ubuntu's busybox tar
 * (bundled), run inside the new rootfs under the runtime. Then it runs Ubuntu's bash under the guest runtime
 * ({@code libgloader.so --root <rootfs>}) and connects it to a basic console.
 *
 * <p>The console uses pipes, not a terminal: line-based programs work (bash, apt, gcc, git);
 * full-screen ones (vim, top) need the terminal engine (M3).
 */
public final class UbuntuActivity extends Activity {
    private static final String RELEASE_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/";
    private static final String MARKER = ".lampara-installed";
    private static final int MAX_CHARS = 200_000;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B\\][^\u0007]*(\u0007|\u001B\\\\)|\u001B[()][0-9A-B]");

    private TextView status;
    private TextView output;
    private ScrollView scroll;
    private EditText input;
    private final StringBuilder text = new StringBuilder();
    private volatile Process shell;
    private volatile OutputStream shellIn;

    private File rootfs() {
        return new File(getFilesDir(), "ubuntu");
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        buildUi();
        // Any failure in a worker thread is shown on screen instead of closing the app.
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> append("\n[" + t.getName() + " failed: " + e + "]\n"));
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
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        int bg = Color.rgb(15, 15, 14), fg = Color.rgb(236, 236, 231), dim = Color.rgb(148, 148, 141);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        root.setPadding(16, 48, 16, 16);

        status = new TextView(this);
        status.setTextColor(dim);
        status.setTypeface(Typeface.MONOSPACE);
        status.setTextSize(12);
        root.addView(status);

        output = new TextView(this);
        output.setTextColor(fg);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextSize(13);
        output.setTextIsSelectable(true);
        scroll = new ScrollView(this);
        scroll.addView(output);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout row = new LinearLayout(this);
        input = new EditText(this);
        input.setTextColor(fg);
        input.setHintTextColor(dim);
        input.setHint("command");
        input.setTypeface(Typeface.MONOSPACE);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_SEND || enter) {
                send(input.getText().toString());
                input.setText("");
                return true;
            }
            return false;
        });
        row.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button go = new Button(this);
        go.setText("Run");
        go.setOnClickListener(v -> {
            send(input.getText().toString());
            input.setText("");
        });
        row.addView(go);
        root.addView(row);

        // Shortcuts for typing on a phone keyboard.
        LinearLayout chips = new LinearLayout(this);
        String[][] shortcuts = {
            {"diagnose", "sh /.lampara/diagnose.sh"},
            {"os", "head -2 /etc/os-release; uname -srm; id"},
            {"apt update", "apt-get update"},
            {"install hello", "apt-get install -y hello && hello"},
            {"gcc test", "apt-get install -y gcc libc6-dev && printf '#include <stdio.h>\\nint main(){puts(\"C compiled on Android\");}' > /tmp/t.c && gcc /tmp/t.c -o /tmp/t && /tmp/t"},
            {"bench", "time (for i in $(seq 100); do /bin/true; done)"},
            {"restart", null},
        };
        for (String[] s : shortcuts) {
            Button b = new Button(this);
            b.setText(s[0]);
            b.setAllCaps(false);
            b.setOnClickListener(v -> {
                if (s[1] == null) restartShell();
                else send(s[1]);
            });
            chips.addView(b);
        }
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.addView(chips);
        root.addView(chipScroll);

        setContentView(root);
    }

    private void setStatus(String s) {
        runOnUiThread(() -> status.setText(s));
    }

    private void append(String s) {
        runOnUiThread(() -> {
            text.append(s);
            if (text.length() > MAX_CHARS) text.delete(0, text.length() - MAX_CHARS);
            output.setText(text);
            scroll.post(() -> scroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    // ------------------------------------------------------------------ install

    private void install() {
        String arch = Build.SUPPORTED_ABIS[0].equals("x86_64") ? "amd64" : "arm64";
        File root = rootfs();
        File archive = new File(getCacheDir(), "ubuntu-base.tar.gz");
        try {
            append("Installing Ubuntu 24.04 (" + arch + ")\n");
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
            append("Ubuntu is installed.\n\n");
            startShell();
        } catch (Throwable e) {
            append("\nInstall failed: " + e + "\nClose and reopen the app to retry.\n");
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
    }

    // ------------------------------------------------------------------ shell

    private void startShell() {
        setStatus("Ubuntu 24.04 · bash under Lampara (pipes; full-screen apps need M3)");
        try {
            File root = rootfs();
            installTools(root);
            List<String> cmd = new ArrayList<>();
            cmd.add(loader().getAbsolutePath());
            cmd.add("--root");
            cmd.add(root.getAbsolutePath());
            cmd.add("/bin/bash");
            cmd.add("-i");
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).directory(new File(root, "root"));
            Map<String, String> env = pb.environment();
            env.clear(); // nothing of Android's environment leaks into Ubuntu
            env.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            env.put("HOME", "/root");
            env.put("USER", "root");
            env.put("SHELL", "/bin/bash");
            env.put("TERM", "dumb");
            env.put("LANG", "C.UTF-8");
            env.put("TMPDIR", "/tmp");
            env.put("DEBIAN_FRONTEND", "noninteractive");
            env.put("PS1", "root@lampara:\\w# ");
            Process p = pb.start();
            shell = p;
            shellIn = p.getOutputStream();
            new Thread(() -> pump(p), "shell-out").start();
        } catch (Exception e) {
            append("Cannot start bash: " + e + "\n");
        }
    }

    /** Refreshes Lampara's own tools inside the rootfs (they ship with the APK). */
    private void installTools(File root) throws IOException {
        File tools = new File(root, ".lampara");
        if (!tools.isDirectory() && !tools.mkdirs()) throw new IOException("cannot create " + tools);
        String abi = Build.SUPPORTED_ABIS[0];
        for (String prog : new String[] {"busybox", "path_coverage", "renameat_garbage"}) {
            File f = new File(tools, prog);
            copyAsset("guest/" + abi + "/" + prog, f);
            f.setExecutable(true, false);
        }
        copyAsset("diagnose.sh", new File(tools, "diagnose.sh"));
    }

    private void pump(Process p) {
        try (Reader r = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) {
                String s = ANSI.matcher(new String(buf, 0, n)).replaceAll("").replace("\r\n", "\n").replace("\r", "");
                // bash's job-control warnings without a terminal are expected noise
                s = s.replaceAll("bash: cannot set terminal process group[^\n]*\n|bash: no job control in this shell\n", "");
                if (!s.isEmpty()) append(s);
            }
            append("\n[bash exited with " + p.waitFor() + " — tap restart]\n");
        } catch (Throwable e) {
            append("\n[shell output closed: " + e + "]\n");
        }
    }

    private void send(String line) {
        OutputStream in = shellIn;
        if (in == null || line == null) return;
        append(line + "\n"); // no terminal echo over pipes
        new Thread(() -> {
            try {
                in.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                in.flush();
            } catch (IOException e) {
                append("[cannot write to bash: " + e.getMessage() + "]\n");
            }
        }, "shell-in").start();
    }

    private void restartShell() {
        Process p = shell;
        if (p != null) p.destroy();
        append("\n[restarting bash]\n");
        startShell();
    }

    // ------------------------------------------------------------------ helpers

    private File loader() {
        return new File(getApplicationInfo().nativeLibraryDir, "libgloader.so");
    }

    private int run(File dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start();
        String out = new String(readAll(p.getInputStream()), StandardCharsets.UTF_8);
        if (!out.isEmpty()) append(out);
        return p.waitFor();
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
