package dev.lampara.spike;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * The game library: the installed games as icons, a tap starts one. Games come from sulo's
 * catalog of free games (Get games) or from a downloaded file (Add a file, or Android's
 * "open with" on a .zip, .tar.gz or .deb). Long press: home-screen shortcut, the x86
 * translator, remove. Everything is done by sulo-games inside Ubuntu (Games).
 */
public final class GamesActivity extends Activity {
    static final String PLAY = "play";
    private static final int PICK = 41;
    private static final int BG = Color.rgb(14, 14, 18), TILE = Color.rgb(30, 30, 38), INK = Color.rgb(236, 236, 240),
            DIM = Color.rgb(150, 150, 165), ACCENT = Color.rgb(250, 190, 60);

    private GridLayout grid;
    private TextView status, empty, setUp;
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Theme.init(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(BG);
        int p = dp(20);
        page.setPadding(p, p, p, 0);
        page.setFitsSystemWindows(true);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText(Flavor.SULO ? "Sulo" : "Games");
        Theme.ui(title, 28, true);
        title.setTextColor(INK);
        // The Developer screen: a long press on the title (no gamer needs it).
        title.setOnLongClickListener(v -> {
            developer();
            return true;
        });
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(button("Get games", true, v -> showCatalog()));
        head.addView(button("Add a file", false, v -> pickFile()));
        page.addView(head);

        status = new TextView(this);
        Theme.ui(status, 14, false);
        status.setTextColor(ACCENT);
        status.setPadding(0, dp(10), 0, 0);
        status.setVisibility(View.GONE);
        page.addView(status);

        empty = new TextView(this);
        Theme.ui(empty, 15, false);
        empty.setTextColor(DIM);
        empty.setPadding(0, dp(28), 0, 0);
        empty.setVisibility(View.GONE);
        page.addView(empty);

        // Sulo, the first time: one tap sets everything up (UbuntuActivity, sulo-setup.sh).
        setUp = button("Set up Sulo", true, v -> startActivity(new Intent(this, UbuntuActivity.class)));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(18);
        setUp.setLayoutParams(sp);
        setUp.setVisibility(View.GONE);
        page.addView(setUp);

        ScrollView scroll = new ScrollView(this);
        grid = new GridLayout(this);
        grid.setPadding(0, dp(16), 0, dp(24));
        scroll.addView(grid);
        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(page);
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    /** A home-screen shortcut's game, or a file opened with lampara. */
    private void handle(Intent i) {
        if (i == null) return;
        String id = i.getStringExtra(PLAY);
        if (id != null) {
            i.removeExtra(PLAY);
            Games.play(this, id, i.getStringExtra("name") == null ? id : i.getStringExtra("name"));
            return;
        }
        Uri u = null;
        if (Intent.ACTION_VIEW.equals(i.getAction())) u = i.getData();
        else if (Intent.ACTION_SEND.equals(i.getAction())) u = i.getParcelableExtra(Intent.EXTRA_STREAM);
        if (u != null) {
            i.setAction(Intent.ACTION_MAIN);
            installFile(u);
        }
    }

    // ------------------------------------------------------------------ the library

    private void refresh() {
        if (!Games.ready(this)) {
            grid.removeAllViews();
            empty.setText(Flavor.SULO
                    ? "One time setup: Sulo downloads Ubuntu and the game packages (about 300 MB), then sets up its game drivers. Keep Wi-Fi on; it takes a few minutes."
                    : "Games need Ubuntu with sulo set up. Install Ubuntu, then sulo (sulo/launch/install.sh).");
            empty.setVisibility(View.VISIBLE);
            setUp.setVisibility(Flavor.SULO ? View.VISIBLE : View.GONE);
            return;
        }
        setUp.setVisibility(View.GONE);
        new Thread(() -> {
            try {
                List<Games.Game> games = Games.list(this);
                runOnUiThread(() -> show(games));
            } catch (Exception e) {
                runOnUiThread(() -> say("Cannot read the library: " + e.getMessage()));
            }
        }, "games-list").start();
    }

    private void show(List<Games.Game> games) {
        grid.removeAllViews();
        int w = getResources().getDisplayMetrics().widthPixels - dp(40);
        int cell = dp(112);
        int cols = Math.max(2, w / cell);
        grid.setColumnCount(cols);
        for (Games.Game g : games) grid.addView(tile(g, w / cols));
        empty.setText("No games yet. Tap Get games for free ones, or Add a file for a game you downloaded.");
        empty.setVisibility(games.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private View tile(Games.Game g, int width) {
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setPadding(dp(6), dp(8), dp(6), dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageBitmap(iconOf(g.icon, g.name, dp(72)));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(TILE);
        bg.setCornerRadius(dp(18));
        icon.setBackground(bg);
        icon.setClipToOutline(true);
        int pad = dp(6);
        icon.setPadding(pad, pad, pad, pad);
        t.addView(icon, new LinearLayout.LayoutParams(dp(76), dp(76)));
        TextView name = new TextView(this);
        name.setText(g.name);
        Theme.ui(name, 13, false);
        name.setTextColor(INK);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        name.setPadding(0, dp(6), 0, 0);
        t.addView(name);
        if (!g.arch.equals("aarch64")) {
            TextView x = new TextView(this);
            x.setText(g.translator.equals("fex") ? "x86 · FEX" : "x86 · box64");
            Theme.ui(x, 11, false);
            x.setTextColor(DIM);
            t.addView(x);
        }
        t.setOnClickListener(v -> Games.play(this, g.id, g.name));
        t.setOnLongClickListener(v -> {
            options(g);
            return true;
        });
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = width;
        t.setLayoutParams(lp);
        return t;
    }

    private void options(Games.Game g) {
        Sheet s = new Sheet(this, g.name).row("Play", null, () -> Games.play(this, g.id, g.name))
                .row("Add to home screen", "An icon that starts the game", () -> pin(g));
        if (!g.arch.equals("aarch64")) {
            s.section("x86 translator");
            s.row(g.translator.equals("box64") ? "box64 (in use)" : "box64", "Less CPU in games that live in their libraries", () -> set(g, "box64"));
            s.row(g.translator.equals("fex") ? "FEX (in use)" : "FEX", "Faster in games that live in their own code", () -> set(g, "fex"));
        }
        s.section("Controls");
        s.row(g.controls.equals("pad") ? "Game controller (in use)" : "Game controller", "For games with gamepad support: the on-screen and Bluetooth controllers as a gamepad",
                () -> work(null, "set", g.id, "controls", "pad"));
        s.row(g.controls.equals("keys") ? "Keyboard and mouse (in use)" : "Keyboard and mouse", "For games without: the stick presses keys, the buttons keys and clicks",
                () -> work(null, "set", g.id, "controls", "keys"));
        s.danger("Remove", "From the library; a downloaded game's files are deleted", () -> work("Removing " + g.name, "remove", g.id));
        s.show();
    }

    private void set(Games.Game g, String translator) {
        work(null, "set", g.id, "translator", translator);
    }

    private void pin(Games.Game g) {
        ShortcutManager sm = getSystemService(ShortcutManager.class);
        if (sm == null || !sm.isRequestPinShortcutSupported()) {
            say("This home screen does not take shortcuts.");
            return;
        }
        Intent i = new Intent(this, GamesActivity.class).setAction(Intent.ACTION_MAIN)
                .putExtra(PLAY, g.id).putExtra("name", g.name).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        ShortcutInfo info = new ShortcutInfo.Builder(this, "game-" + g.id)
                .setShortLabel(g.name)
                .setIcon(Icon.createWithBitmap(iconOf(g.icon, g.name, dp(96))))
                .setIntent(i)
                .build();
        new Thread(() -> sm.requestPinShortcut(info, null), "games-pin").start(); // a worker-thread call
    }

    /** A game's icon from inside Linux (PNG, JPEG), or its first letter on a tile. */
    private Bitmap iconOf(String path, String name, int size) {
        Bitmap b = null;
        if (path != null && !path.isEmpty()) {
            File f = Games.inLinux(Games.root(this), path);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (o.outWidth > 0) {
                o.inJustDecodeBounds = false;
                o.inSampleSize = Math.max(1, Math.min(o.outWidth, o.outHeight) / (size * 2));
                b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            }
        }
        if (b != null) return b;
        b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.rgb(60, 60, 78));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(INK);
        p.setTextSize(size * 0.5f);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Theme.SANS_MEDIUM);
        String letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
        c.drawText(letter, size / 2f, size / 2f - (p.descent() + p.ascent()) / 2, p);
        return b;
    }

    // ------------------------------------------------------------------ adding games

    private void showCatalog() {
        if (!Games.ready(this)) {
            refresh();
            return;
        }
        say("Loading the catalog…");
        new Thread(() -> {
            try {
                List<Games.Offer> offers = Games.catalog(this);
                runOnUiThread(() -> {
                    status.setVisibility(View.GONE);
                    Sheet s = new Sheet(this, "Free games");
                    for (Games.Offer o : offers) {
                        if (o.installed) s.row(o.name + "  ✓", o.about, () -> Games.play(this, o.id, o.name));
                        else s.row(o.name, o.about, () -> work("Installing " + o.name, "install", o.id));
                    }
                    s.show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> say("Cannot read the catalog: " + e.getMessage()));
            }
        }, "games-catalog").start();
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK && result == RESULT_OK && data != null && data.getData() != null) installFile(data.getData());
    }

    /** A downloaded game: copied into the user's ~/Downloads, then installed from there. */
    private void installFile(Uri u) {
        if (!Games.ready(this)) {
            refresh();
            return;
        }
        String name = "game.zip";
        try (android.database.Cursor c = getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
        } catch (RuntimeException ignored) {
            // the default name
        }
        String file = name.replace('/', '_');
        File root = Games.root(this);
        String home = Games.user(root).home;
        File dest = Games.inLinux(root, home + "/Downloads/" + file);
        say("Copying " + file + "…");
        busy = true;
        new Thread(() -> {
            try {
                File dir = dest.getParentFile();
                if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("cannot create " + dir);
                try (InputStream in = getContentResolver().openInputStream(u); OutputStream out = new FileOutputStream(dest)) {
                    if (in == null) throw new java.io.IOException("cannot read the file");
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                busy = false;
                runOnUiThread(() -> work("Installing " + file, "install-file", home + "/Downloads/" + file));
            } catch (Exception e) {
                busy = false;
                runOnUiThread(() -> say("Cannot copy " + file + ": " + e.getMessage()));
            }
        }, "games-copy").start();
    }

    /** Runs sulo-games, its progress on the status line; the library refreshed after. */
    private void work(String what, String... args) {
        if (busy) {
            say("One thing at a time: wait for the current one to finish.");
            return;
        }
        busy = true;
        if (what != null) say(what + "…");
        new Thread(() -> {
            String last = "";
            try {
                for (String l : Games.run(this, line -> {
                    if (line.startsWith("step: ")) runOnUiThread(() -> say(line.substring(6)));
                }, args)) {
                    if (!l.trim().isEmpty()) last = l;
                }
            } catch (Exception e) {
                last = "error: " + e.getMessage();
            }
            String end = last;
            runOnUiThread(() -> {
                busy = false;
                if (end.startsWith("error: ")) say(end.substring(7));
                else status.setVisibility(View.GONE);
                refresh();
            });
        }, "games-work").start();
    }

    // ------------------------------------------------------------------ developer

    private static final String DEV_PREFS = "developer", DEV_PC = "pc";

    /** The Developer screen: the terminal, and a shell for a PC to debug through. */
    private void developer() {
        Sheet s = new Sheet(this, "Developer");
        s.row("Terminal", "Ubuntu's shell in this app", () -> startActivity(new Intent(this, UbuntuActivity.class)));
        if (Games.connected()) {
            s.danger("Disconnect from PC", "Ends the shell the PC is using", () -> {
                Games.disconnect();
                say("Disconnected");
            });
        } else {
            String last = getSharedPreferences(DEV_PREFS, MODE_PRIVATE).getString(DEV_PC, "");
            s.row("Connect to PC", last.isEmpty() ? "A shell for a PC on this Wi-Fi (its address and port)" : last, this::askPc);
        }
        s.show();
    }

    private void askPc() {
        android.widget.EditText in = new android.widget.EditText(this);
        in.setSingleLine(true);
        in.setHint("192.168.1.10:9999");
        in.setText(getSharedPreferences(DEV_PREFS, MODE_PRIVATE).getString(DEV_PC, ""));
        new android.app.AlertDialog.Builder(this)
                .setTitle("Connect to PC")
                .setMessage("The PC's address and port. It gets a shell in Sulo's Ubuntu, as the player.")
                .setView(in)
                .setPositiveButton("Connect", (d, w) -> {
                    String pc = in.getText().toString().trim();
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([0-9A-Za-z.\\-]+):([0-9]{1,5})$").matcher(pc);
                    if (!m.matches()) {
                        say("Not an address:port: " + pc);
                        return;
                    }
                    getSharedPreferences(DEV_PREFS, MODE_PRIVATE).edit().putString(DEV_PC, pc).apply();
                    try {
                        Games.connect(this, m.group(1), Integer.parseInt(m.group(2)));
                        say("Connected to " + pc + " (Developer, to disconnect)");
                    } catch (Exception e) {
                        say("Cannot connect: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void say(String s) {
        status.setText(s);
        status.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------------ small parts

    private TextView button(String label, boolean primary, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        Theme.ui(b, 14, true);
        b.setTextColor(primary ? Color.rgb(20, 20, 20) : INK);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? ACCENT : TILE);
        bg.setCornerRadius(dp(20));
        b.setBackground(bg);
        b.setPadding(dp(16), dp(9), dp(16), dp(9));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(float v) {
        return Theme.dp(this, v);
    }

    @Override
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    public void onBackPressed() {
        if (Sheet.back()) return;
        super.onBackPressed();
    }
}
