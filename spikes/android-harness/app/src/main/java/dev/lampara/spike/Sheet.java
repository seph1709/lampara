package dev.lampara.spike;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Lampara's one surface for choices: a bottom sheet in the app's own look (matte surface,
 * hairlines, tracked caps for headings), used for the menu, distributions, sessions,
 * settings and confirmations, so the app speaks one visual language instead of Android's
 * stock dialogs beside its own.
 *
 * <p>Rows are 56dp (label, optional detail line), with a ripple on press. It slides up from the
 * bottom edge, within thumb reach, and leaves faster than it came (260 / 180 ms, a strong
 * ease-out); the scrim dims what is behind. Back or a tap on the scrim closes it, unless it is
 * a required choice. Android's animator scale applies: with animations off it simply appears.
 */
final class Sheet {
    private static final List<Sheet> OPEN = new ArrayList<>();
    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.23f, 1f, 0.32f, 1f);
    private static final PathInterpolator EASE_IN_OUT = new PathInterpolator(0.77f, 0f, 0.175f, 1f);

    private final Activity activity;
    private final FrameLayout overlay;
    private final View scrim;
    private final LinearLayout panel;
    private final LinearLayout body;
    private boolean required;
    private boolean closing;
    private Runnable onDismiss;
    /** Android 13+: the back gesture reaches an open sheet through this, not onBackPressed. */
    private Object backCallback;

    Sheet(Activity a, String title) {
        activity = a;
        overlay = new FrameLayout(a);
        scrim = new View(a);
        scrim.setBackgroundColor(Color.argb(150, 0, 0, 0));
        scrim.setOnClickListener(v -> {
            if (!required) dismiss();
        });
        overlay.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Theme.SURFACE);
        float r = dp(18);
        bg.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        bg.setStroke(Math.max(1, dp(1) / 2), Theme.HAIRLINE);
        panel.setBackground(bg);
        panel.setClickable(true); // taps on the panel are not taps on the scrim
        panel.setPadding(0, dp(10), 0, dp(12));

        View handle = new View(a);
        GradientDrawable h = new GradientDrawable();
        h.setColor(Theme.HAIRLINE_STRONG);
        h.setCornerRadius(dp(2));
        handle.setBackground(h);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        hp.bottomMargin = dp(10);
        panel.addView(handle, hp);

        if (title != null) {
            // The title is a heading (large, plain case); tracked caps are the groups' only.
            TextView t = new TextView(a);
            t.setText(title);
            t.setTextColor(Theme.INK);
            t.setTextSize(20);
            t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
            t.setPadding(dp(24), dp(4), dp(24), dp(8));
            panel.addView(t);
        }
        body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        overlay.addView(panel, pp);
        // Room for the system bars at the bottom (gesture bar, buttons).
        overlay.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            panel.setPadding(0, dp(10), 0, dp(12) + bottom);
            return insets;
        });
    }

    /** A choice that must be made (the first distribution): no scrim tap, no Back. */
    Sheet required() {
        required = true;
        return this;
    }

    Sheet onDismiss(Runnable r) {
        onDismiss = r;
        return this;
    }

    /** A group heading. */
    Sheet section(String name) {
        TextView t = new TextView(activity);
        t.setText(name);
        Theme.caps(t, activity, 10);
        t.setTextColor(Theme.DIM);
        t.setPadding(dp(24), dp(body.getChildCount() == 0 ? 4 : 18), dp(24), dp(6));
        body.addView(t);
        return this;
    }

    /** A row: label, optional detail (a second line), the action closing the sheet first. */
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
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(24), dp(10), dp(24), dp(10));
        row.setBackground(ripple());
        TextView l = new TextView(activity);
        l.setText(label);
        l.setTextColor(color);
        l.setTextSize(16);
        row.addView(l);
        if (detail != null && detail.length() > 0) {
            TextView d = new TextView(activity);
            d.setText(detail);
            d.setTextColor(Theme.DIM);
            d.setTextSize(13);
            d.setPadding(0, dp(2), 0, 0);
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

    /** An on/off setting: the whole row toggles it; the sheet stays open. */
    Sheet toggle(String label, boolean on, java.util.function.Consumer<Boolean> changed) {
        Switch s = new Switch(activity);
        s.setText(label);
        s.setTextColor(Theme.INK);
        s.setTextSize(16);
        s.setChecked(on);
        s.setMinHeight(dp(56));
        s.setPadding(dp(24), 0, dp(24), 0);
        s.setBackground(ripple());
        s.setThumbTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}}, new int[] {Theme.INK, Theme.DIM}));
        s.setTrackTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}}, new int[] {Theme.CODE_SYSTEM_LIGHT, Theme.CODE_IDLE}));
        s.setOnCheckedChangeListener((b, v) -> changed.accept(v));
        body.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return this;
    }

    /** A value on a range, with its current value beside the label, changed live. */
    Sheet slider(String label, int min, int max, int value, java.util.function.IntConsumer changed) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), dp(4));
        TextView l = new TextView(activity);
        l.setTextColor(Theme.INK);
        l.setTextSize(16);
        l.setText(label + "   " + value);
        box.addView(l);
        SeekBar bar = new SeekBar(activity);
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setContentDescription(label);
        bar.setProgressTintList(ColorStateList.valueOf(Theme.CODE_SYSTEM_LIGHT));
        bar.setThumbTintList(ColorStateList.valueOf(Theme.INK));
        bar.setPadding(0, dp(12), 0, dp(12));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) {
                if (!user) return;
                l.setText(label + "   " + (min + p));
                changed.accept(min + p);
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        body.addView(box);
        return this;
    }

    /** A paragraph (explanations before a permission, a confirmation's consequences). */
    Sheet text(CharSequence s) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextColor(Theme.OUTPUT);
        t.setTextSize(15);
        t.setLineSpacing(0, 1.25f);
        t.setPadding(dp(24), dp(4), dp(24), dp(12));
        body.addView(t);
        return this;
    }

    void show() {
        ViewGroup content = activity.findViewById(android.R.id.content);
        content.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        OPEN.add(this);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.window.OnBackInvokedCallback cb = () -> {
                if (!required) dismiss();
            };
            backCallback = cb;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb);
        }
        overlay.requestApplyInsets();
        scrim.setAlpha(0f);
        panel.setAlpha(0f);
        panel.post(() -> {
            panel.setAlpha(1f);
            panel.setTranslationY(panel.getHeight());
            scrim.animate().alpha(1f).setDuration(200).setInterpolator(EASE_OUT).start();
            panel.animate().translationY(0).setDuration(260).setInterpolator(EASE_OUT).start();
        });
    }

    void dismiss() {
        if (closing) return;
        closing = true;
        OPEN.remove(this);
        if (android.os.Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backCallback);
        }
        scrim.animate().alpha(0f).setDuration(160).setInterpolator(EASE_IN_OUT).start();
        panel.animate().translationY(panel.getHeight()).setDuration(180).setInterpolator(EASE_IN_OUT)
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(Animator animation) {
                        ViewGroup parent = (ViewGroup) overlay.getParent();
                        if (parent != null) parent.removeView(overlay);
                    }
                }).start();
        if (onDismiss != null) onDismiss.run();
    }

    /** Back: closes the top sheet; false if there is none (or it must be answered). */
    static boolean back() {
        if (OPEN.isEmpty()) return false;
        Sheet top = OPEN.get(OPEN.size() - 1);
        if (!top.required) top.dismiss();
        return true;
    }

    static boolean anyOpen() {
        return !OPEN.isEmpty();
    }

    /** For tests and on a new screen: forget sheets of a destroyed activity. */
    static void clear() {
        OPEN.clear();
    }

    private android.graphics.drawable.Drawable ripple() {
        return new RippleDrawable(ColorStateList.valueOf(Theme.PRESS), null, new ColorDrawable(0xffffffff));
    }

    private int dp(int v) {
        return Theme.dp(activity, v);
    }
}
