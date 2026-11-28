package dev.lampara.spike;

import java.io.IOException;

/** A pseudo-terminal running one program (native: src/main/cpp/pty.c, liblampara_pty.so). */
final class Pty {
    static {
        System.loadLibrary("lampara_pty");
    }

    private Pty() {}

    /** Starts {@code path} on a new terminal; returns {pid, master fd}. */
    static native int[] start(String path, String[] argv, String[] env, String cwd, int rows, int cols)
            throws IOException;

    /** Tells the terminal (and so the program, by SIGWINCH) its new size. */
    static native void resize(int fd, int rows, int cols);

    /** Waits for the program; its exit status, or 128 + signal. */
    static native int waitFor(int pid);

    static native void close(int fd);
}
