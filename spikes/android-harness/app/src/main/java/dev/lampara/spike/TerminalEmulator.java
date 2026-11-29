package dev.lampara.spike;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * An xterm-compatible terminal: turns the bytes a program writes into a grid of styled cells.
 * Pure Java (no Android), so it is tested on the desktop with recorded program output.
 *
 * <p>Covers what full-screen and line programs use: UTF-8 with wide and combining characters,
 * cursor movement and addressing, erase and insert/delete of characters and lines, scroll
 * regions, the alternate screen (vim, less, htop, top, nano, Claude Code), SGR attributes with
 * 16, 256 and 24-bit colours, DEC special graphics (line drawing), tab stops, autowrap with
 * the pending-wrap rule, origin mode, application cursor keys, bracketed paste, device status
 * and attribute reports, colour queries (OSC 10/11), the window title (OSC 0/2), the working
 * directory (OSC 7) and command status (OSC 133).
 */
final class TerminalEmulator {
    /** What the emulator reports back. All calls happen on the thread that calls {@link #append}. */
    interface Client {
        /** Bytes for the program (answers to queries). */
        void reply(byte[] bytes);

        default void onTitle(String title) {}

        default void onBell() {}

        /** OSC 7: the shell's working directory (a path). */
        default void onDirectory(String path) {}

        /** OSC 133;D: a command finished with this exit status. */
        default void onCommandDone(int status) {}

        /** OSC 133;C[;command]: a command started (its output follows); its text if the shell said. */
        default void onCommandStart(String command) {}

        /**
         * OSC 7701;open;TOKEN;TARGET from lampara-open (xdg-open, $BROWSER): open a URL or a
         * guest file in an Android app. Delivered only with the session's token (see
         * {@link #setOpenToken}): text a program merely prints cannot open anything.
         */
        default void onOpenRequest(String target) {}
    }

    /** The secret lampara-open must present (LAMPARA_TOKEN in the session's environment). */
    private String openToken;

    void setOpenToken(String token) {
        openToken = token;
    }

    // ---------------------------------------------------------------- cells and styles
    //
    // A cell is a code point (0: blank; WIDE_TAIL: the right half of a wide character) and a
    // style packed in a long: foreground (bits 0-24), background (25-49), attributes (50+).
    // A colour is a palette index 0-255, DEFAULT (256), or 24-bit RGB with bit 24 set.

    static final int WIDE_TAIL = -1;
    static final int DEFAULT = 256;
    static final int RGB = 1 << 24;
    static final long BOLD = 1L << 50, DIM = 1L << 51, ITALIC = 1L << 52, UNDERLINE = 1L << 53,
            BLINK = 1L << 54, INVERSE = 1L << 55, INVISIBLE = 1L << 56, STRIKE = 1L << 57;
    private static final long COLOR_MASK = (1L << 25) - 1;
    static final long PLAIN = style(DEFAULT, DEFAULT, 0);

    static long style(int fg, int bg, long attrs) {
        return (fg & COLOR_MASK) | ((bg & COLOR_MASK) << 25) | attrs;
    }

    static int fg(long s) {
        return (int) (s & COLOR_MASK);
    }

    static int bg(long s) {
        return (int) ((s >>> 25) & COLOR_MASK);
    }

    static long attrs(long s) {
        return s & ~((1L << 50) - 1);
    }

    /** One line of cells. */
    static final class Row {
        final int[] cp;
        final long[] st;
        /** The line continues on the next one (autowrap), for copying text without breaks. */
        boolean wrapped;

        Row(int cols, long fill) {
            cp = new int[cols];
            st = new long[cols];
            Arrays.fill(st, fill);
        }

        Row resized(int cols) {
            Row r = new Row(cols, PLAIN);
            int n = Math.min(cols, cp.length);
            System.arraycopy(cp, 0, r.cp, 0, n);
            System.arraycopy(st, 0, r.st, 0, n);
            if (n > 0 && r.cp[n - 1] != 0 && n < cp.length && cp[n] == WIDE_TAIL) r.cp[n - 1] = 0;
            r.wrapped = wrapped;
            return r;
        }

        String text() {
            StringBuilder b = new StringBuilder();
            for (int c : cp) {
                if (c == WIDE_TAIL) continue;
                b.appendCodePoint(c == 0 ? ' ' : c);
            }
            int end = b.length();
            while (end > 0 && b.charAt(end - 1) == ' ') end--;
            b.setLength(end);
            return b.toString();
        }
    }

    // ---------------------------------------------------------------- state

    private final Client client;
    private int rows, cols;
    private Row[] main, alt, screen;
    private final ArrayDeque<Row> scrollback = new ArrayDeque<>();
    private final int maxScrollback;
    private boolean onAlt;

    private int x, y;
    private boolean pendingWrap;
    private long cur = PLAIN;
    private int top, bottom; // scroll region, inclusive
    private boolean originMode, autowrap = true, insertMode, cursorVisible = true;
    private boolean appCursorKeys, appKeypad, bracketedPaste, reverseVideo;
    private int mouseMode; // 0 off, 1000, 1002, 1003
    private boolean mouseSgr;
    private boolean[] tabs;
    private boolean lineDrawingG0, lineDrawingG1, shiftOut;
    private int lastPrinted = ' ';

    // Saved cursor (DECSC), one per screen.
    private final int[] savedPos = new int[4];
    private final long[] savedStyle = new long[2];
    private final boolean[] savedOrigin = new boolean[2], savedLineDrawing = new boolean[2];

    /** Total lines that ever scrolled off (scrollback changes even when its size is capped). */
    private long scrolledTotal;
    private String title = "";

    TerminalEmulator(int rows, int cols, int maxScrollback, Client client) {
        this.client = client;
        this.maxScrollback = maxScrollback;
        this.rows = Math.max(1, rows);
        this.cols = Math.max(1, cols);
        main = blank(this.rows, this.cols);
        alt = blank(this.rows, this.cols);
        screen = main;
        top = 0;
        bottom = this.rows - 1;
        resetTabs();
    }

    private static Row[] blank(int rows, int cols) {
        Row[] r = new Row[rows];
        for (int i = 0; i < rows; i++) r[i] = new Row(cols, PLAIN);
        return r;
    }

    private void resetTabs() {
        tabs = new boolean[cols];
        for (int i = 8; i < cols; i += 8) tabs[i] = true;
    }

    // ---------------------------------------------------------------- queries for the view

    int rows() { return rows; }
    int cols() { return cols; }
    int cursorX() { return Math.min(x, cols - 1); }
    int cursorY() { return y; }
    boolean cursorVisible() { return cursorVisible; }
    boolean onAltScreen() { return onAlt; }
    boolean appCursorKeys() { return appCursorKeys; }
    boolean bracketedPaste() { return bracketedPaste; }
    boolean reverseVideo() { return reverseVideo; }
    int mouseMode() { return mouseMode; }
    boolean mouseSgr() { return mouseSgr; }
    String title() { return title; }
    int scrollbackSize() { return onAlt ? 0 : scrollback.size(); }
    long scrolledTotal() { return scrolledTotal; }

    /** xterm's encoding of a left click at 1-based (col, row): SGR (1006), or the classic one. */
    static String mouseClick(boolean sgr, int col, int row) {
        if (sgr) return "\033[<0;" + col + ";" + row + "M\033[<0;" + col + ";" + row + "m";
        // Classic: 32 + button, 32 + col, 32 + row; release is button 3. Cells past 223 cannot
        // be encoded there, so they are clamped (programs that need more ask for SGR).
        char c = (char) (32 + Math.min(col, 223)), r = (char) (32 + Math.min(row, 223));
        return "\033[M" + (char) 32 + c + r + "\033[M" + (char) (32 + 3) + c + r;
    }

    // ---------------------------------------------------------------- selection

    /**
     * Absolute line numbers, for a selection that stays on its text while output scrolls:
     * {@code scrolledTotal() + i} for {@link #line(int) line(i)}. The oldest line still held is
     * {@link #firstLine()}, the screen's last {@link #lastLine()}.
     */
    long firstLine() { return scrolledTotal - scrollbackSize(); }

    long lastLine() { return scrolledTotal + rows - 1; }

    /** The row at absolute line {@code abs}, or null once it has left the scrollback. */
    Row lineAt(long abs) {
        long i = abs - scrolledTotal;
        if (i < -scrollbackSize() || i >= rows) return null;
        return line((int) i);
    }

    /**
     * The text from (l0, c0) to (l1, c1) inclusive, in absolute lines: trailing blanks of each
     * line dropped, a newline between lines except where a line wrapped onto the next (so a long
     * command or URL copies as one line). One pass over the scrollback, so selecting all of it
     * stays fast.
     */
    String textBetween(long l0, int c0, long l1, int c1) {
        StringBuilder b = new StringBuilder();
        long abs = firstLine();
        if (!onAlt) {
            for (Row r : scrollback) appendSelected(b, r, abs++, l0, c0, l1, c1);
        }
        for (Row r : screen) appendSelected(b, r, abs++, l0, c0, l1, c1);
        return b.toString();
    }

    private void appendSelected(StringBuilder b, Row r, long abs, long l0, int c0, long l1, int c1) {
        if (abs < l0 || abs > l1) return;
        int from = abs == l0 ? Math.max(0, c0) : 0;
        int to = abs == l1 ? Math.min(r.cp.length - 1, c1) : r.cp.length - 1;
        int start = b.length();
        for (int c = from; c <= to; c++) {
            int cp = r.cp[c];
            if (cp == WIDE_TAIL) continue;
            b.appendCodePoint(cp == 0 ? ' ' : cp);
        }
        boolean toEnd = to == r.cp.length - 1;
        // Blanks after the text are padding, not content (unless the line wrapped through them).
        if (!(toEnd && r.wrapped)) {
            int end = b.length();
            while (end > start && b.charAt(end - 1) == ' ') end--;
            b.setLength(end);
        }
        if (abs < l1 && !r.wrapped) b.append('\n');
    }

    private static final java.util.regex.Pattern URL = java.util.regex.Pattern.compile(
            "(?:https?|ftp|file)://[^\\s<>\"'`]+|www\\.[^\\s<>\"'`]+");

    /**
     * The URL under cell (abs, col), joining lines the terminal wrapped (a long URL spans
     * several), or null. Trailing sentence punctuation and an unmatched closing bracket are
     * not part of it.
     */
    String urlAt(long abs, int col) {
        long first = abs, last = abs;
        Row r;
        while ((r = lineAt(first - 1)) != null && r.wrapped) first--;
        while ((r = lineAt(last)) != null && r.wrapped && lineAt(last + 1) != null) last++;
        StringBuilder text = new StringBuilder();
        int at = -1;
        for (long l = first; l <= last; l++) {
            Row row = lineAt(l);
            if (row == null) break;
            for (int c = 0; c < row.cp.length; c++) {
                if (l == abs && c == col) at = text.length();
                int cp = row.cp[c];
                if (cp == WIDE_TAIL) continue;
                text.appendCodePoint(cp == 0 ? ' ' : cp);
            }
        }
        if (at < 0) return null;
        java.util.regex.Matcher m = URL.matcher(text);
        while (m.find()) {
            int start = m.start(), end = m.end();
            while (end > start && ".,;:!?".indexOf(text.charAt(end - 1)) >= 0) end--;
            String url = text.substring(start, end);
            if (url.endsWith(")") && url.indexOf('(') < 0) url = url.substring(0, url.length() - 1);
            if (at >= start && at < start + url.length()) return url.startsWith("www.") ? "https://" + url : url;
        }
        return null;
    }

    /** Characters that belong to a word for long-press selection: paths, URLs, flags, hashes. */
    static boolean wordChar(int cp) {
        if (cp == 0 || cp == ' ' || cp == WIDE_TAIL) return false;
        if (Character.isLetterOrDigit(cp)) return true;
        return "-_./~:@%+=#?&*$!,".indexOf(cp) >= 0 || cp > 0x7f;
    }

    /** The [start, end] columns of the word at {@code col} on {@code r} (the cell alone if blank). */
    static int[] wordAt(Row r, int col) {
        int n = r.cp.length;
        col = Math.max(0, Math.min(n - 1, col));
        if (r.cp[col] == WIDE_TAIL && col > 0) col--;
        if (!wordChar(r.cp[col])) {
            int end = col + 1 < n && r.cp[col + 1] == WIDE_TAIL ? col + 1 : col;
            return new int[] {col, end};
        }
        int s = col, e = col;
        while (s > 0 && (wordChar(r.cp[s - 1]) || r.cp[s - 1] == WIDE_TAIL)) s--;
        while (e + 1 < n && (wordChar(r.cp[e + 1]) || r.cp[e + 1] == WIDE_TAIL)) e++;
        // A trailing sentence mark is not part of a path or URL.
        while (e > s && ".,:!?".indexOf(r.cp[e]) >= 0) e--;
        return new int[] {s, e};
    }

    /**
     * Line {@code i} of the combined view: negative values reach into scrollback (-1 is the
     * newest scrolled-off line), 0..rows-1 the screen.
     */
    Row line(int i) {
        if (i >= 0) return screen[i];
        int n = scrollback.size() + i;
        if (onAlt || n < 0) return null;
        // ArrayDeque has no index access; scrollback is read for drawing only a screenful at a
        // time, so iterate from the nearer end.
        int k = 0;
        if (n < scrollback.size() / 2) {
            for (Row r : scrollback) { if (k++ == n) return r; }
        } else {
            k = scrollback.size() - 1;
            java.util.Iterator<Row> it = scrollback.descendingIterator();
            while (it.hasNext()) { Row r = it.next(); if (k-- == n) return r; }
        }
        return null;
    }

    /** The screen as text, one line per row (tests and copy). */
    String screenText() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < rows; i++) {
            if (i > 0) b.append('\n');
            b.append(screen[i].text());
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- resize

    void resize(int newRows, int newCols) {
        newRows = Math.max(1, newRows);
        newCols = Math.max(1, newCols);
        if (newRows == rows && newCols == cols) return;
        // Keep the cursor's line on screen: lines above it leave for scrollback first.
        if (newRows < rows) {
            int excess = Math.max(0, y - (newRows - 1));
            for (int i = 0; i < excess; i++) pushScrollback(main[i]);
            main = shift(main, excess, newRows);
            alt = shift(alt, Math.max(0, y - (newRows - 1)), newRows);
            y -= excess;
        } else if (newRows > rows) {
            main = grow(main, newRows);
            alt = grow(alt, newRows);
        }
        for (int i = 0; i < newRows; i++) {
            if (main[i].cp.length != newCols) main[i] = main[i].resized(newCols);
            if (alt[i].cp.length != newCols) alt[i] = alt[i].resized(newCols);
        }
        rows = newRows;
        cols = newCols;
        screen = onAlt ? alt : main;
        top = 0;
        bottom = rows - 1;
        x = Math.min(x, cols - 1);
        y = Math.min(Math.max(y, 0), rows - 1);
        pendingWrap = false;
        resetTabs();
    }

    private Row[] shift(Row[] old, int drop, int n) {
        Row[] r = new Row[n];
        for (int i = 0; i < n; i++) {
            int from = i + drop;
            r[i] = from < old.length ? old[from] : new Row(cols, PLAIN);
        }
        return r;
    }

    private Row[] grow(Row[] old, int n) {
        Row[] r = Arrays.copyOf(old, n);
        for (int i = old.length; i < n; i++) r[i] = new Row(cols, PLAIN);
        return r;
    }

    // ---------------------------------------------------------------- input: bytes

    private int utf8Need, utf8Cp, utf8Min;

    /** Feeds program output. */
    void append(byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) {
            int v = b[i] & 0xff;
            if (utf8Need > 0) {
                if ((v & 0xc0) == 0x80) {
                    utf8Cp = (utf8Cp << 6) | (v & 0x3f);
                    if (--utf8Need == 0) {
                        int c = utf8Cp;
                        if (c < utf8Min || c > 0x10ffff || (c >= 0xd800 && c <= 0xdfff)) c = 0xfffd;
                        process(c);
                    }
                    continue;
                }
                utf8Need = 0;
                process(0xfffd); // truncated sequence; then handle this byte afresh
            }
            if (v < 0x80) process(v);
            else if ((v & 0xe0) == 0xc0) { utf8Need = 1; utf8Cp = v & 0x1f; utf8Min = 0x80; }
            else if ((v & 0xf0) == 0xe0) { utf8Need = 2; utf8Cp = v & 0x0f; utf8Min = 0x800; }
            else if ((v & 0xf8) == 0xf0) { utf8Need = 3; utf8Cp = v & 0x07; utf8Min = 0x10000; }
            else process(0xfffd);
        }
    }

    void append(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        append(b, 0, b.length);
    }

    // ---------------------------------------------------------------- parser

    private static final int GROUND = 0, ESC = 1, ESC_INTER = 2, CSI = 3, OSC = 4, IGNORE_ST = 5, OSC_ESC = 6, IGNORE_ESC = 7;
    private int state = GROUND;
    private final int[] params = new int[32];
    private int nparams;
    private boolean paramStarted;
    private final boolean[] sub = new boolean[32]; // parameter introduced by ':' (SGR sub-params)
    private char csiPrivate; // '?', '>', '=' or 0
    private final StringBuilder inter = new StringBuilder();
    private final StringBuilder osc = new StringBuilder();

    private void process(int c) {
        switch (state) {
            case GROUND: ground(c); break;
            case ESC: esc(c); break;
            case ESC_INTER: escInter(c); break;
            case CSI: csi(c); break;
            case OSC:
                if (c == 0x07) { oscDone(); state = GROUND; }
                else if (c == 0x1b) state = OSC_ESC;
                else if (osc.length() < 4096) osc.appendCodePoint(c);
                break;
            case OSC_ESC:
                if (c == '\\') { oscDone(); state = GROUND; }
                else { oscDone(); state = ESC; esc(c); }
                break;
            case IGNORE_ST:
                if (c == 0x1b) state = IGNORE_ESC;
                else if (c == 0x07) state = GROUND;
                break;
            case IGNORE_ESC:
                state = c == '\\' ? GROUND : IGNORE_ST;
                break;
            default: state = GROUND;
        }
    }

    private void ground(int c) {
        if (c < 0x20 || c == 0x7f) { control(c); return; }
        print(c);
    }

    private void control(int c) {
        switch (c) {
            case 0x07: client.onBell(); break;
            case 0x08: if (x > 0) { x = Math.min(x, cols - 1) - (pendingWrap ? 0 : 1); if (x < 0) x = 0; } pendingWrap = false; break;
            case 0x09: tab(1); break;
            case 0x0a: case 0x0b: case 0x0c: lineFeed(); break;
            case 0x0d: x = 0; pendingWrap = false; break;
            case 0x0e: shiftOut = true; break;
            case 0x0f: shiftOut = false; break;
            case 0x1b: state = ESC; inter.setLength(0); break;
            default: break; // NUL, ENQ, DEL and others: ignored, as xterm does
        }
    }

    private void esc(int c) {
        state = GROUND;
        switch (c) {
            case '[': state = CSI; nparams = 0; paramStarted = false; csiPrivate = 0; inter.setLength(0); Arrays.fill(params, 0); Arrays.fill(sub, false); break;
            case ']': state = OSC; osc.setLength(0); break;
            case 'P': case 'X': case '^': case '_': state = IGNORE_ST; break; // DCS, SOS, PM, APC
            case '(': case ')': case '*': case '+': case '#': case ' ': case '%':
                inter.setLength(0); inter.append((char) c); state = ESC_INTER; break;
            case '7': saveCursor(); break;
            case '8': restoreCursor(); break;
            case 'D': lineFeed(); break;                  // IND
            case 'E': x = 0; pendingWrap = false; lineFeed(); break; // NEL
            case 'H': if (x < cols) tabs[x] = true; break; // HTS
            case 'M': reverseIndex(); break;              // RI
            case 'c': reset(); break;                     // RIS
            case '=': appKeypad = true; break;
            case '>': appKeypad = false; break;
            case '\\': break;                             // stray ST
            default: break;
        }
    }

    private void escInter(int c) {
        state = GROUND;
        char i = inter.charAt(0);
        if (i == '(') lineDrawingG0 = c == '0';
        else if (i == ')') lineDrawingG1 = c == '0';
        else if (i == '#' && c == '8') { // DECALN: fill with E
            for (Row r : screen) { Arrays.fill(r.cp, 'E'); Arrays.fill(r.st, PLAIN); }
        }
    }

    private void csi(int c) {
        if (c >= '0' && c <= '9') {
            if (nparams == 0) nparams = 1;
            int i = nparams - 1;
            if (i < params.length) params[i] = Math.min(params[i] * 10 + (c - '0'), 100000);
            paramStarted = true;
            return;
        }
        if (c == ';' || c == ':') {
            if (nparams == 0) nparams = 1;
            if (nparams < params.length) { sub[nparams] = c == ':'; nparams++; }
            return;
        }
        if (c >= 0x3c && c <= 0x3f) { if (!paramStarted && nparams == 0) csiPrivate = (char) c; return; }
        if (c >= 0x20 && c <= 0x2f) { inter.append((char) c); return; }
        if (c < 0x20) { control(c); return; } // controls inside CSI act immediately
        state = GROUND;
        if (c >= 0x40 && c <= 0x7e) dispatch((char) c);
    }

    private int p(int i, int def) {
        return i < nparams && params[i] != 0 ? params[i] : def;
    }

    private void dispatch(char f) {
        if (csiPrivate == '?') { decPrivate(f); return; }
        if (csiPrivate == '>') {
            if (f == 'c') reply("\033[>1;10;0c");
            return;
        }
        if (inter.length() > 0) {
            if (inter.charAt(0) == ' ' && f == 'q') return; // DECSCUSR cursor shape: drawn as a block
            if (inter.charAt(0) == '!' && f == 'p') { softReset(); return; }
            return;
        }
        switch (f) {
            case '@': insertChars(p(0, 1)); break;
            case 'A': moveY(-p(0, 1)); break;
            case 'B': case 'e': moveY(p(0, 1)); break;
            case 'C': case 'a': moveX(p(0, 1)); break;
            case 'D': moveX(-p(0, 1)); break;
            case 'E': x = 0; moveY(p(0, 1)); break;
            case 'F': x = 0; moveY(-p(0, 1)); break;
            case 'G': case '`': setX(p(0, 1) - 1); break;
            case 'H': case 'f': setPos(p(1, 1) - 1, p(0, 1) - 1); break;
            case 'I': tab(p(0, 1)); break;
            case 'J': eraseDisplay(p(0, 0)); break;
            case 'K': eraseLine(p(0, 0)); break;
            case 'L': insertLines(p(0, 1)); break;
            case 'M': deleteLines(p(0, 1)); break;
            case 'P': deleteChars(p(0, 1)); break;
            case 'S': scrollUp(top, bottom, p(0, 1)); break;
            case 'T': scrollDown(top, bottom, p(0, 1)); break;
            case 'X': eraseChars(p(0, 1)); break;
            case 'Z': tab(-p(0, 1)); break;
            case 'b': for (int i = 0, n = Math.min(p(0, 1), cols * rows); i < n; i++) print(lastPrinted); break;
            case 'c': reply("\033[?62;22c"); break;
            case 'd': setPos(x, p(0, 1) - 1); break;
            case 'g': if (p(0, 0) == 3) Arrays.fill(tabs, false); else if (x < cols) tabs[x] = false; break;
            case 'h': setMode(true); break;
            case 'l': setMode(false); break;
            case 'm': sgr(); break;
            case 'n':
                if (p(0, 0) == 5) reply("\033[0n");
                else if (p(0, 0) == 6) reply("\033[" + (y - (originMode ? top : 0) + 1) + ";" + (Math.min(x, cols - 1) + 1) + "R");
                break;
            case 'r': {
                int t = p(0, 1) - 1, b = p(1, rows) - 1;
                if (t < b && b < rows) { top = t; bottom = b; setPos(0, 0); }
                break;
            }
            case 's': saveCursor(); break;
            case 'u': restoreCursor(); break;
            case 't': // window ops: answer the size queries programs use
                if (p(0, 0) == 18) reply("\033[8;" + rows + ";" + cols + "t");
                break;
            default: break;
        }
    }

    private void setMode(boolean on) {
        for (int i = 0; i < Math.max(1, nparams); i++) {
            if (params[i] == 4) insertMode = on;
            else if (params[i] == 20) { /* LNM: newline mode is rare; ignored */ }
        }
    }

    private void decPrivate(char f) {
        if (f == 'h' || f == 'l') {
            boolean on = f == 'h';
            for (int i = 0; i < Math.max(1, nparams); i++) {
                switch (params[i]) {
                    case 1: appCursorKeys = on; break;
                    case 5: reverseVideo = on; break;
                    case 6: originMode = on; setPos(0, 0); break;
                    case 7: autowrap = on; break;
                    case 25: cursorVisible = on; break;
                    case 47: case 1047: setAlt(on, false); break;
                    case 1048: if (on) saveCursor(); else restoreCursor(); break;
                    case 1049: setAlt(on, true); break;
                    case 1000: case 1002: case 1003: mouseMode = on ? params[i] : 0; break;
                    case 1006: mouseSgr = on; break;
                    case 2004: bracketedPaste = on; break;
                    default: break; // 12 (blink), 1004 (focus), 2026 (sync) and others: no effect needed
                }
            }
        } else if (f == 'n' && p(0, 0) == 6) {
            reply("\033[?" + (y + 1) + ";" + (Math.min(x, cols - 1) + 1) + "R");
        } else if (f == 'p' && inter.length() > 0 && inter.charAt(0) == '$') {
            // DECRQM: report modes we know as set/reset, others as not recognised.
            int m = p(0, 0);
            int v = m == 1 ? (appCursorKeys ? 1 : 2) : m == 25 ? (cursorVisible ? 1 : 2)
                    : m == 1049 ? (onAlt ? 1 : 2) : m == 2004 ? (bracketedPaste ? 1 : 2) : 0;
            reply("\033[?" + m + ";" + v + "$y");
        }
    }

    private void setAlt(boolean on, boolean saveRestore) {
        if (on == onAlt) return;
        if (on) {
            if (saveRestore) saveCursor();
            onAlt = true;
            screen = alt;
            for (Row r : alt) { Arrays.fill(r.cp, 0); Arrays.fill(r.st, PLAIN); r.wrapped = false; }
        } else {
            onAlt = false;
            screen = main;
            if (saveRestore) restoreCursor();
        }
        pendingWrap = false;
    }

    // ---------------------------------------------------------------- SGR

    private void sgr() {
        if (nparams == 0) { cur = PLAIN; return; }
        int fg = fg(cur), bg = bg(cur);
        long a = attrs(cur);
        for (int i = 0; i < nparams; i++) {
            int v = params[i];
            switch (v) {
                case 0: fg = DEFAULT; bg = DEFAULT; a = 0; break;
                case 1: a |= BOLD; break;
                case 2: a |= DIM; break;
                case 3: a |= ITALIC; break;
                case 4: a |= UNDERLINE; while (i + 1 < nparams && sub[i + 1]) { i++; if (params[i] == 0) a &= ~UNDERLINE; } break;
                case 5: case 6: a |= BLINK; break;
                case 7: a |= INVERSE; break;
                case 8: a |= INVISIBLE; break;
                case 9: a |= STRIKE; break;
                case 21: a |= UNDERLINE; break;
                case 22: a &= ~(BOLD | DIM); break;
                case 23: a &= ~ITALIC; break;
                case 24: a &= ~UNDERLINE; break;
                case 25: a &= ~BLINK; break;
                case 27: a &= ~INVERSE; break;
                case 28: a &= ~INVISIBLE; break;
                case 29: a &= ~STRIKE; break;
                case 39: fg = DEFAULT; break;
                case 49: bg = DEFAULT; break;
                case 38: case 48: case 58: {
                    int[] col = new int[1];
                    int used = extendedColor(i + 1, col);
                    if (used > 0) {
                        if (v == 38) fg = col[0];
                        else if (v == 48) bg = col[0];
                    }
                    i += used;
                    break;
                }
                default:
                    if (v >= 30 && v <= 37) fg = v - 30;
                    else if (v >= 40 && v <= 47) bg = v - 40;
                    else if (v >= 90 && v <= 97) fg = v - 90 + 8;
                    else if (v >= 100 && v <= 107) bg = v - 100 + 8;
                    break;
            }
        }
        cur = style(fg, bg, a);
    }

    /** 38;5;n / 38;2;r;g;b (also with ':' and the colour-space slot); returns params used. */
    private int extendedColor(int i, int[] out) {
        if (i >= nparams) return 0;
        int kind = params[i];
        if (kind == 5 && i + 1 < nparams) { out[0] = params[i + 1] & 0xff; return 2; }
        if (kind == 2) {
            // 38:2:cs:r:g:b has an extra (colour space) slot when given with colons.
            int start = i + 1;
            if (sub[i] && i + 4 < nparams && sub[i + 4]) start = i + 2;
            if (start + 2 < nparams) {
                int r = params[start] & 0xff, g = params[start + 1] & 0xff, b = params[start + 2] & 0xff;
                out[0] = RGB | (r << 16) | (g << 8) | b;
                return start + 3 - i;
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------- OSC

    private void oscDone() {
        String s = osc.toString();
        int semi = s.indexOf(';');
        String code = semi < 0 ? s : s.substring(0, semi);
        String arg = semi < 0 ? "" : s.substring(semi + 1);
        switch (code) {
            case "0": case "2": title = arg; client.onTitle(arg); break;
            case "7": { // file://host/path, percent-encoded
                String path = arg;
                if (path.startsWith("file://")) {
                    int slash = path.indexOf('/', 7);
                    path = slash < 0 ? "/" : path.substring(slash);
                }
                client.onDirectory(percentDecode(path));
                break;
            }
            case "10": if (arg.equals("?")) reply("\033]10;rgb:f2f2/f2f2/f2f2\033\\"); break;
            case "11": if (arg.equals("?")) reply("\033]11;rgb:0909/0909/0909\033\\"); break;
            case "7701": { // open;TOKEN;TARGET
                String[] f = arg.split(";", 3);
                if (f.length == 3 && f[0].equals("open") && openToken != null && openToken.equals(f[1]) && !f[2].isEmpty()) {
                    client.onOpenRequest(f[2]);
                }
                break;
            }
            case "133":
                if (arg.startsWith("C")) client.onCommandStart(arg.length() > 2 ? arg.substring(2).trim() : "");
                else if (arg.startsWith("D")) {
                    int code2 = 0;
                    int s2 = arg.indexOf(';');
                    if (s2 >= 0) try { code2 = Integer.parseInt(arg.substring(s2 + 1).trim()); } catch (NumberFormatException ignored) { }
                    client.onCommandDone(code2);
                }
                break;
            default: break;
        }
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                try { out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16)); i += 2; continue; } catch (NumberFormatException ignored) { }
            }
            byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(b, 0, b.length);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private void reply(String s) {
        client.reply(s.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------- printing

    /** DEC special graphics (ESC ( 0): what ncurses draws boxes with. */
    private static final String LINE_DRAWING = "◆▒␉␌␍␊°±␤␋┘┐┌└┼⎺⎻─⎼⎽├┤┴┬│≤≥π≠£·";

    private void print(int c) {
        boolean drawing = shiftOut ? lineDrawingG1 : lineDrawingG0;
        if (drawing && c >= 0x60 && c <= 0x7e) c = LINE_DRAWING.codePointAt(c - 0x60);
        int w = width(c);
        if (w == 0) { // combining mark: belongs to the previous cell; drawn as itself is enough
            return;
        }
        if (pendingWrap) {
            if (autowrap) {
                screen[y].wrapped = true;
                x = 0;
                lineFeed();
            }
            pendingWrap = false;
        }
        if (w == 2 && x == cols - 1) { // a wide character never straddles the edge
            if (autowrap) {
                screen[y].cp[x] = 0;
                screen[y].wrapped = true;
                x = 0;
                lineFeed();
            } else return;
        }
        Row r = screen[y];
        if (insertMode) insertChars(w);
        clearWideAt(r, x);
        r.cp[x] = c;
        r.st[x] = cur;
        if (w == 2 && x + 1 < cols) {
            clearWideAt(r, x + 1);
            r.cp[x + 1] = WIDE_TAIL;
            r.st[x + 1] = cur;
        }
        lastPrinted = c;
        x += w;
        if (x >= cols) {
            x = cols - 1;
            pendingWrap = true;
        }
    }

    /** Overwriting half of a wide character blanks its other half. */
    private void clearWideAt(Row r, int col) {
        if (r.cp[col] == WIDE_TAIL && col > 0) r.cp[col - 1] = 0;
        if (col + 1 < cols && r.cp[col + 1] == WIDE_TAIL && r.cp[col] != WIDE_TAIL) r.cp[col + 1] = 0;
        if (r.cp[col] == WIDE_TAIL) r.cp[col] = 0;
    }

    /** Display width: 0 for combining marks, 2 for East Asian wide and emoji, else 1. */
    static int width(int c) {
        if (c < 0x300) return 1;
        if ((c >= 0x300 && c <= 0x36f) || (c >= 0x483 && c <= 0x489) || (c >= 0x591 && c <= 0x5bd)
                || (c >= 0x610 && c <= 0x61a) || (c >= 0x64b && c <= 0x65f) || (c >= 0x1ab0 && c <= 0x1aff)
                || (c >= 0x1dc0 && c <= 0x1dff) || (c >= 0x200b && c <= 0x200f) || (c >= 0x20d0 && c <= 0x20ff)
                || (c >= 0xfe00 && c <= 0xfe0f) || (c >= 0xfe20 && c <= 0xfe2f) || c == 0x200d
                || (c >= 0xe0100 && c <= 0xe01ef)) return 0;
        if ((c >= 0x1100 && c <= 0x115f) || (c >= 0x231a && c <= 0x231b) || (c >= 0x23e9 && c <= 0x23ec)
                || c == 0x23f0 || c == 0x23f3 || (c >= 0x25fd && c <= 0x25fe) || (c >= 0x2614 && c <= 0x2615)
                || (c >= 0x2648 && c <= 0x2653) || c == 0x267f || c == 0x2693 || c == 0x26a1
                || (c >= 0x26aa && c <= 0x26ab) || (c >= 0x26bd && c <= 0x26be) || (c >= 0x26c4 && c <= 0x26c5)
                || c == 0x26ce || c == 0x26d4 || c == 0x26ea || (c >= 0x26f2 && c <= 0x26f3) || c == 0x26f5
                || c == 0x26fa || c == 0x26fd || c == 0x2705 || (c >= 0x270a && c <= 0x270b) || c == 0x2728
                || c == 0x274c || c == 0x274e || (c >= 0x2753 && c <= 0x2755) || c == 0x2757
                || (c >= 0x2795 && c <= 0x2797) || c == 0x27b0 || c == 0x27bf || (c >= 0x2b1b && c <= 0x2b1c)
                || c == 0x2b50 || c == 0x2b55 || (c >= 0x2e80 && c <= 0x303e) || (c >= 0x3041 && c <= 0x33ff)
                || (c >= 0x3400 && c <= 0x4dbf) || (c >= 0x4e00 && c <= 0x9fff) || (c >= 0xa000 && c <= 0xa4cf)
                || (c >= 0xa960 && c <= 0xa97f) || (c >= 0xac00 && c <= 0xd7a3) || (c >= 0xf900 && c <= 0xfaff)
                || (c >= 0xfe10 && c <= 0xfe19) || (c >= 0xfe30 && c <= 0xfe6f) || (c >= 0xff00 && c <= 0xff60)
                || (c >= 0xffe0 && c <= 0xffe6) || (c >= 0x1f004 && c <= 0x1f004) || c == 0x1f0cf || c == 0x1f18e
                || (c >= 0x1f191 && c <= 0x1f19a) || (c >= 0x1f200 && c <= 0x1f251) || (c >= 0x1f300 && c <= 0x1f64f)
                || (c >= 0x1f680 && c <= 0x1f6ff) || (c >= 0x1f7e0 && c <= 0x1f7eb) || (c >= 0x1f90c && c <= 0x1f9ff)
                || (c >= 0x1fa70 && c <= 0x1faff) || (c >= 0x20000 && c <= 0x3fffd)) return 2;
        return 1;
    }

    // ---------------------------------------------------------------- movement

    private void tab(int n) {
        pendingWrap = false;
        if (n > 0) {
            for (int i = 0; i < n; i++) {
                do { x++; } while (x < cols - 1 && !tabs[x]);
                if (x >= cols - 1) { x = cols - 1; break; }
            }
        } else {
            for (int i = 0; i < -n; i++) {
                do { x--; } while (x > 0 && !tabs[x]);
                if (x <= 0) { x = 0; break; }
            }
        }
    }

    private void moveX(int d) {
        x = Math.max(0, Math.min(cols - 1, Math.min(x, cols - 1) + d));
        pendingWrap = false;
    }

    private void moveY(int d) {
        int lo = y >= top && y <= bottom ? top : 0, hi = y >= top && y <= bottom ? bottom : rows - 1;
        y = Math.max(lo, Math.min(hi, y + d));
        pendingWrap = false;
    }

    private void setX(int col) {
        x = Math.max(0, Math.min(cols - 1, col));
        pendingWrap = false;
    }

    private void setPos(int col, int row) {
        int base = originMode ? top : 0, max = originMode ? bottom : rows - 1;
        y = Math.max(base, Math.min(max, row + base));
        x = Math.max(0, Math.min(cols - 1, col));
        pendingWrap = false;
    }

    private void lineFeed() {
        if (y == bottom) scrollUp(top, bottom, 1);
        else if (y < rows - 1) y++;
        pendingWrap = false;
    }

    private void reverseIndex() {
        if (y == top) scrollDown(top, bottom, 1);
        else if (y > 0) y--;
        pendingWrap = false;
    }

    // ---------------------------------------------------------------- scrolling

    private void scrollUp(int t, int b, int n) {
        n = Math.min(n, b - t + 1);
        for (int i = 0; i < n; i++) {
            Row gone = screen[t];
            // Only the main screen's full-width scroll feeds scrollback, as in xterm.
            if (screen == main && t == 0) pushScrollback(gone);
            System.arraycopy(screen, t + 1, screen, t, b - t);
            screen[b] = new Row(cols, eraseStyle());
        }
    }

    private void scrollDown(int t, int b, int n) {
        n = Math.min(n, b - t + 1);
        for (int i = 0; i < n; i++) {
            System.arraycopy(screen, t, screen, t + 1, b - t);
            screen[t] = new Row(cols, eraseStyle());
        }
    }

    private void pushScrollback(Row r) {
        scrollback.addLast(r);
        scrolledTotal++;
        while (scrollback.size() > maxScrollback) scrollback.removeFirst();
    }

    /** Erased cells keep the current background (xterm's "background colour erase"). */
    private long eraseStyle() {
        return style(DEFAULT, bg(cur), 0);
    }

    // ---------------------------------------------------------------- erase, insert, delete

    private void fill(Row r, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(cols, to);
        if (from >= to) return;
        if (from > 0 && r.cp[from] == WIDE_TAIL) r.cp[from - 1] = 0;
        if (to < cols && r.cp[to] == WIDE_TAIL) r.cp[to] = 0;
        Arrays.fill(r.cp, from, to, 0);
        Arrays.fill(r.st, from, to, eraseStyle());
    }

    private void eraseDisplay(int mode) {
        pendingWrap = false;
        switch (mode) {
            case 0: fill(screen[y], x, cols); for (int i = y + 1; i < rows; i++) { fill(screen[i], 0, cols); screen[i].wrapped = false; } break;
            case 1: for (int i = 0; i < y; i++) fill(screen[i], 0, cols); fill(screen[y], 0, x + 1); break;
            case 2: for (Row r : screen) { fill(r, 0, cols); r.wrapped = false; } break;
            case 3: scrollback.clear(); break;
            default: break;
        }
    }

    private void eraseLine(int mode) {
        Row r = screen[y];
        switch (mode) {
            case 0: fill(r, Math.min(x, cols), cols); r.wrapped = false; break;
            case 1: fill(r, 0, Math.min(x, cols - 1) + 1); break;
            case 2: fill(r, 0, cols); r.wrapped = false; break;
            default: break;
        }
    }

    private void eraseChars(int n) {
        fill(screen[y], x, x + n);
        pendingWrap = false;
    }

    private void insertChars(int n) {
        Row r = screen[y];
        int cx = Math.min(x, cols - 1);
        n = Math.min(n, cols - cx);
        System.arraycopy(r.cp, cx, r.cp, cx + n, cols - cx - n);
        System.arraycopy(r.st, cx, r.st, cx + n, cols - cx - n);
        fill(r, cx, cx + n);
        pendingWrap = false;
    }

    private void deleteChars(int n) {
        Row r = screen[y];
        int cx = Math.min(x, cols - 1);
        n = Math.min(n, cols - cx);
        System.arraycopy(r.cp, cx + n, r.cp, cx, cols - cx - n);
        System.arraycopy(r.st, cx + n, r.st, cx, cols - cx - n);
        fill(r, cols - n, cols);
        pendingWrap = false;
    }

    private void insertLines(int n) {
        if (y < top || y > bottom) return;
        scrollDown(y, bottom, n);
        x = 0;
        pendingWrap = false;
    }

    private void deleteLines(int n) {
        if (y < top || y > bottom) return;
        // Lines deleted inside the screen never go to scrollback.
        n = Math.min(n, bottom - y + 1);
        for (int i = 0; i < n; i++) {
            System.arraycopy(screen, y + 1, screen, y, bottom - y);
            screen[bottom] = new Row(cols, eraseStyle());
        }
        x = 0;
        pendingWrap = false;
    }

    // ---------------------------------------------------------------- cursor save, reset

    private void saveCursor() {
        int i = onAlt ? 1 : 0;
        savedPos[i * 2] = Math.min(x, cols - 1);
        savedPos[i * 2 + 1] = y;
        savedStyle[i] = cur;
        savedOrigin[i] = originMode;
        savedLineDrawing[i] = lineDrawingG0;
    }

    private void restoreCursor() {
        int i = onAlt ? 1 : 0;
        x = Math.min(savedPos[i * 2], cols - 1);
        y = Math.min(savedPos[i * 2 + 1], rows - 1);
        cur = savedStyle[i] == 0 ? PLAIN : savedStyle[i];
        originMode = savedOrigin[i];
        lineDrawingG0 = savedLineDrawing[i];
        pendingWrap = false;
    }

    private void softReset() {
        cursorVisible = true;
        originMode = false;
        autowrap = true;
        insertMode = false;
        appCursorKeys = false;
        top = 0;
        bottom = rows - 1;
        cur = PLAIN;
        lineDrawingG0 = lineDrawingG1 = shiftOut = false;
    }

    private void reset() {
        softReset();
        setAlt(false, false);
        for (Row r : main) { Arrays.fill(r.cp, 0); Arrays.fill(r.st, PLAIN); r.wrapped = false; }
        scrollback.clear();
        x = y = 0;
        pendingWrap = false;
        bracketedPaste = false;
        mouseMode = 0;
        mouseSgr = false;
        reverseVideo = false;
        resetTabs();
    }

    // ---------------------------------------------------------------- keys

    /** Bytes for a cursor key (A up, B down, C right, D left, H home, F end). */
    String cursorKey(char k) {
        return (appCursorKeys ? "\033O" : "\033[") + k;
    }
}
