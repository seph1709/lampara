package dev.lampara.spike;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Home (DESIGN.md, Home): the system in use as a large card, with its latest output and its
 * two ways in; every other system, Docker and any install in progress as rows of one card;
 * adding a system at the foot. Shown when the app opens and on Back from a terminal.
 */
final class HomeView extends ScrollView {
    /** What Home asks of the console. */
    interface Host {
        List<Distro> distros();
        boolean installed(Distro d);
        /** Being downloaded and set up now: its row says so, and opens that session. */
        boolean installing(Distro d);
        int sessionsIn(Distro d);
        String sizeOf(Distro d);
        boolean hasDocker(Distro d);
        /** The system used last, or null. */
        Distro lastUsed();
        /** The last lines its shown session printed, or "". */
        String recentOutput(Distro d);
        void openTerminal(Distro d);
        void openDesktop(Distro d);
        void distroActions(Distro d);
        /** Installs `d`, or shows its install in progress. */
        void install(Distro d);
        void addSystem();
        void menu(View anchor);
    }

    private final Host host;
    private final LinearLayout column;

    HomeView(Context c, Host host) {
        super(c);
        this.host = host;
        setFillViewport(true);
        setBackgroundColor(Theme.GROUND);
        // Takes the keys while shown: a hardware keyboard must not type into the hidden terminal.
        setFocusable(true);
        setFocusableInTouchMode(true);
        LinearLayout page = new LinearLayout(c);
        page.setOrientation(LinearLayout.VERTICAL);
        page.addView(header(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        column = new LinearLayout(c);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), dp(8), dp(16), dp(20));
        page.addView(column, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        addView(page, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private int dp(float v) {
        return Theme.dp(getContext(), v);
    }

    private View header() {
        Context c = getContext();
        LinearLayout bar = new LinearLayout(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(20), 0, dp(8), 0);
        TextView word = text("Lampara", 17, true, Theme.INK);
        bar.addView(word, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView menu = new ImageView(c);
        menu.setImageDrawable(new Icons(Icons.Kind.SETTINGS, Theme.DIM, dp(2)));
        menu.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        menu.setPadding(dp(12), dp(12), dp(12), dp(12));
        menu.setContentDescription("Settings and more");
        menu.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, round(Theme.GROUND, 10)));
        menu.setOnClickListener(host::menu);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(44), dp(44)));
        return bar;
    }

    /** Rebuilds the screen (what is installed and running changes while away). */
    void refresh() {
        column.removeAllViews();
        List<Distro> all = host.distros();
        List<Distro> installed = new ArrayList<>();
        for (Distro d : all) if (host.installed(d)) installed.add(d);
        Distro featured = featured(installed);
        if (featured != null) column.addView(bigCard(featured), spaced(8));

        // Every other system, Docker in each system that has it, and installs in progress.
        List<View> rows = new ArrayList<>();
        for (Distro d : installed) if (d != featured) rows.add(systemRow(d));
        for (Distro d : installed) if (host.hasDocker(d)) rows.add(dockerRow(d, installed.size() > 1));
        for (Distro d : all) if (!host.installed(d) && host.installing(d)) rows.add(installingRow(d));
        if (!rows.isEmpty()) column.addView(group(rows), spaced(8));

        if (installed.isEmpty()) {
            TextView hello = text(rows.isEmpty()
                    ? "No systems yet. Add one: a real Linux system that runs on this phone, without root."
                    : "Your first system is being installed.", 15, false, Theme.DIM);
            hello.setLineSpacing(0, 1.25f);
            hello.setPadding(dp(4), dp(16), dp(4), 0);
            column.addView(hello, spaced(8));
        }
        column.addView(new View(getContext()), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        column.addView(addButton(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)));
    }

    /** The big card's system: the one used last if a shell runs in it, else any with one, else the last used. */
    private Distro featured(List<Distro> installed) {
        if (installed.isEmpty()) return null;
        Distro last = host.lastUsed();
        if (last != null && installed.contains(last) && host.sessionsIn(last) > 0) return last;
        for (Distro d : installed) if (host.sessionsIn(d) > 0) return d;
        return last != null && installed.contains(last) ? last : installed.get(0);
    }

    private String meta(Distro d) {
        int n = host.sessionsIn(d);
        String size = host.sizeOf(d);
        return (n > 0 ? "Running · " + n + (n == 1 ? " session" : " sessions") : "Stopped")
                + (size.isEmpty() ? "" : " · " + size);
    }

    private View bigCard(Distro d) {
        Context c = getContext();
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        card.setBackground(round(Theme.RAISED, 14));

        // Name and state; a tap opens its actions (back up, remove).
        LinearLayout top = new LinearLayout(c);
        top.setGravity(Gravity.TOP);
        top.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, round(Theme.RAISED, 8)));
        top.setContentDescription(d.name + ", " + meta(d) + ": more actions");
        top.setOnClickListener(v -> host.distroActions(d));
        LinearLayout names = new LinearLayout(c);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(d.name, 20, true, Theme.INK);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(name);
        TextView detail = text(meta(d), 13, false, Theme.DIM);
        detail.setPadding(0, dp(4), 0, 0);
        names.addView(detail);
        top.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (host.sessionsIn(d) > 0) {
            TextView pill = text("Running", 12, true, Theme.RUNNING_TEXT);
            pill.setPadding(dp(10), dp(4), dp(10), dp(4));
            pill.setBackground(round(Theme.RUNNING_FILL, 999));
            pill.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); // said by the line beside it
            LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            pl.leftMargin = dp(8);
            top.addView(pill, pl);
        }
        card.addView(top);

        // What its terminal shows last: where the user left off.
        String recent = host.sessionsIn(d) > 0 ? host.recentOutput(d) : ""; // a stopped one's would be stale
        if (!recent.isEmpty()) {
            TextView peek = new TextView(c);
            peek.setText(recent);
            peek.setTypeface(Theme.MONO);
            peek.setTextSize(12.5f);
            peek.setTextColor(Theme.DIM);
            peek.setLineSpacing(0, 1.3f);
            peek.setMaxLines(2);
            peek.setEllipsize(TextUtils.TruncateAt.END);
            peek.setPadding(dp(12), dp(10), dp(12), dp(10));
            peek.setBackground(round(Theme.GROUND, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(16);
            card.addView(peek, lp);
        }

        LinearLayout actions = new LinearLayout(c);
        actions.addView(button("Open terminal", true, 10, v -> host.openTerminal(d)), new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0, dp(44), 1);
        gap.leftMargin = dp(8);
        actions.addView(button("Desktop", false, 10, v -> host.openDesktop(d)), gap);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.topMargin = dp(16);
        card.addView(actions, al);
        return card;
    }

    /** Rows in one card, divided by hairlines. */
    private View group(List<View> rows) {
        LinearLayout g = new LinearLayout(getContext());
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(round(Theme.RAISED, 14));
        g.setClipToOutline(true); // the rows' ripples keep to the rounded corners
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                View line = new View(getContext());
                line.setBackgroundColor(Theme.HAIRLINE);
                g.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
            }
            g.addView(rows.get(i), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return g;
    }

    private LinearLayout row(String title, String detail, String action, View.OnClickListener onAction, View.OnClickListener onRow) {
        Context c = getContext();
        LinearLayout r = new LinearLayout(c);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dp(60));
        r.setPadding(dp(16), dp(8), dp(12), dp(8));
        if (onRow != null) {
            r.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, round(Theme.RAISED, 0)));
            r.setOnClickListener(onRow);
            r.setContentDescription(title + ", " + detail + ": more actions");
        }
        LinearLayout names = new LinearLayout(c);
        names.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 15, true, Theme.INK);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(t);
        TextView d = text(detail, 13, false, Theme.DIM);
        d.setPadding(0, dp(2), 0, 0);
        names.addView(d);
        r.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView b = button(action, false, 8, onAction);
        b.setContentDescription(action + " " + title);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        bl.leftMargin = dp(12);
        r.addView(b, bl);
        return r;
    }

    private View systemRow(Distro d) {
        return row(d.name, meta(d), host.sessionsIn(d) > 0 ? "Open" : "Start", v -> host.openTerminal(d), v -> host.distroActions(d));
    }

    /** Docker runs inside a system: its row opens that system's terminal. */
    private View dockerRow(Distro d, boolean several) {
        String where = "In " + shortName(d) + (host.sessionsIn(d) > 0 ? "" : " · starts with it");
        return row(several ? "Docker · " + shortName(d) : "Docker", where, "Open", v -> host.openTerminal(d), null);
    }

    private View installingRow(Distro d) {
        return row(d.name, "Installing…", "Show", v -> host.install(d), null);
    }

    private View addButton() {
        Context c = getContext();
        LinearLayout b = new LinearLayout(c);
        b.setGravity(Gravity.CENTER);
        GradientDrawable dashed = new GradientDrawable();
        dashed.setCornerRadius(dp(14));
        dashed.setStroke(Math.max(1, dp(1)), Theme.HAIRLINE_STRONG, dp(4), dp(3));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), dashed, round(Theme.GROUND, 14)));
        b.setContentDescription("Add a system");
        b.setOnClickListener(v -> host.addSystem());
        ImageView plus = new ImageView(c);
        plus.setImageDrawable(new Icons(Icons.Kind.PLUS, Theme.OUTPUT, dp(2)));
        plus.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        b.addView(plus, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView t = text("Add a system", 15, false, Theme.OUTPUT);
        t.setPadding(dp(8), 0, 0, 0);
        t.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        b.addView(t);
        return b;
    }

    private TextView text(String s, float sp, boolean medium, int color) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextColor(color);
        Theme.ui(t, sp, medium);
        return t;
    }

    private TextView button(String label, boolean primary, int radiusDp, View.OnClickListener click) {
        TextView b = new TextView(getContext());
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        Theme.ui(b, 14, true);
        b.setTextColor(primary ? Theme.ON_ACCENT : Theme.INK);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setBackground(pressable(primary ? Theme.ACCENT_FILL : Theme.KEY, radiusDp));
        b.setOnClickListener(click);
        return b;
    }

    private LinearLayout.LayoutParams spaced(int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(bottom);
        return lp;
    }

    private GradientDrawable round(int fill, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private Drawable pressable(int fill, int radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), round(fill, radiusDp), null);
    }

    /** "Rocky Linux 9" -> "Rocky": for tight places (the top bar, a session's chip). */
    static String shortName(Distro d) {
        String n = d.name.replace(" Linux", "").replace(" Security", "").replace(" Tumbleweed", "").replace(" ARM", "");
        int digit = -1;
        for (int i = 0; i < n.length(); i++) if (Character.isDigit(n.charAt(i))) { digit = i; break; }
        return (digit > 0 ? n.substring(0, digit) : n).trim();
    }
}
