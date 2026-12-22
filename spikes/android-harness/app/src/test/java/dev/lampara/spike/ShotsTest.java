package dev.lampara.spike;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;

/** Renders screens to PNG for review (not an assertion). */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w393dp-h852dp-xxhdpi")
public class ShotsTest {
    private UbuntuActivity launch(boolean dark, String... installed) throws Exception {
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        c.get().getSharedPreferences("lampara", 0).edit().putBoolean("dark_theme", dark).commit();
        for (String id : installed) {
            File root = new File(c.get().getFilesDir(), id);
            root.mkdirs();
            new File(root, ".lampara-installed").createNewFile();
        }
        new File(c.get().getFilesDir(), "ubuntu/usr/bin").mkdirs();
        new File(c.get().getFilesDir(), "ubuntu/usr/bin/docker").createNewFile();
        c.setup().visible();
        ShadowLooper.idleMainLooper();
        return c.get();
    }

    private static void shot(UbuntuActivity a, String name) throws Exception {
        View v = a.getWindow().getDecorView();
        v.measure(View.MeasureSpec.makeMeasureSpec(1179, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2556, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1179, 2556);
        Bitmap b = Bitmap.createBitmap(1179, 2556, Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        File out = new File(System.getProperty("user.dir"), "build/shots/" + name + ".png");
        out.getParentFile().mkdirs();
        try (FileOutputStream f = new FileOutputStream(out)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, f);
        }
    }

    @Test
    public void home() throws Exception {
        UbuntuActivity a = launch(false, "ubuntu", "debian", "kali");
        shot(a, "home-light");
        a.hideHome();
        a.session().emulator.append("\033[33mroot@ubuntu\033[0m ~ # docker compose up -d\r\n\033[32m✔\033[0m Container n8n-n8n-1  Started\r\n".getBytes("UTF-8"), 0, 90);
        ShadowLooper.idleMainLooper();
        shot(a, "terminal-light");
    }

    @Test
    public void homeDark() throws Exception {
        UbuntuActivity a = launch(true, "ubuntu", "kali");
        shot(a, "home-dark");
        a.hideHome();
        ShadowLooper.idleMainLooper();
        shot(a, "terminal-dark");
        java.util.ArrayList<View> shift = new java.util.ArrayList<>();
        a.getWindow().getDecorView().findViewsWithText(shift, "Shift", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        shift.get(0).performClick();
        shot(a, "terminal-dark-shift");
    }

    @Test
    public void firstRun() throws Exception {
        UbuntuActivity a = launch(false);
        shot(a, "home-first-run");
    }
}
