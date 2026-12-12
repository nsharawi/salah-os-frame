package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Play on a Google Home / Nest speaker (Settings, Adhan & adhkar, Play on). The frames have no Google Play services,
 * so this speaks the Cast protocol itself: speakers are found over mDNS (_googlecast._tcp, NsdManager), and a sound is
 * played by opening a TLS connection to the speaker (port 8009), launching Google's Default Media Receiver (CC1AD845)
 * and asking it to LOAD the public https file (media.salahos.app or app.salahos.com). Messages are CastMessage
 * protobufs (encoded here by hand: six fields), each with a 4-byte length in front.
 *
 * One sound plays at a time. The page (js/cast.js) asks with play(), then reads state() about twice a second and
 * falls back to the frame's own speaker when it says "error". The speaker's own volume is set for the sound and put
 * back afterwards, so the owner's music volume is left as it was.
 */
class CastOut {
    private static final String TAG = "SalahCast";
    private static final String TYPE = "_googlecast._tcp";
    private static final String APP = "CC1AD845";   /* Default Media Receiver */
    private static final String NS_CONN = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_BEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECV = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    static final class Dev { String id, name, model, host; int port; boolean group; long seen; }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Map<String, Dev> devs = new ConcurrentHashMap<>();
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;
    private WifiManager.MulticastLock mlock;
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;

    /* the sound playing now */
    private volatile Session cur;
    private volatile int tok;

    CastOut(Context c, SharedPreferences p) { ctx = c.getApplicationContext(); prefs = p; }

    /* ---------------- Finding speakers ---------------- */

    synchronized void scan() {
        try {
            if (nsd == null) nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (disc != null) return;   /* already looking: discovery keeps running while the app runs */
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null && mlock == null) { mlock = wm.createMulticastLock("salahos-cast"); mlock.setReferenceCounted(false); mlock.acquire(); }
            disc = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); synchronized (CastOut.this) { disc = null; } }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onServiceFound(NsdServiceInfo s) { queue(s); }
                @Override public void onServiceLost(NsdServiceInfo s) { }
            };
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) { Log.w(TAG, "scan", e); disc = null; }
    }

    private void queue(NsdServiceInfo s) {
        synchronized (toResolve) { toResolve.add(s); }
        next();
    }

    /* NsdManager resolves one service at a time on these Android versions */
    private void next() {
        NsdServiceInfo s;
        synchronized (toResolve) { if (resolving || toResolve.isEmpty()) return; s = toResolve.poll(); resolving = true; }
        try {
            nsd.resolveService(s, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int e) { done(); }
                @Override public void onServiceResolved(NsdServiceInfo i) { found(i); done(); }
            });
        } catch (Exception e) { done(); }
    }

    private void done() { synchronized (toResolve) { resolving = false; } next(); }

    private static String attr(NsdServiceInfo i, String k) {
        try { byte[] b = i.getAttributes().get(k); return b == null ? "" : new String(b, StandardCharsets.UTF_8); } catch (Exception e) { return ""; }
    }

    private void found(NsdServiceInfo i) {
        Dev d = new Dev();
        d.id = attr(i, "id"); if (d.id.isEmpty()) d.id = i.getServiceName();
        d.name = attr(i, "fn"); if (d.name.isEmpty()) d.name = i.getServiceName();
        d.model = attr(i, "md");
        d.group = "Google Cast Group".equalsIgnoreCase(d.model);
        d.host = i.getHost() == null ? null : i.getHost().getHostAddress();
        d.port = i.getPort();
        d.seen = System.currentTimeMillis();
        if (d.host == null) return;
        /* only speakers and displays that play sound: a TV or Chromecast plays too, so all are listed */
        devs.put(d.id, d);
        String picked = prefs.getString("castId", "");
        if (picked.equals(d.id)) prefs.edit().putString("castHost", d.host).putInt("castPort", d.port).putString("castName", d.name).apply();
    }

    String list() {
        JSONArray a = new JSONArray();
        try {
            for (Dev d : devs.values()) {
                JSONObject o = new JSONObject();
                o.put("id", d.id); o.put("name", d.name); o.put("model", d.group ? "" : d.model); o.put("group", d.group ? 1 : 0);
                a.put(o);
            }
        } catch (Exception ignored) { }
        return a.toString();
    }

    void pick(String id) {
        Dev d = id == null ? null : devs.get(id);
        SharedPreferences.Editor e = prefs.edit().putString("castId", id == null ? "" : id);
        if (d != null) e.putString("castHost", d.host).putInt("castPort", d.port).putString("castName", d.name);
        e.apply();
        if (id != null && !id.isEmpty()) scan();
    }

    /** where the speaker is: as found now, else where it was last found */
    private Dev where(String id) {
        Dev d = devs.get(id);
        if (d != null) return d;
        if (!id.equals(prefs.getString("castId", ""))) return null;
        String h = prefs.getString("castHost", "");
        if (h.isEmpty()) return null;
        d = new Dev(); d.id = id; d.host = h; d.port = prefs.getInt("castPort", 8009); d.name = prefs.getString("castName", "");
        return d;
    }

    /* ---------------- Playing ---------------- */

    /** Starts url on the speaker; returns a number that state() carries for this sound. vol 0-100, or -1 to leave it. */
    int play(String id, String url, String title, int vol) {
        stop();
        scan();
        final Session s = new Session(++tok, id, url, title, vol);
        cur = s;
        new Thread(s, "cast-play").start();
        return s.tok;
    }

    void stop() { Session s = cur; cur = null; if (s != null) s.end(true); }

    /** {"tok":n,"st":"connecting|playing|paused|buffering|ended|error|idle","pos":s,"dur":s} */
    String state() {
        Session s = cur;
        if (s == null) return "{\"tok\":" + tok + ",\"st\":\"idle\"}";
        return "{\"tok\":" + s.tok + ",\"st\":\"" + s.st + "\",\"pos\":" + s.pos + ",\"dur\":" + s.dur + "}";
    }

    /** Sets the speaker's volume now (Settings slider): on the session playing, or by a short connection. */
    void volume(final String id, final int vol) {
        Session s = cur;
        if (s != null && id.equals(s.id) && s.live) { s.setVol(vol / 100.0); return; }
        new Thread(new Runnable() { @Override public void run() {
            Dev d = where(id); if (d == null) return;
            try (Link l = new Link(d)) { l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", 1).put("volume", new JSONObject().put("level", vol / 100.0))); }
            catch (Exception e) { Log.w(TAG, "volume", e); }
        } }, "cast-vol").start();
    }

    /** One connection to a speaker: TLS, then CastMessage frames. */
    private static final class Link implements AutoCloseable {
        final SSLSocket sock; final DataInputStream in; final OutputStream out;
        static final String SRC = "sender-salahos";

        Link(Dev d) throws Exception {
            SSLContext sc = SSLContext.getInstance("TLS");
            /* Cast devices use their own certificates, not a public authority's: the link is still encrypted */
            sc.init(null, new TrustManager[]{ new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] c, String a) { }
                public void checkServerTrusted(X509Certificate[] c, String a) { }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            } }, null);
            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(d.host, d.port), 4000);
            sock = (SSLSocket) sc.getSocketFactory().createSocket(raw, d.host, d.port, true);
            sock.setSoTimeout(1000);
            sock.startHandshake();
            in = new DataInputStream(sock.getInputStream());
            out = sock.getOutputStream();
            send("receiver-0", NS_CONN, new JSONObject().put("type", "CONNECT"));
        }

        synchronized void send(String dest, String ns, JSONObject j) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            varField(b, 1, 0);                   /* protocol_version CASTV2_1_0 */
            strField(b, 2, SRC);
            strField(b, 3, dest);
            strField(b, 4, ns);
            varField(b, 5, 0);                   /* payload_type STRING */
            strField(b, 6, j.toString());
            byte[] m = b.toByteArray();
            out.write(new byte[]{ (byte) (m.length >>> 24), (byte) (m.length >>> 16), (byte) (m.length >>> 8), (byte) m.length });
            out.write(m); out.flush();
        }

        /** the next message as {ns, src, json}, or null when none came within the socket timeout */
        String[] read() throws IOException {
            int n;
            try { n = in.readInt(); } catch (java.net.SocketTimeoutException e) { return null; }
            if (n < 0 || n > 1 << 20) throw new IOException("bad length");
            byte[] m = new byte[n]; in.readFully(m);
            String src = "", ns = "", pl = "";
            int i = 0;
            while (i < n) {
                long[] key = varint(m, i); i = (int) key[1];
                int f = (int) (key[0] >>> 3), w = (int) (key[0] & 7);
                if (w == 0) { i = (int) varint(m, i)[1]; }
                else if (w == 2) {
                    long[] len = varint(m, i); i = (int) len[1];
                    String s = new String(m, i, (int) len[0], StandardCharsets.UTF_8); i += (int) len[0];
                    if (f == 2) src = s; else if (f == 4) ns = s; else if (f == 6) pl = s;
                } else throw new IOException("wire " + w);
            }
            return new String[]{ ns, src, pl };
        }

        @Override public void close() { try { sock.close(); } catch (Exception ignored) { } }

        private static void varint(ByteArrayOutputStream b, long v) { while ((v & ~0x7FL) != 0) { b.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; } b.write((int) v); }
        private static void varField(ByteArrayOutputStream b, int f, long v) { varint(b, (f << 3)); varint(b, v); }
        private static void strField(ByteArrayOutputStream b, int f, String s) { byte[] x = s.getBytes(StandardCharsets.UTF_8); varint(b, (f << 3) | 2); varint(b, x.length); b.write(x, 0, x.length); }
        private static long[] varint(byte[] m, int i) { long v = 0; int sh = 0; while (true) { int c = m[i++] & 0xFF; v |= (long) (c & 0x7F) << sh; if ((c & 0x80) == 0) break; sh += 7; } return new long[]{ v, i }; }
    }

    private final class Session implements Runnable {
        final int tok; final String id, url, title; final int vol;
        volatile String st = "connecting";
        volatile double pos, dur;
        volatile boolean live, over;
        Link link; String transport, sessionId; long mediaSession = -1;
        double before = -1;   /* the speaker's volume before this sound */
        int req = 10;

        Session(int t, String i, String u, String ti, int v) { tok = t; id = i; url = u; title = ti; vol = v; }

        void setVol(double lv) {
            try { if (link != null) link.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", new JSONObject().put("level", Math.max(0, Math.min(1, lv))))); } catch (Exception ignored) { }
        }

        void end(boolean cut) {
            if (over) return; over = true;
            final Link l = link;
            if (l == null) return;
            new Thread(new Runnable() { @Override public void run() {
                try {
                    if (sessionId != null) l.send("receiver-0", NS_RECV, new JSONObject().put("type", "STOP").put("requestId", ++req).put("sessionId", sessionId));
                    if (before >= 0) l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", new JSONObject().put("level", before)));
                } catch (Exception ignored) { }
                l.close();
            } }, "cast-end").start();
        }

        @Override public void run() {
            Dev d = where(id);
            /* not found yet: give discovery a few seconds */
            for (int i = 0; d == null && i < 16 && !over; i++) { try { Thread.sleep(250); } catch (InterruptedException ignored) { } d = where(id); }
            if (d == null) { st = "error"; return; }
            long beat = 0, started = System.currentTimeMillis();
            boolean loaded = false;
            try {
                link = new Link(d);
                link.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req));
                link.send("receiver-0", NS_RECV, new JSONObject().put("type", "LAUNCH").put("requestId", ++req).put("appId", APP));
                live = true;
                while (!over) {
                    long now = System.currentTimeMillis();
                    if (now - beat > 5000) { beat = now; link.send("receiver-0", NS_BEAT, new JSONObject().put("type", "PING")); }
                    if (!loaded && now - started > 15000) throw new IOException("no answer");
                    String[] m = link.read();
                    if (m == null) {
                        if (loaded && mediaSession >= 0 && transport != null) link.send(transport, NS_MEDIA, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req).put("mediaSessionId", mediaSession));
                        continue;
                    }
                    JSONObject j; try { j = new JSONObject(m[2]); } catch (Exception e) { continue; }
                    String type = j.optString("type");
                    if (NS_BEAT.equals(m[0]) && "PING".equals(type)) { link.send(m[1], NS_BEAT, new JSONObject().put("type", "PONG")); continue; }
                    if ("CLOSE".equals(type) && m[1].equals(transport)) { st = loaded ? "ended" : "error"; break; }
                    if ("RECEIVER_STATUS".equals(type)) {
                        JSONObject status = j.optJSONObject("status");
                        if (status == null) continue;
                        JSONObject v = status.optJSONObject("volume");
                        if (v != null && before < 0 && v.has("level")) {
                            before = v.optDouble("level", -1);
                            if (vol >= 0) setVol(vol / 100.0);
                        }
                        JSONArray apps = status.optJSONArray("applications");
                        if (apps != null && transport == null) for (int k = 0; k < apps.length(); k++) {
                            JSONObject a = apps.getJSONObject(k);
                            if (!APP.equals(a.optString("appId"))) continue;
                            transport = a.optString("transportId"); sessionId = a.optString("sessionId");
                            link.send(transport, NS_CONN, new JSONObject().put("type", "CONNECT"));
                            JSONObject media = new JSONObject().put("contentId", url).put("contentType", "audio/mpeg").put("streamType", "BUFFERED")
                                .put("metadata", new JSONObject().put("metadataType", 3).put("title", title == null || title.isEmpty() ? "Salah OS" : title).put("artist", "Salah OS"));
                            link.send(transport, NS_MEDIA, new JSONObject().put("type", "LOAD").put("requestId", ++req).put("sessionId", sessionId).put("media", media).put("autoplay", true).put("currentTime", 0));
                            loaded = true;
                        }
                    } else if ("MEDIA_STATUS".equals(type)) {
                        JSONArray a = j.optJSONArray("status");
                        if (a == null || a.length() == 0) continue;
                        JSONObject s = a.getJSONObject(0);
                        mediaSession = s.optLong("mediaSessionId", mediaSession);
                        pos = s.optDouble("currentTime", pos);
                        JSONObject md = s.optJSONObject("media"); if (md != null && md.has("duration")) dur = md.optDouble("duration", dur);
                        String ps = s.optString("playerState");
                        if ("PLAYING".equals(ps)) st = "playing";
                        else if ("BUFFERING".equals(ps)) { if (!"playing".equals(st)) st = "buffering"; }
                        else if ("PAUSED".equals(ps)) st = "paused";
                        else if ("IDLE".equals(ps)) {
                            String why = s.optString("idleReason");
                            if ("FINISHED".equals(why)) { st = "ended"; break; }
                            if ("ERROR".equals(why)) { st = "error"; break; }
                            if ("CANCELLED".equals(why) || "INTERRUPTED".equals(why)) { st = "ended"; break; }   /* someone else took the speaker */
                        }
                    } else if ("LOAD_FAILED".equals(type) || "LAUNCH_ERROR".equals(type) || "INVALID_REQUEST".equals(type)) { st = "error"; break; }
                }
            } catch (Exception e) {
                Log.w(TAG, "play", e);
                if (!"ended".equals(st)) st = "error";
            }
            live = false;
            end(false);
        }
    }
}
