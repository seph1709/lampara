package dev.lampara.spike;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The phone's screen, captured for the control channel's "shot" (Control): Android's screen
 * capture (MediaProjection), which the user allows from a system dialog, once a session; held
 * by this foreground service, as Android requires, until the user stops it (the notification)
 * or the app goes. The latest frame is kept; a shot writes it as a PNG.
 */
public final class Capture extends Service {
    static final int REQUEST = 7041;
    private static final String CHANNEL = "capture";

    private static MediaProjection projection;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static Image latest;
    private static HandlerThread thread;
    private static Activity screen;       // the desktop screen, to ask the user from
    private static boolean asked;
    private static Activity askedFrom;

    /** The desktop screen is (or is no longer, null) in front: asking the user goes through it. */
    static synchronized void setScreen(Activity a) {
        screen = a;
        if (a == null) askedFrom = null;
    }

    static synchronized String shot(File out) {
        if (projection == null) {
            Activity a = screen;
            if (a == null) return "error this window is drawn by the GPU: open it on the phone's screen first (menu, Windows)";
            if (!asked || a != askedFrom) { // a screen closed before the answer never gives one
                asked = true;
                askedFrom = a;
                a.runOnUiThread(() -> {
                    MediaProjectionManager m = a.getSystemService(MediaProjectionManager.class);
                    a.startActivityForResult(m.createScreenCaptureIntent(), REQUEST);
                });
            }
            return "error waiting for the user to allow screen capture on the phone; ask again after";
        }
        if (latest == null) return "error no frame captured yet; ask again";
        try {
            Image.Plane p = latest.getPlanes()[0];
            int w = latest.getWidth(), h = latest.getHeight();
            int rowPixels = p.getRowStride() / p.getPixelStride();
            Bitmap padded = Bitmap.createBitmap(rowPixels, h, Bitmap.Config.ARGB_8888);
            ByteBuffer buf = p.getBuffer();
            buf.rewind();
            padded.copyPixelsFromBuffer(buf);
            Bitmap bmp = rowPixels == w ? padded : Bitmap.createBitmap(padded, 0, 0, w, h);
            File tmp = new File(out.getPath() + ".part");
            try (FileOutputStream f = new FileOutputStream(tmp)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, f);
            }
            if (!tmp.renameTo(out)) return "error cannot write " + out;
            UbuntuActivity.ownerAccess(out);
            return "ok " + w + " " + h + " /tmp/.lampara-display/screen.png";
        } catch (IOException | RuntimeException e) {
            return "error " + e;
        }
    }

    /** From the desktop screen's onActivityResult: the user's answer. */
    static void answered(Context c, int result, Intent data) {
        synchronized (Capture.class) {
            asked = false;
        }
        if (result != Activity.RESULT_OK || data == null) return;
        Intent i = new Intent(c, Capture.class).putExtra("result", result).putExtra("data", data);
        c.startForegroundService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Screen capture", NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, Capture.class).setAction("stop");
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Lampara is capturing the screen")
                .setContentText("For the desktop's control channel. Tap to stop.")
                .setContentIntent(android.app.PendingIntent.getService(this, 0, stop, android.app.PendingIntent.FLAG_IMMUTABLE))
                .build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(2, n);
        if (intent == null || "stop".equals(intent.getAction())) {
            release();
            stopSelf();
            return START_NOT_STICKY;
        }
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        MediaProjection p = m.getMediaProjection(intent.getIntExtra("result", 0), intent.getParcelableExtra("data"));
        if (p == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        thread = new HandlerThread("lampara-capture");
        thread.start();
        Handler h = new Handler(thread.getLooper());
        p.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                release();
                stopSelf();
            }
        }, h);
        DisplayMetrics dm = new DisplayMetrics();
        getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(dm);
        ImageReader r = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3);
        r.setOnImageAvailableListener(rd -> {
            Image img = rd.acquireLatestImage();
            if (img == null) return;
            synchronized (Capture.class) {
                if (latest != null) latest.close();
                latest = img;
            }
        }, h);
        synchronized (Capture.class) {
            projection = p;
            reader = r;
            display = p.createVirtualDisplay("lampara-capture", dm.widthPixels, dm.heightPixels, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.getSurface(), null, h);
        }
        return START_NOT_STICKY;
    }

    private static synchronized void release() {
        if (display != null) display.release();
        if (latest != null) latest.close();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        display = null;
        latest = null;
        reader = null;
        projection = null;
        if (thread != null) thread.quitSafely();
        thread = null;
    }

    @Override
    public void onDestroy() {
        release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
