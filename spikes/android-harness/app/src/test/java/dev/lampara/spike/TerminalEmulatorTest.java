package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The terminal emulator against a mature one. Real programs (vim, less, nano, top, htop, bash,
 * a colour/Unicode/cursor script) were recorded on a real pty under Lampara's loader
 * (spikes/terminal/record.py); tmux replayed the same bytes at the same size for the reference
 * screen (spikes/terminal/reference.sh). The emulator must produce the same text on screen.
 */
public class TerminalEmulatorTest {

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = TerminalEmulatorTest.class.getResourceAsStream("/terminal/" + name)) {
            if (in == null) throw new IOException("missing test resource " + name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** Lines without trailing spaces, without trailing empty lines. */
    private static String normalize(String screen) {
        List<String> lines = new ArrayList<>();
        for (String l : screen.split("\n", -1)) lines.add(l.replaceAll(" +$", ""));
        while (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);
        return String.join("\n", lines);
    }

    private static TerminalEmulator replay(byte[] bytes, List<String> replies) {
        TerminalEmulator t = new TerminalEmulator(24, 80, 1000, b -> replies.add(new String(b, StandardCharsets.UTF_8)));
        // Fed in uneven chunks, as reads from a pty arrive: escape sequences and UTF-8
        // characters are split across them.
        for (int i = 0; i < bytes.length; ) {
            int n = Math.min(bytes.length - i, 1 + (i * 7) % 61);
            t.append(bytes, i, n);
            i += n;
        }
        return t;
    }

    private void matchesTmux(String scene) throws IOException {
        List<String> replies = new ArrayList<>();
        TerminalEmulator t = replay(resource(scene + ".bin"), replies);
        String expected = normalize(new String(resource(scene + ".screen"), StandardCharsets.UTF_8));
        String actual = normalize(t.screenText());
        if (scene.equals("colors")) {
            // tmux's capture prints DEC line-drawing cells as their raw letters.
            actual = actual.replace("┌────┐", "lqqqqk").replace("│    │", "x    x").replace("└────┘", "mqqqqj");
        }
        assertEquals(scene + " screen differs from tmux", expected, actual);
    }

    @Test public void vim() throws IOException { matchesTmux("vim"); }
    @Test public void less() throws IOException { matchesTmux("less"); }
    @Test public void nano() throws IOException { matchesTmux("nano"); }
    @Test public void top() throws IOException { matchesTmux("top"); }
    @Test public void htop() throws IOException { matchesTmux("htop"); }
    @Test public void bash() throws IOException { matchesTmux("bash"); }
    @Test public void colorsUnicodeAndCursor() throws IOException { matchesTmux("colors"); }

    @Test
    public void answersQueriesProgramsWaitFor() throws IOException {
        List<String> replies = new ArrayList<>();
        replay(resource("vim.bin"), replies);
        String all = String.join("", replies);
        assertTrue("cursor position report", all.matches("(?s).*\\033\\[\\d+;\\d+R.*"));
        assertTrue("background colour (OSC 11)", all.contains("\033]11;rgb:"));
    }

    @Test
    public void colorsAndAttributesAreKept() {
        TerminalEmulator t = new TerminalEmulator(5, 20, 10, b -> { });
        t.append("\033[1;38;5;196mR\033[0;38;2;1;2;3;48;5;4mG\033[7mI\033[0m.");
        TerminalEmulator.Row r = t.line(0);
        assertEquals(196, TerminalEmulator.fg(r.st[0]));
        assertTrue((r.st[0] & TerminalEmulator.BOLD) != 0);
        assertEquals(TerminalEmulator.RGB | (1 << 16) | (2 << 8) | 3, TerminalEmulator.fg(r.st[1]));
        assertEquals(4, TerminalEmulator.bg(r.st[1]));
        assertTrue((r.st[2] & TerminalEmulator.INVERSE) != 0);
        assertEquals(TerminalEmulator.PLAIN, r.st[3]);
    }

    @Test
    public void alternateScreenRestoresTheShell() {
        TerminalEmulator t = new TerminalEmulator(5, 20, 10, b -> { });
        t.append("$ vim\r\n");
        t.append("\033[?1049h\033[2J\033[Hfull screen app");
        assertTrue(t.onAltScreen());
        t.append("\033[?1049l");
        assertEquals("$ vim", t.screenText().split("\n")[0]);
    }

    @Test
    public void scrollbackKeepsLinesThatLeaveTheScreen() {
        TerminalEmulator t = new TerminalEmulator(3, 10, 100, b -> { });
        for (int i = 0; i < 10; i++) t.append("line " + i + "\r\n");
        assertEquals(8, t.scrollbackSize());
        assertEquals("line 0", t.line(-8).text());
        assertEquals("line 7", t.line(-1).text());
    }

    @Test
    public void resizeKeepsTheCursorLine() {
        TerminalEmulator t = new TerminalEmulator(10, 20, 100, b -> { });
        for (int i = 0; i < 9; i++) t.append("l" + i + "\r\n");
        t.append("$ prompt");
        t.resize(4, 20);
        assertEquals("$ prompt", t.line(t.cursorY()).text());
    }

    @Test
    public void shellIntegrationMarks() {
        List<String> seen = new ArrayList<>();
        TerminalEmulator t = new TerminalEmulator(5, 20, 10, new TerminalEmulator.Client() {
            @Override public void reply(byte[] b) { }
            @Override public void onDirectory(String p) { seen.add("dir " + p); }
            @Override public void onCommandDone(int s) { seen.add("done " + s); }
        });
        t.append("\033]7;file://localhost/root/my%20dir\007\033]133;D;2\007");
        assertEquals(List.of("dir /root/my dir", "done 2"), seen);
        assertEquals("", t.screenText().trim());
    }
}
