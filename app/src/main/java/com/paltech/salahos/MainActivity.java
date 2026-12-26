package com.paltech.salahos;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

/** Full-screen shell that shows https://app.salahos.com on the prayer frame. */
public class MainActivity extends Activity {
    private static final String HOME_URL = "https://app.salahos.com/";
    /* The address frames used before 1.0.91. The browser keeps each address's saved settings apart,
       so a frame that has not moved yet opens move.html on the old address once: it hands the
       settings over to the new address, and from then on the frame opens the new one directly. */
    private static final String OLD_URL = "https://salah-os.web.app/";
    private static final String PREFS = "frame", MOVED = "moved_to_app_salahos_com";
    private boolean moved() { return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(MOVED, false); }
    static boolean isOurs(String u) { return u != null && (u.startsWith(HOME_URL) || u.startsWith(OLD_URL)); }
    private boolean ours(String u) { return isOurs(u); }
    private static final String OFFLINE_URL = "file:///android_asset/offline.html";
    /* The least the mark is held once the page is ready to be seen. The frame waits for the
       page's first paint rather than for the last of its resources, so this no longer has to
       stand in for a page that is not there yet; anything longer is dead time. */
    private static final long MIN_SPLASH_MS = 120;
    /** How long the page takes to come up out of the black. */
    private static final long FADE_MS = 500;
    /** The mark goes first and quicker, so it is not still there under the page coming up. */
    private static final long MARK_FADE_MS = 260;
    /** The page's own background (--bg in the frame's stylesheet), so the fade lands on it. */
    private static final int PAGE_BG = 0xFFF6F7F8;
    private static final long RETRY_MS = 15000;
    /** How long a frame that has been on Wi-Fi is given to rejoin it at start before saying it cannot. */
    private static final long NET_WAIT_MS = 30000;
    /* The MWE-004 (RK3326) rejoins its saved Wi-Fi well after the app is up: 30 s was not enough, and every power-up
       showed the Wi-Fi screens before the frame connected by itself (Dean's bench, 11 Dec 2026). */
    private static final boolean SLOW_WIFI = "MWE-004".equals(android.os.Build.MODEL)
            || String.valueOf(android.os.Build.BOARD).toLowerCase(java.util.Locale.ROOT).contains("rk3326")
            || String.valueOf(android.os.Build.HARDWARE).startsWith("rk30");
    private static final long BOOT_NET_WAIT_MS = SLOW_WIFI ? 120000 : NET_WAIT_MS;
    /** Until when a failed first load means "the Wi-Fi is still coming up", not "there is no network". */
    private long bootWaitUntil = 0;
    private boolean netWaiting = false;

    /** The site, told which language the frame was set to, so the wizard does not ask again. */
    private String homeUrl() {
        String base = moved() ? HOME_URL : OLD_URL + "move.html";
        /* a test copy (apk-test, installed by hand) opens a web test build instead of the live site;
           builds from main never carry one, so frames in masjids always open the live site */
        if (BuildConfig.WEB.length() > 0) base = HOME_URL + "t/" + BuildConfig.WEB + "/pd.html";
        if (host == null) return base;
        String q = "";
        if (host.lang().length() > 0) q = "?lang=" + host.lang();
        if (host.netDone()) q = q.length() > 0 ? q + "&net=1" : "?net=1";
        if (handoff) q = q + (q.length() > 0 ? "&" : "?") + "pair=" + host.pairCode();
        return base + q;
    }

    /** Where the phone goes to carry on, once it is off the frame's hotspot and back on a network. */
    String pairLink() { return "https://salahos.com/s#" + host.pairCode(); }   /* salahos.com/s forwards to app.salahos.com/setup; the code stays on the phone */
    private static final String TECH_URL = "file:///android_asset/tech.html";
    private static final String SELFTEST_URL = "file:///android_asset/selftest.html";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    /* what draws the display (Engine: Android's WebView, or GeckoView in the MWE build) */
    private Engine engine;
    private View web;
    /** a person paused or played on at a Bluetooth speaker (BtOut): the page does it (js/cast.js PFCast.asked) */
    void askedAtSpeaker(String what) {
        try { if (engine != null) engine.eval("window.PFCast&&PFCast.asked&&PFCast.asked('" + ("play".equals(what) ? "play" : "pause") + "')", null); } catch (Throwable ignored) { }
    }

    /* the display's engine, for HostControl.snapshot() */
    Engine mainEngine() { return engine; }
    private HostControl host;
    private Tech tech;
    static volatile boolean resumed;
    private Engine techView;
    private View restartView;

    /*
      The frame says so before it restarts or turns off, as a phone does ("Restarting…" with a turning
      ring on black), so the screen never just goes dark. Drawn by the app itself so it shows whatever
      the page is doing. Language as the frame was set up.
    */
    static final int RESTART = 0, POWER_OFF = 1, RESET = 2, UPDATE = 3, STANDBY = 4;
    /* set when this start is the one right after an update: the frame shows "System updating…" and restarts, without the page */
    private boolean afterUpdate;
    /** Just before a restart: the screen goes dark (the backlight to its lowest, the window black), so Android's own
        "Shutting down" box, drawn over every app, is never seen. Only this window asks for it, so the brightness is
        back to normal when the frame starts again. Blocks the caller for a moment so the change is on screen. */
    void darkForRestart() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    /* Fade only the words and spinner: the black stays, so if the screen wakes again the
                       page and its menu behind are never shown. */
                    if (restartView instanceof android.view.ViewGroup) {
                        android.view.ViewGroup g = (android.view.ViewGroup) restartView;
                        for (int i = 0; i < g.getChildCount(); i++) g.getChildAt(i).animate().alpha(0f).setDuration(250).start();
                    }
                    if (web != null) web.setVisibility(View.INVISIBLE);
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = 0f;
                    getWindow().setAttributes(lp);
                    getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
                    if (root != null) root.setBackgroundColor(Color.BLACK);
                } catch (Throwable ignored) { }
            }
        });
        try { Thread.sleep(450); } catch (InterruptedException ignored) { }
        /* Then the screen off altogether: dimming alone still let the box show on the restart after an update
           (Dean, 11 Dec). Android does not wake a screen that is off to show it. */
        /* The box still showed lit on the update restart (12 Dec), so wait until the screen is really off
           before restarting, and note what happened so it can be read after the boot. */
        String diag;
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            /* On the menu restart the screen came back on 0.26 s after the lock (12 Dec), so it only counts
               as off once it has stayed off for 400 ms; each time it wakes, lock it again (up to 4 s). */
            android.app.admin.DevicePolicyManager dpm =
                (android.app.admin.DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
            long t0 = android.os.SystemClock.uptimeMillis(), offSince = -1;
            int locks = 0;
            while (android.os.SystemClock.uptimeMillis() - t0 < 4000) {
                long now = android.os.SystemClock.uptimeMillis();
                if (pm.isInteractive()) {
                    offSince = -1;
                    dpm.lockNow();
                    locks++;
                    Thread.sleep(100);
                    continue;
                }
                if (offSince < 0) offSince = now;
                if (now - offSince >= 400) break;
                Thread.sleep(25);
            }
            long took = android.os.SystemClock.uptimeMillis() - t0;
            diag = (pm.isInteractive() ? "still on" : "off") + " after " + took + " ms, " + locks + " lock(s)";
        } catch (Throwable t) { diag = "lockNow failed: " + t; }
        android.util.Log.w("SalahOS", "screen off before restart: " + diag);
        try {
            getSharedPreferences("frame", MODE_PRIVATE).edit()
                .putString("restart_diag", diag + " @" + System.currentTimeMillis()).commit();
        } catch (Throwable ignored) { }
    }

    void showRestarting(final int kind) {
        /* read now: a reset clears the saved language a moment later */
        final boolean ar = "ar".equals(getSharedPreferences("frame", MODE_PRIVATE).getString("ui_lang", ""));
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (restartView != null) return;
                try {
                    android.widget.LinearLayout col = new android.widget.LinearLayout(MainActivity.this);
                    col.setOrientation(android.widget.LinearLayout.VERTICAL);
                    col.setGravity(android.view.Gravity.CENTER);
                    col.setBackgroundColor(Color.BLACK);
                    col.setClickable(true);   /* nothing behind it takes a touch now */
                    android.widget.TextView tv = new android.widget.TextView(MainActivity.this);
                    String[] en = { "Restarting…", "Powering off…", "Resetting…", "System updating…", "Powering off…" };
                    String[] arT = { "جارٍ إعادة التشغيل…", "جارٍ إيقاف التشغيل…", "جارٍ إعادة الضبط…", "جارٍ تحديث النظام…", "جارٍ إيقاف التشغيل…" };
                    tv.setText((ar ? arT : en)[kind]);
                    tv.setTextColor(Color.WHITE);
                    tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 36);
                    try {
                        android.graphics.Typeface c = android.graphics.Typeface.createFromAsset(getAssets(), "fonts/Cairo.ttf");
                        tv.setTypeface(android.graphics.Typeface.create(c, 500, false));
                    } catch (Throwable ignored) { }
                    tv.setGravity(android.view.Gravity.CENTER);
                    col.addView(tv, new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    android.widget.ProgressBar pb = new android.widget.ProgressBar(MainActivity.this);
                    pb.setIndeterminate(true);
                    pb.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
                    android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(64, 64);
                    lp.topMargin = 32;
                    col.addView(pb, lp);
                    if (kind == STANDBY) {
                        android.widget.TextView how = new android.widget.TextView(MainActivity.this);
                        how.setText(ar ? "للتشغيل، يُرجى الضغط على الزر الخلفي" : "To turn on, press the button on the back");
                        how.setTextColor(Color.WHITE);
                        how.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 36);
                        how.setTypeface(tv.getTypeface());
                        how.setGravity(android.view.Gravity.CENTER);
                        android.widget.LinearLayout.LayoutParams hp = new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        hp.topMargin = 32;
                        col.addView(how, hp);
                    }
                    root.addView(col, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    restartView = col;
                } catch (Throwable t) { android.util.Log.w("SalahOS", "restart screen: " + t); }
            }
        });
    }

    /* ---- Power off on a frame that cannot stay off (the Onn: HostControl.hostAction). The page is closed, so nothing
       can play or wake it, and the screen and back light go off. The power button on the back lights the screen, and the
       frame starts afresh. Losing power ends it too: the frame then starts as usual. ---- */
    private static final String STANDBY_BOOT = "standby_boot";
    private volatile boolean standby;
    private android.os.PowerManager.WakeLock standbyLock;
    private android.content.BroadcastReceiver standbyWake;

    private int bootCount() { return android.provider.Settings.Global.getInt(getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, -1); }

    /** Called off the main thread. */
    void standby() {
        if (standby) return;
        standby = true;
        showRestarting(STANDBY);
        try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(STANDBY_BOOT, bootCount()).commit();
        runOnUiThread(new Runnable() { @Override public void run() { goQuiet(); } });
        try {
            /* no lock screen in front of the display when the button lights the screen again */
            ((android.app.admin.DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE))
                    .setKeyguardDisabled(new android.content.ComponentName(this, Admin.class), true);
        } catch (Throwable t) { android.util.Log.w("SalahOS", "standby keyguard: " + t); }
        darkForRestart();   /* the screen off, and off again should something light it straight away */
        runOnUiThread(new Runnable() { @Override public void run() { waitForButton(); } });
    }

    /** The page closed and everything it was playing with it. */
    private void goQuiet() {
        ui.removeCallbacks(retry);
        offline = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (host != null) { host.quiet(); host.writeBackLight(false); }
        if (engine != null) engine.load("about:blank");
        try {
            /* The frame itself stays awake: its Wi-Fi keeps its connection and the button answers at once. */
            if (standbyLock == null) {
                standbyLock = ((android.os.PowerManager) getSystemService(POWER_SERVICE))
                        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "salahos:standby");
                standbyLock.setReferenceCounted(false);
            }
            standbyLock.acquire();
        } catch (Throwable t) { android.util.Log.w("SalahOS", "standby lock: " + t); }
    }

    private void waitForButton() {
        if (standbyWake != null || isDestroyed()) return;
        standbyWake = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { endStandby(); }
        };
        registerReceiver(standbyWake, new android.content.IntentFilter(Intent.ACTION_SCREEN_ON));
        android.util.Log.i("SalahOS", "standby: waiting for the button");
        /* pressed between the screen going off and now */
        if (((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive()) endStandby();
    }

    private void endStandby() {
        if (!standby) return;
        standby = false;
        woke = true;
        android.util.Log.i("SalahOS", "standby: over");
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(STANDBY_BOOT).commit();
        recreate();   /* a new start: brightness, back light and page as after power-on */
    }

    /** The button has just ended a standby: the next start holds the mark until the page has drawn. */
    private static boolean woke;

    private void releaseStandby() {
        if (standbyWake != null) { try { unregisterReceiver(standbyWake); } catch (Throwable ignored) { } standbyWake = null; }
        if (standbyLock != null) { try { standbyLock.release(); } catch (Throwable ignored) { } standbyLock = null; }
    }

    /** Android stopped the app while the frame was off, and started it again unseen: it stays off. */
    private boolean stillOff() {
        android.content.SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!p.contains(STANDBY_BOOT)) return false;
        boolean off = p.getInt(STANDBY_BOOT, -2) == bootCount()
                && !((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
        if (!off) p.edit().remove(STANDBY_BOOT).commit();
        return off;
    }

    /** Clears what the page keeps in the browser (its settings, cookies), for a factory reset. */
    void clearWebData() {
        runOnUiThread(new Runnable() {
            @Override public void run() { if (engine != null) engine.clearAllData(); }
        });
    }

    /** Takes the restart screen away again, when Android refused to restart. */
    void hideRestarting() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (restartView == null) return;
                try { root.removeView(restartView); } catch (Throwable ignored) { }
                restartView = null;
            }
        });
    }
    private Engine selfTestView;
    private SelfTest selfTest;
    /* the last good time, once a minute (Clock): restored after a power cut */
    private final Runnable clockTick = new Runnable() {
        @Override public void run() { Clock.tick(MainActivity.this); ui.postDelayed(this, 60L * 1000); }
    };
    static volatile String clockStart = "ok";
    private final Runnable updateTick = new Runnable() {
        @Override public void run() {
            if (host != null && !standby) host.autoCheck();   /* an update would restart, and light, a frame that is off */
            ui.postDelayed(this, 30L * 60 * 1000);
        }
    };
    /** Up to this long after power-on a start counts as straight after the boot animation. */
    private static final long COLD_MS = 4 * 60 * 1000;
    /** The walk-in, from walk() to it having faded off the screen underneath (boot-intro.html, overlay=1). */
    private static final long INTRO_MS = 6600;
    private android.webkit.WebView intro;
    private boolean introLoaded;
    private boolean walking;
    /** Until the opening is off the page: the page plays no sound under it (HostControl.opening). */
    volatile boolean opening = true;
    private boolean shown;      /* the page has been faded up; it is not done twice */
    private Drawable mark;      /* the window's backing, the mark on black */
    private long startedAt;
    private boolean offline;
    /* True from a failed load of the site until the next attempt starts. WebView reports
       onPageFinished for a page that FAILED too, with the site's own address, straight after
       onReceivedError. Without this that call looked like success: it cleared `offline` while the
       no-internet page was on screen, which silently stopped the retries and made the Wi-Fi
       button on that page do nothing. */
    private boolean loadFailed;
    /** Set while the site is being loaded straight after a phone put this frame on Wi-Fi. */
    private boolean handoff = false;
    
    private final Runnable retry = new Runnable() {
        @Override public void run() {
            /* While the hotspot is up the buyer is in the middle of setting Wi-Fi up on their
               phone, and reloading underneath them would throw that away. The phone's own answer
               brings the site back instead, through onHotspotJoined(). */
            if (!offline || web == null) return;
            /* With nothing carrying traffic there is no point asking for the site, and asking
               would reload the page under someone typing a Wi-Fi password into it. Look again
               later instead. */
            if (host.netBusy() || !hasNetwork()) { ui.postDelayed(this, RETRY_MS); return; }
            loadFailed = false; engine.load(homeUrl());
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        clockStart = Clock.restore(this);
        /* The frame's own Wi-Fi on at every start: a setup hotspot that came down could leave it off, and a frame
           with its radio off sat on "Let's get you connected" for good. As device owner the app may switch it on. */
        new Thread(new Runnable() { @Override public void run() {
            try { android.net.wifi.WifiManager w = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                  if (w != null && !w.isWifiEnabled() && FrameWifi.isOwner(MainActivity.this)) w.setWifiEnabled(true); } catch (Throwable ignored) { }
        } }).start();
        /* If first setup opened the control channel and the app stopped before closing it, close it now. */
        HostControl.closeSetupChannel(this, getSharedPreferences("frame", MODE_PRIVATE));
        /* A power cut in the first minutes after the app updated itself can leave Android's record of the
           update unwritten, and the frame then starts the image's old app (seen on the dev frame, Nov 2026).
           So once after each new version, write everything to storage. */
        try {
            android.content.SharedPreferences fp = getSharedPreferences("frame", MODE_PRIVATE);
            long code = getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
            long had = fp.getLong("synced_code", 0);
            /* a new or reset frame has no settings at the old address to hand over */
            if (had == 0) fp.edit().putBoolean(MOVED, true).apply();
            if (had != code) {
                fp.edit().putLong("synced_code", code).commit();
                /* After an update (not the first install) the whole frame restarts once, the way a phone
                   does after a system update, so the new version starts on a clean frame. Storage is
                   written first; the restart comes once that is done. */
                if (had != 0) {
                    afterUpdate = true;   /* "System updating…" goes up as soon as the window exists, below */
                    if (FrameWifi.isOwner(this)) {
                        HostControl.shellAsync(this, "sync");
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    android.app.admin.DevicePolicyManager dpm = (android.app.admin.DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
                                    /* dark first, so Android's "Shutting down" box is never seen */
                                    new Thread(new Runnable() { @Override public void run() {
                                        darkForRestart();
                                        try { dpm.reboot(new android.content.ComponentName(MainActivity.this, Admin.class)); }
                                        catch (Throwable t) { android.util.Log.w("SalahOS", "restart after update: " + t); }
                                    } }).start();
                                } catch (Throwable t) { android.util.Log.w("SalahOS", "restart after update: " + t); }
                            }
                        }, 8000);
                    } else HostControl.shellAsync(this, "sleep 5; sync; reboot");
                } else HostControl.shellAsync(this, "sleep 20; sync");
            }
        } catch (Throwable ignored) { }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startedAt = System.currentTimeMillis();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        /* The window's own backing, held so the mark on it can be faded out later. It is the same
           mark on the same black that the starting window, the wallpaper and the boot logo show,
           so the moment the app takes over nothing on screen changes. */
        mark = getDrawable(R.drawable.window_logo);
        /* its own copy: fading it otherwise fades every later one in this process too, and a frame woken from
           Power off for the second time showed black with no logo (bench Onn, 23 Dec) */
        if (mark != null) mark = mark.mutate();
        /* Straight after power-on the boot animation hands over to the walk-in page (boot-intro.html), which
           opens on the animation's last frame and holds it until the first page is ready. Its own black is
           the backing then, with no second mark that could show between the two. */
        standby = !afterUpdate && stillOff();
        boolean cold = !afterUpdate && !standby && !woke && SystemClock.elapsedRealtime() < COLD_MS;
        if (mark != null) getWindow().setBackgroundDrawable(mark);
        /* Woken by the button: the root's black would hide the window's mark until the page is up, about 4 s that
           look like a frame that did not hear the button. So the root carries the mark, and the page fades up over it. */
        if (woke) root.setBackground(getDrawable(R.drawable.window_logo));

        host = new HostControl(this);
        host.firstVolume();
        host.firstBrightness();
        host.applySaved();
        tech = new Tech(this);
        selfTest = new SelfTest(this);
        engine = Engine.main(this, host, new Engine.Events() {
            @Override public void started(String url) {
                if (url != null && url.startsWith("https://")) siteStarted = true;
                host.trusted = ours(url);
                host.local = url != null && url.startsWith("file:///android_asset/");
            }
            /* A page out of this app is real whatever the site did; loadFailed only tells us
               the site's own address came back as a failure. */
            @Override public void visible(String url) { if (!loadFailed || (url != null && url.startsWith("file:///android_asset/"))) { uncover(); showPage(); } }
            @Override public void finished(String url) { pageFinished(url); }
            @Override public void failed() {
                /* the browser's own "Webpage not available" is never seen: the page is hidden until a real one is painted */
                if (web != null) web.setVisibility(View.INVISIBLE);
                /* Joined but not yet through to the internet right after a start: keep the mark up and keep waiting. */
                if (SystemClock.elapsedRealtime() < bootWaitUntil) { loadFailed = true; if (!netWaiting) waitForNetwork(bootWaitUntil); return; }
                goOffline();
            }
            @Override public void gone() { ui.post(new Runnable() { @Override public void run() { recreate(); } }); }
        });
        web = engine.view();
        /* The page's own colour, not black: the page fades up over the lightening backing, and a
           black sheet behind it while it does would show through as a dark edge. */
        web.setBackgroundColor(PAGE_BG);
        engine.expose(host, "SalahFrame");
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        /* No splash of its own any more: the mark has been on screen since the frame was switched
           on, and one more copy of it for a moment was not worth the step it made. What is left is
           the window's own backing, which is that same mark on black, so nothing changes at the
           moment the app takes over. Once the page is ready the backing lightens to the page's
           colour and the page fades up through it: the frame is never cut from one screen to
           another, it is only ever lit. */
        web.setAlpha(0f);
        if (cold) {
            try {
                /* The window's backing is that same held frame, so nothing still loading (black) can show between
                   the boot animation and the walk-in page; the page underneath stays hidden until the walk-in. */
                root.setBackgroundColor(Color.TRANSPARENT);
                intro = new android.webkit.WebView(this);
                intro.getSettings().setJavaScriptEnabled(true);
                intro.setBackgroundColor(Color.TRANSPARENT);
                intro.setAlpha(0f);
                intro.setWebViewClient(new android.webkit.WebViewClient() {
                    @Override public void onPageFinished(final android.webkit.WebView v, String url) {
                        introLoaded = true;
                        /* shown as soon as it has drawn, so the word's light keeps moving while the frame waits */
                        v.postDelayed(new Runnable() { @Override public void run() {
                            v.setAlpha(1f);
                            /* the page underneath goes up now, behind it, not at the walk-in: putting it up then
                               stalled the screen for half a second and swallowed the word's fade (1.0.183) */
                            if (web != null && root != null) {
                                web.setAlpha(1f);
                                root.setBackgroundColor(PAGE_BG);
                            }
                        } }, 200);
                    }
                });
                intro.loadUrl("file:///android_asset/boot-intro.html?from=boot&hold=1&overlay=1");
                /* Whatever else happens, the logo is never held for good: after 3 minutes the walk-in plays
                   over whatever is underneath (the waiting for Wi-Fi gives up at 2). */
                ui.postDelayed(new Runnable() { @Override public void run() { walkIn(); } }, 180000);
                root.addView(intro, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } catch (Throwable t) { intro = null; }
        }

        setContentView(root);
        /* Right after an update the frame restarts in a few seconds: one "System updating…" screen
           from the install to the restart, never a glimpse of the main screen in between. */
        if (afterUpdate) { showRestarting(UPDATE); return; }
        if (standby) { goQuiet(); waitForButton(); return; }
        /* A frame that is not on a network yet would otherwise spend the first seconds of its life
           waiting for a name lookup to fail before it could show the one page it already has. The
           wizard is a file in this app, so when there is no network it goes up at once and the
           site is tried again in the background; the frame is on its first screen while it would
           otherwise still have been staring at black. */
        boolean known = host.netDone() || hasNetwork();
        if (known) bootWaitUntil = SystemClock.elapsedRealtime() + BOOT_NET_WAIT_MS;
        if (SLOW_WIFI ? usable() : hasNetwork()) engine.load(homeUrl());
        else if (known) {
            /* A frame that has been on Wi-Fi starts faster than its Wi-Fi does: the app is up a
               few seconds before the radio has rejoined. Going straight to the no-network screens
               then put a list of networks in front of someone whose frame was about to connect by
               itself, and looked exactly like a frame that had forgotten its Wi-Fi. So it waits,
               with the mark still on the screen, and only gives up after long enough that the
               network is really not coming. */
            waitForNetwork(bootWaitUntil);
        } else {
            /* A setup that was begun and never got the frame onto a network starts again from the
               first screen, rather than picking up halfway through with a language somebody chose
               before the frame was unplugged, or moved, or handed to someone else. */
            host.forgetUnfinishedSetup();
            goOffline();
        }
        host.selfTest();
        ui.postDelayed(updateTick, 90 * 1000);
        ui.postDelayed(clockTick, 60L * 1000);
        // Off the critical path: the wallpaper only matters on the next boot, not this one.
        /* The wallpaper is drawn by BootWallpaper now, so nothing is set here. Setting a still
           one needed SET_WALLPAPER_HINTS, which this app does not hold, and it threw every boot. */
        // Keep technician mode's navigation bar switched on across restarts.
        ui.postDelayed(new Runnable() { @Override public void run() { NavAccess.ensure(MainActivity.this); } }, 8000);
        selfTestFrom(getIntent());
    }

    private void pageFinished(String url) {
        if (url != null && url.startsWith("https://") && !loadFailed) {
            uncover();
            offline = false;
            /* The site came up, so this frame has a working network: from now on a start without
               one is "the Wi-Fi is still rejoining", not "never set up". Joining through the frame's
               own list could finish after the join call had already given up, and the flag was never
               set: the MWE then showed the offline screens on every restart (11 Dec 2026). */
            if (url.startsWith(HOME_URL) && !host.netDone()) host.markNetDone();
            /* the new address loaded with the settings handed over: open it directly from now on */
            if (url.startsWith(HOME_URL) && !moved()) getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(MOVED, true).apply();
            /* The frame is on the network. The phone is still watching the setup page over
               the hotspot, so it stays up a little longer to show that it worked. */
            if (host.hotspotUp() && joinedAt == 0) {
                joinedAt = android.os.SystemClock.elapsedRealtime();
                ui.removeCallbacks(dropWatch);
                ui.postDelayed(dropWatch, 3000);
            }
            /* The site has the code now and has opened the session with it; a reload later
               on is a different occasion and gets a code of its own. */
            if (handoff) { handoff = false; host.pairUsed(); }
        }
        showPage();
    }

    private void uncover() { if (web != null && web.getVisibility() != View.VISIBLE) web.setVisibility(View.VISIBLE); }

    private void waitForNetwork(final long until) {
        netWaiting = true;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (web == null || isFinishing()) { netWaiting = false; return; }
                if (usable()) { netWaiting = false; loadFailed = false; engine.load(homeUrl()); }
                else if (SystemClock.elapsedRealtime() >= until) { netWaiting = false; if (hasNetwork()) { loadFailed = false; engine.load(homeUrl()); } else goOffline(); }
                else ui.postDelayed(this, 500);
            }
        }, 500);
    }

    /**
     * Asked for by the frame's own Wi-Fi screen once it has joined a network. Joined is not the
     * same as able to reach anything: the address and the check that there is internet behind it
     * come a second or two later, and asking for the site before then fails and throws the frame
     * back to the screen it just left. So this waits for the network to be usable, and the screen
     * asks again every few seconds, so one call landing early costs nothing.
     */
    /** A touch the page's sound can ride on: Cromite (the MWE's WebView) lets media play only after a user activation,
     *  whatever setMediaPlaybackRequiresUserGesture says. A tap through the view's own input at its top-left pixel is a
     *  trusted activation; autoplay.js swallows that tap's events, so the page never acts on it. autoplay.js asks for it
     *  when play() is refused, so a scheduled adhkar, an order from the phone remote or a long surah plays natively.
     *  (A Shift key press was tried first, 13 Dec: modifier keys are not an activation, and it never reached the page.) */
    void soundGesture() {
        runOnUiThread(() -> { try {
            View v = engine != null ? engine.view() : null; if (v == null) return;
            long t = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent d = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, 1f, 1f, 0);
            android.view.MotionEvent u = android.view.MotionEvent.obtain(t, t + 30, android.view.MotionEvent.ACTION_UP, 1f, 1f, 0);
            d.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN); u.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            v.dispatchTouchEvent(d); v.dispatchTouchEvent(u); d.recycle(); u.recycle();
        } catch (Throwable ignored) { } });
    }

    void tryHome() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (web == null || homing) return;
                homing = true;
                ui.removeCallbacks(retry);
                final long from = SystemClock.elapsedRealtime();
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (web == null || isFinishing()) { homing = false; return; }
                        long waited = SystemClock.elapsedRealtime() - from;
                        if (usable() || (hasNetwork() && waited > 6000)) { homing = false; loadFailed = false; goSite(); }
                        else if (waited > 15000) { homing = false; if (offline) ui.postDelayed(retry, RETRY_MS); }
                        else ui.postDelayed(this, 400);
                    }
                });
            }
        });
    }
    private boolean homing;

    /** The site, from setup's own screen: that screen stays up as a still picture until the site has its words, then fades.
        The site's empty page showed for two seconds in between (bench MWE, 26 Dec 2026). */
    private android.widget.ImageView held;
    private void goSite() {
        if (!handoff || held != null || !shown) { engine.load(homeUrl()); return; }
        calm = false;
        goWhenCalm(SystemClock.elapsedRealtime());
    }

    /** "Connected to Wi-Fi" is on the screen and at rest first (offline.html salahCalm), 9 s at most: the picture was once
        taken while the words before it were still moving (bench MWE, 26 Dec 2026). */
    private boolean calm;
    private boolean going;
    private void goWhenCalm(final long from) {
        if (going) return;
        going = true;
        ui.post(new Runnable() {
            @Override public void run() {
                if (web == null || isFinishing()) { going = false; return; }
                if (calm || SystemClock.elapsedRealtime() - from > 9000) { going = false; if (calm) holdAndGo(); else engine.load(homeUrl()); return; }
                try { engine.eval("!!(window.salahCalm&&salahCalm())", v -> { if ("true".equals(v)) calm = true; }); } catch (Throwable ignored) { }
                ui.postDelayed(this, 250);
            }
        });
    }

    /** What the panel really shows (PixelCopy), not a second drawing of the page, which came out distorted. */
    private void holdAndGo() {
        final android.graphics.Bitmap pic = android.graphics.Bitmap.createBitmap(root.getWidth(), root.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
        final int[] at = new int[2];
        root.getLocationInWindow(at);
        final java.util.function.Consumer<android.graphics.Bitmap> go = b -> {
            if (web == null || isFinishing()) return;
            if (b != null) {
                held = new android.widget.ImageView(this);
                held.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
                held.setImageBitmap(b);
                root.addView(held, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            textSince = 0; siteStarted = false;
            engine.load(homeUrl());
            if (held != null) letGo(SystemClock.elapsedRealtime());
        };
        try {
            android.view.PixelCopy.request(getWindow(), new android.graphics.Rect(at[0], at[1], at[0] + pic.getWidth(), at[1] + pic.getHeight()), pic,
                    r -> go.accept(r == android.view.PixelCopy.SUCCESS ? pic : null), ui);
        } catch (Throwable t) { go.accept(null); }
    }

    private void letGo(final long from) {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (held == null) return;
                if (web == null || isFinishing()) { root.removeView(held); held = null; return; }
                long now = SystemClock.elapsedRealtime();
                if (now - from > 12000 || loadFailed || (textSince > 0 && now - textSince > 400)) {
                    final android.widget.ImageView h = held;
                    h.animate().alpha(0f).setDuration(400).withEndAction(() -> { root.removeView(h); if (held == h) held = null; }).start();
                    return;
                }
                /* the setup page still has its own words until the site's page has begun */
                if (siteStarted) askSettled();
                ui.postDelayed(this, 200);
            }
        }, 200);
    }
    private boolean siteStarted;

    /** On a network that Android has checked really leads to the internet. */
    private boolean usable() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Everything the pages remembered, gone, and the frame back on its first screen. */
    void resetWeb() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (engine != null) engine.clearAllData();
                recreate();
            }
        });
    }

    /** For the frame reset, which waits for the network it forgot to be gone. */
    boolean online() { return hasNetwork(); }

    /** Whether anything is carrying traffic right now; not whether the site can be reached. */
    boolean hasNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;              /* cannot tell: behave as before */
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable t) {
            return true;
        }
    }

    private void goOffline() {
        offline = true;
        loadFailed = true;
        ui.removeCallbacks(retry);
        ui.postDelayed(retry, RETRY_MS);
        engine.load(OFFLINE_URL);
    }

    private void showPage() {
        if (shown || standby) return;   /* off: the empty page is pale, and must not be what the button lights */
        shown = true;
        long wait = Math.max(0, MIN_SPLASH_MS - (System.currentTimeMillis() - startedAt));
        if (intro != null) { settle(SystemClock.elapsedRealtime(), ""); return; }
        if (woke) { woke = false; holdMark(SystemClock.elapsedRealtime()); return; }
        startFade(wait);
    }

    /* Woken by the button: the page's first paint is only its pale backing (a white flash, 23 Dec), so the mark
       stays up until the page has its text; 12 s at most, on a timer of its own as in settle(). */
    private void holdMark(final long from) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (web == null || isFinishing() || isDestroyed()) return;
                long now = SystemClock.elapsedRealtime();
                if (now - from > 12000 || (textSince > 0 && now - textSince > 500)) {
                    android.util.Log.i("SalahOS", "standby: page up after " + (now - from) + " ms");
                    startFade(0);
                    return;
                }
                askSettled();
                ui.postDelayed(this, 200);
            }
        });
    }

    /** Notes since when the page has had its text (textSince). */
    private void askSettled() {
        try {
            engine.eval(SETTLED_JS, new android.webkit.ValueCallback<String>() {
                @Override public void onReceiveValue(String v) {
                    boolean ok = v != null && v.contains("ok");
                    if (!ok) textSince = 0;
                    else if (textSince == 0) textSince = SystemClock.elapsedRealtime();
                }
            });
        } catch (Throwable ignored) { }
    }

    /* The site draws in stages after it has loaded: black first, then the display, then the next prayer's card
       as its times arrive (the MWE film, 11 Dec: a second of black and a wrong card). The walk-in waits until the
       page's text is there and has held for a moment, then plays; 12 s at most. The check runs on its own timer:
       WebView drops a script's answer when the page navigates under it (pd -> pd?lang), and a loop that waited
       for that answer stopped for good and left the logo up (1.0.175, 11 Dec). */
    private static final String SETTLED_JS = "(function(){var b=document.body;if(!b||document.readyState!=='complete')return '';"
            + "var t=(b.innerText||'').replace(/\\s+/g,' ').trim();return t.length>8?'ok':'';})()";
    private volatile long textSince = 0;
    private void settle(final long from, final String unused) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (intro == null || web == null || isFinishing()) return;
                long now = SystemClock.elapsedRealtime();
                if (now - from > 12000 || (introLoaded && textSince > 0 && now - textSince > 1500)) { walkIn(); return; }
                askSettled();
                ui.postDelayed(this, 300);
            }
        });
    }

    private void walkIn() {
        if (intro == null || walking) return;
        walking = true;
        /* The page is ready under the held logo: it goes up at once, unseen, and the walk-in plays over it,
           walking through the doorway into white, which then fades off it. */
        intro.setAlpha(1f);
        web.setAlpha(1f);
        root.setBackgroundColor(PAGE_BG);
        intro.evaluateJavascript("walkWhenSmooth()", null);
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (intro == null) return;
                root.removeView(intro);
                intro.destroy();
                intro = null;
                opening = false;
                getWindow().setBackgroundDrawable(new ColorDrawable(PAGE_BG));
            }
        }, INTRO_MS);
    }

    private void startFade(long wait) {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                /* The page comes up out of the black rather than the screen going pale first and
                   the page arriving onto it: there is no moment of bare colour, only the mark
                   giving way to the page. The mark fades quicker than the page rises, so it is
                   gone before the page is transparent enough to show it through. */
                if (mark != null) {
                    ValueAnimator m = ValueAnimator.ofInt(255, 0);
                    m.setDuration(MARK_FADE_MS);
                    m.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                        @Override public void onAnimationUpdate(ValueAnimator x) {
                            mark.setAlpha((Integer) x.getAnimatedValue());
                        }
                    });
                    m.start();
                }
                web.animate().alpha(1f).setDuration(FADE_MS).withEndAction(new Runnable() {
                    @Override public void run() {
                        /* Nothing shows through an opaque page, and leaving black behind it would
                           edge every later screen that is not full width. */
                        root.setBackgroundColor(PAGE_BG);
                        getWindow().setBackgroundDrawable(new ColorDrawable(PAGE_BG));
                        mark = null;
                        opening = false;
                    }
                }).start();
            }
        }, wait);
    }

    /**
     * Technician mode: 5 quick taps in the top corner opposite the Settings gear (within 3 seconds) open the PIN pad.
     * Nothing on screen hints at it.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            Tech.touch(this);
            // The hidden corner is the top corner opposite the Settings gear: top-right, or top-left in Arabic.
            int w = getWindow().getDecorView().getWidth();
            boolean corner = host != null && host.rtl() ? e.getX() < 160 : e.getX() > w - 160;
            if (techView == null && e.getY() < 160 && corner && cornerTaps()) showTech();
        }
        return super.dispatchTouchEvent(e);
    }

    private int tapCount;
    private long tapStart;

    private boolean cornerTaps() {
        long now = System.currentTimeMillis();
        if (now - tapStart > 3000) { tapCount = 0; tapStart = now; }
        if (++tapCount >= 5) { tapCount = 0; return true; }
        return false;
    }

    HostControl host() { return host; }
    boolean isOffline() { return offline; }
    boolean isOnline() { return !offline; }

    private long joinedAt = 0;
    private static final long QUIET_MS = 60000;    /* the phone has sent nothing for a minute: it has gone */
    /* Long enough for the buyer to choose a masjid, a photo and a sound on their phone, which is
       what the hotspot is now carrying. The silence timer above is the real guard: a phone that
       walks away takes the hotspot down thirty seconds later whatever this says. */
    private static final long CAP_MS  = 900000;    /* and a hard stop, whatever it is doing */

    /*
      When to take the hotspot down.

      A fixed delay was wrong in both directions. Eight seconds after the join cut the buyer off
      mid-setup - the frame was online, but the phone still had a screen to show and a button to
      offer, and the network it was standing on vanished underneath it. Two minutes was wrong the
      other way, leaving an open access point up long after the phone had finished with it.

      Neither guess was needed: the phone says whether it is still there by asking for things. So
      the hotspot stays while it is being used and goes thirty seconds after the phone falls
      silent - with a hard cap, because a hotspot must never be left running on a wall-mounted
      frame whatever else happens.
    */
    private final Runnable dropWatch = new Runnable() {
        @Override public void run() {
            if (host == null || !host.hotspotUp()) return;
            long sinceJoin = android.os.SystemClock.elapsedRealtime() - joinedAt;
            if (host.hotspotQuietFor() > QUIET_MS || sinceJoin > CAP_MS) { host.netEnd(); return; }
            ui.postDelayed(this, 3000);
        }
    };

    private final Runnable dropHotspot = new Runnable() {
        @Override public void run() { host.netEnd(); }
    };

    /** The phone sent the Wi-Fi over Bluetooth and the frame joined it: the site, at once. No hotspot to share or drop. */
    void onBleJoined(String ssid) {
        host.markNetDone();
        handoff = true;
        host.note("joined", "a network from the phone over Bluetooth");
        ui.postDelayed(BleSetup::stop, 4000);   /* time for the phone to read "joined" and the pair code */
        /* joined comes a second or two before the internet does: asking for the site at once showed the browser's error
           page for a moment (bench MWE, 25 Dec 2026). The screen says Connected meanwhile. */
        tryHome();
    }

    /** The phone sent a network and the frame joined it: try the site again straight away. */
    void onHotspotJoined() { onHotspotJoined(true); }

    /** share false: the iPhone hotspot is already down (the phone went back to its own network), nothing to carry. */
    void onHotspotJoined(boolean share) {
        host.markNetDone();
        handoff = true;
        host.note("joined", share ? "the phone's network; sharing the connection" : "the phone's network");
        /* The phone is still sitting on the hotspot, and the page it is holding cannot leave the
           window it is in. Now that the frame has a connection, it carries the phone's traffic
           out through it, so that page reaches the setup session on its own. */
        if (share) host.netShare();
        ui.post(new Runnable() {
            @Override public void run() {
                loadFailed = false;
                if (engine != null) engine.load(homeUrl());
            }
        });
        /* If the site still will not load, the hotspot has done its job either way and must not
           be left running on a wall-mounted frame. */
        joinedAt = android.os.SystemClock.elapsedRealtime();
        ui.removeCallbacks(dropHotspot);
        ui.removeCallbacks(dropWatch);
        ui.postDelayed(dropWatch, 3000);
    }

    /** Shows the technician page (PIN pad, then the app grid) on top of the display. */
    void showTech() {
        if (techView != null) return;
        try {
            Engine v = Engine.overlay(this);
            v.expose(tech, "Tech");
            root.addView(v.view(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            techView = v;
            v.load(TECH_URL);
        } catch (Throwable ignored) { techView = null; }
    }

    void hideTech() {
        if (techView == null) return;
        Engine v = techView;
        techView = null;
        try { root.removeView(v.view()); v.destroy(); } catch (Throwable ignored) { }
    }

    void restartApp() {
        if (engine != null) engine.clearCache();
        recreate();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override public void onBackPressed() { /* stay on the display */ }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        engine.resume();
        NavAccess.hide();
        if (Tech.isOpen(this)) { Tech.touch(this); if (techView == null) showTech(); else techView.reload(); }
        else hideTech();
    }

    @Override
    protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); selfTestFrom(intent); }

    /** The flasher asks for a workshop check with an intent extra: selftest = screen, touch, sound or stop. */
    private void selfTestFrom(Intent intent) {
        if (intent == null) return;
        String what = intent.getStringExtra("selftest");
        if (what == null) return;
        intent.removeExtra("selftest");
        if ("touch".equals(what) || "sound".equals(what) || "screen".equals(what)) showSelfTest(what, intent.getStringExtra("nonce"));
        else hideSelfTest();
    }

    void showSelfTest(String mode, String nonce) {
        hideSelfTest();
        try {
            selfTest.begin(nonce);
            Engine v = Engine.overlay(this);
            v.expose(selfTest, "SelfTest");
            root.addView(v.view(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            selfTestView = v;
            v.load(SELFTEST_URL + "#" + mode);
        } catch (Throwable ignored) { selfTestView = null; }
    }

    void hideSelfTest() {
        if (selfTest != null) selfTest.stopSound();
        if (selfTestView == null) return;
        Engine v = selfTestView;
        selfTestView = null;
        try { root.removeView(v.view()); v.destroy(); } catch (Throwable ignored) { }
    }
    @Override protected void onPause() { resumed = false; engine.pause(); super.onPause(); }

    /** Android's answer to remote support's live screen (ScreenCap). */
    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req == ScreenCap.REQ) ScreenCap.granted(this, code, data);
    }

    @Override
    protected void onDestroy() {
        hideSelfTest();
        ui.removeCallbacksAndMessages(null);
        releaseStandby();
        /* A hotspot is a setup tool, never something left running behind a closed app. */
        if (host != null) host.netEnd();
        hideTech();
        ScreenCap.stop(this);
        if (engine != null) { root.removeView(web); engine.destroy(); }
        super.onDestroy();
    }
}
