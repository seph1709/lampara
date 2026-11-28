package dev.lampara.spike;

import static org.junit.Assert.assertEquals;

import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.TimeZone;

/** Ubuntu gets the phone's time zone, with or without tzdata installed. */
public class TimeZoneTest {
    private final TimeZone saved = TimeZone.getDefault();

    @After
    public void restore() {
        TimeZone.setDefault(saved);
    }

    @Test
    public void posixOffsetWithoutTzdata() throws Exception {
        File root = Files.createTempDirectory("rootfs").toFile();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Manila"));
        assertEquals("<+08>-8", UbuntuActivity.timeZone(root));
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
        assertEquals("<+0530>-5:30", UbuntuActivity.timeZone(root));
        TimeZone.setDefault(TimeZone.getTimeZone("GMT-03:00"));
        assertEquals("<-03>3", UbuntuActivity.timeZone(root));
    }

    @Test
    public void nameWhenTzdataIsInstalled() throws Exception {
        File root = Files.createTempDirectory("rootfs").toFile();
        File zone = new File(root, "usr/share/zoneinfo/Asia/Manila");
        zone.getParentFile().mkdirs();
        zone.createNewFile();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Manila"));
        assertEquals("Asia/Manila", UbuntuActivity.timeZone(root));
    }
}
