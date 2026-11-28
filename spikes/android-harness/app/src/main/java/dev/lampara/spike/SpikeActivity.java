package dev.lampara.spike;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * M0 spike harness. Runs inside the app's own security domain (untrusted_app) and reports on
 * screen and through logcat (tag {@code LamparaSpike}).
 *
 * <p>Opened from the launcher: runs the built-in self-test with the Ubuntu busybox-static
 * bundled in the APK (assets/guest/&lt;abi&gt;/busybox), so it needs no PC.
 *
 * <p>Driven by adb (spikes/run-spike.sh):
 * <pre>
 * am start -W -n dev.lampara.spike/.SpikeActivity \
 *   --es mode loader|direct --es guest busybox --esa args echo,hi
 * </pre>
 */
public final class SpikeActivity extends Activity {
    private static final String TAG = "LamparaSpike";

    private TextView view;
    private volatile boolean debug;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new TextView(this);
        view.setTextIsSelectable(true);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextSize(12);
        view.setPadding(24, 48, 24, 48);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        setContentView(scroll);

        Intent intent = getIntent();
        String guest = intent.getStringExtra("guest");
        new Thread(() -> {
            String report;
            if (guest == null || guest.isEmpty()) {
                report = selfTest();
            } else {
                String mode = valueOr(intent.getStringExtra("mode"), "loader");
                String[] args = intent.getStringArrayExtra("args");
                if (args == null) args = new String[] {"echo", "hello from Lampara"};
                StringBuilder out = new StringBuilder();
                device(out);
                run(out, mode, new File(getFilesDir(), guest), args);
                report = out.toString();
            }
            runOnUiThread(() -> view.setText(report));
        }, "spike").start();
    }

    // ------------------------------------------------------------------ self-test

    private String selfTest() {
        StringBuilder out = new StringBuilder();
        line(out, "Lampara M0 self-test");
        line(out, "Runs Ubuntu's busybox-static inside this app, through the loader.");
        line(out, "");
        device(out);

        File busybox = new File(getFilesDir(), "busybox");
        String abi = Build.SUPPORTED_ABIS[0];
        try {
            copyAsset("guest/" + abi + "/busybox", busybox);
            line(out, "GUEST copied " + busybox.length() + " bytes (Ubuntu busybox-static, " + abi + ")");
        } catch (Exception e) {
            line(out, "GUEST missing for " + abi + ": " + e.getMessage());
            return finish(out, 0, 1);
        }
        line(out, "");

        int pass = 0, fail = 0;
        // 1. The platform refuses the normal way: proves the restriction is in force here.
        Result direct = run(out, "direct", busybox, new String[] {"echo", "should-not-run"});
        if (direct.error != null || direct.exit != 0) { pass++; line(out, "PASS  direct exec is refused by Android (expected)"); }
        else { fail++; line(out, "NOTE  direct exec was allowed on this device (restriction not enforced)"); }

        // 2. The loader runs the same program from the app's data folder.
        debug = true; // also lists any syscall Android's app filter refuses on this device
        Result echo = run(out, "loader", busybox, new String[] {"echo", "hello from Ubuntu on Android"});
        debug = false;
        if (echo.exit == 0 && echo.output.contains("hello from Ubuntu on Android")) { pass++; line(out, "PASS  loader runs Ubuntu busybox"); }
        else { fail++; line(out, "FAIL  loader could not run Ubuntu busybox"); }

        // 3. A shell with arithmetic, a loop, and an exit status.
        Result sh = run(out, "loader", busybox, new String[] {"sh", "-c", "i=0; while [ $i -lt 5 ]; do i=$((i+1)); done; echo loop=$i; exit 7"});
        if (sh.exit == 7 && sh.output.contains("loop=5")) { pass++; line(out, "PASS  shell, loop and exit status"); }
        else { fail++; line(out, "FAIL  shell test"); }

        // 4. The kernel and CPU as the guest sees them.
        Result uname = run(out, "loader", busybox, new String[] {"uname", "-srm"});
        if (uname.exit == 0 && !uname.output.isEmpty()) { pass++; line(out, "PASS  uname: " + uname.output.trim()); }
        else { fail++; line(out, "FAIL  uname"); }

        // 5. Start-up time of 20 runs through the loader.
        long t0 = System.nanoTime();
        int ok = 0;
        for (int i = 0; i < 20; i++) {
            Result r = runQuiet(busybox, new String[] {"true"});
            if (r.exit == 0) ok++;
        }
        long avgUs = (System.nanoTime() - t0) / 20 / 1000;
        if (ok == 20) { pass++; line(out, "PASS  20 starts, average " + avgUs + " us each (incl. Java process spawn)"); }
        else { fail++; line(out, "FAIL  only " + ok + " of 20 starts succeeded"); }

        return finish(out, pass, fail);
    }

    private String finish(StringBuilder out, int pass, int fail) {
        line(out, "");
        line(out, "RESULT " + pass + " passed, " + fail + " failed");
        line(out, fail == 0 ? "M0 loader gate: GO on this device" : "M0 loader gate: see failures above");
        line(out, "");
        line(out, "Long-press to select this text and share it.");
        return out.toString();
    }

    // ------------------------------------------------------------------ running

    private static final class Result {
        int exit = -1;
        String output = "";
        String error;
    }

    private void device(StringBuilder out) {
        line(out, "DEVICE " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                + " (sdk " + Build.VERSION.SDK_INT + "), abi " + Build.SUPPORTED_ABIS[0]
                + ", page " + Os.sysconf(OsConstants._SC_PAGESIZE)
                + ", targetSdk " + getApplicationInfo().targetSdkVersion);
        line(out, "KERNEL " + System.getProperty("os.version"));
    }

    private Result run(StringBuilder out, String mode, File guest, String[] args) {
        List<String> cmd = command(mode, guest, args);
        line(out, "CMD    " + String.join(" ", cmd).replace(getApplicationInfo().nativeLibraryDir, "<lib>").replace(getFilesDir().getAbsolutePath(), "<files>"));
        long start = System.nanoTime();
        Result r = exec(cmd);
        long us = (System.nanoTime() - start) / 1000;
        for (String l : r.output.split("\n")) if (!l.isEmpty()) line(out, "OUT    " + l);
        if (r.error != null) line(out, "RESULT mode=" + mode + " error=" + r.error);
        else line(out, "RESULT mode=" + mode + " exit=" + r.exit + " us=" + us);
        return r;
    }

    private Result runQuiet(File guest, String[] args) {
        return exec(command("loader", guest, args));
    }

    private List<String> command(String mode, File guest, String[] args) {
        List<String> cmd = new ArrayList<>();
        if (!mode.equals("direct")) cmd.add(new File(getApplicationInfo().nativeLibraryDir, "libgloader.so").getAbsolutePath());
        cmd.add(guest.getAbsolutePath());
        cmd.addAll(Arrays.asList(args));
        return cmd;
    }

    private Result exec(List<String> cmd) {
        Result r = new Result();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true).directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            if (debug) pb.environment().put("LAMPARA_DEBUG", "1");
            Process p = pb.start();
            StringBuilder o = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) o.append(l).append('\n');
            }
            r.exit = p.waitFor();
            r.output = o.toString();
        } catch (Exception e) {
            r.error = e.getMessage();
        }
        return r;
    }

    private void copyAsset(String name, File dest) throws Exception {
        try (InputStream in = getAssets().open(name); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        // Executable bit on, so the "direct" check tests the platform rule, not file mode.
        dest.setExecutable(true, true);
    }

    private static void line(StringBuilder out, String s) {
        Log.i(TAG, s);
        out.append(s).append('\n');
    }

    private static String valueOr(String v, String fallback) {
        return v == null || v.isEmpty() ? fallback : v;
    }
}
