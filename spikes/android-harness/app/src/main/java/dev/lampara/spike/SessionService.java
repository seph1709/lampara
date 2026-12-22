package dev.lampara.spike;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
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
 * running with the screen off while a shell is open, and a Wi-Fi lock keeps the network from
 * slowing down with it.
 */
public final class SessionService extends Service {
    private static final String CHANNEL = "session";
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    @Override
    public void onCreate() {
        super.onCreate();
        Handoff.context = getApplicationContext();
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
        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        if (wm != null) {
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lampara:session");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Not sticky: were the process killed, its shells are gone, and a service started again
        // without them would only show "running" and hold the wake lock.
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Handoff.context = null;
        Handoff.answer(false);
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
