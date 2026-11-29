package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/** Selection text: words, wrapped lines, padding, and lines that moved into the scrollback. */
public class SelectionTest {
    private static TerminalEmulator term(int rows, int cols, String text) {
        TerminalEmulator t = new TerminalEmulator(rows, cols, 100, b -> { });
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        t.append(b, 0, b.length);
        return t;
    }

    private static String word(TerminalEmulator t, int line, int col) {
        TerminalEmulator.Row r = t.line(line);
        int[] w = TerminalEmulator.wordAt(r, col);
        return t.textBetween(t.scrolledTotal() + line, w[0], t.scrolledTotal() + line, w[1]);
    }

    @Test
    public void longPressSelectsPathsAndUrlsWhole() {
        TerminalEmulator t = term(4, 60, "cat /etc/apt/sources.list, then https://ubuntu.com/x?a=1.\r\n");
        assertEquals("/etc/apt/sources.list", word(t, 0, 8));
        assertEquals("https://ubuntu.com/x?a=1", word(t, 0, 40));
        assertEquals("cat", word(t, 0, 1));
    }

    @Test
    public void wideCharactersSelectAsOneCell() {
        TerminalEmulator t = term(2, 20, "a 日本語 b\r\n");
        assertEquals("日本語", word(t, 0, 3)); // on a wide character's second half
    }

    @Test
    public void linesJoinWithNewlinesAndDropPadding() {
        TerminalEmulator t = term(5, 20, "first   \r\nsecond\r\nthird\r\n");
        long base = t.scrolledTotal();
        assertEquals("first\nsecond\nthi", t.textBetween(base, 0, base + 2, 2));
        assertEquals("rst\nsec", t.textBetween(base, 2, base + 1, 2));
    }

    @Test
    public void aWrappedLineCopiesAsOne() {
        TerminalEmulator t = term(4, 10, "abcdefghijklmnop\r\nnext\r\n");
        long base = t.scrolledTotal();
        assertEquals("abcdefghijklmnop\nnext", t.textBetween(base, 0, base + 2, 9));
    }

    @Test
    public void selectionStaysOnItsTextWhileOutputScrolls() {
        TerminalEmulator t = term(3, 20, "keep me\r\n");
        long line = t.scrolledTotal();          // absolute line of "keep me"
        byte[] more = "1\r\n2\r\n3\r\n4\r\n".getBytes(StandardCharsets.UTF_8);
        t.append(more, 0, more.length);          // "keep me" is now in the scrollback
        assertEquals("keep me", t.textBetween(line, 0, line, 19));
        assertEquals("keep me", t.lineAt(line).text());
    }

    @Test
    public void linesBeyondTheScrollbackAreGone() {
        TerminalEmulator t = new TerminalEmulator(2, 10, 3, b -> { });
        long first = t.scrolledTotal();
        byte[] b = "a\r\nb\r\nc\r\nd\r\ne\r\nf\r\ng\r\n".getBytes(StandardCharsets.UTF_8);
        t.append(b, 0, b.length);
        assertNull(t.lineAt(first));
        assertEquals("d\ne\nf\ng", t.textBetween(t.firstLine(), 0, t.lastLine() - 1, 9));
    }

    @Test
    public void aTapIsAClickWhereTheProgramAskedForTheMouse() {
        assertEquals("\033[<0;5;3M\033[<0;5;3m", TerminalEmulator.mouseClick(true, 5, 3));
        assertEquals("\033[M" + (char) 32 + (char) 37 + (char) 35 + "\033[M" + (char) 35 + (char) 37 + (char) 35,
                TerminalEmulator.mouseClick(false, 5, 3));
    }

    @Test
    public void aTapFindsTheLinkUnderIt() {
        TerminalEmulator t = term(4, 30, "see https://claude.ai/login?code=ab12, then\r\n");
        long l = t.scrolledTotal();
        assertEquals("https://claude.ai/login?code=ab12", t.urlAt(l, 10));
        assertNull("not on a link", t.urlAt(l, 1));
    }

    @Test
    public void aWrappedLinkIsFoundWhole() {
        TerminalEmulator t = term(4, 20, "go https://example.com/a/very/long/path ok\r\n");
        long l = t.scrolledTotal();
        String expected = "https://example.com/a/very/long/path";
        assertEquals(expected, t.urlAt(l, 5));
        assertEquals("from its second line", expected, t.urlAt(l + 1, 3));
    }

    @Test
    public void openRequestsNeedTheSessionToken() {
        String[] opened = {null};
        TerminalEmulator t = new TerminalEmulator(4, 40, 10, new TerminalEmulator.Client() {
            @Override public void reply(byte[] b) { }
            @Override public void onOpenRequest(String target) { opened[0] = target; }
        });
        t.setOpenToken("s3cret");
        byte[] forged = "\033]7701;open;guess;https://evil.example\007".getBytes(StandardCharsets.UTF_8);
        t.append(forged, 0, forged.length);
        assertNull("a request without the token is ignored", opened[0]);
        byte[] real = "\033]7701;open;s3cret;https://claude.ai\007".getBytes(StandardCharsets.UTF_8);
        t.append(real, 0, real.length);
        assertEquals("https://claude.ai", opened[0]);
    }
}
