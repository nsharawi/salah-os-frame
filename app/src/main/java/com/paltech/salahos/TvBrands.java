package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Pause the TV on the TVs that aren't Google TV (TvOut does those): Roku, Samsung (Tizen) and LG (webOS).
 * All three are found with SSDP (UPnP's M-SEARCH on 239.255.255.250:1900) and driven over the home Wi-Fi only.
 *
 * - Roku: External Control Protocol, plain HTTP on port 8060, no pairing. Its Play key toggles play / pause, so the
 *   frame asks /query/media-player first and presses only when the TV is playing (pause) or paused (play).
 * - Samsung: the TV's remote channel, a WebSocket on wss://tv:8002 (ws://tv:8001 on older sets). The first time the TV
 *   asks "Allow Salah OS?"; once allowed it gives a token the frame keeps. Keys KEY_PAUSE / KEY_PLAY.
 * - LG: webOS "second screen" WebSocket, wss://tv:3001 (ws://tv:3000 on older sets). The first time the TV asks to
 *   allow; it gives a client-key the frame keeps. Then ssap://media.controls/pause and /play.
 *
 * Ids are kind + ":" + the TV's address: roku:192.168.1.20, samsung:…, lg:….
 */
class TvBrands {
    private static final String TAG = "SalahTv";

    static final class Tv { String id, kind, name, host; }

    private final SharedPreferences prefs;
    private final Context ctx;
    final Map<String, Tv> found = new java.util.concurrent.ConcurrentHashMap<>();
    volatile boolean scanning;

    TvBrands(Context c, SharedPreferences p) { ctx = c.getApplicationContext(); prefs = p; }

    static String brand(String kind) { return "roku".equals(kind) ? "Roku" : "samsung".equals(kind) ? "Samsung" : "lg".equals(kind) ? "LG" : "Google TV"; }

    /* ---------------- finding them: SSDP, about 4 s ---------------- */

    private static final String[][] ST = {
        { "roku", "roku:ecp" },
        { "samsung", "urn:samsung.com:device:RemoteControlReceiver:1" },
        { "lg", "urn:lge-com:service:webos-second-screen:1" } };

    void scan() {
        if (scanning) return;
        scanning = true;
        new Thread(() -> {
            WifiManager.MulticastLock lock = null;
            try {
                WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) { lock = wm.createMulticastLock("salahos-tv-ssdp"); lock.setReferenceCounted(false); lock.acquire(); }
                MulticastSocket s = new MulticastSocket();
                s.setSoTimeout(800);
                InetAddress grp = InetAddress.getByName("239.255.255.250");
                long end = System.currentTimeMillis() + 4500;
                int round = 0;
                while (System.currentTimeMillis() < end) {
                    if (round++ < 2) for (String[] st : ST) {
                        byte[] m = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st[1] + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                        s.send(new DatagramPacket(m, m.length, grp, 1900));
                    }
                    try {
                        byte[] buf = new byte[2048]; DatagramPacket p = new DatagramPacket(buf, buf.length); s.receive(p);
                        answer(new String(buf, 0, p.getLength(), StandardCharsets.US_ASCII), p.getAddress().getHostAddress());
                    } catch (SocketTimeoutException ignored) { }
                }
                s.close();
            } catch (Exception e) { Log.w(TAG, "ssdp: " + e); }
            try { if (lock != null && lock.isHeld()) lock.release(); } catch (Exception ignored) { }
            scanning = false;
        }).start();
    }

    private static String header(String r, String name) {
        Matcher m = Pattern.compile("(?im)^" + name + ":\\s*(.+?)\\s*$").matcher(r);
        return m.find() ? m.group(1) : "";
    }

    private void answer(String r, String ip) {
        String st = header(r, "ST"), kind = null;
        for (String[] x : ST) if (x[1].equalsIgnoreCase(st)) kind = x[0];
        if (kind == null) return;
        String id = kind + ":" + ip;
        if (found.containsKey(id)) return;
        Tv t = new Tv(); t.id = id; t.kind = kind; t.host = ip; t.name = brand(kind) + " TV";
        found.put(id, t);
        final String loc = header(r, "LOCATION");
        new Thread(() -> { String n = nameOf(t, loc); if (n != null && !n.trim().isEmpty()) t.name = n.trim(); }).start();
        /* the paired TV moved to a new address: follow it */
        if (kind.equals(prefs.getString("tvKind", "")) && sameTv(t)) prefs.edit().putString("tvHost", ip).apply();
    }

    private boolean sameTv(Tv t) { return t.id.equals(prefs.getString("tvId", "")); }

    /* the name the owner gave the TV */
    private static String nameOf(Tv t, String loc) {
        try {
            if ("roku".equals(t.kind)) {
                String x = get("http://" + t.host + ":8060/query/device-info");
                String n = tag(x, "user-device-name"); if (n.isEmpty()) n = tag(x, "friendly-device-name");
                return n.isEmpty() ? null : n;
            }
            if ("samsung".equals(t.kind)) {
                JSONObject o = new JSONObject(get("http://" + t.host + ":8001/api/v2/"));
                JSONObject d = o.optJSONObject("device");
                String n = d != null ? d.optString("name", "") : o.optString("name", "");
                return n.isEmpty() ? null : n;
            }
            if (!loc.isEmpty()) { String n = tag(get(loc), "friendlyName"); return n.isEmpty() ? null : n; }
        } catch (Exception ignored) { }
        return null;
    }

    private static String tag(String x, String t) { Matcher m = Pattern.compile("<" + t + ">([^<]*)</" + t + ">").matcher(x); return m.find() ? m.group(1).replace("&amp;", "&").replace("&apos;", "'") : ""; }

    private static String get(String u) throws IOException { return http("GET", u); }

    private static String http(String method, String u) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(3000); c.setReadTimeout(4000); c.setRequestMethod(method);
        if ("POST".equals(method)) { c.setDoOutput(true); c.getOutputStream().close(); }
        int code = c.getResponseCode();
        if (code >= 400) { c.disconnect(); throw new IOException("http " + code); }
        InputStream in = c.getInputStream(); ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0 && o.size() < 262144) o.write(b, 0, n);
        in.close(); c.disconnect();
        return o.toString("UTF-8");
    }

    /* ---------------- pairing ---------------- */

    interface Result { void done(String state, String token); }

    /** Pairs: Roku answers at once; Samsung and LG ask on the TV (state "allow" while they wait). */
    void pair(final Tv t, final Result r) {
        new Thread(() -> {
            try {
                if ("roku".equals(t.kind)) { get("http://" + t.host + ":8060/query/device-info"); r.done("ok", ""); return; }
                r.done("allow", null);
                String tok = "samsung".equals(t.kind) ? samsungToken(t.host, "") : lgKey(t.host, "");
                r.done(tok != null ? "ok" : "fail", tok);
            } catch (Exception e) { Log.w(TAG, "pair " + t.kind + ": " + e); r.done("fail", null); }
        }).start();
    }

    /* ---------------- keys ---------------- */

    /** Pause (true) or play on the paired TV of this kind. Off the main thread. */
    boolean key(String kind, String host, boolean pause) {
        try {
            if ("roku".equals(kind)) {
                String st = tagAttr(get("http://" + host + ":8060/query/media-player"), "player", "state");
                if (pause ? !"play".equals(st) : !"pause".equals(st)) { Log.i(TAG, "roku is " + st + ": no key"); return true; }
                http("POST", "http://" + host + ":8060/keypress/Play");
                Log.i(TAG, "roku " + (pause ? "pause" : "play"));
                return true;
            }
            if ("samsung".equals(kind)) {
                String tok = prefs.getString("tvToken", "");
                String t2 = samsungKey(host, tok, pause ? "KEY_PAUSE" : "KEY_PLAY");
                if (t2 != null && !t2.equals(tok)) prefs.edit().putString("tvToken", t2).apply();
                return t2 != null;
            }
            if ("lg".equals(kind)) return lgPress(host, prefs.getString("tvToken", ""), pause ? "pause" : "play");
        } catch (Exception e) { Log.w(TAG, kind + " key: " + e); }
        return false;
    }

    private static String tagAttr(String x, String t, String a) { Matcher m = Pattern.compile("<" + t + "[^>]*\\s" + a + "=\"([^\"]*)\"").matcher(x); return m.find() ? m.group(1) : ""; }

    /* ---------------- Samsung ---------------- */

    private static String samsungPath(String tok) {
        String nm = Base64.encodeToString("Salah OS".getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return "/api/v2/channels/samsung.remote.control?name=" + nm + (tok == null || tok.isEmpty() ? "" : "&token=" + tok);
    }

    /** Connects and waits up to 30 s for the owner to press Allow; the token (or "" on a set that gives none). */
    private static String samsungToken(String host, String tok) throws Exception {
        Ws w = Ws.open(host, 8002, true, samsungPath(tok), 30000);
        if (w == null) w = Ws.open(host, 8001, false, samsungPath(tok), 30000);
        if (w == null) return null;
        try {
            while (true) {
                String m = w.read(); if (m == null) return null;
                JSONObject o = new JSONObject(m); String ev = o.optString("event");
                if ("ms.channel.connect".equals(ev)) { JSONObject d = o.optJSONObject("data"); return d != null ? d.optString("token", "") : ""; }
                if ("ms.channel.unauthorized".equals(ev) || "ms.channel.timeOut".equals(ev)) return null;
            }
        } finally { w.close(); }
    }

    private static String samsungKey(String host, String tok, String key) throws Exception {
        Ws w = Ws.open(host, 8002, true, samsungPath(tok), 8000);
        if (w == null) w = Ws.open(host, 8001, false, samsungPath(tok), 8000);
        if (w == null) return null;
        try {
            String got = null;
            while (got == null) {
                String m = w.read(); if (m == null) return null;
                JSONObject o = new JSONObject(m); String ev = o.optString("event");
                if ("ms.channel.connect".equals(ev)) { JSONObject d = o.optJSONObject("data"); got = d != null ? d.optString("token", tok) : tok; }
                else if (ev.startsWith("ms.channel.unauthorized") || "ms.channel.timeOut".equals(ev)) return null;
            }
            JSONObject p = new JSONObject().put("Cmd", "Click").put("DataOfCmd", key).put("Option", "false").put("TypeOfRemote", "SendRemoteKey");
            w.send(new JSONObject().put("method", "ms.remote.control").put("params", p).toString());
            Thread.sleep(300);
            Log.i(TAG, "samsung " + key);
            return got.isEmpty() ? tok : got;
        } finally { w.close(); }
    }

    /* ---------------- LG ---------------- */

    private static final String LG_MANIFEST = "{\"manifestVersion\":1,\"appVersion\":\"1.0\",\"signed\":{\"created\":\"20240101\",\"appId\":\"com.paltech.salahos\",\"vendorId\":\"com.paltech\",\"localizedAppNames\":{\"\":\"Salah OS\"},\"localizedVendorNames\":{\"\":\"Salah OS\"},\"permissions\":[\"CONTROL_INPUT_MEDIA_PLAYBACK\"],\"serial\":\"1\"},\"permissions\":[\"CONTROL_INPUT_MEDIA_PLAYBACK\"],\"signatures\":[{\"signatureVersion\":1,\"signature\":\"\"}]}";

    private static Ws lgOpen(String host, int wait) throws Exception {
        Ws w = Ws.open(host, 3001, true, "/", wait);
        return w != null ? w : Ws.open(host, 3000, false, "/", wait);
    }

    /** Registers with the TV; with no key yet the TV asks the owner (up to 60 s). The client-key, or null. */
    private static String lgRegister(Ws w, String key) throws Exception {
        JSONObject pl = new JSONObject().put("forcePairing", false).put("pairingType", "PROMPT").put("manifest", new JSONObject(LG_MANIFEST));
        if (key != null && !key.isEmpty()) pl.put("client-key", key);
        w.send(new JSONObject().put("type", "register").put("id", "reg0").put("payload", pl).toString());
        while (true) {
            String m = w.read(); if (m == null) return null;
            JSONObject o = new JSONObject(m); String ty = o.optString("type");
            if ("registered".equals(ty)) { JSONObject p = o.optJSONObject("payload"); return p != null ? p.optString("client-key", key) : key; }
            if ("error".equals(ty)) { Log.w(TAG, "lg: " + o.optString("error")); return null; }
        }
    }

    private static String lgKey(String host, String key) throws Exception {
        Ws w = lgOpen(host, 60000); if (w == null) return null;
        try { return lgRegister(w, key); } finally { w.close(); }
    }

    private static boolean lgPress(String host, String key, String what) throws Exception {
        Ws w = lgOpen(host, 8000); if (w == null) return false;
        try {
            if (lgRegister(w, key) == null) return false;
            w.send(new JSONObject().put("type", "request").put("id", "k1").put("uri", "ssap://media.controls/" + what).toString());
            Thread.sleep(300);
            Log.i(TAG, "lg " + what);
            return true;
        } finally { w.close(); }
    }

    /* ---------------- a small WebSocket client (RFC 6455: text frames, ping, close) ---------------- */

    static final class Ws {
        private final Socket s; private final InputStream in; private final OutputStream out;

        private Ws(Socket s) throws IOException { this.s = s; in = s.getInputStream(); out = s.getOutputStream(); }

        /** null when the port doesn't answer or refuses the upgrade */
        static Ws open(String host, int port, boolean tls, String path, int readMs) {
            Socket s = null;
            try {
                if (tls) {
                    TrustManager[] any = { new X509TrustManager() {   /* the TV's own self-made certificate */
                        public void checkClientTrusted(X509Certificate[] c, String a) { }
                        public void checkServerTrusted(X509Certificate[] c, String a) { }
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; } } };
                    SSLContext sc = SSLContext.getInstance("TLS"); sc.init(null, any, null);
                    s = sc.getSocketFactory().createSocket();
                } else s = new Socket();
                s.connect(new InetSocketAddress(host, port), 3000);
                s.setSoTimeout(readMs);
                if (s instanceof SSLSocket) ((SSLSocket) s).startHandshake();
                byte[] k = new byte[16]; new SecureRandom().nextBytes(k);
                String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: "
                        + Base64.encodeToString(k, Base64.NO_WRAP) + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
                OutputStream o = s.getOutputStream(); o.write(req.getBytes(StandardCharsets.US_ASCII)); o.flush();
                InputStream i = s.getInputStream(); StringBuilder h = new StringBuilder(); int c;
                while ((c = i.read()) >= 0) { h.append((char) c); if (h.length() > 4 && h.substring(h.length() - 4).equals("\r\n\r\n")) break; if (h.length() > 8192) break; }
                if (!h.toString().startsWith("HTTP/1.1 101")) { s.close(); return null; }
                return new Ws(s);
            } catch (Exception e) {
                try { if (s != null) s.close(); } catch (Exception ignored) { }
                return null;
            }
        }

        synchronized void send(String text) throws IOException {
            byte[] p = text.getBytes(StandardCharsets.UTF_8); ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(0x81);
            if (p.length < 126) f.write(0x80 | p.length);
            else if (p.length < 65536) { f.write(0x80 | 126); f.write(p.length >> 8); f.write(p.length & 0xFF); }
            else { f.write(0x80 | 127); for (int i = 7; i >= 0; i--) f.write((int) ((long) p.length >> (8 * i)) & 0xFF); }
            byte[] m = new byte[4]; new SecureRandom().nextBytes(m); f.write(m, 0, 4);
            for (int i = 0; i < p.length; i++) f.write(p[i] ^ m[i & 3]);
            out.write(f.toByteArray()); out.flush();
        }

        private void frame(int op, byte[] p) throws IOException {
            ByteArrayOutputStream f = new ByteArrayOutputStream(); f.write(0x80 | op); f.write(0x80 | p.length);
            byte[] m = new byte[4]; new SecureRandom().nextBytes(m); f.write(m, 0, 4);
            for (int i = 0; i < p.length; i++) f.write(p[i] ^ m[i & 3]);
            synchronized (this) { out.write(f.toByteArray()); out.flush(); }
        }

        private int rd() throws IOException { int b = in.read(); if (b < 0) throw new IOException("closed"); return b; }

        /** the next text message; null when the link closes or the wait runs out */
        String read() {
            try {
                ByteArrayOutputStream msg = new ByteArrayOutputStream();
                while (true) {
                    int b0 = rd(), b1 = rd(), op = b0 & 0x0F; long n = b1 & 0x7F;
                    if (n == 126) n = (rd() << 8) | rd(); else if (n == 127) { n = 0; for (int i = 0; i < 8; i++) n = (n << 8) | rd(); }
                    byte[] mk = null; if ((b1 & 0x80) != 0) { mk = new byte[4]; for (int i = 0; i < 4; i++) mk[i] = (byte) rd(); }
                    if (n > 1 << 20) throw new IOException("frame size");
                    byte[] p = new byte[(int) n]; int r = 0; while (r < n) { int k = in.read(p, r, (int) n - r); if (k < 0) throw new IOException("closed"); r += k; }
                    if (mk != null) for (int i = 0; i < p.length; i++) p[i] ^= mk[i & 3];
                    if (op == 8) return null;
                    if (op == 9) { frame(10, p); continue; }
                    if (op == 10) continue;
                    msg.write(p, 0, p.length);
                    if ((b0 & 0x80) != 0) return msg.toString("UTF-8");
                }
            } catch (Exception e) { return null; }
        }

        void close() { try { frame(8, new byte[0]); } catch (Exception ignored) { } try { s.close(); } catch (Exception ignored) { } }
    }
}
