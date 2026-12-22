package dev.lampara.spike;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A script's step for the person at the phone (`lampara-ctl ask MESSAGE`): signing in, a code
 * from another app, a website's check for humans. The script waits; a notification opens the
 * window, and the bar over it ends the wait with Done or Can't. One question at a time.
 */
final class Handoff {
    private static final String CHANNEL = "handoff";
    private static final int NOTIFICATION = 3;

    /** The app's, while a shell runs (SessionService). */
    static volatile Context context;
    private static Handoff now;

    private final String message;
    private final CountDownLatch answered = new CountDownLatch(1);
    private volatile String reply;

    private Handoff(String message) {
        this.message = message;
    }

    /** What is asked at the moment, or null. */
    static synchronized String message() {
        return now == null ? null : now.message;
    }

    static synchronized void answer(boolean done) {
        if (now != null) now.end(done ? "ok done" : "error the user could not do it");
    }

    private void end(String r) {
        if (reply == null) reply = r;
        answered.countDown();
    }

    /** Asks, and waits for the answer: the control channel's reply. */
    static String ask(String message, long seconds) {
        Context c = context;
        if (c == null) return "error no terminal is running";
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled()) return "error notifications are off for Lampara: allow them in Android's settings";
        Handoff h = new Handoff(message.isEmpty() ? "A program needs you" : message);
        synchronized (Handoff.class) {
            if (now != null) return "error another question is waiting: " + now.message;
            now = h;
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Your turn", NotificationManager.IMPORTANCE_HIGH));
            nm.notify(NOTIFICATION, new Notification.Builder(c, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("Your turn")
                    .setContentText(h.message)
                    .setStyle(new Notification.BigTextStyle().bigText(h.message))
                    .setContentIntent(PendingIntent.getActivity(c, NOTIFICATION,
                            new Intent(c, DisplayActivity.class).putExtra(DisplayActivity.WINDOWS, true)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                    .build());
        }
        try {
            if (!h.answered.await(seconds, TimeUnit.SECONDS)) h.end("error no answer in " + seconds + " seconds");
        } catch (InterruptedException e) {
            h.end("error interrupted");
        }
        synchronized (Handoff.class) {
            now = null;
            nm.cancel(NOTIFICATION);
        }
        return h.reply;
    }

    /** The bar over the window: the question, Done and Can't. Hidden until refresh() finds one. */
    static LinearLayout bar(Context c, Runnable after) {
        LinearLayout bar = new LinearLayout(c);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int p = Theme.dp(c, 8);
        bar.setPadding(2 * p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(225, 0, 0, 0));
        bg.setCornerRadius(p);
        bar.setBackground(bg);
        TextView text = new TextView(c);
        text.setTextColor(Color.WHITE);
        text.setTextSize(14);
        text.setMaxLines(2);
        text.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.setMaxWidth(Theme.dp(c, 420));
        bar.addView(text, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(button(c, "Can't", false, after));
        bar.addView(button(c, "Done", true, after));
        bar.setVisibility(View.GONE);
        return bar;
    }

    private static TextView button(Context c, String label, boolean done, Runnable after) {
        TextView b = new TextView(c);
        b.setText(label);
        b.setTextSize(14);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(done ? Color.BLACK : Color.WHITE);
        b.setPadding(Theme.dp(c, 16), 0, Theme.dp(c, 16), 0);
        b.setMinHeight(Theme.dp(c, 48));
        if (done) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(Theme.dp(c, 8));
            b.setBackground(bg);
        }
        b.setOnClickListener(v -> {
            answer(done);
            after.run();
        });
        return b;
    }

    static void refresh(LinearLayout bar) {
        String m = message();
        bar.setVisibility(m == null ? View.GONE : View.VISIBLE);
        if (m != null) ((TextView) bar.getChildAt(0)).setText(m);
    }
}
