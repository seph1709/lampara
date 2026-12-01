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

import java.util.List;

/**
 * Home: the systems on this phone and the ones that can be added, each by its own mark
 * (Brand). Shown when the app opens and on Back from a terminal; built in code like the rest
 * of the console (DESIGN.md, Home).
 */
final class HomeView extends ScrollView {
    /** What Home asks of the console. */
    interface Host {
        List<Distro> distros();
        boolean installed(Distro d);
        int sessionsIn(Distro d);
        String sizeOf(Distro d);
        boolean hasDocker(Distro d);
        void openTerminal(Distro d);
        void openDesktop(Distro d);
        void distroActions(Distro d);
        void install(Distro d);
        void menu(View anchor);
        void restore();
    }

    private final Host host;
    private final LinearLayout column;

    HomeView(Context c, Host host) {
        super(c);
        this.host = host;
        setFillViewport(true);
        setBackgroundColor(Theme.SURFACE);
        LinearLayout page = new LinearLayout(c);
        page.setOrientation(LinearLayout.VERTICAL);
        page.addView(header(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        View line = new View(c);
        line.setBackgroundColor(Theme.HAIRLINE);
        page.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        column = new LinearLayout(c);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), dp(20), dp(16), dp(28));
        page.addView(column);
        addView(page);
    }

    private int dp(float v) {
        return Theme.dp(getContext(), v);
    }

    private View header() {
        Context c = getContext();
        LinearLayout bar = new LinearLayout(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(4), 0);
        ImageView mark = new ImageView(c);
        mark.setImageResource(R.drawable.lamp_mark);
        mark.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        bar.addView(mark, new LinearLayout.LayoutParams(dp(28), dp(28)));
        TextView word = new TextView(c);
        word.setText("lampara");
        word.setTextColor(Theme.INK);
        Theme.ui(word, 17, true);
        word.setPadding(dp(10), 0, 0, 0);
        bar.addView(word, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ImageView menu = new ImageView(c);
        menu.setImageDrawable(new Icons(Icons.Kind.MENU, Theme.INK, dp(1.6f)));
        menu.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        menu.setPadding(dp(13), dp(13), dp(13), dp(13));
        menu.setContentDescription("Menu");
        menu.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, round(Theme.SURFACE, 0, 10)));
        menu.setOnClickListener(host::menu);
        bar.addView(menu, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    /** Rebuilds the lists (what is installed and running changes while away). */
    void refresh() {
        column.removeAllViews();
        List<Distro> all = host.distros();
        boolean any = false;
        for (Distro d : all) {
            if (!host.installed(d)) continue;
            if (!any) column.addView(heading("Your systems", null));
            any = true;
            column.addView(card(d), spaced(10));
        }
        if (!any) {
            TextView hello = new TextView(getContext());
            hello.setText("Welcome to Lampara. Pick a Linux system to install: it runs here, without root.");
            hello.setTextColor(Theme.INK);
            Theme.ui(hello, 15, false);
            hello.setLineSpacing(0, 1.2f);
            column.addView(hello, spaced(18));
        }
        // Docker, where it is installed: its engine runs with the system.
        for (Distro d : all) {
            if (host.installed(d) && host.hasDocker(d)) {
                column.addView(dockerCard(d), spaced(10));
                break;
            }
        }
        boolean more = false;
        LinearLayout row = null;
        int inRow = 0;
        for (Distro d : all) {
            if (host.installed(d)) continue;
            if (!more) {
                column.addView(heading("Add a system", "No root needed"), topSpaced(any ? 14 : 0));
                more = true;
            }
            if (row == null || inRow == 4) {
                row = new LinearLayout(getContext());
                row.setOrientation(LinearLayout.HORIZONTAL);
                column.addView(row, spaced(8));
                inRow = 0;
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(84), 1);
            if (inRow > 0) lp.leftMargin = dp(8);
            row.addView(addTile(d), lp);
            inRow++;
        }
        while (row != null && inRow > 0 && inRow < 4) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(84), 1);
            lp.leftMargin = dp(8);
            row.addView(new View(getContext()), lp);
            inRow++;
        }
        TextView restore = new TextView(getContext());
        restore.setText("Restore a system from a backup");
        restore.setTextColor(Theme.CODE_SYSTEM_LIGHT);
        Theme.ui(restore, 14, true);
        restore.setGravity(Gravity.CENTER);
        restore.setMinHeight(dp(48));
        restore.setBackground(new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, round(Theme.SURFACE, 0, 10)));
        restore.setOnClickListener(v -> host.restore());
        column.addView(restore, topSpaced(14));
    }

    private LinearLayout.LayoutParams spaced(int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(bottom);
        return lp;
    }

    private LinearLayout.LayoutParams topSpaced(int top) {
        LinearLayout.LayoutParams lp = spaced(10);
        lp.topMargin = dp(top);
        return lp;
    }

    private View heading(String text, String aside) {
        LinearLayout h = new LinearLayout(getContext());
        h.setGravity(Gravity.BOTTOM);
        h.setPadding(0, 0, 0, dp(10));
        TextView t = new TextView(getContext());
        t.setText(text);
        Theme.heading(t);
        t.setTextSize(13);
        h.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (aside != null) {
            TextView a = new TextView(getContext());
            a.setText(aside);
            a.setTextColor(Theme.DIM);
            Theme.ui(a, 12.5f, false);
            h.addView(a);
        }
        return h;
    }

    private GradientDrawable round(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private Drawable pressable(int fill, int stroke, int radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), round(fill, stroke, radiusDp), null);
    }

    private TextView button(String text, boolean primary, View.OnClickListener click) {
        TextView b = new TextView(getContext());
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        Theme.ui(b, 14, true);
        b.setTextColor(primary ? Theme.ON_ACCENT : Theme.INK);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setBackground(primary ? pressable(Theme.ACCENT_FILL, 0, 10) : pressable(Theme.RAISED, Theme.HAIRLINE_STRONG, 10));
        b.setOnClickListener(click);
        return b;
    }

    private View card(Distro d) {
        Context c = getContext();
        LinearLayout card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(round(Theme.RAISED, Theme.HAIRLINE, 14));
        LinearLayout top = new LinearLayout(c);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(Brand.tile(c, d.id, 44, 26), new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout text = new LinearLayout(c);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(12), 0, 0, 0);
        TextView name = new TextView(c);
        name.setText(d.name);
        name.setTextColor(Theme.INK);
        Theme.ui(name, 15.5f, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(name);
        int sessions = host.sessionsIn(d);
        LinearLayout meta = new LinearLayout(c);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        if (sessions > 0) {
            View dot = new View(c);
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(Theme.CODE_RUNNING);
            dot.setBackground(g);
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(7), dp(7));
            dl.rightMargin = dp(6);
            meta.addView(dot, dl);
        }
        TextView detail = new TextView(c);
        String size = host.sizeOf(d);
        detail.setText((sessions > 0 ? "Running · " + sessions + (sessions == 1 ? " session" : " sessions") : "Stopped")
                + (size.isEmpty() ? "" : " · " + size));
        detail.setTextColor(Theme.DIM);
        Theme.ui(detail, 12.5f, false);
        meta.addView(detail);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ml.topMargin = dp(2);
        text.addView(meta, ml);
        top.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(top);
        LinearLayout actions = new LinearLayout(c);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.addView(button(sessions > 0 ? "Open terminal" : "Start", true, v -> host.openTerminal(d)),
                new LinearLayout.LayoutParams(0, dp(42), 1));
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42));
        gap.leftMargin = dp(8);
        actions.addView(button("Desktop", false, v -> host.openDesktop(d)), gap);
        ImageView more = new ImageView(c);
        more.setImageDrawable(new Icons(Icons.Kind.MENU, Theme.INK, dp(1.6f)));
        more.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        more.setPadding(dp(11), dp(11), dp(11), dp(11));
        more.setContentDescription("More for " + d.name);
        more.setBackground(pressable(Theme.RAISED, Theme.HAIRLINE_STRONG, 10));
        more.setOnClickListener(v -> host.distroActions(d));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(42), dp(42));
        mlp.leftMargin = dp(8);
        actions.addView(more, mlp);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.topMargin = dp(12);
        card.addView(actions, al);
        return card;
    }

    private View dockerCard(Distro d) {
        Context c = getContext();
        LinearLayout card = new LinearLayout(c);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        // On the dark theme's ground the night card needs its edge.
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(android.graphics.Color.argb(40, 255, 255, 255)),
                round(Brand.NIGHT, Theme.light ? 0 : Theme.HAIRLINE_STRONG, 14), null));
        card.setOnClickListener(v -> host.openTerminal(d));
        ImageView logo = new ImageView(c);
        logo.setImageResource(R.drawable.logo_docker);
        logo.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(logo, new LinearLayout.LayoutParams(dp(30), dp(30)));
        LinearLayout text = new LinearLayout(c);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(12), 0, dp(8), 0);
        TextView t = new TextView(c);
        t.setText("Docker in " + d.name);
        t.setTextColor(android.graphics.Color.rgb(243, 237, 226));
        Theme.ui(t, 14, true);
        text.addView(t);
        TextView s = new TextView(c);
        s.setText("docker and docker compose work in its terminal");
        s.setTextColor(android.graphics.Color.rgb(184, 175, 162));
        Theme.ui(s, 12.5f, false);
        text.addView(s);
        card.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView open = new TextView(c);
        open.setText("Open");
        open.setTextColor(android.graphics.Color.rgb(245, 165, 36));
        Theme.ui(open, 13, true);
        card.addView(open);
        return card;
    }

    private View addTile(Distro d) {
        Context c = getContext();
        boolean night = Brand.onNight(d.id);
        LinearLayout t = new LinearLayout(c);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER);
        t.setBackground(night
                ? new RippleDrawable(ColorStateList.valueOf(android.graphics.Color.argb(40, 255, 255, 255)), round(Brand.NIGHT, 0, 12), null)
                : pressable(Theme.RAISED, Theme.HAIRLINE, 12));
        t.setContentDescription("Install " + d.name + ", " + d.size + " download");
        t.setOnClickListener(v -> host.install(d));
        t.addView(Brand.tile(c, d.id, 36, 24), new LinearLayout.LayoutParams(dp(36), dp(36)));
        TextView name = new TextView(c);
        name.setText(shortName(d));
        name.setTextColor(night ? android.graphics.Color.rgb(243, 237, 226) : Theme.INK);
        Theme.ui(name, 12, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setPadding(dp(4), dp(6), dp(4), 0);
        t.addView(name);
        return t;
    }

    /** "Rocky Linux 9" -> "Rocky": tiles are narrow. */
    static String shortName(Distro d) {
        String n = d.name.replace(" Linux", "").replace(" Security", "").replace(" Tumbleweed", "").replace(" ARM", "");
        int digit = -1;
        for (int i = 0; i < n.length(); i++) if (Character.isDigit(n.charAt(i))) { digit = i; break; }
        return (digit > 0 ? n.substring(0, digit) : n).trim();
    }

}
