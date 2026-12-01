package dev.lampara.spike;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Lampara's one surface for choices, in the manner of a developer tool's menus and dialogs: a
 * compact panel (raised surface, 1px border, small radius, a soft shadow) used for the menu,
 * distributions, sessions, settings and confirmations, so the app speaks one visual language
 * instead of Android's stock dialogs beside its own.
 *
 * <p>Two placements: {@link #anchor} drops it from a control (the menu, under its button, as a
 * dropdown); otherwise it is a dialog centred on the screen over a light scrim. It appears and
 * goes at once: no slide, no fade (a menu opened many times a day should not make anyone wait).
 * Back or a tap outside closes it, unless it is a required choice.
 */
final class Sheet {
    private static final List<Sheet> OPEN = new ArrayList<>();

    private final Activity activity;
    private final FrameLayout overlay;
    private final LinearLayout panel;
    private final LinearLayout body;
    private View anchor;
    private boolean required;
    private boolean closed;
    private Runnable onDismiss;
    /** The panel's tallest: 85% of the screen (a dialog) or what is below the anchor (a menu). */
    private int panelMax = Integer.MAX_VALUE;
    /** Android 13+: the back gesture reaches an open panel through this, not onBackPressed. */
    private Object backCallback;

    Sheet(Activity a, String title) {
        activity = a;
        overlay = new FrameLayout(a) {
            @Override protected void onMeasure(int w, int h) {
                int avail = MeasureSpec.getSize(h) - getPaddingTop() - getPaddingBottom();
                panelMax = Math.max(dp(160), anchor != null ? avail - top() - dp(12) : avail * 85 / 100);
                super.onMeasure(w, h);
            }
        };
        overlay.setOnClickListener(v -> {
            if (!required) dismiss();
        });

        panel = new LinearLayout(a) {
            @Override protected void onMeasure(int w, int h) {
                // The rows scroll within the panel's tallest.
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(panelMax, MeasureSpec.getSize(h)), MeasureSpec.AT_MOST));
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.RAISED);
        bg.setCornerRadius(dp(10));
        bg.setStroke(Math.max(1, dp(1) / 2), Theme.HAIRLINE_STRONG);
        panel.setBackground(bg);
        panel.setElevation(dp(8));
        panel.setClipToOutline(true);
        panel.setClickable(true); // taps on the panel are not taps outside it
        panel.setPadding(0, dp(6), 0, dp(6));

        if (title != null) {
            TextView t = new TextView(a);
            t.setText(title);
            t.setTextColor(Theme.INK);
            Theme.ui(t, 16, true);
            t.setPadding(dp(16), dp(10), dp(16), dp(6));
            panel.addView(t);
        }
        body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay.addView(panel);
    }

    /** Drops the panel from `v` (its top right under v's bottom right): a dropdown menu. */
    Sheet anchor(View v) {
        anchor = v;
        return this;
    }

    /** A choice that must be made (the first distribution): no tap outside, no Back. */
    Sheet required() {
        required = true;
        return this;
    }

    Sheet onDismiss(Runnable r) {
        onDismiss = r;
        return this;
    }

    /** A group heading; groups after the first are set off by a divider. */
    Sheet section(String name) {
        if (body.getChildCount() > 0) {
            View line = new View(activity);
            line.setBackgroundColor(Theme.HAIRLINE);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
            lp.topMargin = dp(6);
            lp.bottomMargin = dp(4);
            body.addView(line, lp);
        }
        if (name == null || name.trim().isEmpty()) return this;
        TextView t = new TextView(activity);
        t.setText(name);
        Theme.heading(t);
        t.setPadding(dp(16), dp(6), dp(16), dp(2));
        body.addView(t);
        return this;
    }

    /** A row: label, optional detail (a second line), the action closing the panel first. */
    Sheet row(CharSequence label, CharSequence detail, Runnable action) {
        return row(label, detail, Theme.INK, action);
    }

    /** A destructive row (removing, replacing): its label in the failure colour. */
    Sheet danger(CharSequence label, CharSequence detail, Runnable action) {
        return row(label, detail, Theme.CODE_FAILED_TEXT, action);
    }

    private Sheet row(CharSequence label, CharSequence detail, int color, Runnable action) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48)); // the touch target; the text sits compact within it
        row.setPadding(dp(16), dp(7), dp(16), dp(7));
        row.setBackground(ripple());
        TextView l = new TextView(activity);
        l.setText(label);
        l.setTextColor(color);
        Theme.ui(l, 15, false);
        row.addView(l);
        if (detail != null && detail.length() > 0) {
            TextView d = new TextView(activity);
            d.setText(detail);
            d.setTextColor(Theme.DIM);
            Theme.ui(d, 12.5f, false);
            d.setPadding(0, dp(1), 0, 0);
            row.addView(d);
        }
        row.setContentDescription(detail == null ? label : label + ", " + detail);
        row.setOnClickListener(v -> {
            dismiss();
            if (action != null) action.run();
        });
        body.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return this;
    }

    /** An on/off setting: the whole row toggles it; the panel stays open. */
    Sheet toggle(String label, boolean on, java.util.function.Consumer<Boolean> changed) {
        Switch s = new Switch(activity);
        s.setText(label);
        s.setTextColor(Theme.INK);
        Theme.ui(s, 15, false);
        s.setChecked(on);
        s.setMinHeight(dp(48));
        s.setPadding(dp(16), 0, dp(16), 0);
        s.setBackground(ripple());
        s.setThumbTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                new int[] {Color.WHITE, Theme.light ? Color.WHITE : Theme.DIM}));
        s.setTrackTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}},
                new int[] {Theme.CODE_SYSTEM, Theme.HAIRLINE_STRONG}));
        s.setOnCheckedChangeListener((b, v) -> changed.accept(v));
        body.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return this;
    }

    /** A value on a range, its current value at the right in mono, changed live. */
    Sheet slider(String label, int min, int max, int value, java.util.function.IntConsumer changed) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        LinearLayout head = new LinearLayout(activity);
        TextView l = new TextView(activity);
        l.setTextColor(Theme.INK);
        Theme.ui(l, 15, false);
        l.setText(label);
        head.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView n = new TextView(activity);
        n.setTextColor(Theme.DIM);
        n.setTypeface(Theme.MONO);
        n.setTextSize(13);
        n.setText(String.valueOf(value));
        head.addView(n);
        box.addView(head);
        SeekBar bar = new SeekBar(activity);
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setContentDescription(label);
        bar.setProgressTintList(ColorStateList.valueOf(Theme.CODE_SYSTEM));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Theme.HAIRLINE_STRONG));
        bar.setThumbTintList(ColorStateList.valueOf(Theme.CODE_SYSTEM));
        bar.setPadding(0, dp(10), 0, dp(10));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (!user) return;
                n.setText(String.valueOf(min + p));
                changed.accept(min + p);
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
        body.addView(box);
        return this;
    }

    /** A paragraph (explanations before a permission, a confirmation's consequences). */
    Sheet text(CharSequence s) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(Theme.OUTPUT);
        Theme.ui(t, 14, false);
        t.setLineSpacing(0, 1.3f);
        t.setPadding(dp(16), dp(2), dp(16), dp(10));
        body.addView(t);
        return this;
    }

    void show() {
        ViewGroup content = activity.findViewById(android.R.id.content);
        boolean menu = anchor != null;
        overlay.setBackgroundColor(menu ? 0 : Theme.SCRIM);
        int screen = content.getWidth() > 0 ? content.getWidth() : activity.getResources().getDisplayMetrics().widthPixels;
        int width = menu ? Math.min(dp(288), screen - dp(16)) : Math.min(dp(440), screen - dp(32));
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT,
                menu ? Gravity.TOP | Gravity.END : Gravity.CENTER);
        if (menu) {
            pp.topMargin = top();
            pp.rightMargin = Math.max(dp(8), screen - right());
        }
        panel.setLayoutParams(pp);
        // A dialog stays clear of the system bars and the keyboard (edge-to-edge on Android 15+).
        overlay.setOnApplyWindowInsetsListener((v, insets) -> {
            if (!menu) v.setPadding(0, insets.getSystemWindowInsetTop(), 0, insets.getSystemWindowInsetBottom());
            return insets;
        });
        content.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.requestApplyInsets();
        OPEN.add(this);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.window.OnBackInvokedCallback cb = () -> {
                if (!required) dismiss();
            };
            backCallback = cb;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb);
        }
    }

    /** The anchor's bottom, less a little overlap, in the content view's coordinates. */
    private int top() {
        if (anchor == null) return 0;
        return offset()[1] + anchor.getHeight() - dp(4);
    }

    /** The anchor's right edge, less its inner padding, in the content view's coordinates. */
    private int right() {
        return offset()[0] + anchor.getWidth() - dp(4);
    }

    private int[] offset() {
        int[] a = new int[2], c = new int[2];
        anchor.getLocationInWindow(a);
        activity.findViewById(android.R.id.content).getLocationInWindow(c);
        return new int[] {a[0] - c[0], a[1] - c[1]};
    }

    void dismiss() {
        if (closed) return;
        closed = true;
        OPEN.remove(this);
        if (android.os.Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backCallback);
        }
        ViewGroup parent = (ViewGroup) overlay.getParent();
        if (parent != null) parent.removeView(overlay);
        if (onDismiss != null) onDismiss.run();
    }

    /** Back: closes the top panel; false if there is none (or it must be answered). */
    static boolean back() {
        if (OPEN.isEmpty()) return false;
        Sheet top = OPEN.get(OPEN.size() - 1);
        if (!top.required) top.dismiss();
        return true;
    }

    static boolean anyOpen() {
        return !OPEN.isEmpty();
    }

    /** For tests and on a new screen: forget panels of a destroyed activity. */
    static void clear() {
        OPEN.clear();
    }

    private android.graphics.drawable.Drawable ripple() {
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, new ColorDrawable(0xffffffff));
    }

    private int dp(float v) {
        return Theme.dp(activity, v);
    }
}
