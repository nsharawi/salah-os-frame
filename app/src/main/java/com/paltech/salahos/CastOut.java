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
class CastOut implements SpeakerOut {
    private static final String TAG = "SalahCast";
    private static final String TYPE = "_googlecast._tcp";
    private static final String APP = "CC1AD845";   /* Default Media Receiver */
    /* Our own player (salah-os cast.html), which shows the words of the sound on a Nest Hub (Dean, Dec 2026). The page
       names it, with the words, before each sound (look). A speaker that refuses to launch it (not published yet and
       not one of our test devices) gets Google's player for the rest of the run. */
    private volatile JSONObject look;
    private final java.util.Set<String> noOwn = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    /** {app, ar, en, dark, adhan} for the next play(); null or bad JSON = Google's player */
    void look(String json) { try { look = json == null ? null : new JSONObject(json); } catch (Exception e) { look = null; } }

    private String appFor(String id, JSONObject k) {
        String a = k == null ? "" : k.optString("app");
        return a.matches("[0-9A-F]{8}") && !noOwn.contains(id) ? a : APP;
    }
    private static volatile long lastMid;   /* when a sound last carried on over a new link (resumeMid) */
    private static final long SCREEN_GRACE = 6000;   /* ms after a sound ends before a display is let go */
    private static final long WORDS_GRACE = 10000;   /* the same on our own player: a dhikr lasts a second or two, its words stay to be read (Dean, 21 Dec 2026) */
    private static final String NS_CONN = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_BEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECV = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";
    private static final String NS_PF = "urn:x-cast:app.salahos.asked";   /* our own player tells what a person asked at the speaker (cast.html) */
    private static final long HOLD_MS = 10 * 60000;   /* paused by a person: how long the speaker stays ours, so "play" there carries on */
    private static final long MOVE_MS = 6000;   /* our player closed mid-sound: how long to look for it on another speaker before starting it again */
    private static final String NS_MZ = "urn:x-cast:com.google.cast.multizone";
    private static final long CHIME_MS = 1800;   /* the speaker's launch chime is over by then */

    static final class Dev { String id, name, model, host; int port; boolean group, screen, tv; long seen; }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Map<String, Dev> devs = new ConcurrentHashMap<>();
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;
    private WifiManager.MulticastLock mlock;
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;


    CastOut(Context c, SharedPreferences p) { ctx = c.getApplicationContext(); prefs = p; }

    /* ---------------- Finding speakers ---------------- */

    /* Looking for speakers runs for 20 s at a time (from the picker, or a sound about to play), then stops and lets go of
       the multicast lock: left on, every mDNS packet on a busy home network woke the frame and touch felt slow (Onn,
       12 Dec). A picked speaker's address is kept (where), so playing never waits for a scan. */
    private final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable stopScan = new Runnable() { @Override public void run() { stopScan(); } };

    synchronized void stopScan() {
        try { if (disc != null && nsd != null) nsd.stopServiceDiscovery(disc); } catch (Exception ignored) { }
        disc = null;
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Exception ignored) { }
        mlock = null;
    }

    public synchronized void scan() {
        h.removeCallbacks(stopScan); h.postDelayed(stopScan, 20000);
        try {
            if (nsd == null) nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (disc != null) return;   /* already looking: the 20 s start again */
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

    /** A Nest Hub, other smart display, TV or Chromecast: the "ca" capability bits say video out (bit 0); the model
        name is the fallback when a speaker doesn't send them. */
    static boolean hasScreen(String ca, String md) {
        try { if (!ca.isEmpty()) return (Long.parseLong(ca.trim()) & 1) != 0; } catch (Exception ignored) { }
        String m = md == null ? "" : md.toLowerCase(java.util.Locale.ROOT);
        return m.contains("hub") || m.contains("display") || m.contains("chromecast") || m.contains("tv");
    }

    private void found(NsdServiceInfo i) {
        Dev d = new Dev();
        d.id = attr(i, "id"); if (d.id.isEmpty()) d.id = i.getServiceName();
        d.name = attr(i, "fn"); if (d.name.isEmpty()) d.name = i.getServiceName();
        d.model = attr(i, "md");
        d.group = "Google Cast Group".equalsIgnoreCase(d.model);
        d.screen = !d.group && hasScreen(attr(i, "ca"), d.model);
        String m = d.model.toLowerCase(java.util.Locale.ROOT);
        d.tv = d.screen && !m.contains("hub") && !m.contains("display");   /* a TV, Chromecast or streamer: a sound there takes over what is being watched */
        d.host = i.getHost() == null ? null : i.getHost().getHostAddress();
        d.port = i.getPort();
        d.seen = System.currentTimeMillis();
        if (d.host == null) return;
        /* only speakers and displays that play sound: a TV or Chromecast plays too, so all are listed */
        devs.put(d.id, d);
        String picked = prefs.getString("castId", "");
        if (picked.equals(d.id)) prefs.edit().putString("castHost", d.host).putInt("castPort", d.port).putString("castName", d.name).putBoolean("castGroup", d.group).putBoolean("castScreen", d.screen).apply();
    }

    /** every id that isn't another kind's (Sonos / DLNA "upnp:", AirPlay "ap:") is a Cast speaker's */
    public boolean owns(String id) { return id != null && !id.startsWith(UpnpOut.P) && !id.startsWith(RaopOut.P); }

    public void collect(JSONArray a) {
        try {
            for (Dev d : devs.values()) {
                JSONObject o = new JSONObject();
                o.put("id", d.id); o.put("name", d.name); o.put("model", d.group ? "" : d.model); o.put("group", d.group ? 1 : 0); o.put("kind", "cast"); if (d.tv) o.put("tv", 1);
                a.put(o);
            }
        } catch (Exception ignored) { }
    }

    /** the address of the speaker or TV our sound is on now, else null (Pause the TV leaves that one alone) */
    String liveHost() { Conn c = conn; return c != null && c.usable() ? c.dev.host : null; }

    public void pick(String id) {
        Dev d = id == null ? null : devs.get(id);
        SharedPreferences.Editor e = prefs.edit().putString("castId", id == null ? "" : id);
        if (d != null) e.putString("castHost", d.host).putInt("castPort", d.port).putString("castName", d.name).putBoolean("castGroup", d.group).putBoolean("castScreen", d.screen);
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
        d = new Dev(); d.id = id; d.host = h; d.port = prefs.getInt("castPort", 8009); d.name = prefs.getString("castName", ""); d.group = prefs.getBoolean("castGroup", false); d.screen = prefs.getBoolean("castScreen", false);
        return d;
    }

    /* ---------------- Playing ----------------
       One connection per speaker stays open while sounds follow one another (the adhan then its dua, one ayah after
       another), so the receiver app is launched once. Each sound is a queue: the sound itself and, when the page names
       it, the next one, which the speaker loads ahead so it starts with no gap. When the speaker moves on to that next
       item by itself, the page's play() of the same address just takes it over. Nothing playing for 30 s (ended,
       paused or stopped): the receiver app is closed and the speaker's volume put back. */

    private final java.util.concurrent.ExecutorService work = java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile Conn conn;
    private volatile int tok;
    private volatile Conn leaving;   /* the speaker handing over: closed once the new one plays, or after leaveBy */
    private volatile long leaveBy;

    private void letGo(Conn c) {
        Conn l = leaving;
        if (l == null) return;
        if (c == null || "playing".equals(c.st) || "error".equals(c.st) || System.currentTimeMillis() > leaveBy) { leaving = null; l.close(true); }
    }

    /** Starts url on the speaker from start (s); next = the sound that follows (or ""); vol 0-100, -1 leaves it. */
    public int play(final String id, final String url, final String title, final int vol, final double start, final String next) {
        scan();
        final int t = ++tok;
        final JSONObject k = look; look = null;
        Conn c0 = conn;
        if (c0 != null && c0.usable() && c0.id.equals(id) && c0.app.equals(appFor(id, k)) && (!c0.moved || (k != null && k.optBoolean("media")))) c0.expect(t, url, start);   /* moved: only the Quran and the Library stay where they were moved to; the adhan and the reminders go to the chosen speaker */
        else {
            Conn l0 = leaving; leaving = null; if (l0 != null && l0 != c0) l0.close(true);
            /* another speaker: the one playing now carries on until the new one plays (Play on changed mid-sound) */
            if (c0 != null && !c0.closed && "playing".equals(c0.st)) { leaving = c0; leaveBy = System.currentTimeMillis() + 15000; }
            else if (c0 != null) c0.close(true);
            Conn n = new Conn(id, k); n.expect(t, url, start); conn = n;
        }
        work.execute(new Runnable() { @Override public void run() { Conn c = conn; if (c != null) c.look = k; if (c != null) c.load(t, url, title, vol, start, next); } });
        return t;
    }

    /** Pauses the sound playing (the session stays open for a while). */
    public void pause() { final Conn c = conn; if (c != null) work.execute(new Runnable() { @Override public void run() { c.media("PAUSE", null); } }); }

    /** Carries on after pause(). */
    public void resume() { final Conn c = conn; if (c != null) work.execute(new Runnable() { @Override public void run() { c.media("PLAY", null); } }); }

    public void seek(final double sec) { final Conn c = conn; if (c != null) work.execute(new Runnable() { @Override public void run() {
        try { c.media("SEEK", new JSONObject().put("currentTime", Math.max(0, sec))); } catch (Exception ignored) { } } }); }

    public void rate(final double r) { final Conn c = conn; if (c != null) work.execute(new Runnable() { @Override public void run() {
        try { c.media("SET_PLAYBACK_RATE", new JSONObject().put("playbackRate", Math.max(.5, Math.min(2, r)))); } catch (Exception ignored) { } } }); }

    /** Ends whatever plays and closes the receiver app now. */
    public void stop() { ++tok; Conn c = conn; conn = null; if (c != null) c.close(true); Conn l = leaving; leaving = null; if (l != null) l.close(true); }   /* the page gave up on it (it plays on the frame now): nothing queued or retried may start it on the speaker after this */

    /** {"tok":n,"st":"connecting|buffering|playing|paused|ended|error|idle","pos":s,"at":ms,"rate":r,"dur":s} */
    public String state() {
        Conn c = conn;
        letGo(c);
        if (c == null) return "{\"tok\":" + tok + ",\"st\":\"idle\"}";
        return "{\"tok\":" + c.tok + ",\"st\":\"" + c.st + "\",\"pos\":" + c.pos + ",\"at\":" + c.posAt + ",\"rate\":" + c.rate + ",\"dur\":" + c.dur + ",\"vol\":" + (c.nowVol < 0 ? -1 : Math.round(c.nowVol * 100)) + ",\"volAt\":" + c.lastSet + "}";
    }

    /** Sets the speaker's volume now (Settings slider): on the open connection, or by a short one. */
    public void volume(final String id, final int vol) {
        Conn c = conn;
        if (c != null && c.alive && c.id.equals(id)) { c.setVol(vol / 100.0); c.volChanged = true; return; }   /* live, for this sound only: the speaker's own level comes back when our sound is over */
        work.execute(new Runnable() { @Override public void run() {
            Dev d = where(id); if (d == null) return;
            try (Link l = new Link(d)) { l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", 1).put("volume", new JSONObject().put("level", vol / 100.0))); }
            catch (Exception e) { Log.w(TAG, "volume", e); }
        } });
    }

    /* Speakers of a group that we muted and that haven't yet said they are unmuted, as host:port. Kept in the prefs, so
       one that was out of reach, or muted when the app stopped, gets its sound back later. Never the owner's own mute. */
    private void owe(String hp, boolean on) {
        synchronized (oweLock) {
            java.util.Set<String> left = owed();
            if (on ? left.add(hp) : left.remove(hp)) prefs.edit().putString("castMutedMembers", android.text.TextUtils.join(",", left)).apply();
        }
    }

    private java.util.Set<String> owed() {
        java.util.Set<String> left = new java.util.LinkedHashSet<>();
        synchronized (oweLock) { for (String hp : prefs.getString("castMutedMembers", "").split(",")) if (!hp.isEmpty()) left.add(hp); }
        return left;
    }
    private final Object oweLock = new Object();
    /* counts the launches that mute a group, so a late check never undoes the next sound's mute */
    private final java.util.concurrent.atomic.AtomicInteger muteRound = new java.util.concurrent.atomic.AtomicInteger();

    /** a member still muted by us (the app was stopped mid-launch, or it was out of reach): give it its sound back */
    private void unmuteLeftovers() {
        for (String hp : owed()) { int c = hp.lastIndexOf(':'); if (c > 0) try { unmuteAt(hp.substring(0, c), Integer.parseInt(hp.substring(c + 1))); } catch (Exception ignored) { } }
    }

    /** unmutes a speaker over a link of its own, trying for up to a minute; if that fails, the next sound tries again */
    private void unmuteAt(final String host, final int port) {
        new Thread(new Runnable() { @Override public void run() {
            Dev d = new Dev(); d.host = host; d.port = port;
            for (int wait : new int[]{ 500, 500, 5000, 15000, 30000, 0 }) {
                try (Link l = new Link(d)) { if (unmuteNow(l)) { owe(host + ":" + port, false); Log.i(TAG, "sound back, own link: " + host); return; } }
                catch (Exception e) { Log.w(TAG, "unmute " + host + ": " + e); }
                try { Thread.sleep(wait); } catch (InterruptedException ignored) { }
            }
            Log.w(TAG, "still muted: " + host);
        } }, "cast-unmute").start();
    }

    /** One connection to a speaker: TLS, then CastMessage frames. */
    private static final class Link implements AutoCloseable {
        final SSLSocket sock; final DataInputStream in; final OutputStream out;
        final String host; final int port;
        static final String SRC = "sender-salahos";

        Link(Dev d) throws Exception {
            host = d.host; port = d.port;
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

    /** The open connection to one speaker, with its receiver app and the sound it plays now. */
    /** sets a speaker's level without its volume tone: as is when it is muted already, else muted, level, unmuted */
    static void quietLevel(Link l, double lv, boolean muted, int rq) throws Exception {
        JSONObject level = new JSONObject().put("type", "SET_VOLUME").put("requestId", rq).put("volume", new JSONObject().put("level", lv));
        if (muted) { l.send("receiver-0", NS_RECV, level); return; }
        l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", rq + 50000).put("volume", new JSONObject().put("muted", true)));
        l.send("receiver-0", NS_RECV, level);
        try { Thread.sleep(250); } catch (InterruptedException ignored) { }   /* the level is taken before the sound comes back */
        l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", rq + 50001).put("volume", new JSONObject().put("muted", false)));
    }

    /** Gives a speaker its sound back and waits for its answer. Closing a link with answers still unread resets it, and
        the speaker then drops the order: on a group both Minis stayed muted after a dhikr (bench, 21 Dec 2026). */
    static boolean unmuteNow(Link l) throws Exception {
        final int rq = 7001;
        l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", rq).put("volume", new JSONObject().put("muted", false)));
        for (long end = System.currentTimeMillis() + 2000; System.currentTimeMillis() < end; ) {
            String[] r = l.read(); if (r == null) continue;
            JSONObject j = new JSONObject(r[2]);
            if (j.optInt("requestId") != rq || !"RECEIVER_STATUS".equals(j.optString("type"))) continue;
            JSONObject st = j.optJSONObject("status"), v = st == null ? null : st.optJSONObject("volume");
            return v != null && !v.optBoolean("muted", false);
        }
        return false;
    }

    private static final java.util.concurrent.atomic.AtomicInteger VOL_ASK = new java.util.concurrent.atomic.AtomicInteger();

    /** the speaker's own volume {level, muted}, or null when it doesn't say */
    static JSONObject volOf(Link l) throws Exception {
        final int rq = 7100 + VOL_ASK.incrementAndGet() % 1000;
        l.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", rq));
        for (long end = System.currentTimeMillis() + 2000; System.currentTimeMillis() < end; ) {
            String[] r = l.read(); if (r == null) continue;
            JSONObject j = new JSONObject(r[2]);
            if (j.optInt("requestId") != rq || !"RECEIVER_STATUS".equals(j.optString("type"))) continue;   /* not an older answer still waiting to be read */
            JSONObject st = j.optJSONObject("status");
            return st == null ? null : st.optJSONObject("volume");
        }
        return null;
    }

    /** How many apps a TV lists as open over Cast (an idle screen isn't one), or -1 when it doesn't say. Only asks. */
    static int appsAt(String host) {
        Dev d = new Dev(); d.host = host; d.port = 8009;
        try (Link l = new Link(d)) {
            final int rq = 7100 + VOL_ASK.incrementAndGet() % 1000;
            l.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", rq));
            for (long end = System.currentTimeMillis() + 2000; System.currentTimeMillis() < end; ) {
                String[] r = l.read(); if (r == null) continue;
                JSONObject j = new JSONObject(r[2]);
                if (j.optInt("requestId") != rq || !"RECEIVER_STATUS".equals(j.optString("type"))) continue;
                JSONObject st = j.optJSONObject("status"); if (st == null) return -1;
                org.json.JSONArray a = st.optJSONArray("applications");
                int n = 0;
                for (int i = 0; a != null && i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && !o.optBoolean("isIdleScreen", false)) n++; }
                return n;
            }
        } catch (Exception e) { Log.w(TAG, "apps at " + host + ": " + e); }
        return -1;
    }

    private final class Conn implements Runnable {
        final Dev dev; final String id; final boolean moved;   /* moved: the sound was moved here at the speaker (movedTo); id stays the chosen speaker's */ volatile String app; volatile JSONObject look;
        volatile boolean alive = true, closed;
        volatile int tok; volatile String url = "", st = "connecting";
        volatile double pos, dur, rate = 1; volatile long posAt;
        Link link; String transport, sessionId; long mediaSession = -1; int curItem = -1;
        /* what the speaker itself is doing with its current item (it may already be on the queued next one) */
        volatile String rs = ""; volatile double rpos, rdur; volatile long rposAt;
        final Map<Integer, String> itemUrl = new ConcurrentHashMap<>();
        double before = -1; boolean volDone; int wantVol = -1;
        /* Quiet volume (Dean, 21 Dec 2026: a Nest speaker played its volume sound with every tasbeeh, though it was already
           at the level asked for). A Google speaker sounds a short tone whenever its volume is set. So the level is only
           sent when it really differs (VOL_TOL: the speaker stores its own steps, so 0.40 can come back as 0.39), it is sent
           while the speaker is still muted for the launch, and otherwise inside a mute (muted, level, unmuted); the
           speaker's own level is put back the same way, and only when we changed it. */
        static final double VOL_TOL = 0.025;
        volatile boolean volChanged;
        /* the level the speaker reports now (0-1, -1 unknown), so the page can follow its own buttons; lastSet: when we last set it */
        volatile double nowVol = -1; volatile long lastSet;
        /* Quiet start: a Google speaker plays its "cast" chime when a receiver app launches on it (not when one that is
           already running takes a new sound). So when the app isn't running yet, the speaker is muted for the launch and
           unmuted just before the sound loads, once the chime is over. muteHeld: muted by us and not yet given back. */
        volatile boolean muteHeld; boolean wasMuted, launched; long launchAt, linkAt;
        /* A group launches the app on every speaker in it and each one chimes, so each member is muted too, over its
           own link (the group's mute doesn't reach the chime). Members come from the group's multizone status. */
        boolean mzAsked, mzDone, launchWait, gaveBack; final java.util.List<Dev> members = new java.util.ArrayList<>();
        final java.util.List<Link> mutedLinks = new java.util.ArrayList<>();
        /* each group member's own level before our sound (restoreMembers) */
        final Map<Dev, Double> ownLevel = new ConcurrentHashMap<>();
        int req = 10; long quietSince = 0;
        boolean screen() { if (dev.screen) return true; for (Dev m : members) if (m.screen) return true; return false; }
        final Object ready = new Object();

        Conn(String i, JSONObject k) { id = i; look = k; app = appFor(i, k); Dev d = where(i); dev = d != null ? d : new Dev(); if (d == null) dev.id = i; moved = false; new Thread(this, "cast-conn").start(); }

        /** follows a sound that was moved to another speaker: joins our player there, which already plays it */
        Conn(Conn from, Dev to) {
            id = from.id; look = from.look; app = from.app; dev = to; moved = true; launched = true;
            tok = from.tok; url = from.url; pos = from.pos; posAt = from.posAt; dur = from.dur; rate = from.rate; st = from.isOn() ? "buffering" : "paused";
            lt = from.lt; lu = from.lu; ltitle = from.ltitle; lnext = from.lnext; lvol = from.lvol; played = true; begun = 1; retried = true;
            wantPause = from.wantPause; held = from.held; talks = from.talks; pauseThere = from.wantPause && from.isOn();   /* paused on the frame while we looked for it */
            itemUrl.putAll(from.itemUrl);
            new Thread(this, "cast-conn").start();
        }

        /** the page's newest sound; until the speaker says otherwise it is connecting */
        void expect(int t, String u, double start) {
            tok = t; url = u;
            if (took(u)) { st = rs; pos = rpos; posAt = rposAt; dur = rdur; }   /* the speaker already moved on to it */
            else { st = "connecting"; pos = start; posAt = System.currentTimeMillis(); dur = 0; }
        }

        /* still worth reusing: connecting, or the speaker is on a sound (playing, buffering or paused). Once it has
           finished and gone quiet the receiver app may close itself at any moment, so a new sound opens a new link. */
        boolean usable() {
            if (!alive || closed || looking) return false;
            /* the app is still up on the speaker (it says so when it closes): the next sound reuses it. Opening a new
               link instead STOPs this one, which can close the app under the new link (a gap, or the sound falls back
               to the frame), and every relaunch costs a muted start. */
            if (transport != null) return true;
            String s0 = st, r0 = rs;
            return "connecting".equals(s0) || "playing".equals(s0) || "buffering".equals(s0) || "paused".equals(s0)
                || "playing".equals(r0) || "buffering".equals(r0) || "paused".equals(r0);
        }

        /* the last sound asked for, so a link that fails before it starts can be tried once more on a fresh one */
        String lu, ltitle, lnext; int lt = -1, lvol = -1; double lstart; boolean played, retried;

        /** the link failed: a sound that hadn't started yet gets one more try on a new link; true when one was made */
        synchronized boolean retry() {
            Conn cur = conn;
            if (retried || played || lt < 0 || lt != CastOut.this.tok || (cur != this && cur != null)) return false;
            retried = true;
            final Conn n = new Conn(id, look); n.retried = true; n.expect(lt, lu, lstart); conn = n;
            final int t = lt; final String u = lu, ti = ltitle, nx = lnext; final int v = lvol; final double s0 = lstart;
            work.execute(new Runnable() { @Override public void run() { n.load(t, u, ti, v, s0, nx); } });
            Log.i(TAG, "retry on a new link");
            close(true);   /* this one is done with: its muted speakers get their sound back */
            return true;
        }

        boolean midLost; volatile int loadReq = -1, launchReq = -1;
        volatile boolean wantPause; volatile JSONObject lastCmd, resend; volatile int lastCmdReq = -1; long lastKick; int kicks;
        /* A person paused, played on or stopped at the speaker (Dean, Dec 2026). Our own player says so (talks, NS_PF): then a
           pause it doesn't name is the speaker's own (a group stalling between loads) and plays on. Google's player can't
           say: there a pause in the middle of steady playing is a person's; on a group, which also pauses by itself, only
           when it comes again right after we played on. playingAt: since when it has played steadily (0 = not). */
        volatile boolean talks, held, gone, looking, pauseThere; volatile long playingAt, askedStop, begun;   /* begun: when this sound was first heard */

        /* "Hey Google, stop" on a speaker group just closes our player, with no word of who asked (bench, 25 Dec 2026: the
           Quran started again 6 s later). A dropped link looks different (it breaks, resumeMid), so a player closed on a
           sound that was well under way was stopped by a person; only one that closes as it starts is started again. */
        private boolean underWay() { return begun > 0 && System.currentTimeMillis() - begun > 3000; }

        private boolean byPerson(long now) {
            if (talks || playingAt == 0 || (rdur > 0 && rdur - rpos < 2)) return false;
            long on = now - playingAt;
            return dev.group ? lastKick > 0 && now - lastKick < 20000 && on > 1000 : on > 4000;
        }

        private void asked(String w) {
            boolean play = Asked.PLAY.equals(w);
            wantPause = !play; held = !play; playingAt = 0;
            if (play) quietSince = 0;
            Log.i(TAG, "asked at the speaker: " + w);
            Asked.did(w);
        }

        /** the sound was stopped at the speaker, or something else plays there now: ours waits at its place, and nothing starts it again */
        private void stoppedThere() { if (!gone) { gone = true; asked(Asked.STOP); st = "paused"; } }

        /** what our own player says a person asked for ("hi" as the link opens: it is one that tells) */
        private void told(String w) throws Exception {
            talks = true;
            if (Asked.PAUSE.equals(w)) {
                if (wantPause || !(isOn() || "paused".equals(st))) return;
                boolean kicked = "playing".equals(rs) || System.currentTimeMillis() - lastKick < 3000;
                asked(w);
                if (kicked && mediaSession >= 0 && lastKick > 0) link.send(transport, NS_MEDIA, new JSONObject().put("type", "PAUSE").put("requestId", ++req).put("mediaSessionId", mediaSession)
                    .put("customData", new JSONObject().put("pf", 1)));   /* we had just played on over it */
            } else if (Asked.PLAY.equals(w)) { if (wantPause) asked(w); }
            else if (Asked.STOP.equals(w) && (isOn() || "paused".equals(st))) askedStop = System.currentTimeMillis();   /* its media or app closes next */
        }

        /** Our app closed in the middle of a sound: was the sound moved to another speaker (the Google Home app, "Hey Google,
            move this to the kitchen"; Dean, 24 Dec 2026)? Google then runs our player there with the same sound and tells
            the frame nothing. Asks every speaker we know for up to ms; the one that has our sound, or null. Without this the
            frame started a second copy on the first speaker, and the moved one was out of its reach. */
        private Dev movedTo(long ms) {
            scan();   /* two speakers picked together there become a new group */
            final boolean on = isOn(); final long end = System.currentTimeMillis() + ms;
            final Dev[] hit = new Dev[1]; final java.util.Set<String> asked = new java.util.HashSet<>();
            while (System.currentTimeMillis() < end && hit[0] == null && !closed && conn == this) {
                java.util.List<Dev> all = new java.util.ArrayList<>(devs.values()); all.add(dev);
                for (final Dev d : all) if (d.host != null && asked.add(d.host + ":" + d.port)) new Thread(new Runnable() { @Override public void run() {
                    while (System.currentTimeMillis() < end && hit[0] == null && !closed) {
                        try { if (hasOurs(d, on)) { synchronized (hit) { if (hit[0] == null) hit[0] = d; } return; } } catch (Exception ignored) { }
                        try { Thread.sleep(700); } catch (InterruptedException ignored) { }
                    }
                } }, "cast-find").start();
                try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            }
            return closed || conn != this ? null : hit[0];
        }

        /** is our player on this speaker with the sound we lost (playing, or also paused when ours was)? */
        private boolean hasOurs(Dev d, boolean on) throws Exception {
            try (Link l = new Link(d)) {
                final int rq = 7100 + VOL_ASK.incrementAndGet() % 1000; String tr = null;
                l.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", rq));
                for (long end = System.currentTimeMillis() + 2000; System.currentTimeMillis() < end; ) {
                    String[] r = l.read(); if (r == null) continue;
                    JSONObject j = new JSONObject(r[2]);
                    if (tr == null) {
                        if (j.optInt("requestId") != rq || !"RECEIVER_STATUS".equals(j.optString("type"))) continue;
                        JSONObject s = j.optJSONObject("status"); JSONArray a = s == null ? null : s.optJSONArray("applications");
                        for (int i = 0; a != null && i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && app.equals(o.optString("appId")) && !o.optString("transportId").equals(transport)) tr = o.optString("transportId"); }
                        if (tr == null || tr.isEmpty()) return false;
                        l.send(tr, NS_CONN, new JSONObject().put("type", "CONNECT"));
                        l.send(tr, NS_MEDIA, new JSONObject().put("type", "GET_STATUS").put("requestId", rq + 1000));
                    } else if ("MEDIA_STATUS".equals(j.optString("type"))) {
                        JSONArray a = j.optJSONArray("status"); JSONObject s = a == null ? null : a.optJSONObject(0); if (s == null) return false;
                        String ps = s.optString("playerState"); JSONObject md = s.optJSONObject("media"); String u = md == null ? "" : md.optString("contentId");
                        return ("PLAYING".equals(ps) || "BUFFERING".equals(ps) || (!on && "PAUSED".equals(ps))) && !u.isEmpty() && (u.equals(url) || itemUrl.containsValue(u));
                    }
                }
            }
            return false;
        }

        /** carries on with the sound where it was moved to; true when it was */
        private boolean follow(long ms) {
            if (isOn()) { pos = Math.max(0, pos + ("playing".equals(st) ? (System.currentTimeMillis() - posAt) / 1000.0 * rate : 0)); posAt = System.currentTimeMillis(); st = "buffering"; }
            looking = true;   /* a new sound asked meanwhile opens its own link */
            Dev to = movedTo(ms);
            synchronized (CastOut.this) { if (closed || conn != this) return true; if (to == null) return false; conn = new Conn(this, to); }
            sessionId = null;   /* never stop it: a moved session can keep its id */
            Log.i(TAG, "moved to " + to.name + ": following");
            return true;
        }

        /** our app closed while it played: is another app on the speaker now (someone's music)? */
        private boolean taken() {
            try {
                final int rq = ++req;
                link.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", rq));
                for (long end = System.currentTimeMillis() + 1500; System.currentTimeMillis() < end; ) {
                    String[] r = link.read(); if (r == null || !NS_RECV.equals(r[0])) continue;
                    JSONObject j = new JSONObject(r[2]); if (!"RECEIVER_STATUS".equals(j.optString("type")) || j.optInt("requestId") != rq) continue;
                    JSONObject s = j.optJSONObject("status"); JSONArray a = s == null ? null : s.optJSONArray("applications");
                    for (int i = 0; a != null && i < a.length(); i++) { JSONObject o = a.optJSONObject(i); if (o != null && !o.optBoolean("isIdleScreen", false) && !app.equals(o.optString("appId"))) return true; }
                    return false;
                }
            } catch (Exception ignored) { }
            return false;
        }

        boolean isOn() { return "playing".equals(st) || "buffering".equals(st); }

        /** the link or the app went away in the middle of a sound (a speaker group regrouping, a Wi-Fi blip): carry on
            from the same point on a new link, so the sound stays on the speaker instead of falling back to the frame.
            At most once in 20 s, so a speaker that keeps refusing still falls back. */
        synchronized boolean resumeMid() {
            Conn cur = conn; long now = System.currentTimeMillis();
            if (!played || lt < 0 || lt != CastOut.this.tok || (cur != this && cur != null) || now - lastMid < 20000) return false;
            lastMid = now;
            final double at = Math.max(0, pos + ("playing".equals(st) ? (now - posAt) / 1000.0 * rate : 0));
            final Conn n = new Conn(id, look); n.played = true; n.expect(lt, lu, at); n.st = "buffering"; conn = n;
            final int t = lt; final String u = lu, ti = ltitle, nx = lnext; final int v = lvol;
            work.execute(new Runnable() { @Override public void run() { n.load(t, u, ti, v, at, nx); n.played = true; } });
            Log.i(TAG, "resumed on a new link at " + Math.round(at) + " s");
            return true;
        }

        boolean took(String u) { return curItem >= 0 && u.equals(itemUrl.get(curItem)) && ("playing".equals(rs) || "buffering".equals(rs));
        }

        private void launch(boolean mute) throws Exception {
            launched = true; launchWait = false;
            if (mute) muteMembers();
            /* A display draws its volume bar and "Media volume on" over the words at every mute and unmute, so it is never
               muted for the launch when it plays alone, where the words are ours. In a group it shows Google's own screen,
               so there it is muted like the speakers beside it and doesn't chime (muteMembers; Dean, 22 Dec 2026). */
            if (mute && !screen()) { muteHeld = true; prefs.edit().putString("castMutedBy", id).apply(); link.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", new JSONObject().put("muted", true))); }
            /* a display on its own takes the level now, so its volume bar is gone by the time the words show (Dean, 21 Dec 2026) */
            if (dev.screen && !dev.group && wantVol >= 0 && volDone) quietVol(wantVol / 100.0);
            launchAt = System.currentTimeMillis();
            link.send("receiver-0", NS_RECV, new JSONObject().put("type", "LAUNCH").put("requestId", launchReq = ++req).put("appId", app));
        }

        /** gives the speaker its sound back (the chime is over by now), at the wanted volume */
        private void unmute() {
            boolean held; synchronized (mutedLinks) { held = !mutedLinks.isEmpty(); }
            if (!muteHeld && !held && members.isEmpty()) return;   /* a member may still be on its way to being muted */
            long wait = launchAt + CHIME_MS - System.currentTimeMillis();
            if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException ignored) { }
            if (muteHeld) try {
                JSONObject v = new JSONObject().put("muted", false);
                link.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", v));
            } catch (Exception ignored) { }
            unmuteMembers();
            muteHeld = false; prefs.edit().remove("castMutedBy").apply();
        }

        /** notes every group member's own level, and mutes the ones that aren't muted already, displays included (the
            owner's own mute is left alone); up to ~1.5 s */
        private void muteMembers() {
            if (members.isEmpty() || closed) return;
            muteRound.incrementAndGet();
            final java.util.List<Thread> ts = new java.util.ArrayList<>();
            synchronized (mutedLinks) { gaveBack = false; }
            for (final Dev m : members) {
                final String hp = m.host + ":" + m.port;
                Thread t = new Thread(new Runnable() { @Override public void run() {
                    Link l = null; boolean ours = false;
                    try {
                        l = new Link(m);
                        JSONObject v = volOf(l);
                        if (v != null && v.has("level") && !volChanged) ownLevel.put(m, v.optDouble("level"));
                        boolean ownMute = v != null && v.optBoolean("muted", false);
                        if (ownMute && !owed().contains(hp)) { Log.i(TAG, "already muted by its owner: " + m.name); l.close(); return; }
                        ours = true; owe(hp, true);
                        if (!ownMute) l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", 2).put("volume", new JSONObject().put("muted", true)));
                        boolean late; synchronized (mutedLinks) { late = gaveBack || closed; if (!late) mutedLinks.add(l); }
                        Log.i(TAG, "muted for the launch: " + m.name + (late ? " (late)" : ""));
                        if (late) soundBack(l);   /* the sound has started already; on the same link, so the orders stay in turn */
                    } catch (Exception e) { Log.w(TAG, "member mute " + m.name, e); if (l != null) l.close(); if (ours) unmuteAt(m.host, m.port); }
                } }, "cast-mute");
                ts.add(t); t.start();
            }
            long end = System.currentTimeMillis() + 1500;
            for (Thread t : ts) try { t.join(Math.max(1, end - System.currentTimeMillis())); } catch (InterruptedException ignored) { }
        }

        /** puts each group member back at its own level. The group's level alone isn't enough: Google shares a change out
            between the speakers, so putting the group back left each one a little off (22% became 27%, 100% became 94%;
            bench, 21 Dec 2026). */
        private void restoreMembers() {
            final java.util.List<Thread> ts = new java.util.ArrayList<>();
            for (final Map.Entry<Dev, Double> e : ownLevel.entrySet()) {
                Thread t = new Thread(new Runnable() { @Override public void run() {
                    Dev m = e.getKey(); double lv = e.getValue(); boolean ours = false; final String hp = m.host + ":" + m.port;
                    try (Link l = new Link(m)) {
                        JSONObject v = volOf(l);
                        if (v != null && Math.abs(v.optDouble("level", -1) - lv) < 0.005) return;
                        boolean own = v != null && v.optBoolean("muted", false);
                        if (!own && !m.screen) { ours = true; owe(hp, true); }   /* muted for a moment, so the change makes no tone */
                        quietLevel(l, lv, m.screen || own, 5);
                        if (!ours) volOf(l); else if (unmuteNow(l)) owe(hp, false); else unmuteAt(m.host, m.port);   /* read its answer before the link closes */
                    } catch (Exception x) { Log.w(TAG, "member level " + m.name, x); if (ours) unmuteAt(m.host, m.port); }
                } }, "cast-level");
                ts.add(t); t.start();
            }
            long end = System.currentTimeMillis() + 3000;
            for (Thread t : ts) try { t.join(Math.max(1, end - System.currentTimeMillis())); } catch (InterruptedException ignored) { }
        }

        /** gives every muted member its sound back and lets their links go */
        private void unmuteMembers() {
            final java.util.List<Link> ls;
            synchronized (mutedLinks) { ls = new java.util.ArrayList<>(mutedLinks); mutedLinks.clear(); gaveBack = true; }
            if (ls.isEmpty() && members.isEmpty()) return;
            for (final Link l : ls) new Thread(new Runnable() { @Override public void run() { soundBack(l); } }, "cast-unmute").start();
        }

        /** unmutes a member, looks again a moment later in case it went back to muted, and closes its link */
        private void soundBack(Link l) {
            final int round = muteRound.get();
            boolean ok = false;
            try {
                ok = unmuteNow(l);
                if (ok) {
                    owe(l.host + ":" + l.port, false);
                    try { Thread.sleep(2500); } catch (InterruptedException ignored) { }
                    JSONObject v = round == muteRound.get() ? volOf(l) : null;
                    if (v != null && v.optBoolean("muted", false) && round == muteRound.get()) { Log.w(TAG, "muted again: " + l.host); owe(l.host + ":" + l.port, true); ok = false; }
                    else Log.i(TAG, "sound back: " + l.host + (v == null ? "" : " at " + Math.round(v.optDouble("level", -1) * 100) + "%"));
                }
            } catch (Exception e) { Log.w(TAG, "member unmute " + l.host, e); }
            l.close();
            if (!ok) unmuteAt(l.host, l.port);
        }

        /** sets our level for this sound without the speaker's volume tone (see VOL_TOL) */
        void quietVol(double lv) {
            lv = Math.max(0, Math.min(1, lv));
            if (nowVol >= 0 && Math.abs(lv - nowVol) < VOL_TOL) return;
            volChanged = true; lastSet = System.currentTimeMillis();
            try { if (link != null) quietLevel(link, lv, muteHeld || wasMuted || screen(), ++req); } catch (Exception ignored) { }
        }

        /** the speaker's live slider (Settings): sent as is */
        void setVol(double lv) {
            lastSet = System.currentTimeMillis();
            try { if (link != null) link.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", new JSONObject().put("level", Math.max(0, Math.min(1, lv))))); } catch (Exception ignored) { }
        }

        void media(String type, JSONObject extra) {
            try {
                if (link == null || transport == null || mediaSession < 0) return;
                if ("PAUSE".equals(type) && !"playing".equals(st) && !"buffering".equals(st)) return;
                JSONObject j = extra != null ? extra : new JSONObject();
                if ("PAUSE".equals(type)) wantPause = true; else if ("PLAY".equals(type)) { wantPause = false; held = false; }
                else if ("SEEK".equals(type) && !wantPause) j.put("resumeState", "PLAYBACK_START");   /* paused, it stays paused at the new place */
                if ("PAUSE".equals(type) || "PLAY".equals(type)) j.put("customData", new JSONObject().put("pf", 1));   /* ours, not a person's at the speaker */
                playingAt = 0;
                j.put("type", type).put("requestId", ++req).put("mediaSessionId", mediaSession);
                lastCmd = j; lastCmdReq = req;
                link.send(transport, NS_MEDIA, j);
            } catch (Exception e) { Log.w(TAG, type, e); }
        }

        private JSONObject item(String u, String title, double start) throws Exception {
            JSONObject media = new JSONObject().put("contentId", u).put("contentType", "audio/mpeg").put("streamType", "BUFFERED")
                .put("metadata", new JSONObject().put("metadataType", 3).put("title", title == null || title.isEmpty() ? "Salah OS" : title).put("artist", "Salah OS"));
            JSONObject k = look;
            if (k != null && !APP.equals(app)) media.put("customData", k);   /* the words, and for the adhan the frame's own adhan screen */
            JSONObject it = new JSONObject().put("media", media).put("autoplay", true).put("preloadTime", 8);
            if (start > 0) it.put("startTime", start);
            return it;
        }

        /** waits (up to 15 s) until the receiver app is up */
        private boolean up() {
            long end = System.currentTimeMillis() + 15000;
            synchronized (ready) { while (alive && transport == null && System.currentTimeMillis() < end) { try { ready.wait(250); } catch (InterruptedException ignored) { } } }
            return transport != null;
        }

        void load(int t, String u, String title, int vol, double start, String next) {
            if (t != tok || t != CastOut.this.tok) return;   /* a newer sound already asked, or the page stopped it */
            wantVol = vol; lt = t; lu = u; ltitle = title; lvol = vol; lstart = start; lnext = next; played = false; wantPause = false; held = false; playingAt = 0; askedStop = 0; begun = 0; kicks = 0;
            if (!up()) { Log.w(TAG, "load: the app never came up"); if (t == tok && !retry()) st = "error"; return; }
            try {
                if (vol >= 0 && volDone && !moved) quietVol(vol / 100.0);   /* still muted for the launch, if it was: no tone */
                unmute();
                if (!took(u)) {
                    JSONArray items = new JSONArray().put(item(u, title, start));
                    if (next != null && !next.isEmpty()) items.put(item(next, title, 0));
                    itemUrl.clear(); curItem = -1;
                    link.send(transport, NS_MEDIA, new JSONObject().put("type", "QUEUE_LOAD").put("requestId", loadReq = ++req).put("sessionId", sessionId)
                        .put("items", items).put("startIndex", 0).put("repeatMode", "REPEAT_OFF"));
                } else if (next != null && !next.isEmpty() && !itemUrl.containsValue(next) && mediaSession >= 0) {
                    link.send(transport, NS_MEDIA, new JSONObject().put("type", "QUEUE_INSERT").put("requestId", ++req).put("mediaSessionId", mediaSession)
                        .put("items", new JSONArray().put(item(next, title, 0))));
                }
            } catch (Exception e) { Log.w(TAG, "load", e); if (t == tok && !retry()) st = "error"; }
        }

        void close(final boolean now) {
            if (closed) return; closed = true; alive = false;
            final Link l = link; final String sid = sessionId; final double b = volChanged && (nowVol < 0 || Math.abs(before - nowVol) >= VOL_TOL) ? before : -1; final boolean mh = muteHeld, sc = screen(), om = wasMuted; muteHeld = false; if (mh) prefs.edit().remove("castMutedBy").apply();
            if (l == null) return;
            new Thread(new Runnable() { @Override public void run() {
                try {
                    if (sid != null) l.send("receiver-0", NS_RECV, new JSONObject().put("type", "STOP").put("requestId", 99999).put("sessionId", sid));
                    if (b >= 0 && (members.isEmpty() || ownLevel.size() < members.size())) quietLevel(l, b, mh || om || sc, 99998);   /* the speaker's own level back, before an unmute (no tone) */
                    if (mh) l.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", 99997).put("volume", new JSONObject().put("muted", false)));   /* never leave it muted */
                    if (volChanged) restoreMembers();
                } catch (Exception ignored) { }
                unmuteMembers();   /* also when the link above was already gone */
                l.close();
            } }, "cast-close").start();
        }

        @Override public void run() {
            Dev d = dev.host != null ? dev : null;
            for (int i = 0; d == null && i < 16 && alive; i++) { try { Thread.sleep(250); } catch (InterruptedException ignored) { } d = where(id); }
            if (d == null) { st = "error"; alive = false; if (conn == this) conn = null; return; }
            dev.host = d.host; dev.port = d.port; dev.name = d.name; dev.screen |= d.screen;
            long beat = 0;
            try {
                link = new Link(d);
                link.send("receiver-0", NS_RECV, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req));
                linkAt = System.currentTimeMillis();
                unmuteLeftovers();
                if (dev.group) { mzAsked = true; link.send("receiver-0", NS_MZ, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req)); }
                while (alive) {
                    long now = System.currentTimeMillis();
                    if (launchWait && (mzDone || now - linkAt > 1500)) launch(true);   /* a group: its members are known (or never told) */
                    if (!launched && transport == null && now - linkAt > 2000) launch(false);   /* no status came: launch as before */
                    if (now - beat > 5000) { beat = now; link.send("receiver-0", NS_BEAT, new JSONObject().put("type", "PING")); }
                    boolean busy = "playing".equals(st) || "buffering".equals(st) || "connecting".equals(st);
                    if (busy) quietSince = 0; else if (quietSince == 0) quietSince = now; else if (now - quietSince > (held ? HOLD_MS : 30000)) break;
                    /* A screen (a Nest Hub in the group, a TV) shows the cast screen while the app runs: once the sound has
                       ended (not paused), close the app after a short grace for the next sound, so it goes back to its
                       clock or photos at once instead of 30 s later. The next sound relaunches muted, with no chime.
                       Never while the speaker itself still plays: it may have moved on to the queued next ayah or surah
                       before the page has taken it over (the Quran), which only the speaker's own state shows. */
                    else if (("ended".equals(st) || "error".equals(st)) && !"playing".equals(rs) && !"buffering".equals(rs) && !"paused".equals(rs)
                             && now - quietSince > (APP.equals(app) ? SCREEN_GRACE : WORDS_GRACE) && screen()) { Log.i(TAG, "screen: closing now"); break; }
                    String[] m = link.read();
                    if (m == null) { if (transport != null && mediaSession >= 0 && "playing".equals(st)) link.send(transport, NS_MEDIA, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req)); continue; }
                    JSONObject j; try { j = new JSONObject(m[2]); } catch (Exception e) { continue; }
                    String type = j.optString("type");
                    if (NS_BEAT.equals(m[0]) && "PING".equals(type)) { link.send(m[1], NS_BEAT, new JSONObject().put("type", "PONG")); continue; }
                    if ("CLOSE".equals(type) && m[1].equals(transport)) {
                        Log.i(TAG, "app closed on the speaker (" + st + ")");
                        boolean way = underWay();
                        if ((isOn() || "paused".equals(st)) && askedStop == 0 && follow(!isOn() ? 3000 : taken() ? 2000 : MOVE_MS)) { close(true); return; }
                        if ((isOn() || "paused".equals(st)) && (askedStop > 0 || (isOn() && (way || taken())))) { stoppedThere(); break; }
                        if ("paused".equals(st)) break;   /* paused, then let go by the speaker: the page keeps its place */
                        midLost = isOn(); if (!midLost) st = "ended"; break; }
                    if (NS_PF.equals(m[0])) { told(j.optString("ask")); continue; }
                    if ("RECEIVER_STATUS".equals(type)) {
                        JSONObject status = j.optJSONObject("status"); if (status == null) continue;
                        JSONObject v = status.optJSONObject("volume");
                        if (v != null && v.has("level")) nowVol = v.optDouble("level", -1);
                        if (v != null && !volDone && v.has("level")) { before = v.optDouble("level", -1); wasMuted = v.optBoolean("muted", false); volDone = true;
                            /* muted by us last time and never given back (the app was stopped mid-launch): not the owner's mute */
                            if (wasMuted && id.equals(prefs.getString("castMutedBy", ""))) { wasMuted = false; link.send("receiver-0", NS_RECV, new JSONObject().put("type", "SET_VOLUME").put("requestId", ++req).put("volume", new JSONObject().put("muted", false))); }
                            prefs.edit().remove("castMutedBy").apply(); }
                        JSONArray apps = status.optJSONArray("applications");
                        boolean ours = false;
                        if (apps != null) for (int k = 0; k < apps.length(); k++) {
                            JSONObject a = apps.getJSONObject(k);
                            if (!app.equals(a.optString("appId")) || (transport != null && !transport.equals(a.optString("transportId")))) continue;   /* our player again under another address: the sound was moved back here */
                            ours = true;
                            if (transport == null) {
                                transport = a.optString("transportId"); sessionId = a.optString("sessionId");
                                link.send(transport, NS_CONN, new JSONObject().put("type", "CONNECT"));
                                if (moved) link.send(transport, NS_MEDIA, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req));   /* it plays already: where is it */
                                synchronized (ready) { ready.notifyAll(); }
                            }
                        }
                        if (transport != null && !ours && apps != null) {   /* someone else took the speaker, or the app went away by itself */
                            Log.i(TAG, "app gone from the speaker (" + apps.length() + " other apps, " + st + ")");
                            boolean way = underWay() && isOn();
                            if ((isOn() || "paused".equals(st)) && askedStop == 0 && follow(!isOn() ? 3000 : apps.length() > 0 ? 2000 : MOVE_MS)) { close(true); return; }
                            if ((isOn() || "paused".equals(st)) && (askedStop > 0 || way || apps.length() > 0)) { stoppedThere(); break; }
                            if ("paused".equals(st)) break;
                            midLost = apps.length() == 0 && isOn(); if (!midLost) st = "ended"; break; }
                        if (moved && !ours && transport == null) { midLost = isOn(); break; }   /* gone again before we got there */
                        if (!ours && !launched && !launchWait) {   /* not running yet: launch it (muted, for no chime) */
                            if (volDone && !wasMuted && mzAsked && !mzDone) launchWait = true; else launch(volDone && !wasMuted);
                        }
                        else if (ours && !launched) { launched = true; if (wantVol >= 0 && volDone) quietVol(wantVol / 100.0); }   /* already running: no launch, no chime */
                    } else if ("MULTIZONE_STATUS".equals(type) && !mzDone) {
                        mzDone = true;
                        JSONObject status = j.optJSONObject("status"); JSONArray ds = status == null ? null : status.optJSONArray("devices");
                        if (ds != null) for (int k = 0; k < ds.length(); k++) {
                            String did = ds.getJSONObject(k).optString("deviceId").replace("-", "").toLowerCase(java.util.Locale.ROOT);
                            for (Dev mb : devs.values()) if (!mb.group && mb.host != null && mb.id.replace("-", "").toLowerCase(java.util.Locale.ROOT).equals(did)) { members.add(mb); break; }
                        }
                        Log.i(TAG, "group members " + members.size() + " of " + (ds == null ? 0 : ds.length()));
                    } else if ("MEDIA_STATUS".equals(type)) {
                        JSONArray a = j.optJSONArray("status");
                        if (a == null || a.length() == 0) continue;
                        JSONObject s = a.getJSONObject(0);
                        mediaSession = s.optLong("mediaSessionId", mediaSession);
                        if (pauseThere) { pauseThere = false; link.send(transport, NS_MEDIA, new JSONObject().put("type", "PAUSE").put("requestId", ++req).put("mediaSessionId", mediaSession).put("customData", new JSONObject().put("pf", 1))); }
                        if (resend != null) { JSONObject r = resend; resend = null; r.put("mediaSessionId", mediaSession).put("requestId", ++req); link.send(transport, NS_MEDIA, r); }
                        JSONArray items = s.optJSONArray("items");
                        if (items != null) for (int k = 0; k < items.length(); k++) { JSONObject it = items.getJSONObject(k); JSONObject md = it.optJSONObject("media");
                            if (md != null) itemUrl.put(it.optInt("itemId"), md.optString("contentId")); }
                        int ci = s.optInt("currentItemId", curItem);
                        if (ci != curItem) {
                            /* the speaker moved on to the queued next sound: the page's sound has ended */
                            if (curItem >= 0 && url.equals(itemUrl.get(curItem)) && !"connecting".equals(st)) st = "ended";
                            curItem = ci; rs = ""; rdur = 0; playingAt = 0;
                        }
                        if (s.has("currentTime")) { rpos = s.optDouble("currentTime", rpos); rposAt = System.currentTimeMillis(); }
                        rate = s.optDouble("playbackRate", rate);
                        JSONObject md = s.optJSONObject("media"); if (md != null && md.has("duration")) rdur = md.optDouble("duration", rdur);
                        String ps = s.optString("playerState"), why = s.optString("idleReason");
                        long nw = System.currentTimeMillis();
                        if ("PLAYING".equals(ps)) {
                            if (wantPause && "paused".equals(rs)) asked(Asked.PLAY);   /* paused on the frame, played on at the speaker */
                            if (playingAt == 0) playingAt = nw;
                            rs = "playing"; }
                        else if ("BUFFERING".equals(ps)) { playingAt = 0; if (!"playing".equals(rs)) rs = "buffering"; }
                        else if ("PAUSED".equals(ps)) {
                            if (!wantPause && "playing".equals(rs) && byPerson(nw)) asked(Asked.PAUSE);
                            rs = "paused"; playingAt = 0;
                            /* paused by the speaker itself (a group stalling between loads), not by the page: play on */
                            if (!wantPause && mediaSession >= 0 && nw - lastKick > 3000 && kicks < 5) { lastKick = nw; kicks++;
                                Log.i(TAG, "speaker paused by itself: playing on");
                                link.send(transport, NS_MEDIA, new JSONObject().put("type", "PLAY").put("requestId", ++req).put("mediaSessionId", s.optLong("mediaSessionId", mediaSession)).put("customData", new JSONObject().put("pf", 1))); }
                        }
                        else if ("IDLE".equals(ps)) {
                            /* "Hey Google, stop": not the end of the sound, so nothing follows it (the next surah, the dua) */
                            if ("CANCELLED".equals(why) && (askedStop > 0 || (!talks && played && playingAt > 0 && nw - playingAt > 4000)) && (isOn() || "paused".equals(st))) { stoppedThere(); break; }
                            playingAt = 0; rs = "ERROR".equals(why) ? "error" : why.length() > 0 ? "ended" : rs; if ("ERROR".equals(why)) Log.w(TAG, "speaker: IDLE ERROR " + s.optString("extendedStatus")); }
                        /* only the page's own sound is reported (not a queued next one it hasn't asked for yet) */
                        String ciUrl = itemUrl.get(curItem);
                        boolean mine = ciUrl == null ? !"ended".equals(st) : ciUrl.equals(url);
                        if (!mine) continue;
                        if (rs.length() > 0 && !("connecting".equals(st) && "ended".equals(rs))) st = rs;
                        if ("playing".equals(st)) { played = true; if (begun == 0) begun = nw; }
                        pos = rpos; posAt = rposAt; dur = rdur;
                    } else if ("LOAD_FAILED".equals(type) || "LAUNCH_ERROR".equals(type) || "INVALID_REQUEST".equals(type)) {
                        /* only a refused LOAD or LAUNCH fails the sound: a refused status, queue, seek or rate request
                           (a group answers those now and then) is no reason to drop the speaker */
                        int rq = j.optInt("requestId", -1);
                        /* a stale media session id (the speaker moved to a new session after a load): fetch the current one,
                           then send the page's last order again */
                        if ("INVALID_MEDIA_SESSION_ID".equals(j.optString("reason"))) {
                            if (rq == lastCmdReq && lastCmd != null) { resend = lastCmd; lastCmd = null; }
                            link.send(transport, NS_MEDIA, new JSONObject().put("type", "GET_STATUS").put("requestId", ++req));
                            continue;
                        }
                        if (!APP.equals(app) && transport == null && ("LAUNCH_ERROR".equals(type) || rq == launchReq)) {
                            Log.i(TAG, "own player refused (" + j.optString("reason") + "): Google's instead");
                            noOwn.add(id); app = APP;
                            launchAt = System.currentTimeMillis();
                            link.send("receiver-0", NS_RECV, new JSONObject().put("type", "LAUNCH").put("requestId", launchReq = ++req).put("appId", app));
                            continue;
                        }
                        boolean fatal = !"INVALID_REQUEST".equals(type) || rq == loadReq || rq == launchReq;
                        Log.w(TAG, type + " " + j.optString("reason") + " for request " + rq + (fatal ? "" : " (ignored)"));
                        if (fatal) st = "error";
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "conn", e);
                alive = false;
                midLost = played && isOn();
                if (!midLost && !retry() && !"ended".equals(st)) st = "error";
            }
            alive = false;
            if (!closed) Log.i(TAG, "link ended (" + st + ", speaker " + rs + ")");
            if (gone) midLost = false;
            if (midLost && resumeMid()) { close(true); return; }
            if (midLost && !"ended".equals(st)) st = "error";
            if (conn == this) conn = null;
            close(true);
        }
    }
}
