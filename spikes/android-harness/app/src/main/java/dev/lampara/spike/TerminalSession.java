package dev.lampara.spike;

import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One program on a pseudo-terminal, connected to a {@link TerminalEmulator}. Output is read on
 * a background thread and applied to the emulator on the main thread once per frame, so a fast
 * program costs one redraw per frame, not one per read. With the screen off there may be no
 * frames: a timer applies it then, so a program waiting for the terminal's answer gets it.
 */
final class TerminalSession {
    interface Listener {
        /** The screen changed (main thread). */
        void onScreenChanged();

        /** The program ended (main thread). */
        void onExit(int status);
    }

    final TerminalEmulator emulator;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> new Thread(r, "pty-write"));

    private volatile int pid = -1;
    private volatile int fd = -1;
    private FileOutputStream out;
    /** Owns the master descriptor; kept referenced so it is never closed by finalization. */
    private android.os.ParcelFileDescriptor master;

    // Output waiting for the next frame (filled by the reader, drained on the main thread).
    private final Object lock = new Object();
    private byte[] pending = new byte[1 << 16];
    private int pendingLen;
    private boolean frameScheduled;
    /** The program waits (as on any terminal) while this much of its output is not shown yet. */
    private static final int MAX_PENDING = 1 << 20;
    private static final long NO_FRAME_MS = 50;
    private final Choreographer.FrameCallback onFrame = t -> drain();
    private final Runnable onNoFrame = this::drain;

    TerminalSession(int rows, int cols, TerminalEmulator.Client client, Listener listener) {
        this.listener = listener;
        // Answers to the program's queries go back to it; everything else to the caller.
        this.emulator = new TerminalEmulator(rows, cols, 5000, new TerminalEmulator.Client() {
            @Override public void reply(byte[] bytes) { write(bytes); }
            @Override public void onTitle(String t) { client.onTitle(t); }
            @Override public void onBell() { client.onBell(); }
            @Override public void onDirectory(String p) { client.onDirectory(p); }
            @Override public void onCommandDone(int s) { client.onCommandDone(s); }
            @Override public void onCommandStart(String c) { client.onCommandStart(c); }
            @Override public void onOpenRequest(String target) { client.onOpenRequest(target); }
        });
    }

    boolean running() {
        return pid > 0;
    }

    int pid() {
        return pid;
    }

    void start(String path, String[] argv, String[] env, String cwd) throws IOException {
        int[] r = Pty.start(path, argv, env, cwd, emulator.rows(), emulator.cols());
        pid = r[0];
        fd = r[1];
        master = android.os.ParcelFileDescriptor.adoptFd(fd);
        FileDescriptor d = master.getFileDescriptor();
        out = new FileOutputStream(d);
        FileInputStream in = new FileInputStream(d);
        Thread reader = new Thread(() -> read(in), "pty-read");
        reader.setDaemon(true);
        reader.start();
        Thread waiter = new Thread(() -> {
            int status = Pty.waitFor(r[0]);
            main.post(() -> {
                pid = -1;
                listener.onExit(status);
            });
        }, "pty-wait");
        waiter.setDaemon(true);
        waiter.start();
    }

    private void read(FileInputStream in) {
        byte[] buf = new byte[1 << 15];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                synchronized (lock) {
                    while (pendingLen >= MAX_PENDING) lock.wait();
                    if (pendingLen + n > pending.length) {
                        pending = java.util.Arrays.copyOf(pending, Math.max(pending.length * 2, pendingLen + n));
                    }
                    System.arraycopy(buf, 0, pending, pendingLen, n);
                    pendingLen += n;
                    if (frameScheduled) continue;
                    frameScheduled = true;
                }
                main.post(() -> Choreographer.getInstance().postFrameCallback(onFrame));
                main.postDelayed(onNoFrame, NO_FRAME_MS);
            }
        } catch (IOException | InterruptedException ignored) {
            // EIO when the program side closes: normal end of output
        }
    }

    /** Applies waiting output (main thread). Also used by tests and to show the app's own text. */
    void drain() {
        byte[] chunk;
        int n;
        synchronized (lock) {
            chunk = pending;
            n = pendingLen;
            pending = new byte[Math.max(1 << 16, Math.min(chunk.length, 1 << 20))];
            pendingLen = 0;
            frameScheduled = false;
            lock.notifyAll();
        }
        main.removeCallbacks(onNoFrame);
        Choreographer.getInstance().removeFrameCallback(onFrame);
        if (n == 0) return;
        emulator.append(chunk, 0, n);
        listener.onScreenChanged();
    }

    /** Shows the app's own text (install progress, notices) as terminal output (main thread). */
    void print(String s) {
        emulator.append(s.replace("\n", "\r\n"));
        listener.onScreenChanged();
    }

    void write(byte[] bytes) {
        FileOutputStream o = out;
        if (o == null) return;
        writer.execute(() -> {
            try {
                o.write(bytes);
            } catch (IOException ignored) {
                // the program is gone; its exit is reported by the waiter
            }
        });
    }

    void write(String s) {
        write(s.getBytes(StandardCharsets.UTF_8));
    }

    void resize(int rows, int cols) {
        emulator.resize(rows, cols);
        int f = fd;
        if (f >= 0) Pty.resize(f, rows, cols);
        listener.onScreenChanged();
    }

    /** Hang up: as when a terminal window closes, the shell and its jobs get SIGHUP. */
    void close() {
        int p = pid;
        if (p > 0) android.os.Process.sendSignal(p, 1);
        fd = -1;
        out = null;
        try {
            if (master != null) master.close();
        } catch (IOException ignored) {
            // already closed
        }
        writer.shutdown();
    }
}
