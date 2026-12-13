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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

/**
 * The phone remote (Dean, Dec 2026): a phone on the same Wi-Fi opens a page the frame serves itself and works the frame
 * from there. Nothing to install, and the page updates with the app.
 *
 * Only someone standing at the frame can pair a phone: the Remote button on the frame shows a QR code with a six-digit
 * code that works once, for five minutes. The phone trades it for a long random key, which it keeps; every later
 * request carries the key, and the frame keeps only the key's hash. Being on the Wi-Fi is not enough.
 *
 *   GET  /            the remote page (assets/remote.html)
 *   GET  /font.ttf    Cairo, so the page looks like the frame even with no internet
 *   POST /pair        {code, name} -> {key}
 *   GET  /state       the frame's state for the page (X-Key)
 *   POST /cmd         {c, v} an order (X-Key)
 *
 * The page on the frame (js/display.js, PFRemote) carries the orders out with the functions its own buttons use, and
 * sends its state here whenever it changes. The screen cover and Restart are handled here, in the app.
 *
 * One thread, one request at a time, like the setup server. It answers only on the frame's own Wi-Fi address (never
 * on the setup hotspot), and runs only while the Remote card is open or a phone is paired.
 */
final class RemoteServer {
    private static final String TAG = "SalahRemote";
    static final int PORT = 8642;
    private static final long CODE_LIFE = 5 * 60 * 1000L;
    private static final int MAX_TRIES = 5;
    private static final long REST = 60 * 1000L;
    private static final int MAX_PHONES = 12;

    private final MainActivity act;
    private final HostControl host;
    private final SharedPreferences prefs;
    private ServerSocket socket;
    private volatile boolean running;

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

    /** Start if a phone is paired (called at start-up). */
    void resume() { if (phones().length() > 0) try { start(); } catch (Throwable t) { Log.w(TAG, "start: " + t); } }

    synchronized void start() throws IOException {
        if (running) return;
        socket = new ServerSocket(PORT);
        socket.setSoTimeout(1000);
        running = true;
        Thread t = new Thread(new Runnable() { @Override public void run() { loop(); } }, "salah-remote");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "remote listening on " + PORT);
    }

    synchronized void stop() {
        running = false;
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
        socket = null;
    }

    /** The Remote card opened: a fresh code, and what the card shows. */
    String open() {
        try { start(); } catch (Throwable t) { Log.w(TAG, "start: " + t); return "{\"error\":\"server\"}"; }
        code = String.format(Locale.US, "%06d", new SecureRandom().nextInt(1000000));
        codeUntil = SystemClock.elapsedRealtime() + CODE_LIFE;
        wrong = 0;
        String ip = wifiIp();
        try {
            JSONObject o = new JSONObject();
            o.put("ip", ip);
            o.put("port", PORT);
            o.put("code", code);
            o.put("life", CODE_LIFE / 1000);
            o.put("ssid", FrameWifi.ssid(act));
            o.put("url", ip.isEmpty() ? "" : "http://" + ip + ":" + PORT + "/#" + code);
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /** The Remote card closed: the code stops working; with no phone paired the server stops too. */
    void close() {
        code = "";
        codeUntil = 0;
        if (phones().length() == 0) stop();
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
        if (phones().length() == 0 && code.isEmpty()) stop();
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

    private synchronized String pair(String body) {
        long now = SystemClock.elapsedRealtime();
        if (now < restUntil) return "{\"error\":\"rest\",\"wait\":" + ((restUntil - now) / 1000 + 1) + "}";
        String c = "", name = "";
        try { JSONObject o = new JSONObject(body); c = o.optString("code").replaceAll("\\D", ""); name = o.optString("name"); } catch (Throwable ignored) { }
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

    // ---- requests --------------------------------------------------------------------------

    private void loop() {
        while (running) {
            Socket c = null;
            try {
                c = socket.accept();
                c.setSoTimeout(8000);
                serve(c);
            } catch (java.net.SocketTimeoutException e) {
                /* nobody knocked; go round again so stop() is noticed */
            } catch (Throwable t) {
                if (running) Log.w(TAG, "request failed: " + t);
            } finally {
                try { if (c != null) c.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private void serve(Socket c) throws IOException {
        /* Only on the home Wi-Fi: the address the phone reached must be the frame's own Wi-Fi address, so nothing
           arrives over the setup hotspot (or any other way in). */
        InetAddress local = c.getLocalAddress();
        String ip = wifiIp();
        if (ip.isEmpty() || local == null || !ip.equals(local.getHostAddress())) return;

        InputStream in = c.getInputStream();
        OutputStream out = c.getOutputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int last4 = 0, b;
        while ((b = in.read()) >= 0) {
            head.write(b);
            last4 = (last4 << 8) | b;
            if (last4 == 0x0d0a0d0a || head.size() > 8192) break;
        }
        String[] lines = head.toString("UTF-8").split("\r?\n");
        String[] first = lines.length > 0 ? lines[0].split(" ") : new String[0];
        if (first.length < 2) return;
        String method = first[0], path = first[1];
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int len = 0;
        String key = "";
        for (String l : lines) {
            int colon = l.indexOf(':');
            if (colon <= 0) continue;
            String k = l.substring(0, colon).trim(), v = l.substring(colon + 1).trim();
            if (k.equalsIgnoreCase("Content-Length")) try { len = Integer.parseInt(v); } catch (Throwable ignored) { }
            else if (k.equalsIgnoreCase("X-Key")) key = v;
        }
        String body = "";
        if (len > 0 && len < 8192) {
            byte[] buf = new byte[len];
            int got = 0;
            while (got < len) { int n = in.read(buf, got, len - got); if (n < 0) break; got += n; }
            body = new String(buf, 0, got, "UTF-8");
        }

        if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) { sendAsset(out, "remote.html", "text/html; charset=utf-8"); return; }
        if ("GET".equals(method) && "/font.ttf".equals(path)) { sendAsset(out, "fonts/Cairo.ttf", "font/ttf"); return; }
        if ("POST".equals(method) && "/pair".equals(path)) { send(out, 200, pair(body)); return; }

        if (who(key) == null) { send(out, 401, "{\"error\":\"key\"}"); return; }
        if ("GET".equals(method) && "/state".equals(path)) { send(out, 200, stateJson()); return; }
        if ("POST".equals(method) && "/cmd".equals(path)) { send(out, 200, order(body)); return; }
        send(out, 404, "{}");
    }

    private String stateJson() {
        try {
            JSONObject o = new JSONObject(pageState);
            o.put("off", covered);
            o.put("bl", host.backLight());
            o.put("vol", host.volumePct());
            o.put("ssid", FrameWifi.ssid(act));
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /** The orders the page understands, and the two the app keeps for itself. */
    private static final java.util.Set<String> PAGE = new java.util.HashSet<String>(java.util.Arrays.asList(
            "vol", "bl", "fm", "nav", "app", "np", "spk", "key", "txt", "q", "ak", "al", "lock"));

    /** The frame has a PIN: Restart and Power off stay on the frame (the remote page hides them too). */
    private boolean pinned() { try { return new JSONObject(pageState).optBoolean("lock"); } catch (Throwable t) { return false; } }

    private String order(String body) {
        String cmd; Object v;
        try { JSONObject o = new JSONObject(body); cmd = o.optString("c"); v = o.opt("v"); } catch (Throwable t) { return "{\"error\":\"bad\"}"; }
        if ("screen".equals(cmd)) { cover("off".equals(v)); return "{\"ok\":true}"; }
        if ("restart".equals(cmd) || "power".equals(cmd)) {
            if (pinned()) return "{\"error\":\"lock\"}";
            host.powerFromRemote("power".equals(cmd) ? "shutdown" : "reboot"); return "{\"ok\":true}"; }
        if (!PAGE.contains(cmd)) return "{\"error\":\"order\"}";
        if (covered) cover(false);           /* any other order wakes the screen, so its result can be seen */
        final String js;
        try {
            JSONObject o = new JSONObject();
            o.put("c", cmd);
            o.put("v", v == null ? JSONObject.NULL : v);
            js = "window.PFRemote&&PFRemote.run(" + o + ")";
        } catch (Throwable t) { return "{\"error\":\"bad\"}"; }
        act.runOnUiThread(new Runnable() { @Override public void run() {
            Engine e = act.mainEngine();
            if (e != null) e.eval(js, new android.webkit.ValueCallback<String>() { @Override public void onReceiveValue(String s) { } });
        } });
        return "{\"ok\":true}";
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

    private void send(OutputStream out, int code, String json) throws IOException {
        byte[] data = json.getBytes("UTF-8");
        String headers = "HTTP/1.1 " + code + (code == 200 ? " OK" : code == 401 ? " Unauthorized" : " Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private void sendAsset(OutputStream out, String name, String type) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        InputStream in = null;
        try {
            in = act.getAssets().open(name);
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
        } finally { try { if (in != null) in.close(); } catch (Throwable ignored) { } }
        byte[] data = buf.toByteArray();
        String headers = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + (type.startsWith("font") ? "Cache-Control: max-age=604800\r\n" : "Cache-Control: no-store\r\n")
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }
}
