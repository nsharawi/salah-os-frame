package com.paltech.salahos;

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
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;

/**
 * Live screen for remote support. Runs only inside a support session the owner allowed on the device's own screen
 * (js/support.js), and only while the team has the Live screen open. It keeps the latest picture of the screen as a
 * small JPEG, about once a second, which the page reads with SalahFrame.rsFrame() and sends to the console.
 * Nothing is recorded or kept: one picture in memory, replaced by the next, dropped when the session ends.
 *
 * Android asks before an app may see the screen. A frame has nobody to answer, so the app first gives itself that
 * permission over its own control channel (appops PROJECT_MEDIA), and Android then skips the question.
 */
public class ScreenCap extends Service {
    static final int REQ = 7301;
    private static final String CH = "support";
    private static final long EVERY = 900;

    private static volatile ScreenCap running;
    private static volatile String latest = "";
    private static volatile int seq = 0;
    private static volatile int w = 0, h = 0;

    private MediaProjection mp;
    private VirtualDisplay vd;
    private ImageReader ir;
    private HandlerThread th;
    private Handler bg;
    private long lastCrc = -1;

    static boolean on() { return running != null; }

    /** The latest picture as base64 JPEG with its number, "n|w|h|data", or "" when there is nothing newer than since. */
    static String frame(int since) {
        if (running == null || seq == since || latest.isEmpty()) return "";
        return seq + "|" + w + "|" + h + "|" + latest;
    }

    /** Asks Android for the screen (no question on a frame: the app has allowed itself first). Called on the UI thread. */
    static void start(final Activity a) {
        if (running != null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                HostControl.shell(a, "appops set " + a.getPackageName() + " PROJECT_MEDIA allow");
                a.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try {
                            MediaProjectionManager m = (MediaProjectionManager) a.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                            a.startActivityForResult(m.createScreenCaptureIntent(), REQ);
                        } catch (Throwable ignored) { }
                    }
                });
            }
        }).start();
    }

    /** Android's answer, from MainActivity.onActivityResult. */
    static void granted(Context c, int code, Intent data) {
        if (code != Activity.RESULT_OK || data == null) return;
        Intent i = new Intent(c, ScreenCap.class).putExtra("code", code).putExtra("data", data);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static void stop(Context c) { c.stopService(new Intent(c, ScreenCap.class)); }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CH, "Salah OS support", NotificationManager.IMPORTANCE_LOW));
        Notification n = (Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this))
                .setContentTitle("Salah OS support can see this screen").setSmallIcon(R.mipmap.ic_launcher).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(1, n);
        if (mp != null || intent == null) return START_NOT_STICKY;
        try {
            Intent data = intent.getParcelableExtra("data");
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mp = m.getMediaProjection(intent.getIntExtra("code", 0), data);
            if (mp == null) { stopSelf(); return START_NOT_STICKY; }
            DisplayMetrics dm = new DisplayMetrics();
            ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
            /* small enough to send every second, large enough to read: the long side at 800 */
            float k = Math.min(1f, 800f / Math.max(dm.widthPixels, dm.heightPixels));
            w = Math.round(dm.widthPixels * k) & ~1; h = Math.round(dm.heightPixels * k) & ~1;
            th = new HandlerThread("screencap"); th.start(); bg = new Handler(th.getLooper());
            ir = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            if (Build.VERSION.SDK_INT >= 34) mp.registerCallback(new MediaProjection.Callback() { @Override public void onStop() { stopSelf(); } }, bg);
            vd = mp.createVirtualDisplay("salahos-support", w, h, Math.max(120, Math.round(dm.densityDpi * k)),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, ir.getSurface(), null, bg);
            running = this;
            bg.postDelayed(grab, 300);
        } catch (Throwable t) { stopSelf(); }
        return START_NOT_STICKY;
    }

    private final Runnable grab = new Runnable() {
        @Override public void run() {
            if (running == null) return;
            Image im = null;
            try {
                im = ir.acquireLatestImage();
                if (im != null) {
                    Image.Plane p = im.getPlanes()[0];
                    ByteBuffer b = p.getBuffer();
                    int ps = p.getPixelStride(), rs = p.getRowStride(), pad = rs - ps * w;
                    Bitmap bm = Bitmap.createBitmap(w + pad / ps, h, Bitmap.Config.ARGB_8888);
                    bm.copyPixelsFromBuffer(b);
                    Bitmap out = pad > 0 ? Bitmap.createBitmap(bm, 0, 0, w, h) : bm;
                    ByteArrayOutputStream o = new ByteArrayOutputStream();
                    out.compress(Bitmap.CompressFormat.JPEG, 55, o);
                    if (out != bm) out.recycle(); bm.recycle();
                    byte[] j = o.toByteArray();
                    CRC32 c = new CRC32(); c.update(j);
                    if (c.getValue() != lastCrc) { lastCrc = c.getValue(); latest = Base64.encodeToString(j, Base64.NO_WRAP); seq++; }
                }
            } catch (Throwable ignored) {
            } finally { if (im != null) try { im.close(); } catch (Throwable ignored) { } }
            if (running != null) bg.postDelayed(this, EVERY);
        }
    };

    @Override
    public void onDestroy() {
        running = null; latest = "";
        try { if (vd != null) vd.release(); } catch (Throwable ignored) { }
        try { if (mp != null) mp.stop(); } catch (Throwable ignored) { }
        try { if (ir != null) ir.close(); } catch (Throwable ignored) { }
        try { if (th != null) th.quitSafely(); } catch (Throwable ignored) { }
        mp = null; vd = null; ir = null;
        super.onDestroy();
    }
}
