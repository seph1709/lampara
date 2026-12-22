package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

/** Natural commands arrive where they were sent, by a way a hand could take. */
public class HandTest {
    @Test
    public void pathEndsAtTheTargetAndStaysNearTheWay() {
        for (int seed = 0; seed < 500; seed++) {
            Random r = new Random(seed);
            float x0 = r.nextInt(1280), y0 = r.nextInt(720), x1 = r.nextInt(1280), y1 = r.nextInt(720);
            float[][] p = Hand.path(x0, y0, x1, y1, r);
            assertEquals(x1, p[p.length - 1][0], 0);
            assertEquals(y1, p[p.length - 1][1], 0);
            double d = Math.hypot(x1 - x0, y1 - y0), ms = 0;
            for (float[] q : p) {
                ms += q[2];
                double off = d < 2 ? 0 : Math.abs((x1 - x0) * (y0 - q[1]) - (x0 - q[0]) * (y1 - y0)) / d;
                assertTrue("off the way by " + off, off < 75);
            }
            assertTrue("took " + ms, ms < 2000);
        }
    }

    @Test
    public void noMovementWhenAlreadyThere() {
        assertEquals(1, Hand.path(5, 5, 5, 5, new Random(1)).length);
    }

    @Test
    public void scrollAddsUpAndSlowsDown() {
        for (float dy : new float[] {900, -900, 10, 20000}) {
            float[][] p = Hand.scroll(dy, new Random(2));
            float sum = 0;
            for (float[] q : p) sum += q[0];
            assertEquals(dy, sum, Math.abs(dy) * 0.001);
            assertTrue(Math.abs(p[0][0]) > Math.abs(p[p.length - 1][0]));
        }
    }
}
