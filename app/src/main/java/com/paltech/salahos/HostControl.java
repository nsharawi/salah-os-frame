package com.paltech.salahos;

import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.media.AudioManager;
import android.view.WindowManager;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.io.FileWriter;
import java.util.Date;

import dadb.AdbKeyPair;
import dadb.AdbShellResponse;
import dadb.Dadb;

/**
 * Lets the Settings page control the frame itself. Exposed to the page as window.SalahFrame.
 * Volume and brightness are set directly. Restart and shut down go through the frame's own adb
 * service on 127.0.0.1:5555, using a key made on this device (see frame-setup-control.bat).
 */
public class HostControl {
    private static final String TAG = "SalahHost";
    private static final int ADB_PORT = 5555;

    private final MainActivity act;
    private final SharedPreferences prefs;
    private final File priv;
    private final File pub;
    private volatile String last = "idle";
    volatile boolean trusted;
    /**
     * True while the page on screen is one of our own bundled files. Those ship inside the APK and
     * cannot be replaced from the network, so they are allowed the little that first-run setup
     * needs — Wi-Fi and the hotspot — and nothing else. Everything heavier stays behind
     * {@link #trusted}, which only the hosted site earns.
     */
    volatile boolean local;

    /** Play on a Wi-Fi speaker: Google Cast, Sonos / DLNA or AirPlay (see Speakers). */
    final Speakers cast;
    /** Play on a Bluetooth speaker (see BtOut; classic Bluetooth frames only). */
    final BtOut bt;
    /** Pause a Google TV / Android TV while the adhan or adhkar plays (see TvOut). */
    final TvOut tv;

    /** The Quran recitations kept on the frame (see QuranStore). */
    final QuranStore quran;

    /** The phone remote on the home Wi-Fi (see RemoteServer). */
    final RemoteServer remote;

    private HotspotServer server;
    private CaptivePortal portal;
    private DhcpServer dhcp;
    private volatile String netPhase = "";
    private volatile String netWhy = "";
    private volatile String apSsid = "";
    private volatile String apPass = "";
    private volatile String apUrl = "";
    private volatile String apIface = "";
    /* The iPhone path (Dean, 14 Dec 2026): Android's own Local-only hotspot, which an app may start (WPA2, a name and password
       Android picks), where the shell's start-softap is refused (the MWE: MAINLINE_NETWORK_STACK). Android runs its address,
       DHCP and DNS; the frame serves the setup page on it. */
    private volatile android.net.wifi.WifiManager.LocalOnlyHotspotReservation lohs;
    private volatile boolean lohsWanted = false;
    boolean onLohs() { return lohs != null; }
    /* Whether a phone has joined the iPhone hotspot: the radio has a neighbour on that interface
       (only hotspot guests there, since the frame's own Wi-Fi is down while it runs). Read at most every 2 s. */
    private volatile long lohsSeenAt = 0; private volatile int lohsSeen = 0;
    int lohsClients() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lohsSeenAt < 2000) return lohsSeen;
        lohsSeenAt = now;
        int n = 0;
        try {
            String r = outShell("ip neigh show dev " + (apIface == null || apIface.isEmpty() ? "wlan0" : apIface) + " 2>/dev/null");
            if (r != null) for (String l : r.split("\n")) if (l.contains("lladdr") && !l.contains("FAILED")) n++;
        } catch (Throwable ignored) { }
        return lohsSeen = n;
    }
    private volatile String preScan = "";
    /** True while the access point is running without encryption. */
    private volatile boolean apOpen = false;
    /** Shown on the frame, typed on the phone: what keeps a stranger out of setup. */
    private volatile String apCode = "";

    /**
     * Six digits, from the same source as the password it replaces.
     *
     * Digits rather than letters because this one is read off a screen across a room and typed on
     * a phone by somebody who did not choose it. Six because four is worth guessing and eight is
     * worth mistyping; the server stops answering long before a million can be tried over the air.
     */
    private String newCode() {
        int n = new java.security.SecureRandom().nextInt(1000000);
        return String.format(java.util.Locale.US, "%06d", n);
    }

    String apCode() { return apCode; }
    private volatile long preScanAt = 0;
    private final Object radio = new Object();   /* one thread at a time may touch the Wi-Fi radio */

    /**
     * What the frame could see before it became an access point.
     *
     * One radio: the moment it is broadcasting a network of its own it can no longer look for
     * anyone else's, so asking it to scan while the buyer is standing in the setup page returns
     * nothing at all. The list is taken a few seconds earlier, while the frame is still only
     * listening, and that is what the phone is shown.
     */
    String preScan() { return preScan; }

    HostControl(MainActivity a) {
        act = a;
        prefs = a.getSharedPreferences("frame", Context.MODE_PRIVATE);
        priv = new File(a.getFilesDir(), "adbkey");
        pub = new File(a.getFilesDir(), "adbkey.pub");
        quran = new QuranStore(a);
        cast = new Speakers(a, prefs);
        remote = new RemoteServer(a, this, prefs);
        bt = new BtOut(a, prefs, a::askedAtSpeaker);
        tv = new TvOut(a, prefs);
        try {
            if (!priv.exists() || !pub.exists()) AdbKeyPair.generate(priv, pub);
        } catch (Throwable ignored) { }
    }

    /** Re-apply the saved brightness and volume (called at start). */
    void applySaved() {
        keyboard();
        int b = prefs.getInt("brightness", -1);
        if (b >= 0) applyBrightness(b);
        int v = prefs.getInt("volume", -1);
        if (v >= 0) applyVolume(v);
        int l = prefs.getInt("backlight", -1);
        if (l >= 0) writeBackLight(l == 1);
    }

    /** Writes the result of a connection test to files/hostcheck.txt (read by the setup script). */
    void selfTest() {
        new Thread(new Runnable() {
            @Override public void run() {
                String r = runShell("echo ok");
                try (FileWriter w = new FileWriter(new File(act.getFilesDir(), "hostcheck.txt"))) {
                    w.write(new Date() + " " + r + "\n");
                } catch (Throwable ignored) { }
            }
        }).start();
    }

    private AudioManager audio() { return (AudioManager) act.getSystemService(Context.AUDIO_SERVICE); }

    private void applyBrightness(final int pct) {
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                WindowManager.LayoutParams lp = act.getWindow().getAttributes();
                lp.screenBrightness = Math.max(0.05f, Math.min(1f, pct / 100f));
                act.getWindow().setAttributes(lp);
            }
        });
        /* Android's own brightness follows the frame's too, so a boot does not light the screen at the system's level
           and then dim it to the frame's when the app opens (the Onn dimmed twice, 11 Dec). */
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (android.os.Build.VERSION.SDK_INT < 28 || !FrameWifi.isOwner(act)) return;
                    android.content.ContentResolver cr = act.getContentResolver();
                    float f = Math.max(0.05f, Math.min(1f, pct / 100f));
                    String want = String.valueOf(Math.round(1 + f * 254));
                    String have = android.provider.Settings.System.getString(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS);
                    String mode = android.provider.Settings.System.getString(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE);
                    if (want.equals(have) && "0".equals(mode)) return;
                    DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
                    ComponentName me = new ComponentName(act, Admin.class);
                    dpm.setSystemSetting(me, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE, "0");
                    dpm.setSystemSetting(me, android.provider.Settings.System.SCREEN_BRIGHTNESS, want);
                } catch (Throwable t) { Log.w(TAG, "system brightness: " + t); }
            }
        }).start();
    }

    /* A new or reset device starts at full volume: the adhan is meant to be heard across the home.
       Once only; after that the volume is whatever the owner sets (a factory reset clears the flag). */
    void firstVolume() {
        if (prefs.getBoolean("vol_done", false)) return;
        try { applyVolume(100); } catch (Throwable ignored) { }
        prefs.edit().putBoolean("vol_done", true).apply();
    }

    /* It also starts at full brightness (Dean, 25 Dec 2026: a reset display came up at Android's own level, about
       half). Kept from then on like any brightness the owner sets; a reset clears it, so it starts full again. */
    void firstBrightness() {
        /* 10 is the night screen's level: a display waiting for its first setup is never left at it */
        if (!prefs.contains("brightness") || !netDone() && prefs.getInt("brightness", 100) <= 10) prefs.edit().putInt("brightness", 100).apply();
    }

    private void applyVolume(int pct) {
        AudioManager am = audio();
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(max * pct / 100f), 0);
    }

    /** For autoplay.js: a tap the page never sees, so the WebView lets the next play() through (MainActivity.soundGesture). */
    @JavascriptInterface
    public void soundGesture() { act.soundGesture(); }

    @JavascriptInterface
    public String state() {
        AudioManager am = audio();
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int vol = Math.round(100f * am.getStreamVolume(AudioManager.STREAM_MUSIC) / max);
        return "{\"volume\":" + vol + ",\"brightness\":" + prefs.getInt("brightness", 100) + "}";
    }

    /* While a reset runs, the page is still up for some seconds without its own marks: at night it turned the night screen
       on and saved its 10%, so the reset display came up dim (bench MWE, 25 Dec 2026). */
    private volatile boolean resetting = false;

    @JavascriptInterface
    public void setBrightness(int pct) {
        if (!trusted || resetting) return;
        pct = Math.max(5, Math.min(100, pct));
        prefs.edit().putInt("brightness", pct).apply();
        applyBrightness(pct);
    }

    /** The media volume now, 0 to 100 (the phone remote shows it). */
    int volumePct() {
        AudioManager am = audio();
        int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        return Math.round(100f * am.getStreamVolume(AudioManager.STREAM_MUSIC) / max);
    }

    /** Back to the frame's own brightness (after the remote's screen cover). */
    void restoreBrightness() { applyBrightness(prefs.getInt("brightness", 100)); }

    /** Restart ("reboot") or Power off ("shutdown"), asked from a paired phone (RemoteServer checks the phone's key). */
    void powerFromRemote(String what) {
        boolean was = trusted;
        trusted = true;
        try { hostAction(what); } finally { trusted = was; }
    }

    /* ---- The phone remote (RemoteServer). The Remote button opens a card with a QR code; the page talks to the phone
       over a direct WebRTC link (PFRemote in js/display.js), asks here for pairing, the key check and the orders the
       app keeps (screen cover, restart, power), and carries out the rest itself. ---- */

    /** Opens pairing: {code, life, ssid}, or {error}. */
    @JavascriptInterface
    public String remoteOpen() { return trusted ? remote.open() : "{\"error\":\"trust\"}"; }

    @JavascriptInterface
    public void remoteClose() { if (trusted) remote.close(); }

    /** When a phone last paired (ms since boot; 0 = never), so the card can say it worked. */
    @JavascriptInterface
    public long remotePaired() { return remote.pairedAt(); }

    @JavascriptInterface
    public void remoteState(String json) { if (trusted) remote.state(json); }

    /** The paired phones: [{id, name, at, seen}]. */
    @JavascriptInterface
    public String remotePhones() { return trusted ? remote.list() : "[]"; }

    /** Forget one phone by id, or "all". */
    @JavascriptInterface
    public void remoteForget(String id) { if (trusted && id != null) remote.forget(id); }

    /** A phone sends the card's code: {key}, or {error: expired | wrong | rest}. */
    @JavascriptInterface
    public String remotePair(String code, String name) { return trusted ? remote.pair(code, name) : "{\"error\":\"trust\"}"; }

    /** {id, name} of the paired phone with this key, or "". */
    @JavascriptInterface
    public String remoteWho(String key) { return trusted ? remote.whoJson(key) : ""; }

    /** The name of the phone that paired last, for the card. */
    @JavascriptInterface
    public String remoteLast() { return trusted ? remote.pairedName() : ""; }

    /** Settings renames a paired phone. */
    @JavascriptInterface
    public void remoteRename(String id, String name) { if (trusted) remote.rename(id, name); }

    /** The orders the app keeps: screen on|off, wake, restart, power (refused with a PIN). */
    @JavascriptInterface
    public String remoteCmd(String c, String v) { return trusted ? remote.cmd(c, v) : "{\"error\":\"trust\"}"; }

    /** The frame's Wi-Fi address, put in the direct link's answer so a phone can reach the frame without multicast. */
    @JavascriptInterface
    public String remoteIp() { if (!trusted) return ""; remote.hold(); return RemoteServer.wifiIp(); }

    /** {off, bl, vol, ssid}, added to the page's own state for the phone. */
    @JavascriptInterface
    public String remoteExtra() { return trusted ? remote.extra() : "{}"; }

    @JavascriptInterface
    public void setVolume(int pct) {
        if (!trusted) return;
        pct = Math.max(0, Math.min(100, pct));
        prefs.edit().putInt("volume", pct).apply();
        applyVolume(pct);
    }

    /* ---- The back light (the Onn frame's ambient light): one GPIO through the vendor's kb_pwr driver.
       Reading /dev/kb_pwr gives 1 (on) or 0 (off); writing "1" or "0" switches it. Frames without it (the MWE) say -1. ---- */
    private static final File BACK_LIGHT = new File("/dev/kb_pwr");

    /** 1 on, 0 off, -1 when this frame has no back light. */
    @JavascriptInterface
    public int backLight() {
        if (!BACK_LIGHT.exists()) return -1;
        try (FileInputStream in = new FileInputStream(BACK_LIGHT)) {
            int c = in.read();
            return c == '1' ? 1 : c == '0' ? 0 : -1;
        } catch (Exception e) { return -1; }
    }

    /** Switches the back light; true when it worked. */
    @JavascriptInterface
    public boolean setBackLight(boolean on) {
        if (!trusted || !writeBackLight(on)) return false;
        prefs.edit().putInt("backlight", on ? 1 : 0).apply();   /* kept, and put back at the next start */
        return true;
    }

    boolean writeBackLight(boolean on) {
        if (!BACK_LIGHT.exists()) return false;
        try (FileOutputStream out = new FileOutputStream(BACK_LIGHT)) {
            out.write(on ? '1' : '0'); out.flush();
            return true;
        } catch (Exception e) { return false; }
    }

    /* ---- Settings, System, Storage and the gear's dot (js/settings.js) ---- */

    private String storageJson = ""; private long storageAt = 0;

    /** The device's own storage in bytes: total and free, what the kept Quran recitations and Salah OS (app and its data)
        take; the rest is Android itself. Worked out at most once a minute (it walks the files). */
    @JavascriptInterface
    public synchronized String storage() {
        long now = SystemClock.elapsedRealtime();
        if (storageJson.length() > 0 && now - storageAt < 60000) return storageJson;
        JSONObject o = new JSONObject();
        try {
            android.os.StatFs fs = new android.os.StatFs(android.os.Environment.getDataDirectory().getPath());
            o.put("total", fs.getTotalBytes());
            o.put("free", fs.getAvailableBytes());
            o.put("quran", quran.bytes());
            long app = 0;
            try { app += new File(act.getApplicationInfo().sourceDir).length(); } catch (Throwable ignored) { }
            try { app += QuranStore.du(new File(act.getApplicationInfo().dataDir)); } catch (Throwable ignored) { }
            o.put("app", app);
        } catch (Throwable ignored) { }
        storageJson = o.toString(); storageAt = now;
        return storageJson;
    }

    /** The connection, for the gear's dot: wifi (Wi-Fi switched on), on (joined a Wi-Fi network),
        net (Android has checked that the internet answers through it). */
    @JavascriptInterface
    public String netState() {
        boolean wifiOn = false, joined = false, net = false;
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) act.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiOn = wm != null && wm.isWifiEnabled();
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) act.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network n = cm == null ? null : cm.getActiveNetwork();
            android.net.NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
            if (c != null) {
                joined = c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET);
                net = c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            }
        } catch (Throwable ignored) { }
        return "{\"wifi\":" + wifiOn + ",\"on\":" + joined + ",\"net\":" + net + "}";
    }

    /* ---- Play on (Wi-Fi speakers; js/cast.js). The page asks; Speakers sends it to CastOut, UpnpOut or RaopOut. ---- */

    /** Starts looking for speakers on the Wi-Fi (keeps looking while the app runs). */
    @JavascriptInterface
    public void castScan() { if (trusted) cast.scan(); }

    /** The speakers found: JSON [{id, name, model, kind: cast|sonos|dlna|airplay, group}]. */
    @JavascriptInterface
    public String castList() { return trusted ? cast.list() : "[]"; }

    /** The speaker sounds go to; "" = the frame. */
    @JavascriptInterface
    public void castPick(String id) { if (trusted) cast.pick(id); }

    /** Sets a speaker's own volume, 0-100. */
    @JavascriptInterface
    public void castVol(String id, int v) { if (trusted && id != null) cast.volume(id, Math.max(0, Math.min(100, v))); }

    /** Plays a public https file on the speaker; vol 0-100 for this sound (-1 leaves it). Returns its number for castState(). */
    @JavascriptInterface
    public int castPlay(String id, String url, String title, int vol) {
        if (!trusted || id == null || url == null || !url.startsWith("https://")) return -1;
        return cast.play(id, url, title, vol, 0, "");
    }

    /** The next castPlay's words and player: {app, ar, en, dark} (CastOut.look; other kinds of speaker ignore it). */
    @JavascriptInterface
    public void castLook(String json) { if (trusted) cast.cast.look(json); }

    /** castPlay, from start (s), with the sound that follows (next, or "") queued on the speaker so it starts with no gap. */
    @JavascriptInterface
    public int castPlay2(String id, String url, String title, int vol, double start, String next) {
        if (!trusted || id == null || url == null || !url.startsWith("https://")) return -1;
        return cast.play(id, url, title, vol, start, next != null && next.startsWith("https://") ? next : "");
    }

    @JavascriptInterface
    public void castPause() { if (trusted) cast.pause(); }

    @JavascriptInterface
    public void castResume() { if (trusted) cast.resume(); }

    @JavascriptInterface
    public void castSeek(double sec) { if (trusted) cast.seek(sec); }

    @JavascriptInterface
    public void castRate(double r) { if (trusted) cast.rate(r); }

    /** {tok, st: connecting|buffering|playing|paused|ended|error|idle, pos (s, at time at, ms), rate, dur} */
    @JavascriptInterface
    public String castState() { return cast.state(); }

    @JavascriptInterface
    public void castStop() { if (trusted) cast.stop(); }

    /** Standby: whatever plays on a speaker ends with the page. */
    void quiet() { cast.stop(); }

    /* ---- Play on a Bluetooth speaker (js/cast.js). Connected, it is the frame's whole sound output. ---- */

    /** true when this frame can play on a Bluetooth speaker (classic Bluetooth: the MWE, not the Onn). */
    @JavascriptInterface
    public boolean btOk() { return BtOut.ok(); }

    /** Looks for speakers nearby for about 12 s. */
    @JavascriptInterface
    public void btScan() { if (trusted) bt.scan(); }

    /** {ok, scanning, bonding, failed, paired: [{id, name, on}], found: [{id, name}]} */
    @JavascriptInterface
    public String btList() { return trusted ? bt.list() : "{}"; }

    /** Pairs a speaker found nearby; paired, it is picked and connected. */
    @JavascriptInterface
    public void btPair(String id) { if (trusted) bt.pair(id); }

    /** The Bluetooth speaker sound goes to; "" = none (the frame, or a Cast speaker). */
    @JavascriptInterface
    public void btPick(String id) { if (trusted) bt.pick(id == null ? "" : id); }

    /** Bluetooth on or off. */
    @JavascriptInterface
    public void btEnable(boolean on) { if (trusted) bt.enable(on); }

    /** Forgets a paired speaker. */
    @JavascriptInterface
    public void btForget(String id) { if (trusted) bt.forget(id); }

    /* ---- Pause the TV (Google TV / Android TV on the same Wi-Fi; TvOut). ---- */

    /** Looks for TVs for about 20 s. */
    @JavascriptInterface
    public void tvScan() { if (trusted) tv.scan(); }

    /** {scanning, found: [{id, name, brand}], tvs: [{id, name, brand, on}], tv: the first | null, pair: idle|busy|code|allow|ok|bad|fail, who} */
    @JavascriptInterface
    public String tvList() { return trusted ? tv.list() : "{}"; }

    /** Asks a TV found nearby to pair: it shows a code on screen. */
    @JavascriptInterface
    public void tvPair(String id) { if (trusted) tv.pair(id == null ? "" : id); }

    /** The code the TV shows; right, the TV is paired. */
    @JavascriptInterface
    public void tvCode(String code) { if (trusted) tv.code(code); }

    /** Stops a pairing in progress. */
    @JavascriptInterface
    public void tvCancel() { if (trusted) tv.cancelPair(); }

    /** Forgets every paired TV. */
    @JavascriptInterface
    public void tvForget() { if (trusted) tv.forget(); }

    /** Forgets one paired TV. */
    @JavascriptInterface
    public void tvForget(String id) { if (trusted && id != null) tv.forget(id); }

    /** Switches one paired TV on (it pauses with the others) or off. */
    @JavascriptInterface
    public void tvOn(String id, boolean on) { if (trusted && id != null) tv.turn(id, on); }

    /** One press on every paired TV that is on: "pause" or "play". */
    @JavascriptInterface
    public void tvKey(final String k) {
        if (!trusted) return;
        final int code = "play".equals(k) ? TvOut.KEY_PLAY : TvOut.KEY_PAUSE;
        final String on = cast.cast.liveHost();
        new Thread(() -> tv.key(code, on)).start();
    }

    /* ---- Remote support's live screen (js/support.js). The page calls these only in a session the owner allowed. ---- */

    /** Starts or stops the live screen. */
    @JavascriptInterface
    public void rsScreen(final boolean on) {
        if (!trusted) return;
        act.runOnUiThread(new Runnable() { @Override public void run() { if (on) ScreenCap.start(act); else ScreenCap.stop(act); } });
    }

    /** "n|w|h|base64 jpeg" when there is a picture newer than since, "" otherwise. */
    @JavascriptInterface
    public String rsFrame(int since) { return trusted ? ScreenCap.frame(since) : ""; }

    /** What remote control can do here: screen (live screen running), touch (taps and swipes possible). */
    @JavascriptInterface
    public String rsCan() { return "{\"screen\":" + ScreenCap.on() + ",\"touch\":" + NavAccess.connected() + "}"; }

    /** A tap (x1 = x2, y1 = y2) or a swipe, in fractions of the screen; ms is how long the finger is down. */
    @JavascriptInterface
    public boolean rsTouch(float x1, float y1, float x2, float y2, int ms) {
        if (!trusted) return false;
        if (!NavAccess.connected()) NavAccess.ensure(act);
        return NavAccess.gesture(x1, y1, x2, y2, ms);
    }

    /** back, home or recents. */
    @JavascriptInterface
    public boolean rsKey(String k) { return trusted && NavAccess.key(k); }

    @JavascriptInterface
    public void restartApp() {
        if (!trusted) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() { act.restartApp(); }
        });
    }

    /** name is one of: test, reboot, shutdown. Poll hostResult() for the outcome. */
    @JavascriptInterface
    public void hostAction(final String name) {
        if (!trusted) return;
        last = "running";
        new Thread(new Runnable() {
            @Override public void run() {
                /* Restart and power off say so on screen first, and give it a moment to be seen. */
                /* The Onn has no battery and its board starts again whenever it has power, so a real power off
                   ends in a restart (Dean's bench, 23 Dec 2026): there, Power off is a standby. */
                if ("shutdown".equals(name) && backLight() >= 0 && FrameWifi.isOwner(act)) {
                    last = "ok"; act.standby(); return;
                }
                if ("reboot".equals(name) || "shutdown".equals(name)) {
                    act.showRestarting("shutdown".equals(name) ? MainActivity.POWER_OFF : MainActivity.RESTART);
                    try { Thread.sleep(1200); } catch (InterruptedException ignored) { }
                }
                /* As the frame's owner the app restarts it by asking Android. The command line is
                   the older way, kept for a frame that has not been made the owner. */
                if (FrameWifi.isOwner(act)) {
                    if ("test".equals(name)) { last = "ok"; return; }
                    if ("reboot".equals(name)) {
                        try {
                            DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
                            last = "ok";
                            act.darkForRestart();
                        dpm.reboot(new ComponentName(act, Admin.class));
                        } catch (Throwable t) { last = "error: " + t; act.hideRestarting(); }
                        return;
                    }
                }
                if ("test".equals(name)) last = runShell("echo ok");
                else if ("reboot".equals(name)) last = fireShell("reboot");
                else if ("shutdown".equals(name)) last = powerOff();
                else last = "error: unknown action";
                if (last != null && last.startsWith("error")) act.hideRestarting();
            }
        }).start();
    }

    /** Android lets a device owner restart the frame but not switch it off, so Power off goes over the control
        channel. A shipping frame keeps that channel closed after setup (USB debugging off), so it is opened just
        for this; closeSetupChannel closes it at the next start, or here if the frame did not go off. */
    private String powerOff() {
        if (!readyWithin(4000)) {
            /* USB debugging already on (a bench or serviced frame) but no channel: adbd started before the start-up
               script set its port, and only reads that when it starts. Off, then on again, starts it afresh. */
            try {
                if (android.provider.Settings.Global.getInt(act.getContentResolver(), android.provider.Settings.Global.ADB_ENABLED, 0) == 1) {
                    ((DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE)).setGlobalSetting(
                            new ComponentName(act, Admin.class), android.provider.Settings.Global.ADB_ENABLED, "0");
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
                    ((DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE)).setGlobalSetting(
                            new ComponentName(act, Admin.class), android.provider.Settings.Global.ADB_ENABLED, "1");
                }
            } catch (Throwable t) { Log.w(TAG, "power off, channel restart: " + t); }
            if (!openChannelForSetup()) return "error: control channel closed";
        }
        String r = fireShell("reboot -p");
        if (r.startsWith("error")) { closeSetupChannel(act, prefs); return r; }
        /* It goes off within seconds. Still here after that: say so rather than stay on a black screen. */
        try { Thread.sleep(25000); } catch (InterruptedException ignored) { }
        closeSetupChannel(act, prefs);
        return "error: still on";
    }

    /** The apps a Salah OS device never uses (factory tests, phone, clock, gallery and the like). The same list as the
        assembly tool's payload/extras.list: change them together. */
    static final String[] EXTRAS = {
        "com.devicetest.fest", "com.yhk.devicenewtest", "com.clock.pt1.keeptesting", "com.yhk.rabbit.yhkages",
        "com.softwinner.dragonatt", "com.softwinner.awlogsettings", "com.android.traceur",
        "com.android.cellbroadcastreceiver", "com.android.mms.service", "com.android.simappdialog",
        "com.android.deskclock", "com.android.calendar", "com.android.contacts", "com.android.calculator2",
        "com.android.gallery3d", "com.android.music", "com.android.soundrecorder", "com.softwinner.videoplayer",
        "com.softwinner.camera", "com.softwinner.qrscanner", "com.android.quicksearchbox", "org.chromium.webview_shell",
        "com.android.dreams.basic", "com.android.egg", "com.android.wallpaper", "com.android.printspooler",
        "com.android.bips", "com.android.printservice.recommendation", "com.android.bookmarkprovider",
        "com.android.dynsystem", "com.android.managedprovisioning", "com.android.onetimeinitializer",
        "com.softwinner.timerswitch" };

    /** mode "off": switches the extras off (switched off, not removed; they stop starting at boot). "on": back on.
        Only the apps on this device are touched. Poll hostResult(): "ok <n>", or the first error. A remote order
        from the console (team only). */
    @JavascriptInterface
    public void extras(final String mode) {
        if (!trusted || !("off".equals(mode) || "on".equals(mode))) return;
        last = "running";
        new Thread(new Runnable() {
            @Override public void run() {
                android.content.pm.PackageManager pm = act.getPackageManager();
                StringBuilder cmd = new StringBuilder(); int n = 0;
                for (String p : EXTRAS) {
                    try { pm.getApplicationInfo(p, android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS); }
                    catch (Throwable t) { continue; }   /* not on this device */
                    cmd.append("off".equals(mode) ? "pm disable-user --user 0 " + p + " >/dev/null 2>&1; am force-stop " + p + " 2>/dev/null; "
                                                  : "pm enable " + p + " >/dev/null 2>&1; ");
                    n++;
                }
                if (n == 0) { last = "ok 0"; return; }
                String r = runShell(cmd.append("true").toString());
                last = r.startsWith("ok") ? "ok " + n : r;
            }
        }).start();
    }

    @JavascriptInterface
    public String hostResult() { return last; }

    private volatile boolean wifiBusy;
    private volatile String wifiOut = "";

    private static String q(String v) { return quote(v); }

    static String quote(String v) { return "'" + v.replace("'", "'\\''") + "'"; }

    /** op: status, scan, connect, forget or forgetall. sec: open, owe, wep, wpa2 or wpa3. Poll wifiBusy() and read wifiResult(). */
    @JavascriptInterface
    public void wifi(final String op, final String ssid, final String sec, final String pass) {
        if (!(trusted || local) || wifiBusy) return;
        /* As the frame's owner the app asks Android itself. The command line below is the older
           way and stays only for a frame that has not been made the owner yet. */
        if (FrameWifi.isOwner(act)) {
            if (!"status".equals(op) && !"scan".equals(op)
                    && !("connect".equals(op) && ssid != null && ssid.length() > 0 && sec != null && sec.matches("open|owe|wep|wpa2|wpa3"))
                    && !("forget".equals(op) && ssid != null && ssid.length() > 0)
                    && !"forgetall".equals(op)) return;
            wifiBusy = true;
            wifiOut = "";
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        if ("status".equals(op)) wifiOut = FrameWifi.status(act);
                        else if ("scan".equals(op)) wifiOut = FrameWifi.scan(act);
                        else if ("connect".equals(op)) wifiOut = FrameWifi.connect(act, ssid, sec, pass);
                        /* Settings › System › Reset options › Reset Wi-Fi: every saved network, forgotten */
                        else if ("forgetall".equals(op)) { FrameWifi.forgetAll(act); prefs.edit().putBoolean("net_done", false).apply(); wifiOut = "forgot all"; }   /* no network now: setup (Bluetooth with the phone too) opens again */
                        else wifiOut = FrameWifi.forget(act, ssid);
                        if ("connect".equals(op) && wifiOut.toLowerCase().contains("connected to")) markNetDone();
                    } catch (Throwable t) {
                        wifiOut = "error: " + t;
                    } finally {
                        wifiBusy = false;
                    }
                }
            }).start();
            return;
        }
        final String cmd;
        if ("status".equals(op)) cmd = "cmd wifi status";
        else if ("scan".equals(op)) cmd = "cmd wifi start-scan; sleep 3; cmd wifi list-scan-results";
        else if ("connect".equals(op) && ssid != null && ssid.length() > 0
                && sec != null && sec.matches("open|owe|wep|wpa2|wpa3"))
            cmd = "cmd wifi connect-network " + q(ssid) + " " + sec
                    + (pass != null && pass.length() > 0 && !sec.equals("open") && !sec.equals("owe") ? " " + q(pass) : "")
                    + "; sleep 7; cmd wifi status";
        else if ("forget".equals(op) && ssid != null && ssid.length() > 0)
            cmd = "cmd wifi list-networks | awk -v s=" + q(ssid)
                    + " 'NR>1{id=$1; $1=\"\"; $NF=\"\"; sub(/^ +/,\"\"); sub(/ +$/,\"\"); if($0==s) print id}'"
                    + " | while read i; do cmd wifi forget-network $i; done; sleep 2; cmd wifi status";
        else return;
        wifiBusy = true;
        wifiOut = "";
        new Thread(new Runnable() {
            @Override public void run() {
                wifiOut = outShell(cmd);
                /* Wi-Fi set by hand counts as set: the wizard has no reason to ask again either. */
                if ("connect".equals(op) && wifiOut != null && wifiOut.toLowerCase().contains("connected to"))
                    markNetDone();
                wifiBusy = false;
            }
        }).start();
    }

    /** Setup's soft chimes (1 ready for a phone, 2 paired, 3 connected), drawn whole into memory before they play: made live in
        the page, they stuttered whenever the page or the Wi-Fi was busy (Dean, 26 Dec 2026). */
    @JavascriptInterface
    public void chime(int n) {
        final double[] hz = n == 3 ? new double[] { 523.25, 659.25, 783.99 } : n == 2 ? new double[] { 659.25, 987.77 } : new double[] { 523.25, 783.99 };
        new Thread(() -> {
            android.media.AudioTrack t = null;
            try {
                final int rate = 48000, lead = rate / 5, gap = (int) (rate * 0.18), one = rate;   /* 0.2 s of silence first: the output wakes in it */
                short[] pcm = new short[lead + gap * (hz.length - 1) + one + rate / 10];
                double[] mix = new double[pcm.length];
                for (int k = 0; k < hz.length; k++) for (int i = 0; i < one; i++) {
                    double s = i / (double) rate, env = s < 0.02 ? 0.18 * s / 0.02 : 0.18 * Math.pow(0.0001 / 0.18, Math.min(1, (s - 0.02) / 0.88));
                    if (i > one - 960) env *= (one - i) / 960.0;
                    mix[lead + gap * k + i] += Math.sin(2 * Math.PI * hz[k] * s) * env;
                }
                for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (Math.max(-1, Math.min(1, mix[i])) * Short.MAX_VALUE);
                t = new android.media.AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                        .setAudioFormat(new android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                        .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length * 2).build();
                t.write(pcm, 0, pcm.length);
                t.play();
                Thread.sleep(pcm.length * 1000L / rate + 400);
            } catch (Throwable e) { android.util.Log.w("SalahOS", "chime: " + e);
            } finally { if (t != null) try { t.release(); } catch (Throwable ignored) { } }
        }, "chime").start();
    }

    /** True while the arch, or the fade from it, still covers the page. */
    @JavascriptInterface
    public boolean opening() { return act.opening; }

    /** Whether the frame runs its own Wi-Fi by asking Android, with nothing else needing to be set up. */
    @JavascriptInterface
    public boolean wifiOwned() { return FrameWifi.isOwner(act); }

    /** The frame is on a network now: go and get the site, rather than waiting to notice. */
    @JavascriptInterface
    public void goHome() {
        if (!local && !trusted) return;
        act.tryHome();
    }

    /**
     * Back to how the frame came out of the box, as far as Salah OS goes: the language, every
     * saved network, and everything the site remembered about this frame. Then the first screen.
     */
    @JavascriptInterface
    public void resetFrame() {
        if (!local && !trusted) return;
        resetting = true;
        new Thread(new Runnable() {
            @Override public void run() {
                /* "Resetting…" from the first moment until the frame restarts */
                act.showRestarting(MainActivity.RESET);
                try { Thread.sleep(800); } catch (InterruptedException ignored) { }
                try {
                    if (FrameWifi.isOwner(act)) FrameWifi.forgetAll(act);
                    else outShell("cmd wifi list-networks | awk 'NR>1{print $1}' | while read i; do cmd wifi forget-network $i; done");
                } catch (Throwable t) { Log.w(TAG, "reset: networks: " + t); }
                /* the frame's name, its technician-code counter and the last good clock stay: they belong to
                   the unit, not to the setup */
                java.util.Map<String, ?> all = prefs.getAll();
                SharedPreferences.Editor keep = prefs.edit().clear();
                for (String k : new String[] { "frame_name", "tech_n", "clock_good" }) {
                    Object v = all.get(k);
                    if (v instanceof String) keep.putString(k, (String) v);
                    else if (v instanceof Integer) keep.putInt(k, (Integer) v);
                    else if (v instanceof Long) keep.putLong(k, (Long) v);
                }
                keep.commit();
                /* The page's own settings (masjid, look, adhan) too. The page clears them itself just before
                   it asks for the reset, but the browser writes that to storage lazily and the restart came
                   first, so a reset frame came back with its old masjid and skipped the setup wizard. Clear
                   them here as well, and remove the stored copy from disk. */
                act.clearWebData();
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
                deleteTree(new java.io.File(act.getApplicationInfo().dataDir, "app_webview/Default/Local Storage"));
                /* Android takes a moment to notice the forgotten network is gone. Restarting before it has
                   made the frame try the site over a network that was going away, and end on a browser error
                   instead of its first screen. Wait (up to 10 s) until the network is really down. */
                for (int i = 0; i < 20 && act.online(); i++) { try { Thread.sleep(500); } catch (InterruptedException e) { break; } }
                /* Then the whole frame restarts, as a phone does after a reset: Wi-Fi, the hotspot and the
                   page all start clean, and setup begins at the language screen. Only if Android refuses
                   does the page start over in place. */
                try {
                    if (FrameWifi.isOwner(act)) {
                        DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
                        act.darkForRestart();
                        dpm.reboot(new ComponentName(act, Admin.class));
                        return;
                    }
                    String r = fireShell("reboot");
                    if (r != null && !r.startsWith("error")) return;
                } catch (Throwable t) { Log.w(TAG, "reset: restart: " + t); }
                resetting = false;
                act.hideRestarting();
                act.resetWeb();
            }
        }).start();
    }

    /** Forgets a setup that was begun and never finished; see MainActivity. */
    void forgetUnfinishedSetup() { prefs.edit().remove("ui_lang").remove("pair_code").apply(); }

    @JavascriptInterface
    public boolean wifiBusy() { return wifiBusy; }

    @JavascriptInterface
    public String wifiResult() { return wifiOut; }

    /** Runs a command and returns what it printed. */
    String outShell(String cmd) {
        Dadb d = null;
        try {
            d = connect();
            return d.shell(cmd).getAllOutput();
        } catch (Throwable t) {
            return "error: " + t.getClass().getSimpleName() + " " + t.getMessage();
        } finally {
            try { if (d != null) d.close(); } catch (Throwable ignored) { }
        }
    }

    // ---- Updates: version.json and salah-os.apk are published to the apk branch by the build ----
    private static final String BASE = "https://raw.githubusercontent.com/nsharawi/salah-os-frame/apk/";
    private volatile String updMsg = "idle";
    private volatile boolean updBusy;
    private volatile int remoteCode;
    private volatile String remoteName = "";
    private volatile long remoteSize;
    private volatile String remoteNotes = "null";

    private long localCode() {
        try { return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).getLongVersionCode(); }
        catch (Throwable t) { return 0; }
    }

    private String localName() {
        try { return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName; }
        catch (Throwable t) { return ""; }
    }

    private volatile boolean screenBusy;

    /** The display tells us when a prayer countdown or adhan is showing; updates wait until it is over. */
    @JavascriptInterface
    public void setBusy(boolean b) {
        if (trusted) screenBusy = b;
        if (trusted && b && remote.covered()) remote.cover(false);   /* a prayer alert lights the screen again */
    }

    /** Called every 30 minutes. Finds a newer version; installs it by itself only at night (midnight to 2 AM, the
        frame's time) and never during a prayer alert. Settings, System, App update installs it at once. */
    void autoCheck() {
        int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        /* Never in the middle of setting up: an update restarts the frame, and one that landed between the Wi-Fi
           step and the phone finishing (it was a quarter to two at night) threw the buyer back to the start.
           So not while the setup hotspot is up or being raised, and not in the first hour after the frame got
           its Wi-Fi. */
        long since = System.currentTimeMillis() - prefs.getLong("net_done_at", 0);
        boolean settingUp = hotspotUp() || netBusy() || since < 3600000L;
        update(!screenBusy && !settingUp && h < 2, false);
    }

    /** The secret for one-time unlock codes (the console shows them; the frame's page keeps it in pf-otp).
        The page hands it over so technician mode can take the same codes; both sides keep the highest
        counter used, so a code works once whichever pad it is typed into. Returns that counter. */
    @JavascriptInterface
    public int otpSync(String secret, int n) {
        if (!trusted || secret == null || !secret.matches("[0-9a-f]{40}")) return n;
        android.content.SharedPreferences p = act.getSharedPreferences("frame", android.content.Context.MODE_PRIVATE);
        int have = secret.equals(p.getString("otp_s", "")) ? p.getInt("otp_n", 0) : 0;
        int m = Math.max(have, n);
        p.edit().putString("otp_s", secret).putInt("otp_n", m).apply();
        return m;
    }

    /** What Clock did when the app started: "ok", "restored" (put back after a power cut), or a reason it could not. */
    @JavascriptInterface
    public String clockState() { return MainActivity.clockStart; }

    private void update(final boolean install, final boolean manual) {
        if (updBusy) return;
        updBusy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try { doUpdate(install, manual); }
                catch (Throwable t) { updMsg = "error: " + t.getClass().getSimpleName() + " " + t.getMessage(); }
                finally { updBusy = false; }
            }
        }).start();
    }

    private InputStream open(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
        return c.getInputStream();
    }

    private void doUpdate(boolean install, boolean manual) throws Exception {
        updMsg = "checking";
        StringBuilder sb = new StringBuilder();
        try (InputStream in = open(BASE + "version.json?t=" + System.currentTimeMillis())) {
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
        }
        JSONObject o = new JSONObject(sb.toString());
        remoteCode = o.getInt("versionCode");
        remoteName = o.getString("versionName");
        remoteSize = o.optLong("size", 0);
        remoteNotes = o.optJSONObject("notes") != null ? o.optJSONObject("notes").toString() : "null";
        String sha = o.getString("sha256");
        if (remoteCode <= localCode()) { updMsg = "current"; webviewUpdate(install, manual, BASE + "webview/version.json"); return; }
        if (!install) { updMsg = "available"; return; }
        int tries = prefs.getInt("upd_try_" + remoteCode, 0);
        if (!manual && tries >= 3) { updMsg = "failed"; return; }
        prefs.edit().putInt("upd_try_" + remoteCode, tries + 1).apply();
        updMsg = "installing";
        File f = new File(act.getFilesDir(), "update.apk");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = open(BASE + "salah-os.apk?t=" + System.currentTimeMillis());
             FileOutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[16384]; int n;
            while ((n = in.read(b)) > 0) { out.write(b, 0, n); md.update(b, 0, n); }
        }
        StringBuilder hex = new StringBuilder();
        for (byte x : md.digest()) hex.append(String.format("%02x", x));
        if (!hex.toString().equalsIgnoreCase(sha)) { f.delete(); updMsg = "error: checksum"; return; }
        /* The owner may install without anyone being asked, which is what an appliance updating
           itself needs. Android starts the home app again by itself once it has been replaced. */
        /* "System updating…" from here to the restart that follows the update (MainActivity shows it
           again on the start after the install). If the install fails, the screen comes back. */
        act.showRestarting(MainActivity.UPDATE);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() { act.hideRestarting(); } }, 180000);
        if (FrameWifi.isOwner(act)) {
            PackageInstaller pi = act.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sp.setAppPackageName(act.getPackageName());
            int sid = pi.createSession(sp);
            PackageInstaller.Session ses = pi.openSession(sid);
            try (InputStream in = new FileInputStream(f); OutputStream out = ses.openWrite("salah-os", 0, f.length())) {
                byte[] b = new byte[65536]; int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                ses.fsync(out);
            }
            PendingIntent done = PendingIntent.getBroadcast(act, sid,
                    new Intent("com.paltech.salahos.UPDATED").setPackage(act.getPackageName()),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            ses.commit(done.getIntentSender());
            ses.close();
            return;
        }
        Dadb d = null;
        try {
            d = connect();
            d.push(f, "/data/local/tmp/salahos-update.apk", 420, System.currentTimeMillis());
            // The install replaces this app, so the restart is done by a command that outlives it.
            d.open("shell:nohup sh -c 'pm install -r /data/local/tmp/salahos-update.apk; rm -f /data/local/tmp/salahos-update.apk; am start -n com.paltech.salahos/.MainActivity' >/data/local/tmp/salahos-update.log 2>&1 &");
            Thread.sleep(2500);
        } finally {
            try { if (d != null) d.close(); } catch (Throwable ignored) { }
        }
    }

    // ---- WebView updates (Onn frames): the Salah OS WebView, com.salahos.webview, signed with our own key ----
    /* The Onn's product image carries the WebView (/product/app/SalahOSWebView). A newer one is published the same way
       as the app: webview/version.json on the apk branch, written by the "Publish Salah OS WebView" workflow, says
       {package, versionCode, versionName, sha256, size, signer, url}; url is a release asset on this repository
       (the APK is about 94 MB, too close to GitHub's 100 MB file limit for the branch). It is installed with the
       same rules as the app: at night only, never during a prayer alert or setup (autoCheck), and only on a night
       the app itself is already current, so the two never restart the frame together. Never a downgrade, never
       a package other than com.salahos.webview, never one signed by anyone else, never on a frame without it
       installed already (the MWE: its display is Cromite/GeckoView). Android stops the apps that use the WebView
       when it is replaced, this one included, and starts the home app again, as after an app update. A factory
       reset puts the product image's WebView back. */
    static final String WV_PKG = "com.salahos.webview";
    private volatile String wvMsg = "idle";

    private long wvLocalCode() {
        try { return act.getPackageManager().getPackageInfo(WV_PKG, 0).getLongVersionCode(); }
        catch (Throwable t) { return -1; }
    }

    private static String sha256Hex(byte[] b) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) hex.append(String.format("%02x", x));
        return hex.toString();
    }

    /** the SHA-256 of the signing certificate of an installed package (archive == null) or of an APK file */
    private String wvSigner(File archive) {
        try {
            android.content.pm.PackageManager pm = act.getPackageManager();
            android.content.pm.PackageInfo pi = archive == null
                    ? pm.getPackageInfo(WV_PKG, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                    : pm.getPackageArchiveInfo(archive.getPath(), android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
            if (pi == null || pi.signingInfo == null) return "";
            android.content.pm.Signature[] sg = pi.signingInfo.getApkContentsSigners();
            if (archive != null && !WV_PKG.equals(pi.packageName)) return "";
            return sg != null && sg.length == 1 ? sha256Hex(sg[0].toByteArray()) : "";
        } catch (Throwable t) { return ""; }
    }

    /** WebView-update test copies only (BuildConfig.WV_LIST set; empty in every real build): runs the overnight
        decision as autoCheck would at the given hour, with a prayer alert up or not, against the test list named. */
    @JavascriptInterface
    public void wvTest(final String list, final int hour, final boolean alert) {
        if (BuildConfig.WV_LIST.isEmpty() || list == null || !list.matches("[a-z0-9-]{1,30}\\.json")) return;
        long since = System.currentTimeMillis() - prefs.getLong("net_done_at", 0);
        final boolean settingUp = hotspotUp() || netBusy() || since < 3600000L;
        if (updBusy) return;
        updBusy = true;
        new Thread(new Runnable() { @Override public void run() {
            try { webviewUpdate(!alert && !screenBusy && !settingUp && hour < 2, false, BuildConfig.WV_LIST + list); }
            finally { updBusy = false; } } }).start();
    }

    private void webviewUpdate(boolean install, boolean manual, String list) {
        try {
            long have = wvLocalCode();
            if (have < 0 || android.os.Build.VERSION.SDK_INT < 28) { wvMsg = "none"; return; }   /* not this frame (the MWE) */
            StringBuilder sb = new StringBuilder();
            try (InputStream in = open(list + "?t=" + System.currentTimeMillis())) {
                byte[] b = new byte[4096]; int n;
                while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8"));
            }
            JSONObject o = new JSONObject(sb.toString());
            long code = o.getLong("versionCode");
            String sha = o.getString("sha256"), signer = o.getString("signer").replace(":", "").toLowerCase(java.util.Locale.ROOT), url = o.getString("url");
            long size = o.optLong("size", 0);
            if (!WV_PKG.equals(o.optString("package"))) { wvMsg = "error: package"; return; }
            if (code <= have) { wvMsg = "current"; return; }   /* never a downgrade, nor the same one again */
            if (!signer.equals(wvSigner(null))) { wvMsg = "error: signer"; return; }   /* ours is installed, and the list names ours */
            if (!url.startsWith("https://github.com/nsharawi/salah-os-frame/releases/download/")) { wvMsg = "error: url"; return; }
            if (!install) { wvMsg = "available " + o.optString("versionName"); return; }
            int tries = prefs.getInt("wv_try_" + code, 0);
            if (!manual && tries >= 3) { wvMsg = "failed"; return; }
            /* room for the download, the installed copy and its compiled code */
            if (act.getFilesDir().getUsableSpace() < 3 * size + 200L * 1024 * 1024) { wvMsg = "error: space"; return; }
            prefs.edit().putInt("wv_try_" + code, tries + 1).apply();
            wvMsg = "downloading";
            File f = new File(act.getFilesDir(), "webview-update.apk");
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = open(url); FileOutputStream out = new FileOutputStream(f)) {
                byte[] b = new byte[65536]; int n;
                while ((n = in.read(b)) > 0) { out.write(b, 0, n); md.update(b, 0, n); }
            }
            StringBuilder hex = new StringBuilder();
            for (byte x : md.digest()) hex.append(String.format("%02x", x));
            if (!hex.toString().equalsIgnoreCase(sha)) { f.delete(); wvMsg = "error: checksum"; return; }
            if (!signer.equals(wvSigner(f))) { f.delete(); wvMsg = "error: signer"; return; }   /* the file itself, before Android sees it */
            /* a prayer alert may have begun during the download (a minute or two): then it waits for the next check */
            if (!manual && screenBusy) { f.delete(); wvMsg = "waiting"; return; }
            wvMsg = "installing";
            act.showRestarting(MainActivity.UPDATE);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { act.hideRestarting(); } }, 300000);
            if (FrameWifi.isOwner(act)) {
                PackageInstaller pi = act.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                sp.setAppPackageName(WV_PKG);
                int sid = pi.createSession(sp);
                PackageInstaller.Session ses = pi.openSession(sid);
                try (InputStream in = new FileInputStream(f); OutputStream out = ses.openWrite("webview", 0, f.length())) {
                    byte[] b = new byte[65536]; int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                    ses.fsync(out);
                }
                PendingIntent done = PendingIntent.getBroadcast(act, sid,
                        new Intent("com.paltech.salahos.UPDATED").setPackage(act.getPackageName()),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                ses.commit(done.getIntentSender());
                ses.close();
                f.delete();
                return;
            }
            Dadb d = null;
            try {
                d = connect();
                d.push(f, "/data/local/tmp/salahos-webview.apk", 420, System.currentTimeMillis());
                d.open("shell:nohup sh -c 'pm install -r /data/local/tmp/salahos-webview.apk; rm -f /data/local/tmp/salahos-webview.apk; am start -n com.paltech.salahos/.MainActivity' >/data/local/tmp/salahos-webview.log 2>&1 &");
                Thread.sleep(2500);
            } finally {
                try { if (d != null) d.close(); } catch (Throwable ignored) { }
                f.delete();
            }
        } catch (Throwable t) { wvMsg = "error: " + t.getClass().getSimpleName() + " " + t.getMessage(); }
    }

    @JavascriptInterface
    public String webviewState() {
        return "{\"code\":" + wvLocalCode() + ",\"s\":\"" + wvMsg.replace("\"", "'") + "\"}";
    }

    @JavascriptInterface
    public String updateState() {
        return "{\"cur\":\"" + localName() + "\",\"code\":" + localCode() + ",\"remote\":\"" + remoteName
                + "\",\"rc\":" + remoteCode + ",\"size\":" + remoteSize + ",\"notes\":" + remoteNotes + ",\"s\":\"" + updMsg.replace("\"", "'") + "\",\"busy\":" + updBusy + "}";
    }

    /** install=false only checks. install=true installs now if a newer version exists. */
    @JavascriptInterface
    public void updateCheck(boolean install) {
        if (!trusted) return;
        update(install, install);
    }

    /** Runs a command over the frame's control channel from anywhere in the app (used by technician mode). */
    static String shell(Context c, String cmd) {
        Dadb d = null;
        try {
            d = Dadb.create("127.0.0.1", ADB_PORT,
                    AdbKeyPair.read(new File(c.getFilesDir(), "adbkey"), new File(c.getFilesDir(), "adbkey.pub")));
            return d.shell(cmd).getAllOutput();
        } catch (Throwable t) {
            return "error: " + t.getClass().getSimpleName() + " " + t.getMessage();
        } finally {
            try { if (d != null) d.close(); } catch (Throwable ignored) { }
        }
    }

    static void shellAsync(final Context c, final String cmd) {
        new Thread(new Runnable() { @Override public void run() { shell(c, cmd); } }).start();
    }

    private String readFile(String name) {
        try {
            File f = new File(act.getFilesDir(), name);
            if (!f.exists()) return "";
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) { return ""; }
    }

    /** The frame's own name, SalahOS- and six characters from its hardware serial (the same name as its
     *  hotspot and the carton). Every frame has one, even one that never went through the Flasher. */
    @JavascriptInterface
    public String frameId() { return frameName(); }

    /** The frame's Salah OS serial (SOS-....), written at setup. Empty when the frame has none yet. */
    @JavascriptInterface
    public String serial() {
        String s = readFile("serial.txt");
        return s.matches("[A-Z0-9-]{6,24}") ? s : "";
    }

    @JavascriptInterface
    public String versionName() { return localName(); }

    /** The web test build this test copy opens ("" on a real frame, which opens the live site). */
    @JavascriptInterface
    public String webBuild() { return BuildConfig.WEB; }

    /** A small JPEG of what the display shows right now, base64, for the Frames list in the admin console.
     *  It draws the app's own view, so it needs no screen-capture permission and never sees other apps.
     *  Empty when it cannot be made. Called from the page's check-in, about once an hour. */
    @JavascriptInterface
    public String snapshot() {
        final String[] out = { "" };
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        act.runOnUiThread(() -> {
            try {
                Engine en = act.mainEngine();
                android.view.View v = en == null ? null : en.view();
                int w = v == null ? 0 : v.getWidth(), h = v == null ? 0 : v.getHeight();
                if (w <= 0 || h <= 0) { done.countDown(); return; }
                en.capture(384, Math.round(384f * h / w), b -> {
                    try {
                        if (b != null) {
                            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bo);
                            b.recycle();
                            out[0] = android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP);
                        }
                    } catch (Throwable t) { Log.w("SalahOS", "snapshot failed", t); }
                    done.countDown();
                });
            } catch (Throwable t) { Log.w("SalahOS", "snapshot failed", t); done.countDown(); }
        });
        try { done.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { }
        return out[0];
    }

    /** The display tells the app which way it reads, so the hidden technician corner stays opposite the Settings gear. */
    @JavascriptInterface
    public void setRtl(boolean rtl) {
        if (!trusted) return;
        if (prefs.getBoolean("rtl", false) != rtl) prefs.edit().putBoolean("rtl", rtl).apply();
    }

    boolean rtl() { return prefs.getBoolean("rtl", false); }

    /** True when the last control-channel test at start-up worked. */
    boolean controlOk() { return readFile("hostcheck.txt").endsWith(" ok"); }

    /** Opens Android's Wi-Fi screen. Only from the bundled "no internet" page, so a frame can be connected on first run. */
    @JavascriptInterface
    public void openWifi() {
        if (!act.isOffline() && !local) return;
        act.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    act.startActivity(new android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
                } catch (Throwable t) {
                    /* Some frame builds do not answer that request from an app. Ask the system
                       itself, over the control channel, rather than leave the button dead. */
                    android.util.Log.w("SalahHost", "Wi-Fi settings did not open directly: " + t);
                    new Thread(new Runnable() {
                        @Override public void run() { runShell("am start -a android.settings.WIFI_SETTINGS"); }
                    }).start();
                }
            }
        });
    }

    private Dadb connect() {
        return Dadb.create("127.0.0.1", ADB_PORT, AdbKeyPair.read(priv, pub));
    }

    /** Runs a command and waits for it to finish. */
    String runShell(String cmd) {
        Dadb d = null;
        try {
            d = connect();
            AdbShellResponse r = d.shell(cmd);
            return r.getExitCode() == 0 ? "ok" : "exit " + r.getExitCode() + ": " + r.getAllOutput().trim();
        } catch (Throwable t) {
            return "error: " + t.getClass().getSimpleName() + " " + t.getMessage();
        } finally {
            try { if (d != null) d.close(); } catch (Throwable ignored) { }
        }
    }

    /** Sends a command that ends the connection (reboot, power off) and does not wait for a reply. */
    String fireShell(String cmd) {
        Dadb d = null;
        try {
            d = connect();
            d.open("shell:" + cmd);
            Thread.sleep(1500);
            return "ok";
        } catch (Throwable t) {
            return "error: " + t.getClass().getSimpleName() + " " + t.getMessage();
        } finally {
            try { if (d != null) d.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * The language, chosen on the very first screen the frame ever shows and then never asked for
     * again — not on the no-network screen, not on the phone, and not by the wizard once the site
     * loads, which is handed the answer in its address.
     */
    @JavascriptInterface
    public void setLang(String x) {
        if (!local && !trusted) return;
        if (!"en".equals(x) && !"ar".equals(x)) return;
        prefs.edit().putString("ui_lang", x).apply();
    }

    @JavascriptInterface
    public String getLang() { return lang(); }

    /** The Salah OS keyboard: the page names the layout ("hex", "digits", "password", "en", "ar" or "" for the field's
        own type) and the action key's word when a field takes focus; dark is 1, 0, or -1 to follow the system. */
    @JavascriptInterface
    public void kbMode(String mode, String label, int dark) {
        if (!local && !trusted) return;
        SalahKeyboard.want(mode, label, dark);
    }

    /** True once the Salah OS keyboard is the device's keyboard, so the page can drop its own key pads. */
    @JavascriptInterface
    public boolean kbOn() {
        try {
            String cur = android.provider.Settings.Secure.getString(act.getContentResolver(), android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            return kbId().equals(cur);
        } catch (Throwable t) { return false; }
    }

    private String kbId() { return new ComponentName(act, SalahKeyboard.class).flattenToShortString(); }

    /** Makes the Salah OS keyboard the device's keyboard (at every start; nothing happens when it already is):
        directly where the app may write secure settings (a privileged install), else as the device owner, which
        may set the default keyboard; the local control channel's "ime" command is the last way. */
    void keyboard() {
        new Thread(new Runnable() { @Override public void run() {
            String id = kbId();
            android.content.ContentResolver cr = act.getContentResolver();
            try {
                if (id.equals(android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD))) return;
            } catch (Throwable ignored) { }
            try {
                String en = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_INPUT_METHODS);
                if (en == null || !(":" + en + ":").contains(":" + id + ":"))
                    android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.ENABLED_INPUT_METHODS, en == null || en.isEmpty() ? id : en + ":" + id);
                android.provider.Settings.Secure.putString(cr, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD, id);
                Log.i(TAG, "keyboard: set directly");
                return;
            } catch (Throwable t) { Log.i(TAG, "keyboard: no secure settings (" + t.getClass().getSimpleName() + ")"); }
            try {
                DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
                if (dpm != null && dpm.isDeviceOwnerApp(act.getPackageName())) {
                    dpm.setSecureSetting(new ComponentName(act, Admin.class), android.provider.Settings.Secure.DEFAULT_INPUT_METHOD, id);
                    Log.i(TAG, "keyboard: set by the device owner");
                }
            } catch (Throwable t) { Log.i(TAG, "keyboard: device owner refused (" + t.getMessage() + ")"); }
            try {
                if (id.equals(android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD))) return;
                Log.i(TAG, "keyboard: " + outShell("ime enable " + id + " && ime set " + id));
            } catch (Throwable ignored) { }
        } }).start();
    }

    /**
     * Whether this frame has put itself on a network - the phone handed it one, or the wizard's
     * own Wi-Fi page did. The site is told, so that its wizard drops the Wi-Fi step rather than
     * asking a buyer to join a network they are demonstrably already on.
     */
    boolean netDone() { return prefs.getBoolean("net_done", false); }

    /** Set up before: off its network now, it is an outage, not a first run. */
    @JavascriptInterface
    public boolean netKnown() { return local && netDone(); }

    /**
     * The code for the setup session this frame and the buyer's phone will share.
     *
     * Chosen here, on the frame, while it still has no internet at all - which is the whole point.
     * The phone is handed it over the hotspot, before the hotspot comes down, and the site opens
     * the session under the same code once the frame is online. So the phone carries straight on
     * from where it was, and the buyer never scans a second code. Twenty-four characters from an
     * alphabet without look-alikes, the same shape the site uses, so neither end has to care which
     * of them picked it.
     */
    String pairCode() {
        String c = prefs.getString("pair_code", "");
        if (c.length() == 8) return c;      /* eight characters a person can type, as the site shows them */
        String a = "abcdefghjkmnpqrstuvwxyz23456789";
        byte[] b = new byte[8];
        new java.security.SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < b.length; i++) sb.append(a.charAt((b[i] & 0xFF) % a.length()));
        c = sb.toString();
        prefs.edit().putString("pair_code", c).apply();
        return c;
    }

    /** Forgets it, so the next first run is a session of its own. */
    void pairUsed() { prefs.edit().remove("pair_code").apply(); }

    void markNetDone() { prefs.edit().putBoolean("net_done", true).putLong("net_done_at", System.currentTimeMillis()).apply(); }

    String lang() { return prefs.getString("ui_lang", ""); }

    // ---- first run: no network yet ---------------------------------------------------------

    /**
     * Starts the part of setup that happens before the frame has any internet at all.
     *
     * A frame that has never been on a network raises a hotspot of its own and serves a setup
     * page to the buyer's phone; a frame that knows a network and simply cannot reach it right
     * now does nothing here and keeps retrying. Everything runs on its own thread — the page
     * asks, then polls {@link #netInfo()} — because none of it is quick and the one thing that
     * must not stall is the screen.
     */
    @JavascriptInterface
    public void netBegin() { netBegin(false); }

    /** The setup hotspot for an iPhone (no Web Bluetooth there): always secured, its Wi-Fi code shown as a QR. */
    @JavascriptInterface
    public void hotBegin() { netBegin(true); }

    private void netBegin(boolean iphone) {
        Log.i(TAG, "netBegin iphone=" + iphone + " local=" + local + " phase=" + netPhase);
        if (!local) return;
        lohsWanted = iphone || new java.io.File("/data/local/tmp/salah-lohs").exists();
        if ("ready".equals(netPhase) || "working".equals(netPhase)) return;
        netPhase = "working";
        netWhy = "";
        new Thread(new Runnable() {
            @Override public void run() { bringUpHotspot(); }
        }, "salah-net").start();
    }

    /**
     * Gets the radio ready and takes the list of networks while the buyer is still choosing a
     * language.
     *
     * This used to happen after they pressed Get started, and it is the slowest part of the whole
     * thing: the frame has one radio, so it cannot look around while it is broadcasting, and the
     * look takes the better part of ten seconds. Done here it costs nothing - the buyer is reading
     * the screen - and the code appears almost at once when they do press it. Nothing is said on
     * screen about any of this.
     */
    @JavascriptInterface
    public void netWarm() {
        if (!local) return;
        if (netPhase.length() > 0) return;          /* setup is already past this point */
        new Thread(new Runnable() {
            @Override public void run() { try { lookAround(); } catch (Throwable ignored) { } }
        }, "salah-warm").start();
    }

    private boolean scanFresh() {
        return preScan.length() > 0 && SystemClock.elapsedRealtime() - preScanAt < 90000;
    }

    /**
     * Puts the radio back to listening and asks what is in range.
     *
     * Only works when the frame is not already broadcasting: restarting the app leaves the
     * previous run's access point up, and a scan taken then finds nothing, which is exactly what
     * the buyer saw. So the radio is put back to listening, given a moment, and then asked.
     */
    private void lookAround() {
        synchronized (radio) {
            if (scanFresh()) return;                /* another thread just did this */
            if (!controlReady()) return;
            String saved = outShell("cmd wifi list-networks");
            if (saved != null && saved.matches("(?s).*\\n\\s*\\d+\\s+\\S.*")) return;
            outShell("cmd wifi stop-softap >/dev/null 2>&1; "
                   + "cmd wifi set-wifi-enabled enabled 2>&1; "
                   /* Android hands back scan results only where location is on - a photo frame
                      has no reason to have it on, and with it off the list comes back empty with
                      no error to say why. Scanning-always-available is asked for at the same
                      time, since the radio is otherwise allowed to go quiet. */
                   + "cmd location set-location-enabled true 2>&1; "
                   + "settings put secure location_mode 3 2>&1; "
                   + "cmd wifi set-scan-always-available enabled 2>&1; "
                   + "sleep 3");
            String s = outShell("cmd wifi start-scan 2>&1; sleep 6; cmd wifi list-scan-results");
            int seen = HotspotServer.parseScan(s).size();
            Log.i(TAG, "networks in range before going up: " + seen);
            if (seen == 0) {
                String head = s == null ? "" : s.trim();
                Log.w(TAG, "the scan said: " + (head.length() > 400 ? head.substring(0, 400) : head));
            }
            preScan = s == null ? "" : s;
            preScanAt = SystemClock.elapsedRealtime();
        }
    }

    /** phase: working, retry (a network is already saved), ready, or error. */
    @JavascriptInterface
    public String netInfo() {
        JSONObject o = new JSONObject();
        try {
            o.put("phase", netPhase.length() == 0 ? "idle" : netPhase);
            o.put("why", netWhy);
            o.put("ssid", apSsid);
            o.put("pass", apPass);
            o.put("url", apUrl);
            o.put("name", frameName());
            o.put("state", server != null ? server.state() : "idle");
            o.put("joining", server != null ? server.joining() : "");
            o.put("open", apOpen);
            o.put("code", apCode);
            o.put("lohs", onLohs());
            o.put("joined", onLohs() && lohsClients() > 0);
            /* What the frame's own screen follows: somebody has joined, and then somebody has
               the page open. One at a time, in the order they happen. */
            o.put("client", dhcp != null && dhcp.served());
            o.put("asked", server != null && server.sawPage());
            o.put("unlocked", server != null && server.unlockedAny());
            o.put("noweb", server != null && server.noWeb());
        } catch (Throwable ignored) { }
        return o.toString();
    }

    // ---- setup over Bluetooth (BleSetup) ------------------------------------------------------

    /** Starts advertising "Salah OS Setup" for a phone to hand over the Wi-Fi. For a frame that cannot raise a hotspot (the MWE). */
    @JavascriptInterface
    public void bleBegin() {
        /* Only a frame that is online already has nothing to set up. The net_done mark alone is not enough: it stays after
           Reset Wi-Fi or a lost network, and then the page fell to the hotspot, which Android refuses on the MWE (14 Dec 2026). */
        if (!local || (netDone() && act.hasNetwork())) { Log.i("BleSetup", "not started: online"); return; }
        Log.i("BleSetup", "starting Bluetooth setup");
        BleSetup.start(act, this, ssid -> act.onBleJoined(ssid));
    }

    /** {on, phone, code, state, joining}: whether it is advertising, whether a phone has connected, the 6 digits to show. */
    @JavascriptInterface
    public String bleInfo() { return local ? BleSetup.state() : "{}"; }

    @JavascriptInterface
    public void bleEnd() { if (local) BleSetup.stop(); }

    /** Takes the hotspot and the setup server down. Safe to call when neither is up. */
    @JavascriptInterface
    public void netEnd() {
        new Thread(new Runnable() {
            @Override public void run() { tearDownHotspot(); }
        }, "salah-net-end").start();
    }

    private void bringUpHotspot() {
        try {
            if (!controlReady() && !openChannelForSetup()) {
                netWhy = "this frame cannot control its own Wi-Fi"; Log.w(TAG, "hotspot: " + netWhy);
                netPhase = "error";
                return;
            }
            /* A frame that already knows a network is having an outage, not a first run. */
            String saved = outShell("cmd wifi list-networks");
            if (saved != null && saved.matches("(?s).*\\n\\s*\\d+\\s+\\S.*")) {
                /* The radio may have been left off by a hotspot that came down (on this board the access point
                   switches the frame's own Wi-Fi off), and then the known network is never reached: put it on. */
                note("retry", outShell("cmd wifi stop-softap >/dev/null 2>&1; cmd wifi set-wifi-enabled enabled 2>&1; cmd wifi status 2>&1 | head -2"));
                closeSetupChannel(act, prefs);
                netPhase = "retry";
                return;
            }

            /* Which build is talking, so a log can never be mistaken for a newer one again. */
            String ver = "?";
            try { ver = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName; }
            catch (Throwable ignored) { }
            Log.i(TAG, "Salah OS " + ver + " bringing up the hotspot");

            /* Usually already done, while the buyer was choosing a language - see netWarm(). */
            if (scanFresh()) Log.i(TAG, "using the list taken while the language was being chosen");
            else lookAround();
            if (lohsWanted) { bringUpLohs(); return; }

            String ssid = frameName();
            String pass = newPassword();

            /*
              No band argument. Asked for 2.4 GHz explicitly this ROM brings the access point up
              and then reports "Soft AP failed to start" in the same breath; left alone it picks a
              2.4 GHz channel itself and says only that it worked. Watched on the frame on
              12 November 2026. The printed word is not trusted either way — what counts is
              whether an access point interface appears.
            */
            /*
              Open, only when somebody has deliberately asked for it.

              WPA2 is the only thing protecting the buyer's own Wi-Fi password, which their phone
              sends to this frame over this link in plain HTTP. Open the access point and anyone
              in radio range during those few minutes can read it off the air. So an open one is
              reachable for testing - touch /data/local/tmp/salah-open-ap and restart - and never
              by default, and the log says plainly when it is in use.

              A hidden name is not offered because it is not protection: the name is recoverable
              from the air whether or not it is advertised, and on an open network everything is
              readable either way. start-softap has no flag for it in any case.
            */
            /* Open by default now, with the code on the frame standing in for the passphrase.
               Touch /data/local/tmp/salah-wpa2-ap to go back to an encrypted one. */
            boolean open = !new java.io.File("/data/local/tmp/salah-wpa2-ap").exists();
            apOpen = open;
            apCode = open ? newCode() : "";
            if (open) Log.w(TAG, "OPEN access point. The code on the frame keeps strangers out "
                               + "of setup, but the air is unencrypted: a listener in range can "
                               + "read the buyer's own Wi-Fi password off it.");
            String how = open ? "open" : ("wpa2 " + quote(pass));
            String out = outShell("cmd wifi stop-softap >/dev/null 2>&1; sleep 1; "
                    + "cmd wifi start-softap " + quote(ssid) + " " + how);
            String iface = apInterface(out);
            for (int i = 0; i < 16 && iface == null; i++) {
                try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                iface = apInterface(outShell("dumpsys wifi 2>/dev/null | grep -m 2 mApInstanceIdentifier"));
            }
            if (iface == null) {
                netWhy = "the frame would not raise its hotspot";
                netPhase = "error";
                Log.w(TAG, "start-softap said: " + out);
                return;
            }

            /*
              And now the part Android leaves undone. The shell command raises the radio only: it
              says itself that it does not start tethering, and the interface comes up with no
              address on it and nothing handing any out. So the frame gives itself the address at
              the top of the subnet and answers DHCP, DNS and HTTP on it by itself.
            */
            /*
              The address, and then a routing rule for the subnet it is on.
              Android routes an app's traffic through the network that app is bound to, and with
              the frame's own Wi-Fi down there is none - so answering the phone failed with
              "network is unreachable" even though the phone was sitting on the other end of a
              working access point. The rule points anything addressed to this subnet at the main
              table, where the interface's own route lives.
            */
            String addr = outShell("ip addr flush dev " + iface + " 2>&1; "
                   + "ip addr add " + DhcpServer.SELF + "/24 dev " + iface + " 2>&1; "
                   + "ip link set " + iface + " up 2>&1; "
                   + "ip rule del to " + DhcpServer.NET + ".0/24 2>/dev/null; "
                   + "ip rule add to " + DhcpServer.NET + ".0/24 lookup main pref 11000 2>&1; "
                   + "ip -o -4 addr show dev " + iface + " 2>&1; ip rule list 2>&1 | head -8");
            Log.i(TAG, "address on " + iface + ": " + (addr == null ? "" : addr.trim()));

            /*
              Ports 53, 67 and 80 are the kernel's by default. Opening them to ordinary processes
              lets the app answer on them directly, which matters most for DHCP: a phone checks
              that the answer came from port 67 and discards anything else, and an answer rewritten
              on the way out by the firewall is not reliably accepted. Where the kernel has no such
              setting the servers fall back and the firewall carries the ports instead.
            */
            Log.i(TAG, "low ports: " + outShell(
                    "sysctl -w net.ipv4.ip_unprivileged_port_start=53 2>&1; "
                  + "echo 53 > /proc/sys/net/ipv4/ip_unprivileged_port_start 2>&1; "
                  + "cat /proc/sys/net/ipv4/ip_unprivileged_port_start 2>&1").trim());

            if (dhcp == null) dhcp = new DhcpServer();
            dhcp.start();
            if (server == null) server = new HotspotServer(act, this);
            server.start();
            if (portal == null) portal = new CaptivePortal(this, dhcp, server);
            portal.start(DhcpServer.SELF, iface);

            apIface = iface;
            apSsid = ssid;
            apPass = pass;
            apUrl = "http://" + DhcpServer.SELF + (server.port() == 80 ? "" : ":" + server.port()) + "/";
            netPhase = "ready";
            Log.i(TAG, "hotspot " + ssid + " up on " + iface);
            note("hotspot up", ssid + " on " + iface);
        } catch (Throwable t) {
            netWhy = t.getClass().getSimpleName();
            netPhase = "error";
            Log.w(TAG, "hotspot: " + t);
        }
    }

    private void bringUpLohs() {
        final android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) act.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final String[] why = { "" };
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        for (int attempt = 0; attempt < 2 && lohs == null; attempt++) {
            if (attempt == 1) {
                /* a single-radio board may need its own Wi-Fi off before it can broadcast */
                note("lohs", "retrying with the frame's Wi-Fi off: " + why[0]);
                try { wm.setWifiEnabled(false); } catch (Throwable ignored) { }
                outShell("cmd wifi set-wifi-enabled disabled 2>&1; sleep 2");
            }
            final java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
            h.post(() -> {
                try {
                    wm.startLocalOnlyHotspot(new android.net.wifi.WifiManager.LocalOnlyHotspotCallback() {
                        @Override public void onStarted(android.net.wifi.WifiManager.LocalOnlyHotspotReservation r) { lohs = r; l.countDown(); }
                        @Override public void onStopped() { Log.w(TAG, "local-only hotspot stopped by Android"); note("lohs", "stopped by Android"); }
                        @Override public void onFailed(int reason) { why[0] = "failed " + reason; l.countDown(); }
                    }, h);
                } catch (Throwable t) { why[0] = t.toString(); l.countDown(); }
            });
            try { l.await(25, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            if (lohs == null && why[0].length() == 0) why[0] = "no answer";
        }
        if (lohs == null) {
            netWhy = "the frame would not raise its hotspot (" + why[0] + ")";
            netPhase = "error";
            Log.w(TAG, "local-only hotspot: " + why[0]);
            note("lohs", "refused: " + why[0]);
            return;
        }
        try {
            String ssid = "", pass = "";
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.net.wifi.SoftApConfiguration c = lohs.getSoftApConfiguration();
                ssid = c.getSsid() == null ? "" : c.getSsid();
                pass = c.getPassphrase() == null ? "" : c.getPassphrase();
            } else {
                @SuppressWarnings("deprecation") android.net.wifi.WifiConfiguration c = lohs.getWifiConfiguration();
                if (c != null) { ssid = c.SSID == null ? "" : c.SSID; pass = c.preSharedKey == null ? "" : c.preSharedKey; }
            }
            ssid = ssid.replaceAll("^\"|\"$", "");
            /* Android gives the interface its own address; look for it (not the house Wi-Fi, loopback or dummy) */
            String ip = "", iface = "";
            for (int i = 0; i < 20 && ip.length() == 0; i++) {
                String a = outShell("ip -o -4 addr show 2>/dev/null");
                for (String line : (a == null ? "" : a).split("\n")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\d+:\\s+(\\S+)\\s+inet\\s+([0-9.]+)/").matcher(line.trim());
                    if (!m.find()) continue;
                    String n = m.group(1);
                    /* wlan0 too: this board has no AP + client at once, so Android runs the hotspot on wlan0 itself
                       (bench MWE 1.0.268: 192.168.221.44/24 on wlan0); during setup the frame is on no other network */
                    if (n.equals("lo") || n.startsWith("dummy") || n.startsWith("rmnet") || n.startsWith("eth")) continue;
                    if (iface.length() == 0 || !n.equals("wlan0")) { iface = n; ip = m.group(2); }
                    if (!n.equals("wlan0")) break;
                }
                if (ip.length() == 0) try { Thread.sleep(500); } catch (InterruptedException ignored) { }
            }
            Log.i(TAG, "local-only hotspot " + ssid + " on " + iface + " " + ip + ": " + outShell("ip -o -4 addr show 2>&1").trim());
            if (ip.length() == 0) throw new IllegalStateException("no address on the hotspot");
            if (server == null) server = new HotspotServer(act, this);
            server.start();
            apIface = iface;
            apSsid = ssid;
            apPass = pass;
            apOpen = false;
            apCode = "";      /* WPA2 guards it; the password is shown only on the frame */
            apUrl = "http://" + ip + (server.port() == 80 ? "" : ":" + server.port()) + "/";
            netPhase = "ready";
            note("lohs up", ssid + " on " + iface + " " + apUrl);
        } catch (Throwable t) {
            netWhy = t.getClass().getSimpleName() + " " + t.getMessage();
            netPhase = "error";
            Log.w(TAG, "local-only hotspot: " + t);
            lohsDown();
        }
    }

    /** After a failed join on the iPhone path: the hotspot comes back (a new name and password), for another go. */
    void relohs() {
        new Thread(() -> { lohsWanted = true; netPhase = "working"; bringUpLohs(); }, "salah-relohs").start();
    }

    void lohsDown() {
        android.net.wifi.WifiManager.LocalOnlyHotspotReservation r = lohs;
        lohs = null;
        if (r != null) try { r.close(); } catch (Throwable ignored) { }
    }

    /** The access point's interface name, which the frame prints as mApInstanceIdentifier. */
    private static String apInterface(String out) {
        if (out == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("mApInstanceIdentifier=\\s*(\\w+)").matcher(out);
        return m.find() ? m.group(1) : null;
    }

    /**
     * Lets the phone out through the frame's own Wi-Fi, for as long as the hotspot is still up.
     *
     * Without this the last step of setup is a dead end. The page the buyer is holding lives in
     * Android's sign-in window, and that window is tied to this hotspot for its whole life: it
     * does not follow the phone onto another network, so a link to the open internet from inside
     * it can never load however the phone's Wi-Fi is set afterwards. The frame is online by the
     * time this runs, though, and it is still running the access point the phone is sitting on.
     * So it carries the phone's traffic out through its own connection, and the page the buyer
     * already has in their hand simply works.
     *
     * Android's own tethering is not behind start-softap, so forwarding, the masquerade and the
     * route for traffic arriving on the hotspot all have to be put in by hand. The upstream table
     * is looked up rather than assumed: the frame's default route lives in a per-network table,
     * not in main, and a rule pointing at the wrong one forwards into a black hole.
     */
    void netShare() {
        if (!hotspotUp() || apIface == null || apIface.length() == 0) return;
        try {
            String out = outShell(
                "echo 1 > /proc/sys/net/ipv4/ip_forward 2>&1; "
              /* the house Wi-Fi's own route (one with a gateway): not the hotspot, and not Android's
                 dummy0, a black hole whose default route used to be picked first, so the phone's
                 traffic went nowhere and its setup page could never reach the internet */
              + "UP=$(ip route show table all 2>/dev/null | grep '^default via ' | grep -v 'dev " + apIface + " ' | grep -v 'dev dummy' | grep -v 'dev lo ' | head -1); "
              + "DEV=$(echo \"$UP\" | sed -n 's/.* dev \\([^ ]*\\).*/\\1/p'); "
              + "TB=$(echo \"$UP\" | sed -n 's/.* table \\([^ ]*\\).*/\\1/p'); "
              + "[ -z \"$TB\" ] && TB=main; "
              + "echo \"out via ${DEV:-?} table $TB\"; "
              + "ip rule del iif " + apIface + " 2>/dev/null; "
              + "ip rule add iif " + apIface + " lookup $TB pref 11001 2>&1; "
              + "iptables -t nat -D POSTROUTING -s " + DhcpServer.NET + ".0/24 ! -o " + apIface + " -j MASQUERADE 2>/dev/null; "
              + "iptables -t nat -I POSTROUTING 1 -s " + DhcpServer.NET + ".0/24 ! -o " + apIface + " -j MASQUERADE 2>&1; "
              + "iptables -D FORWARD -i " + apIface + " -j ACCEPT 2>/dev/null; "
              + "iptables -I FORWARD 1 -i " + apIface + " -j ACCEPT 2>&1; "
              + "iptables -D FORWARD -o " + apIface + " -j ACCEPT 2>/dev/null; "
              + "iptables -I FORWARD 1 -o " + apIface + " -j ACCEPT 2>&1; "
              + "echo forwarding=$(cat /proc/sys/net/ipv4/ip_forward); "
              + "ip rule list 2>&1 | head -10");
            Log.i(TAG, "sharing the frame's connection with the phone: "
                     + (out == null ? "" : out.trim()));
            note("share", out);
            if (portal != null) portal.share(true);
            watchForwarding();
        } catch (Throwable t) {
            Log.w(TAG, "netShare: " + t);
        }
    }

    /*
      A shipping frame has USB debugging off, and with it the control channel the hotspot is raised
      through. For first setup only, the frame (its device owner) turns the channel on for itself and
      turns it off again as soon as the hotspot comes down. Only keys the frame already trusts (the app's
      own, added by the image's start-up script, and the bench PCs') are accepted on it, and only from the frame itself. If the app stops mid-setup, MainActivity closes it on
      the next start (the hotspot is not up then; setup reopens it if needed).
    */
    private boolean openChannelForSetup() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null || !dpm.isDeviceOwnerApp(act.getPackageName())) return false;
            /* Close it again later only if it was off: debugging a technician or the bench turned on stays on. */
            boolean wasOn = android.provider.Settings.Global.getInt(act.getContentResolver(), android.provider.Settings.Global.ADB_ENABLED, 0) == 1;
            dpm.setGlobalSetting(new ComponentName(act, Admin.class), android.provider.Settings.Global.ADB_ENABLED, "1");
            if (!wasOn) prefs.edit().putBoolean("setup_channel", true).commit();
            Log.i(TAG, "control channel opened");
            /* Up to about a minute: right after a reset the frame's own start-up script may still be adding the app's
               key to the ones the channel trusts. */
            for (int i = 0; i < 12; i++) {
                if (readyWithin(4000)) {
                    /* The channel also listens on the network. Only the frame itself may use it: closed to
                       everything else, the setup hotspot included, before any phone can join. */
                    Log.i(TAG, "setup channel firewall: " + outShell(
                            "for t in iptables ip6tables; do $t -C INPUT ! -i lo -p tcp --dport " + ADB_PORT + " -j DROP 2>/dev/null"
                          + " || $t -I INPUT 1 ! -i lo -p tcp --dport " + ADB_PORT + " -j DROP 2>&1; done; echo done"));
                    return true;
                }
                try { Thread.sleep(500); } catch (InterruptedException e) { break; }
            }
            Log.w(TAG, "control channel did not answer after opening it");
            closeSetupChannel(act, prefs);
        } catch (Throwable t) { Log.w(TAG, "control channel for setup: " + t); }
        return false;
    }

    /* One try at the channel that gives up after ms: a key the frame does not trust leaves the connection
       waiting for an "Allow?" that never appears (the status bar that draws it is off). */
    private boolean readyWithin(int ms) {
        final boolean[] ok = { false };
        Thread t = new Thread(new Runnable() { @Override public void run() { ok[0] = controlReady(); } });
        t.setDaemon(true);
        t.start();
        try { t.join(ms); } catch (InterruptedException ignored) { }
        return ok[0];
    }

    private static void deleteTree(java.io.File f) {
        try {
            java.io.File[] in = f.listFiles();
            if (in != null) for (java.io.File c : in) deleteTree(c);
            if (f.exists() && !f.delete()) Log.w(TAG, "reset: could not delete " + f);
        } catch (Throwable t) { Log.w(TAG, "reset: delete " + f + ": " + t); }
    }

    /** Turns USB debugging back off if first setup turned it on. Safe to call any time. */
    static void closeSetupChannel(Context c, SharedPreferences p) {
        if (!p.getBoolean("setup_channel", false)) return;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isDeviceOwnerApp(c.getPackageName()))
                dpm.setGlobalSetting(new ComponentName(c, Admin.class), android.provider.Settings.Global.ADB_ENABLED, "0");
            Log.i(TAG, "control channel closed after setup");
        } catch (Throwable t) { Log.w(TAG, "closing the setup channel: " + t); }
        p.edit().remove("setup_channel").commit();
    }

    private void tearDownHotspot() {
        try { tearDownHotspotNow(); } finally { closeSetupChannel(act, prefs); }
    }

    private void tearDownHotspotNow() {
        note("hotspot down", "quiet " + (hotspotQuietFor() / 1000) + " s");
        try { if (server != null) server.stop(); } catch (Throwable ignored) { }
        try { if (portal != null) portal.stop(); } catch (Throwable ignored) { }
        try { if (dhcp != null) dhcp.stop(); } catch (Throwable ignored) { }
        apSsid = "";
        apPass = "";
        apUrl = "";
        if (onLohs()) {
            lohsDown();
            netPhase = "";
            apIface = "";
            outShell("cmd wifi set-wifi-enabled enabled 2>&1");
            return;
        }
        if (!"ready".equals(netPhase)) { netPhase = ""; return; }
        netPhase = "";
        try {
            String ap = apIface;
            outShell("ip rule del to " + DhcpServer.NET + ".0/24 2>/dev/null; "
                   + (ap == null || ap.length() == 0 ? "" :
                       "ip rule del iif " + ap + " 2>/dev/null; "
                     + "iptables -t nat -D POSTROUTING -s " + DhcpServer.NET + ".0/24 ! -o " + ap + " -j MASQUERADE 2>/dev/null; "
                     + "iptables -D FORWARD -i " + ap + " -j ACCEPT 2>/dev/null; "
                     + "iptables -D FORWARD -o " + ap + " -j ACCEPT 2>/dev/null; ")
                   + "cmd wifi stop-softap; cmd wifi set-wifi-enabled enabled");   /* the access point can leave the frame's own Wi-Fi off */
        }
        catch (Throwable ignored) { }
        apIface = "";
    }

    boolean hotspotUp() { return server != null && server.isRunning(); }

    /** How long the phone has been silent. Long.MAX_VALUE if there is no hotspot to be silent on. */
    /* A short record of the setup network steps in the app's own files (files/setup-net.log, last 20 KB), so a
       bench PC can read what happened after the frame has restarted and its log is gone. */
    void note(String what, String detail) {
        try {
            java.io.File f = new java.io.File(act.getFilesDir(), "setup-net.log");
            if (f.length() > 20000) f.delete();
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date())
                    + " " + what + ": " + (detail == null ? "" : detail.trim().replace("\n", " | ")) + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }

    long hotspotQuietFor() {
        long q = server == null ? Long.MAX_VALUE : server.quietFor();
        /* Once the phone has gone on to the setup site through the frame, it stops asking the frame's own
           page for anything; the traffic it sends through the frame is what says it is still there. */
        if (lastFwdAt > 0) q = Math.min(q, android.os.SystemClock.elapsedRealtime() - lastFwdAt);
        return q;
    }

    private volatile long lastFwdAt = 0;
    private Thread fwdWatch;

    /* Every 5 s while the frame shares its connection: has the phone sent anything through it? (the packet
       count on the hotspot's forwarding rule) */
    private synchronized void watchForwarding() {
        if (fwdWatch != null) return;
        lastFwdAt = android.os.SystemClock.elapsedRealtime();
        fwdWatch = new Thread(new Runnable() {
            @Override public void run() {
                String was = "";
                while (hotspotUp()) {
                    try {
                        String n = outShell("iptables -L FORWARD -v -x -n 2>/dev/null | awk '$6==\"" + apIface + "\"{print $1; exit}'");
                        n = n == null ? "" : n.trim();
                        if (n.length() > 0 && !n.equals(was)) { was = n; lastFwdAt = android.os.SystemClock.elapsedRealtime(); }
                        Thread.sleep(5000);
                    } catch (InterruptedException e) { break; } catch (Throwable ignored) { }
                }
                synchronized (HostControl.this) { fwdWatch = null; lastFwdAt = 0; }
            }
        }, "salah-fwd-watch");
        fwdWatch.setDaemon(true);
        fwdWatch.start();
    }

    /**
     * True from the moment first-run setup starts until it is finished with.
     *
     * The retry that reloads the site every fifteen seconds has to hold off for all of it, not
     * only for the part where the hotspot is already up: raising it takes the better part of
     * twenty seconds, and a reload in the middle of that threw the screen back to the beginning
     * and started it over, which is the flicker - picker, spinner, picker, spinner, code.
     */
    boolean netBusy() {
        return "working".equals(netPhase) || "ready".equals(netPhase);
    }

    private static boolean looksFailed(String out) {
        if (out == null) return true;
        String s = out.toLowerCase();
        return s.contains("error") || s.contains("fail") || s.contains("exception") || s.contains("usage:");
    }

    /** True when the frame answers over its own adb channel, which everything here needs. */
    private boolean controlReady() {
        return "ok".equals(runShell("echo ok"));
    }

    /**
     * This frame's name, which is also its hotspot: SalahOS- and six characters worked out from
     * the serial. The Flasher and the assembly tool compute the same name the same way, so the one on
     * the carton, the one the technician secret was made for, and the one the buyer sees all match.
     * The serial is read directly (the device owner may); the shell is only a second try, because on a
     * shipping frame its connection is off after setup. A name worked out from anything else is used
     * for now but never saved, so the next start tries the serial again.
     */
    String frameName() {
        String serial = hwSerial();
        if (serial.length() > 0) {
            String name = "SalahOS-" + crockford(serial);
            if (!name.equals(prefs.getString("frame_name", ""))) prefs.edit().putString("frame_name", name).apply();
            return name;
        }
        String had = prefs.getString("frame_name", "");
        if (had.length() > 0) return had;
        String id = android.provider.Settings.Secure.getString(act.getContentResolver(),
                android.provider.Settings.Secure.ANDROID_ID);
        return "SalahOS-" + crockford(id == null ? "" : id);
    }

    /** ro.serialno: Build.getSerial() (the device owner grants itself the phone-state permission it needs),
     *  then the shell. Empty when neither gives a usable serial. */
    String hwSerial() {
        String s = "";
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) act.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isDeviceOwnerApp(act.getPackageName())
                    && act.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                dpm.setPermissionGrantState(new ComponentName(act, Admin.class), act.getPackageName(),
                        android.Manifest.permission.READ_PHONE_STATE, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
            s = android.os.Build.getSerial();
        } catch (Throwable t) { Log.w(TAG, "serial: " + t); }
        if (!usable(s)) s = outShell("getprop ro.serialno").trim();
        return usable(s) ? s : "";
    }

    private static boolean usable(String s) {
        return s != null && s.matches("[0-9A-Za-z]{6,40}") && !s.equalsIgnoreCase("unknown");
    }

    /** First 30 bits of the hash, read as six characters of Crockford's alphabet. */
    private static String crockford(String serial) {
        final String A = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(serial.getBytes("US-ASCII"));
            long bits = ((long) (h[0] & 255) << 22) | ((long) (h[1] & 255) << 14)
                    | ((long) (h[2] & 255) << 6) | ((long) (h[3] & 255) >> 2);
            StringBuilder b = new StringBuilder();
            for (int i = 5; i >= 0; i--) b.append(A.charAt((int) ((bits >> (i * 5)) & 31)));
            return b.toString();
        } catch (Throwable t) {
            return "000000";
        }
    }

    /**
     * A fresh password every time the hotspot comes up. It is never typed — it travels inside the
     * QR code — so there is nothing to gain by making it memorable, and everything to lose by
     * deriving it from the name printed on the box.
     */
    private static String newPassword() {
        final String A = "abcdefghjkmnpqrstuvwxyz23456789";
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 14; i++) b.append(A.charAt(r.nextInt(A.length())));
        return b.toString();
    }

    /* ---- Quran recitations kept on the frame (QuranStore) ---- */

    /** True when this reciter's surah is kept on the frame (the page then plays /qa/<key>/<SSS>.mp3). */
    @JavascriptInterface
    public boolean quranHas(String key, int surah) { return quran.has(key, surah); }

    /** The plan of what to keep: [{k, url, words, files: [[surah, size], ...]}, ...], in order ({n} = the surah). */
    @JavascriptInterface
    public void quranSync(String plan) { if (!trusted) return; quran.sync(plan); }

    /** What is kept and how the download is going (JSON). */
    @JavascriptInterface
    public String quranState() { return quran.state(); }

    @JavascriptInterface
    public void quranDelete(String key) { if (!trusted) return; quran.delete(key); }
}
