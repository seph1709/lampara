package dev.lampara.spike;

import static org.junit.Assert.assertEquals;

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
import java.util.ArrayList;

/** Shift from the extra keys: characters as on a US keyboard, named keys as xterm sends them. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w393dp-h852dp-xxhdpi")
public class ShiftKeyTest {
    private static View key(UbuntuActivity a, String name) {
        ArrayList<View> found = new ArrayList<>();
        a.getWindow().getDecorView().findViewsWithText(found, name, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        return found.get(0);
    }

    @Test
    public void staysArmedForOneKey() throws Exception {
        ActivityController<UbuntuActivity> c = Robolectric.buildActivity(UbuntuActivity.class);
        File root = new File(c.get().getFilesDir(), "ubuntu");
        root.mkdirs();
        new File(root, ".lampara-installed").createNewFile();
        UbuntuActivity a = c.setup().visible().get();
        ShadowLooper.idleMainLooper();
        a.hideHome();
        ShadowLooper.idleMainLooper();
        View shift = key(a, "Shift");
        for (String next : new String[] {"Slash", "Tab", "Delete", "Up", "Shift"}) {
            shift.performClick();
            assertEquals("Shift, on", shift.getContentDescription());
            (next.equals("Shift") ? shift : key(a, next)).performClick();
            assertEquals(next, "Shift", shift.getContentDescription());
        }
    }

    @Test
    public void characters() {
        String plain = "az/-1`|~ \n\u00e9A", shifted = "AZ?_!~|~ \n\u00c9A";
        for (int i = 0; i < plain.length(); i++) assertEquals(shifted.charAt(i), Keys.shifted(plain.charAt(i)));
    }

    @Test
    public void namedKeys() {
        assertEquals("\033[Z", TerminalView.shifted("\t"));
        assertEquals("\033[1;2A", TerminalView.shifted("\033[A"));
        assertEquals("\033[1;2A", TerminalView.shifted("\033OA")); // application cursor keys
        assertEquals("\033[3;2~", TerminalView.shifted("\033[3~"));
        assertEquals("\033[15;2~", TerminalView.shifted("\033[15~"));
        for (String same : new String[] {"\r", "\u007f", "\033"}) assertEquals(same, TerminalView.shifted(same));
    }
}
