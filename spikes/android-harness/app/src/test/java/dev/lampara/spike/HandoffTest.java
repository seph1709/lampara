package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.NotificationManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.View;
import android.widget.LinearLayout;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A script's question reaches the person, and the answer reaches the script. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w852dp-h393dp-land-xxhdpi")
public class HandoffTest {
    private Activity a;
    private NotificationManager nm;

    @Before
    public void setUp() {
        a = Robolectric.buildActivity(Activity.class).setup().get();
        nm = a.getSystemService(NotificationManager.class);
        Shadows.shadowOf(nm).setNotificationsEnabled(true);
        Handoff.context = a.getApplicationContext();
    }

    @After
    public void tearDown() {
        Handoff.answer(false);
        Handoff.context = null;
    }

    private static CompletableFuture<String> ask(String m, long seconds) throws Exception {
        CompletableFuture<String> f = CompletableFuture.supplyAsync(() -> Handoff.ask(m, seconds));
        for (int i = 0; i < 200 && Handoff.message() == null && !f.isDone(); i++) Thread.sleep(10);
        return f;
    }

    private int notifications() {
        return Shadows.shadowOf(nm).size();
    }

    @Test
    public void doneAndCantAnswerTheScript() throws Exception {
        for (int button = 1; button <= 2; button++) {
            LinearLayout bar = Handoff.bar(a, () -> {});
            Handoff.refresh(bar);
            assertEquals(View.GONE, bar.getVisibility());
            CompletableFuture<String> f = ask("Please pass the site's check, then tap Done", 20);
            assertEquals(1, notifications());
            Handoff.refresh(bar);
            assertEquals(View.VISIBLE, bar.getVisibility());
            if (button == 2) picture(bar);
            bar.getChildAt(button).performClick();
            assertEquals(button == 2 ? "ok done" : "error the user could not do it", f.get(5, TimeUnit.SECONDS));
            assertEquals(0, notifications());
            assertNull(Handoff.message());
        }
    }

    @Test
    public void endsWithoutAnAnswerAndTakesOneQuestionAtATime() throws Exception {
        CompletableFuture<String> f = ask("first", 1);
        assertTrue(Handoff.ask("second", 1).startsWith("error another question"));
        assertEquals("error no answer in 1 seconds", f.get(5, TimeUnit.SECONDS));
        assertEquals(0, notifications());
    }

    @Test
    public void saysWhenItCannotAsk() {
        Shadows.shadowOf(nm).setNotificationsEnabled(false);
        assertTrue(Handoff.ask("x", 1).startsWith("error notifications are off"));
        Handoff.context = null;
        assertTrue(Handoff.ask("x", 1).startsWith("error no terminal"));
    }

    private static void picture(View v) throws Exception {
        v.measure(View.MeasureSpec.makeMeasureSpec(2556, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(1179, View.MeasureSpec.AT_MOST));
        v.layout(0, 0, v.getMeasuredWidth(), v.getMeasuredHeight());
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.LTGRAY);
        v.draw(new Canvas(b));
        java.io.File out = new java.io.File(System.getProperty("user.dir"), "build/shots/handoff.png");
        out.getParentFile().mkdirs();
        try (java.io.FileOutputStream f = new java.io.FileOutputStream(out)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, f);
        }
    }
}
