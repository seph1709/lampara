package dev.lampara.spike;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Launch smoke tests on the real Android UI framework (Robolectric). Added after the console
 * crashed at launch on a phone: turning on text selection silently made the output buffer
 * non-editable, and the first output from bash hit a null editable buffer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 31) // the Android version of the phone the bug was found on
public class UbuntuActivityLaunchTest {

    /** Launches with an "installed" rootfs, so the shell start and output path run at once. */
    private UbuntuActivity launchInstalled() throws Exception {
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        File root = new File(c.get().getFilesDir(), "ubuntu");
        assertTrue(root.mkdirs() || root.isDirectory());
        assertTrue(new File(root, ".lampara-installed").createNewFile() || true);
        c.setup();
        ShadowLooper.idleMainLooper();
        return c.get();
    }

    @Test
    public void launchesAndShowsOutputWithoutCrashing() throws Exception {
        UbuntuActivity a = launchInstalled();
        callAppend(a, "first line\n");
        callAppend(a, "second line\n");
        ShadowLooper.idleMainLooper();
        TextView output = findOutput(a);
        assertNotNull("output view exists", output);
        assertTrue("output keeps an editable buffer", output.getEditableText() != null);
        assertTrue("output shows appended text", output.getText().toString().contains("second line"));
    }

    @Test
    public void clearThenAppendStillWorks() throws Exception {
        UbuntuActivity a = launchInstalled();
        callAppend(a, "before clear\n");
        ShadowLooper.idleMainLooper();
        findOutput(a).setText("", TextView.BufferType.EDITABLE);
        callAppend(a, "after clear\n");
        ShadowLooper.idleMainLooper();
        assertTrue(findOutput(a).getText().toString().contains("after clear"));
    }

    private static void callAppend(UbuntuActivity a, String s) throws Exception {
        Method m = UbuntuActivity.class.getDeclaredMethod("append", String.class);
        m.setAccessible(true);
        m.invoke(a, s);
    }

    /** The output is the selectable TextView inside the ScrollView. */
    private static TextView findOutput(UbuntuActivity a) {
        return find(a.getWindow().getDecorView());
    }

    private static TextView find(View v) {
        if (v instanceof TextView && ((TextView) v).isTextSelectable()) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i));
                if (t != null) return t;
            }
        }
        return null;
    }
}
