package dev.lampara.spike;

import java.util.Random;

/**
 * How a hand moves, scrolls and types, for the control channel's "natural" commands
 * (Control.java): programs that react to movement (hover menus, drag thresholds, games) get what
 * a person's mouse gives them, not a jump. Times are in milliseconds.
 */
final class Hand {
    private Hand() {}

    /**
     * The way from one point to another: {x, y, wait before it}. Slightly bowed, slow at both
     * ends, longer for longer ways; it ends exactly at the target.
     */
    static float[][] path(float x0, float y0, float x1, float y1, Random r) {
        float dx = x1 - x0, dy = y1 - y0, d = (float) Math.hypot(dx, dy);
        if (d < 2) return new float[][] {{x1, y1, 8}};
        double ms = Math.min(1100, 140 + 95 * Math.log(1 + d / 30) / Math.log(2)) * (0.85 + 0.3 * r.nextDouble());
        int n = Math.max(4, (int) (ms / 12));
        double side = r.nextBoolean() ? 1 : -1;
        double bow1 = side * Math.min(70, d * (0.03 + 0.1 * r.nextDouble())), bow2 = bow1 * (0.3 + 0.8 * r.nextDouble());
        float[][] p = new float[n][];
        for (int i = 1; i <= n; i++) {
            double t = (double) i / n, s = t * t * t * (10 - 15 * t + 6 * t * t), u = 1 - s;
            // Across the way: a cubic Bezier curve's two inner points, and a slight tremor.
            double off = 3 * u * u * s * bow1 + 3 * u * s * s * bow2 + (i < n ? r.nextGaussian() * 0.35 : 0);
            p[i - 1] = new float[] {(float) (x0 + dx * s - dy / d * off), (float) (y0 + dy * s + dx / d * off), 8 + r.nextInt(9)};
        }
        p[n - 1][0] = x1;
        p[n - 1][1] = y1;
        return p;
    }

    /** A scroll of dy pixels in parts that slow down: {pixels, wait before it}. */
    static float[][] scroll(float dy, Random r) {
        int n = Math.max(3, Math.min(60, (int) (Math.abs(dy) / 24)));
        float[][] p = new float[n][];
        float done = 0;
        for (int i = 1; i <= n; i++) {
            double left = 1 - (double) i / n;
            float at = i == n ? dy : (float) (dy * (1 - left * left));
            p[i - 1] = new float[] {at - done, 12 + r.nextInt(10)};
            done = at;
        }
        return p;
    }

    /** How long a key or button is held. */
    static int hold(Random r) {
        return 45 + r.nextInt(50);
    }

    /** The pause after typing a character: longer after a word or a sentence. */
    static int gap(char typed, Random r) {
        int ms = 35 + r.nextInt(75);
        if (typed == ' ') ms += r.nextInt(60);
        if (".,!?\n".indexOf(typed) >= 0) ms += 80 + r.nextInt(170);
        return ms;
    }
}
