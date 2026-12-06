package dev.lampara.spike;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Keeps Ubuntu's processes running while Lampara is not on screen.
 *
 * <p>Android freezes and kills the processes of apps in the background (the cached app
 * freezer; Android 12's phantom process killer): an {@code apt install}, {@code npm install}
 * or build stopped as soon as the user switched apps, and downloads broke ("Software caused
 * connection abort"). A foreground service, with its ongoing notification, tells Android the
 * app is doing work the user started, as terminal apps do. A partial wake lock keeps the CPU
 * running with the screen off while a shell is open.
 */
public final class SessionService extends Service {
    private static final String CHANNEL = "session";
    private PowerManager.WakeLock wake;

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Running shell", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while Linux is running, so Android keeps its programs going");
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, Flavor.SULO ? GamesActivity.class : UbuntuActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(Flavor.SULO ? "Sulo is running" : "Lampara is running")
                .setContentText(Flavor.SULO ? "Your game and its Linux keep running" : "Linux keeps running in the background")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null) {
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lampara:session");
            wake.setReferenceCounted(false);
            wake.acquire();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
