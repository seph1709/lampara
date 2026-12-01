package dev.lampara.spike;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.IntConsumer;
import java.util.zip.GZIPInputStream;

/**
 * The fast path for unpacking: the app inflates gzip itself (Android's zlib, native and about
 * twice as fast as busybox's gunzip) on its own thread while tar, on another core, only writes
 * files; and it counts what it reads, so the screen shows a real percentage.
 */
final class TarStream {
    private TarStream() {}

    /** `in`, inflated if it is gzip (by its magic number), else as it is (a plain tar). */
    static InputStream gunzipIfNeeded(InputStream in) throws IOException {
        BufferedInputStream b = new BufferedInputStream(in, 1 << 16);
        b.mark(2);
        int m1 = b.read(), m2 = b.read();
        b.reset();
        return m1 == 0x1f && m2 == 0x8b ? new GZIPInputStream(b, 1 << 16) : b;
    }

    /** Counts what is read from `in`, telling `percent` each time a whole percent of `total` passes. */
    static InputStream counting(InputStream in, long total, IntConsumer percent) {
        return new FilterInputStream(in) {
            private long done;
            private int shown = -1;

            @Override public int read() throws IOException {
                int c = super.read();
                if (c >= 0) advance(1);
                return c;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) advance(n);
                return n;
            }

            private void advance(int n) {
                done += n;
                if (total <= 0) return;
                int p = (int) Math.min(100, done * 100 / total);
                if (p != shown) {
                    shown = p;
                    percent.accept(p);
                }
            }
        };
    }
}
