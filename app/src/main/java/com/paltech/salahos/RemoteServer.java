package com.paltech.salahos;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

/**
 * The phone remote (Dean, Dec 2026): a phone opens https://app.salahos.com/remote and works the frame from there.
 * Nothing to install, no address to type and no "Not secure" page: the page (js/display.js, PFRemote on the frame)
 * swaps one WebRTC offer and answer with the phone through Firestore, then the two talk directly over the Wi-Fi.
 * This class keeps what must stay in the app: pairing, the paired phones and the screen cover.
 *
 * Only someone standing at the frame can pair a phone: the Remote button on the frame shows a QR code with a six-digit
 * code that works once, for five minutes. The phone trades it for a long random key, which it keeps; every later
 * request carries the key, and the frame keeps only the key's hash.
 *
 *   remotePair(code, name) -> {key}       remoteWho(key) -> {id, name} or ""
 *   remoteCmd(c, v)  screen on/off, wake, restart, power     remoteExtra() -> {off, bl, vol, ssid}
 *
 * (Named for the LAN server it was at first; it serves nothing now.)
 */
final class RemoteServer {
    private static final String TAG = "SalahRemote";
    private static final long CODE_LIFE = 5 * 60 * 1000L;
    private static final int MAX_TRIES = 5;
    private static final long REST = 60 * 1000L;
    private static final int MAX_PHONES = 12;

    private final MainActivity act;
    private final HostControl host;
    private final SharedPreferences prefs;

    private volatile String code = "";
    private volatile long codeUntil = 0;
    private volatile int wrong = 0;
    private volatile long restUntil = 0;
    private volatile long pairedAt = 0;
    /** What the page on the frame last said about itself (JSON). */
    private volatile String pageState = "{}";
    private volatile boolean covered = false;
    private View cover;

    RemoteServer(MainActivity a, HostControl h, SharedPreferences p) { act = a; host = h; prefs = p; }

    // ---- life ------------------------------------------------------------------------------

    /** The Remote card opened: a fresh code, and what the card shows (the page makes the link). */
    String open() {
        if (wifiIp().isEmpty()) return "{\"error\":\"wifi\"}";
        code = String.format(Locale.US, "%06d", new SecureRandom().nextInt(1000000));
        codeUntil = SystemClock.elapsedRealtime() + CODE_LIFE;
        wrong = 0;
        try {
            JSONObject o = new JSONObject();
            o.put("code", code);
            o.put("life", CODE_LIFE / 1000);
            o.put("ssid", FrameWifi.ssid(act));
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /** The Remote card closed: the code stops working. */
    void close() {
        code = "";
        codeUntil = 0;
    }

    /** When a phone last paired (ms since boot), so the card can say it worked. */
    long pairedAt() { return pairedAt; }

    void state(String json) { if (json != null && json.length() < 64 * 1024) pageState = json; }

    // ---- paired phones ---------------------------------------------------------------------

    /** [{id, name, at, seen, h}] (h = the key's hash, never shown). */
    private JSONArray phones() {
        try { return new JSONArray(prefs.getString("remote_phones", "[]")); } catch (Throwable t) { return new JSONArray(); }
    }

    private void save(JSONArray a) { prefs.edit().putString("remote_phones", a.toString()).apply(); }

    /** The list for Settings, without the hashes. */
    String list() {
        JSONArray a = phones(), out = new JSONArray();
        try {
            for (int i = 0; i < a.length(); i++) {
                JSONObject p = a.getJSONObject(i), q = new JSONObject();
                q.put("id", p.optString("id")); q.put("name", p.optString("name")); q.put("at", p.optLong("at")); q.put("seen", p.optLong("seen"));
                out.put(q);
            }
        } catch (Throwable ignored) { }
        return out.toString();
    }

    synchronized void forget(String id) {
        if ("all".equals(id)) save(new JSONArray());
        else {
            JSONArray a = phones(), keep = new JSONArray();
            for (int i = 0; i < a.length(); i++) { JSONObject p = a.optJSONObject(i); if (p != null && !id.equals(p.optString("id"))) keep.put(p); }
            save(keep);
        }
    }

    /** {id, name} of the phone this key belongs to, or "". */
    String whoJson(String key) {
        JSONObject p = who(key);
        if (p == null) return "";
        try { JSONObject o = new JSONObject(); o.put("id", p.optString("id")); o.put("name", p.optString("name")); return o.toString(); } catch (Throwable t) { return ""; }
    }

    /** The phone this key belongs to, or null. Notes when it was last seen (at most once a minute). */
    private synchronized JSONObject who(String key) {
        if (key == null || key.length() < 20) return null;
        String h = sha(key);
        JSONArray a = phones();
        for (int i = 0; i < a.length(); i++) {
            JSONObject p = a.optJSONObject(i);
            if (p != null && MessageDigest.isEqual(h.getBytes(), p.optString("h").getBytes())) {
                long now = System.currentTimeMillis();
                if (now - p.optLong("seen") > 60000) { try { p.put("seen", now); } catch (Throwable ignored) { } save(a); }
                return p;
            }
        }
        return null;
    }

    synchronized String pair(String c, String name) {
        long now = SystemClock.elapsedRealtime();
        if (now < restUntil) return "{\"error\":\"rest\",\"wait\":" + ((restUntil - now) / 1000 + 1) + "}";
        c = c == null ? "" : c.replaceAll("\\D", "");
        if (name == null) name = "";
        if (code.isEmpty() || now > codeUntil) return "{\"error\":\"expired\"}";
        if (!code.equals(c)) {
            if (++wrong >= MAX_TRIES) { wrong = 0; restUntil = now + REST; }
            return "{\"error\":\"wrong\"}";
        }
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        StringBuilder key = new StringBuilder();
        for (byte x : b) key.append(String.format(Locale.US, "%02x", x));
        try {
            JSONArray a = phones();
            while (a.length() >= MAX_PHONES) a.remove(0);
            JSONObject p = new JSONObject();
            p.put("id", key.substring(0, 8));
            p.put("name", name.length() > 40 ? name.substring(0, 40) : name);
            p.put("at", System.currentTimeMillis());
            p.put("seen", System.currentTimeMillis());
            p.put("h", sha(key.toString()));
            a.put(p);
            save(a);
        } catch (Throwable t) { return "{\"error\":\"save\"}"; }
        code = "";              /* once only */
        codeUntil = 0;
        pairedAt = now;
        host.note("remote", "a phone was paired");
        return "{\"key\":\"" + key + "\"}";
    }

    // ---- the screen cover ------------------------------------------------------------------

    /**
     * "Turn off screen" from the phone: a black cover over everything and the backlight at its lowest, rather than
     * Android's screen off, which would pause the page and silence the next adhan. A touch on the frame, Turn on screen
     * on the phone, or a prayer alert takes it away.
     */
    void cover(final boolean on) {
        covered = on;
        act.runOnUiThread(new Runnable() { @Override public void run() {
            ViewGroup root = (ViewGroup) act.getWindow().getDecorView();
            if (on && cover == null) {
                cover = new View(act);
                cover.setBackgroundColor(Color.BLACK);
                cover.setClickable(true);
                cover.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { cover(false); } });
                root.addView(cover, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                WindowManager.LayoutParams lp = act.getWindow().getAttributes();
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF;
                act.getWindow().setAttributes(lp);
            } else if (!on && cover != null) {
                root.removeView(cover);
                cover = null;
                host.restoreBrightness();
            }
        } });
    }

    boolean covered() { return covered; }

    // ---- orders the app keeps ------------------------------------------------------------

    /** What the page adds to its own state for the phone. */
    String extra() {
        try {
            JSONObject o = new JSONObject();
            o.put("off", covered);
            o.put("bl", host.backLight());
            o.put("vol", host.volumePct());
            o.put("ssid", FrameWifi.ssid(act));
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /** The frame has a PIN: Restart and Power off stay on the frame (the remote page hides them too). */
    private boolean pinned() { try { return new JSONObject(pageState).optBoolean("lock"); } catch (Throwable t) { return false; } }

    /** screen on|off (the cover), wake (any other order lifts the cover), restart, power. The page checked the key. */
    String cmd(String c, String v) {
        if ("screen".equals(c)) { cover("off".equals(v)); return "{\"ok\":true}"; }
        if ("wake".equals(c)) { if (covered) cover(false); return "{\"ok\":true}"; }
        if ("restart".equals(c) || "power".equals(c)) {
            if (pinned()) return "{\"error\":\"lock\"}";
            host.powerFromRemote("power".equals(c) ? "shutdown" : "reboot"); return "{\"ok\":true}"; }
        return "{\"error\":\"order\"}";
    }

    /** Multicast on while phones use the remote, so the WebView can also find a phone by its name.local address. */
    private android.net.wifi.WifiManager.MulticastLock mlock;
    synchronized void hold() {
        try {
            if (mlock != null) return;
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) act.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm != null) { mlock = wm.createMulticastLock("salahos-remote"); mlock.setReferenceCounted(false); mlock.acquire(); }
        } catch (Throwable t) { Log.w(TAG, "multicast: " + t); }
    }

    // ---- helpers ---------------------------------------------------------------------------

    /** The frame's IPv4 address on its Wi-Fi (wlan0), or "". */
    static String wifiIp() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || !n.getName().startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !DhcpServer.SELF.equals(a.getHostAddress())) return a.getHostAddress();
                }
            }
        } catch (Throwable ignored) { }
        return "";
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format(Locale.US, "%02x", x));
            return b.toString();
        } catch (Throwable t) { return ""; }
    }
}
