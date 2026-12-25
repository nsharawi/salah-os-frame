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
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;

/**
 * Play on an AirPlay speaker (Settings, Adhan & adhkar, Play on; Dean, Dec 2026): a HomePod, an Apple TV, a Mac with
 * AirPlay Receiver on, an AirPort Express, and the many speakers and receivers with AirPlay built in.
 *
 * Speakers are found over mDNS (_raop._tcp). The frame decodes the sound itself (Pcm) and streams it as RAOP: RTSP on
 * TCP to set the session up, then 16-bit 44.1 kHz audio in RTP packets over UDP, 352 frames a packet, paced in real
 * time, with the speaker playing it LATENCY frames (1.5 s) after it is sent. Sync packets tie the stream to the clock,
 * the speaker asks the time on the timing port, and lost packets are sent again when it asks.
 *
 * AirPlay 2 speakers (the features say so) first want a HomeKit pairing: a transient one (Hap: SRP with PIN 3939,
 * nothing typed, nothing stored), after which RTSP runs encrypted, SETUP takes binary plists, an event link is
 * opened, and each audio packet is sealed with ChaCha20-Poly1305. Older AirPlay speakers take the stream as it is.
 * Apple's MFi authentication (needed to be listed as an AirPlay 2 product) is not used and not needed for this.
 *
 * Sounds queue in one stream: the next sound the page names (the Quran's next ayah) follows the current one with no
 * gap. Pausing flushes the speaker's buffer; carrying on (or seeking) decodes again from that point.
 */
class RaopOut implements SpeakerOut {
    private static final String TAG = "SalahAirPlay";
    static final String P = "ap:";
    private static final String TYPE = "_raop._tcp";
    private static final int FPP = 352;                       /* frames a packet */
    private static final int LATENCY = 22050 + Pcm.RATE;      /* frames between sending and hearing */
    private static final int AHEAD = Pcm.RATE / 4;             /* packets leave this far ahead of their time: a busy moment on the frame doesn't reach the speaker */

    static final class Dev { String id, name, model, host; int port; Map<String, String> txt = new HashMap<>(); long seen; }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Map<String, Dev> devs = new ConcurrentHashMap<>();
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;
    private WifiManager.MulticastLock mlock;
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;

    RaopOut(Context c, SharedPreferences p) { ctx = c == null ? null : c.getApplicationContext(); prefs = p; h = c == null ? null : new android.os.Handler(android.os.Looper.getMainLooper()); }

    @Override public boolean owns(String id) { return id != null && id.startsWith(P); }

    /* ---------------- finding speakers (20 s at a time, as CastOut) ---------------- */

    private final android.os.Handler h;
    private final Runnable stopScan = this::stopScan;

    synchronized void stopScan() {
        try { if (disc != null && nsd != null) nsd.stopServiceDiscovery(disc); } catch (Exception ignored) { }
        disc = null;
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Exception ignored) { }
        mlock = null;
    }

    @Override public synchronized void scan() {
        if (ctx == null) return;
        h.removeCallbacks(stopScan); h.postDelayed(stopScan, 20000);
        try {
            if (nsd == null) nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (disc != null) return;
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null && mlock == null) { mlock = wm.createMulticastLock("salahos-airplay"); mlock.setReferenceCounted(false); mlock.acquire(); }
            disc = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) { synchronized (RaopOut.this) { disc = null; } }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onServiceFound(NsdServiceInfo s) { synchronized (toResolve) { toResolve.add(s); } next(); }
                @Override public void onServiceLost(NsdServiceInfo s) { }
            };
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) { Log.w(TAG, "scan " + e); disc = null; }
    }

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

    private void found(NsdServiceInfo i) {
        if (i.getHost() == null) return;
        Map<String, String> txt = new HashMap<>();
        try { for (Map.Entry<String, byte[]> e : i.getAttributes().entrySet()) txt.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue() == null ? "" : new String(e.getValue(), StandardCharsets.UTF_8)); } catch (Exception ignored) { }
        add(i.getServiceName(), i.getHost().getHostAddress(), i.getPort(), txt);
    }

    /** a speaker heard: service name "AABBCCDDEEFF@Living Room" */
    void add(String svc, String host, int port, Map<String, String> txt) {
        if ("true".equalsIgnoreCase(txt.get("pw")) || "1".equals(txt.get("pw"))) return;   /* asks for a password: not offered */
        Dev d = new Dev();
        int at = svc.indexOf('@');
        d.id = P + (at > 0 ? svc.substring(0, at) : svc).toLowerCase(Locale.ROOT);
        d.name = at > 0 ? svc.substring(at + 1) : svc;
        d.host = host; d.port = port; d.txt = txt; d.seen = System.currentTimeMillis();
        d.model = model(txt.get("am"));
        devs.put(d.id, d);
        if (prefs != null && d.id.equals(prefs.getString("apId", ""))) remember(d);
    }

    static String model(String am) {
        if (am == null || am.isEmpty()) return "AirPlay";
        if (am.startsWith("AudioAccessory5")) return "HomePod mini";
        if (am.startsWith("AudioAccessory")) return "HomePod";
        if (am.startsWith("AppleTV")) return "Apple TV";
        if (am.startsWith("AirPort")) return "AirPort Express";
        if (am.startsWith("Mac") || am.startsWith("iMac")) return "Mac";
        return am.matches(".*\\d+,\\d+$") ? "AirPlay" : am;   /* a maker's own model name, e.g. "Sonos One" */
    }

    private void remember(Dev d) {
        if (prefs == null) return;
        prefs.edit().putString("apHost", d.host).putInt("apPort", d.port).putString("apName", d.name).putString("apTxt", new JSONObject(d.txt).toString()).apply();
    }

    @Override public void collect(JSONArray a) {
        try {
            for (Dev d : devs.values()) {
                if (System.currentTimeMillis() - d.seen > 10 * 60000) continue;
                a.put(new JSONObject().put("id", d.id).put("name", d.name).put("model", d.model).put("kind", "airplay").put("group", 0));
            }
        } catch (Exception ignored) { }
    }

    @Override public void pick(String id) {
        if (prefs == null) return;
        prefs.edit().putString("apId", owns(id) ? id : "").apply();
        Dev d = id == null ? null : devs.get(id);
        if (d != null) remember(d);
        if (owns(id)) scan();
    }

    private Dev where(String id) {
        Dev d = devs.get(id);
        if (d != null) return d;
        if (prefs == null || !id.equals(prefs.getString("apId", ""))) return null;
        String hst = prefs.getString("apHost", "");
        if (hst.isEmpty()) return null;
        d = new Dev(); d.id = id; d.host = hst; d.port = prefs.getInt("apPort", 7000); d.name = prefs.getString("apName", "");
        try { JSONObject o = new JSONObject(prefs.getString("apTxt", "{}")); for (Iterator<String> k = o.keys(); k.hasNext(); ) { String x = k.next(); d.txt.put(x, o.optString(x)); } } catch (Exception ignored) { }
        return d;
    }

    /** AirPlay 2 (pairing and encryption) when the speaker's features have bit 38 or 48 */
    static boolean v2(Map<String, String> txt) {
        String ft = txt.get("ft"); if (ft == null || ft.isEmpty()) ft = txt.get("features");
        if (ft == null || ft.isEmpty()) return false;
        try {
            String[] p = ft.split(",");
            long lo = Long.decode(p[0].trim()), hi = p.length > 1 ? Long.decode(p[1].trim()) : 0;
            long f = (hi << 32) | (lo & 0xFFFFFFFFL);
            return (f >>> 38 & 1) == 1 || (f >>> 48 & 1) == 1;
        } catch (Exception e) { return false; }
    }

    /* ---------------- playing ---------------- */

    private volatile Conn conn;
    private volatile int tok;

    @Override public int play(String id, String url, String title, int vol, double start, String next) {
        final int t = ++tok;
        Conn c = conn;
        if (c == null || !c.usable() || !c.id.equals(id)) {
            if (c != null) c.close();
            c = new Conn(id);
            conn = c;
        }
        c.ask(t, url, title, vol, start, next);
        return t;
    }

    @Override public void pause() { Conn c = conn; if (c != null) c.pauseNow(); }
    @Override public void resume() { Conn c = conn; if (c != null) c.resumeNow(); }
    @Override public void seek(double sec) { Conn c = conn; if (c != null) c.seekNow(sec); }
    @Override public void rate(double r) { /* AirPlay plays at normal speed; state() says rate 1, so the page keeps time */ }
    @Override public void stop() { ++tok; Conn c = conn; conn = null; if (c != null) c.close(); }

    @Override public String state() {
        Conn c = conn;
        if (c == null) return "{\"tok\":" + tok + ",\"st\":\"idle\"}";
        return c.state();
    }

    @Override public void volume(String id, int vol) {
        Conn c = conn;
        if (c != null && c.id.equals(id) && c.alive) c.volNow(vol);
        /* no session open: it is set when the next sound starts */
    }

    /* ---------------- the speaker's own buttons and voice (Dean, Dec 2026) ----------------
       A speaker tells the sender what a person asked at it: AirPlay 2 on its event link (a "sendMediaRemoteCommand" with a
       four-letter value), AirPlay 1 by DACP: it looks up iTunes_Ctrl_<our DACP-ID> (_dacp._tcp) and asks
       /ctrl-int/1/pause there, with the Active-Remote number we gave it. */

    private void remoteAsk(Conn c, String cmd) {
        if (c == null || c != conn || c.closed || c.err != null) return;
        boolean pz = c.paused, play;
        switch (cmd) {
            case "paus": case "pause": case "stop": play = false; break;
            case "play": case "playresume": play = true; break;
            case "plps": case "playpause": play = pz; break;
            default: return;
        }
        if (play != pz) return;   /* already so */
        Log.i(TAG, "asked at the speaker: " + cmd);
        if (play) c.resumeNow(); else c.pauseNow();
        Asked.did(play ? Asked.PLAY : Asked.PAUSE);
    }

    private final String dacpId = String.format(Locale.ROOT, "%016X", new SecureRandom().nextLong());
    private java.net.ServerSocket dacpSrv;
    private NsdManager.RegistrationListener dacpReg;

    /** answers a speaker's DACP requests while a sound is on; announced on the Wi-Fi from the first sound on */
    private synchronized void dacpOn() {
        if (dacpSrv != null) return;
        try {
            dacpSrv = new java.net.ServerSocket(0);
            final java.net.ServerSocket ss = dacpSrv;
            Thread t = new Thread(() -> {
                while (!ss.isClosed()) {
                    try (Socket s = ss.accept()) { s.setSoTimeout(2000); dacpServe(s); } catch (Exception e) { Log.d(TAG, "dacp " + e); }
                }
            }, "airplay-dacp");
            t.setDaemon(true); t.start();
            if (ctx == null) return;
            NsdServiceInfo i = new NsdServiceInfo();
            i.setServiceName("iTunes_Ctrl_" + dacpId); i.setServiceType("_dacp._tcp"); i.setPort(ss.getLocalPort());
            i.setAttribute("txtvers", "1"); i.setAttribute("Ver", "131075"); i.setAttribute("DbId", dacpId); i.setAttribute("OSsi", "0x1F5");
            dacpReg = new NsdManager.RegistrationListener() {
                @Override public void onRegistrationFailed(NsdServiceInfo x, int e) { Log.w(TAG, "dacp not announced " + e); }
                @Override public void onUnregistrationFailed(NsdServiceInfo x, int e) { }
                @Override public void onServiceRegistered(NsdServiceInfo x) { }
                @Override public void onServiceUnregistered(NsdServiceInfo x) { }
            };
            NsdManager m = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            m.registerService(i, NsdManager.PROTOCOL_DNS_SD, dacpReg);
        } catch (Exception e) { Log.w(TAG, "dacp " + e); }
    }

    int dacpPort() { return dacpSrv == null ? 0 : dacpSrv.getLocalPort(); }
    String dacpId() { return dacpId; }

    /* one request after another on a link (some speakers keep it open) */
    private void dacpServe(Socket s) throws IOException {
        InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
        for (int k = 0; k < 20; k++) {
            String l0 = LanHttp.line(in); if (l0 == null || l0.length() > 500) return;
            String ar = ""; int n = 0;
            for (String l; (l = LanHttp.line(in)) != null && !l.isEmpty() && n++ < 40; ) if (l.toLowerCase(Locale.ROOT).startsWith("active-remote:")) ar = l.substring(14).trim();
            Conn c = conn;
            boolean ok = c != null && ar.equals(String.valueOf(c.remote));   /* only the speaker we gave the number to */
            out.write(("HTTP/1.1 " + (ok ? "204 No Content" : "403 Forbidden") + "\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.UTF_8)); out.flush();
            String[] p = l0.split(" ");
            if (ok && p.length > 1 && p[1].startsWith("/ctrl-int/1/")) remoteAsk(c, p[1].substring(12).split("[?]")[0]);
        }
    }

    static String db(int pct) { return pct <= 0 ? "-144.0" : String.format(Locale.ROOT, "%.2f", -30.0 + 30.0 * Math.min(100, pct) / 100.0); }

    /** a sound in the stream */
    private static final class Item {
        final String url, title; Pcm pcm; double dur;
        long headAt = -1;     /* stream frame where its first frame (from pos0) went out */
        double pos0;          /* where in the sound that frame was */
        long endAt = -1;      /* stream frame after its last one */
        boolean failed;
        Item(String u, String t, double start) { url = u; title = t; pos0 = start; }
    }

    /** one RAOP session with a speaker, and the thread that streams to it */
    private final class Conn implements Runnable {
        final String id;
        volatile boolean alive = true, closed;
        volatile int tok; volatile String url = "";
        volatile Item cur, nxt, prev;   /* playing now, queued after it, and the one before (still heard for LATENCY) */
        volatile boolean paused;
        volatile int wantVol = -1; volatile boolean volSent = true;
        volatile double pausedPos;
        volatile String err;
        final Object lock = new Object();

        Socket sock; InputStream in; OutputStream out;
        String uri, session = "1", dacp, local; int cseq = 1; final long remote = new SecureRandom().nextInt() & 0xFFFFFFFFL;
        DatagramSocket audio, control, timing; Socket events;
        InetAddress host; int dataPort, controlPort;
        boolean v2, alac; byte[] shk; Cipher aead; long actr;
        int seq = new SecureRandom().nextInt() & 0xFFFF; long ssrc;
        long head;               /* frames sent so far in this session */
        long rtp0 = new SecureRandom().nextInt() & 0x7FFFFFFFL;
        long startNs; boolean first = true;
        final Map<Integer, byte[]> backlog = new LinkedHashMap<Integer, byte[]>(1100, .75f, false) {
            @Override protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> e) { return size() > 1000; }
        };

        Conn(String i) { id = i; Thread t = new Thread(this, "airplay"); t.setDaemon(true); t.start(); }

        boolean usable() { return alive && !closed && err == null; }

        /* ---- what the page asks ---- */

        void ask(int t, String u, String title, int vol, double start, String next) {
            synchronized (lock) {
                tok = t; url = u;
                if (vol >= 0) { wantVol = vol; volSent = false; }
                Item n0 = nxt;
                if (n0 != null && n0.url.equals(u) && n0.headAt >= 0) {
                    /* the stream already moved on to it by itself: just take it over */
                    cur = n0; nxt = null;
                } else if (cur != null && cur.url.equals(u) && cur.headAt >= 0 && cur.endAt < 0 && start <= 0.5 && n0 == null && !paused) {
                    /* the same sound, already playing */
                } else {
                    Item it = new Item(u, title, start);
                    if (cur != null && cur.endAt < 0 && cur.headAt >= 0) flushPending = true;   /* cut what was playing */
                    cur = it; nxt = null; paused = false;
                }
                if (next != null && !next.isEmpty() && (nxt == null || !nxt.url.equals(next))) {
                    Item q = new Item(next, title, 0);
                    if (nxt != null && nxt.pcm != null) nxt.pcm.close();
                    nxt = q;
                    opener(q);
                }
                lock.notifyAll();
            }
        }

        volatile boolean flushPending;

        void pauseNow() { synchronized (lock) { if (paused || cur == null) return; pausedPos = pos(cur); paused = true; flushPending = true; lock.notifyAll(); } }

        void resumeNow() { synchronized (lock) { if (!paused || cur == null) return; Item it = new Item(cur.url, cur.title, pausedPos); keep(it); cur = it; paused = false; lock.notifyAll(); } }

        void seekNow(double s) {
            synchronized (lock) {
                if (cur == null) return;
                Item it = new Item(cur.url, cur.title, Math.max(0, s)); keep(it);
                if (paused) { pausedPos = it.pos0; cur = it; return; }
                flushPending = true; cur = it; lock.notifyAll();
            }
        }

        /* a new Item for the same sound reuses nothing but its length; the next one stays queued */
        private void keep(Item it) { Item c = cur; if (c != null) { it.dur = c.dur; if (c.pcm != null) { try { c.pcm.close(); } catch (Exception ignored) { } c.pcm = null; } } }

        void volNow(int v) { wantVol = v; volSent = false; synchronized (lock) { lock.notifyAll(); } }

        /** opens (and so starts fetching) a queued sound ahead of time */
        private void opener(final Item q) {
            Thread t = new Thread(() -> {
                try { Pcm p = Pcm.Src.factory.open(q.url); synchronized (lock) { if (nxt == q) { q.pcm = p; q.dur = p.duration(); } else p.close(); } }
                catch (Exception e) { q.failed = true; }
            }, "airplay-next");
            t.setDaemon(true); t.start();
        }

        /** where the listener is in item it, in seconds */
        double pos(Item it) {
            if (it.headAt < 0) return it.pos0;
            long heard = head - AHEAD - LATENCY - it.headAt;
            if (it.endAt >= 0) heard = Math.min(heard, it.endAt - it.headAt);
            return it.pos0 + Math.max(0, heard) / (double) Pcm.RATE;
        }

        String state() {
            Item it;
            synchronized (lock) {
                it = cur;
                if (it != null && !it.url.equals(url)) { Item n = nxt, b = prev; it = n != null && n.url.equals(url) ? n : b != null && b.url.equals(url) ? b : null; }
            }
            String st;
            double p = 0, du = 0;
            if (err != null) st = "error";
            else if (it == null) st = "connecting";
            else {
                du = it.dur; p = paused ? pausedPos : pos(it);
                long heardHead = head - AHEAD - LATENCY;
                if (it.failed) st = "error";
                else if (paused) st = "paused";
                else if (it.endAt >= 0 && heardHead >= it.endAt) st = "ended";
                else if (it.headAt >= 0 && heardHead >= it.headAt) st = "playing";
                else st = "connecting";
            }
            return "{\"tok\":" + tok + ",\"st\":\"" + st + "\",\"pos\":" + p + ",\"at\":" + System.currentTimeMillis() + ",\"rate\":1,\"dur\":" + du + "}";
        }

        /* ---- the session ---- */

        @Override public void run() {
            try {
                Dev d = null;
                for (int i = 0; i < 16 && d == null && alive; i++) { d = where(id); if (d == null) Thread.sleep(250); }
                if (d == null) throw new IOException("speaker not found");
                WifiHold.on(); held = true;
                open(d);
                stream();
            } catch (Exception e) {
                if (!closed) { Log.w(TAG, "session " + e); err = String.valueOf(e); }
            } finally {
                alive = false;
                if (conn == this && err == null) conn = null;
                shut();
                if (held) { held = false; WifiHold.off(); }
                if (resends > 0) Log.i(TAG, "resent " + resends + " packets, " + lates + " late sends");
            }
        }

        private void open(Dev d) throws Exception {
            host = InetAddress.getByName(d.host);
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, d.port), 4000);
            sock.setSoTimeout(8000); sock.setTcpNoDelay(true);
            in = sock.getInputStream(); out = sock.getOutputStream();
            local = sock.getLocalAddress().getHostAddress();
            long sid = new SecureRandom().nextInt() & 0xFFFFFFFFL;
            uri = "rtsp://" + local + "/" + sid;
            dacp = dacpId; dacpOn();
            ssrc = sid;
            control = new DatagramSocket(); timing = new DatagramSocket(); audio = new DatagramSocket();
            control.setSoTimeout(100); timing.setSoTimeout(200);
            v2 = v2(d.txt);
            Thread tt = new Thread(this::timingLoop, "airplay-timing"); tt.setDaemon(true); tt.start();
            if (v2) setup2(); else setup1(d);
            Thread ct = new Thread(this::controlLoop, "airplay-control"); ct.setDaemon(true); ct.start();
            rtsp("RECORD", null, hdr("Range", "npt=0-", "Session", session, "RTP-Info", "seq=" + seq + ";rtptime=" + rtp()), null, null);
            Thread ft = new Thread(this::feedbackLoop, "airplay-feedback"); ft.setDaemon(true); ft.start();
        }

        private void setup1(Dev d) throws Exception {
            String et = d.txt.get("et"), am = d.txt.get("am");
            if (et != null && et.contains("4") && am != null && am.startsWith("AirPort")) {
                byte[] b = new byte[33]; b[0] = 1;
                byte[] k = { 0x59, 0x02, (byte) 0xed, (byte) 0xe9, 0x0d, 0x4e, (byte) 0xf2, (byte) 0xbd, 0x4c, (byte) 0xb6, (byte) 0x8a, 0x63, 0x30, 0x03, (byte) 0x82, 0x07,
                    (byte) 0xa9, 0x4d, (byte) 0xbd, 0x50, (byte) 0xd8, (byte) 0xaa, 0x46, 0x5b, 0x5d, (byte) 0x8c, 0x01, 0x2a, 0x0c, 0x7e, 0x1d, 0x4e };
                System.arraycopy(k, 0, b, 1, 32);
                http("POST", "/auth-setup", "application/octet-stream", b, true);
            }
            /* Apple Lossless (every AirPlay receiver takes it; sent as uncompressed ALAC frames), or plain L16 if that is all it lists */
            String cn = d.txt.get("cn");
            alac = cn == null || cn.isEmpty() || cn.contains("1");
            String sdp = "v=0\r\no=iTunes " + ssrc + " 0 IN IP4 " + local + "\r\ns=iTunes\r\nc=IN IP4 " + host.getHostAddress() + "\r\nt=0 0\r\n"
                + "m=audio 0 RTP/AVP 96\r\na=rtpmap:96 " + (alac ? "AppleLossless" : "L16/44100/2") + "\r\na=fmtp:96 " + FPP + " 0 16 40 10 14 2 255 0 0 44100\r\n";
            rtsp("ANNOUNCE", null, null, "application/sdp", sdp.getBytes(StandardCharsets.UTF_8));
            Res r = rtsp("SETUP", null, hdr("Transport", "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=" + control.getLocalPort() + ";timing_port=" + timing.getLocalPort()), null, null);
            Map<String, String> tp = new HashMap<>();
            for (String o : r.head("transport").split(";")) { int e = o.indexOf('='); if (e > 0) tp.put(o.substring(0, e), o.substring(e + 1)); }
            session = r.head("session").split(";")[0].trim();
            dataPort = Integer.parseInt(tp.get("server_port"));
            controlPort = Integer.parseInt(tp.get("control_port"));
        }

        private void setup2() throws Exception {
            /* transient pairing: M1, then M3 with our SRP public key and proof */
            http("POST", "/pair-pin-start", null, null, true);
            Res m2 = http("POST", "/pair-setup", "application/octet-stream",
                Hap.tlv(Hap.T_METHOD, new byte[]{ 0 }, Hap.T_STATE, new byte[]{ 1 }, Hap.T_FLAGS, new byte[]{ 0x10 }), false);
            Map<Integer, byte[]> t2 = Hap.tlv(m2.body);
            if (t2.containsKey(Hap.T_ERROR)) throw new IOException("pair-setup refused " + (t2.get(Hap.T_ERROR)[0] & 0xFF));
            Hap.Srp srp = new Hap.Srp();
            srp.step(t2.get(Hap.T_SALT), t2.get(Hap.T_PUBKEY), "Pair-Setup", "3939");
            Res m4 = http("POST", "/pair-setup", "application/octet-stream", Hap.tlv(Hap.T_STATE, new byte[]{ 3 }, Hap.T_PUBKEY, srp.A, Hap.T_PROOF, srp.M1), false);
            Map<Integer, byte[]> t4 = Hap.tlv(m4.body);
            if (t4.containsKey(Hap.T_ERROR)) throw new IOException("pairing refused " + (t4.get(Hap.T_ERROR)[0] & 0xFF));
            byte[] K = srp.K;
            out = new Hap.Out(sock.getOutputStream(), Hap.hkdf("Control-Salt", "Control-Write-Encryption-Key", K));
            in = new Hap.In(sock.getInputStream(), Hap.hkdf("Control-Salt", "Control-Read-Encryption-Key", K));

            Map<String, Object> base = new LinkedHashMap<>();
            base.put("deviceID", "AA:BB:CC:DD:EE:FF"); base.put("sessionUUID", java.util.UUID.randomUUID().toString().toUpperCase(Locale.ROOT));
            base.put("timingPort", (long) timing.getLocalPort()); base.put("timingProtocol", "NTP");
            base.put("isMultiSelectAirPlay", true); base.put("groupContainsGroupLeader", false);
            base.put("macAddress", "AA:BB:CC:DD:EE:FF"); base.put("model", "SalahOS1,1"); base.put("name", "Salah OS");
            base.put("osName", "Android"); base.put("sourceVersion", "690.7.1"); base.put("senderSupportsRelay", false); base.put("statsCollectionEnabled", false);
            Res r1 = rtsp("SETUP", null, null, "application/x-apple-binary-plist", BPlist.write(base));
            Object p1 = BPlist.read(r1.body);
            long evPort = p1 instanceof Map && ((Map<?, ?>) p1).get("eventPort") instanceof Number ? ((Number) ((Map<?, ?>) p1).get("eventPort")).longValue() : 0;
            if (evPort > 0) {
                final byte[] eo = Hap.hkdf("Events-Salt", "Events-Read-Encryption-Key", K), ei = Hap.hkdf("Events-Salt", "Events-Write-Encryption-Key", K);
                events = new Socket(); events.connect(new InetSocketAddress(host, (int) evPort), 4000);
                final Socket ev = events;
                Thread et = new Thread(() -> eventLoop(ev, eo, ei), "airplay-events"); et.setDaemon(true); et.start();
            }
            shk = Hap.hkdf("Events-Salt", "Events-Write-Encryption-Key", K);
            aead = Hap.chacha();
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("audioFormat", 0x800L); s.put("audioMode", "default"); s.put("controlPort", (long) control.getLocalPort());
            s.put("ct", 1L); s.put("isMedia", true); s.put("latencyMax", 88200L); s.put("latencyMin", 11025L);
            s.put("shk", shk); s.put("spf", (long) FPP); s.put("sr", 44100L); s.put("type", 0x60L);
            s.put("supportsDynamicStreamID", false); s.put("streamConnectionID", ssrc);
            List<Object> arr = new ArrayList<>(); arr.add(s);
            Map<String, Object> body = new LinkedHashMap<>(); body.put("streams", arr);
            Res r2 = rtsp("SETUP", null, null, "application/x-apple-binary-plist", BPlist.write(body));
            Object p2 = BPlist.read(r2.body);
            Map<?, ?> st0 = (Map<?, ?>) ((List<?>) ((Map<?, ?>) p2).get("streams")).get(0);
            dataPort = ((Number) st0.get("dataPort")).intValue();
            controlPort = ((Number) st0.get("controlPort")).intValue();
        }

        /** the event link (AirPlay 2): answers whatever the speaker sends with 200 OK */
        private void eventLoop(Socket ev, byte[] outKey, byte[] inKey) {
            try {
                Hap.In ein = new Hap.In(ev.getInputStream(), inKey); Hap.Out eout = new Hap.Out(ev.getOutputStream(), outKey);
                while (alive) {
                    String l0 = LanHttp.line(ein); if (l0 == null) break;
                    String cs = "", srv = ""; int len = 0;
                    for (String l; (l = LanHttp.line(ein)) != null && !l.isEmpty(); ) {
                        String k = l.toLowerCase(Locale.ROOT);
                        if (k.startsWith("cseq:")) cs = l.substring(5).trim();
                        else if (k.startsWith("server:")) srv = l.substring(7).trim();
                        else if (k.startsWith("content-length:")) len = Integer.parseInt(l.substring(15).trim());
                    }
                    if (len < 0 || len > 1 << 20) break;
                    byte[] bd = new byte[len]; int got = 0;
                    while (got < len) { int k = ein.read(bd, got, len - got); if (k < 0) break; got += k; }
                    String r = "RTSP/1.0 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n" + (srv.isEmpty() ? "" : "Server: " + srv + "\r\n") + (cs.isEmpty() ? "" : "CSeq: " + cs + "\r\n") + "\r\n";
                    eout.write(r.getBytes(StandardCharsets.UTF_8)); eout.flush();
                    try {
                        Object o = BPlist.read(bd);
                        if (o instanceof Map && "sendMediaRemoteCommand".equals(((Map<?, ?>) o).get("type"))) remoteAsk(this, String.valueOf(((Map<?, ?>) o).get("value")));
                    } catch (Exception e) { Log.d(TAG, "event " + e); }
                }
            } catch (Exception e) { if (alive) Log.d(TAG, "events " + e); }
        }

        /* ---- RTSP / HTTP on the control link ---- */

        final class Res { int code; final Map<String, String> h = new HashMap<>(); byte[] body = new byte[0]; String head(String k) { String v = h.get(k); return v == null ? "" : v; } }

        private Map<String, String> hdr(String... kv) { Map<String, String> m = new LinkedHashMap<>(); for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]); return m; }

        private Res http(String method, String path, String ctype, byte[] body, boolean allowErr) throws IOException {
            Map<String, String> h = hdr("X-Apple-HKP", "4", "Connection", "keep-alive");
            return exchange(method, path, "HTTP/1.1", h, ctype, body, allowErr);
        }

        private Res rtsp(String method, String u, Map<String, String> h, String ctype, byte[] body) throws IOException {
            return exchange(method, u == null ? uri : u, "RTSP/1.0", h, ctype, body, false);
        }

        private synchronized Res exchange(String method, String u, String proto, Map<String, String> h, String ctype, byte[] body, boolean allowErr) throws IOException {
            StringBuilder b = new StringBuilder(method).append(' ').append(u).append(' ').append(proto).append("\r\n");
            b.append("CSeq: ").append(cseq++).append("\r\nDACP-ID: ").append(dacp).append("\r\nActive-Remote: ").append(remote)
             .append("\r\nClient-Instance: ").append(dacp).append("\r\nUser-Agent: AirPlay/550.10\r\n");
            if (h != null) for (Map.Entry<String, String> e : h.entrySet()) b.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            if (ctype != null) b.append("Content-Type: ").append(ctype).append("\r\n");
            b.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n\r\n");
            ByteArrayOutputStream m = new ByteArrayOutputStream();
            byte[] hb = b.toString().getBytes(StandardCharsets.UTF_8); m.write(hb, 0, hb.length);
            if (body != null) m.write(body, 0, body.length);
            out.write(m.toByteArray()); out.flush();
            String st = LanHttp.line(in);
            if (st == null) throw new IOException(method + ": link closed");
            Res r = new Res();
            String[] p = st.split(" ", 3);
            r.code = p.length > 1 ? Integer.parseInt(p[1].trim()) : 0;
            int len = 0;
            for (String l; (l = LanHttp.line(in)) != null && !l.isEmpty(); ) {
                int i = l.indexOf(':'); if (i <= 0) continue;
                String k = l.substring(0, i).trim().toLowerCase(Locale.ROOT), v = l.substring(i + 1).trim();
                r.h.put(k, v);
                if ("content-length".equals(k)) len = Integer.parseInt(v);
            }
            byte[] bd = new byte[len]; int got = 0;
            while (got < len) { int k = in.read(bd, got, len - got); if (k < 0) throw new IOException("cut short"); got += k; }
            r.body = bd;
            if (r.code >= 300 && !allowErr) throw new IOException(method + " " + u + " -> " + r.code);
            return r;
        }

        private void feedbackLoop() {
            long every = v2 ? 2000 : 25000;
            try {
                if (!v2 && exchangeSafe("POST", "/feedback") != 200) return;
                while (alive) { Thread.sleep(every); if (alive) exchangeSafe("POST", "/feedback"); }
            } catch (InterruptedException ignored) { }
        }

        private int exchangeSafe(String m, String u) { try { return exchange(m, u, "RTSP/1.0", null, null, null, true).code; } catch (Exception e) { return -1; } }

        /* ---- UDP: timing answers and sync packets ---- */

        private void timingLoop() {
            byte[] b = new byte[128];
            while (alive) {
                try {
                    DatagramPacket p = new DatagramPacket(b, b.length); timing.receive(p);
                    if (p.getLength() < 32 || (b[1] & 0x7F) != 0x52) continue;
                    long now = ntpNow();
                    byte[] r = new byte[32];
                    r[0] = b[0]; r[1] = (byte) 0xD3; r[2] = 0; r[3] = 7;
                    System.arraycopy(b, 24, r, 8, 8);    /* their send time = our reference time */
                    put64(r, 16, now); put64(r, 24, now);
                    timing.send(new DatagramPacket(r, r.length, p.getAddress(), p.getPort()));
                } catch (SocketTimeoutException ignored) { } catch (Exception e) { if (alive) Log.d(TAG, "timing " + e); }
            }
        }

        /** sync packets once a second, and answers to "send that packet again" */
        private void controlLoop() {
            byte[] b = new byte[64];
            long nextSync = 0; boolean firstSync = true;
            while (alive) {
                try {
                    long now = System.currentTimeMillis();
                    if (now >= nextSync && startNs != 0) { nextSync = now + 1000; sendSync(firstSync); firstSync = false; }
                    DatagramPacket p = new DatagramPacket(b, b.length); control.receive(p);
                    if (p.getLength() >= 8 && (b[1] & 0x7F) == 0x55) {
                        int lost = ((b[4] & 0xFF) << 8) | (b[5] & 0xFF), n = ((b[6] & 0xFF) << 8) | (b[7] & 0xFF);
                        for (int i = 0; i < n && i < 64; i++) {
                            byte[] pk; synchronized (backlog) { pk = backlog.get((lost + i) & 0xFFFF); }
                            if (pk == null) continue;
                            resends++;
                            byte[] r = new byte[4 + pk.length]; r[0] = (byte) 0x80; r[1] = (byte) 0xD6; r[2] = pk[2]; r[3] = pk[3];
                            System.arraycopy(pk, 0, r, 4, pk.length);
                            control.send(new DatagramPacket(r, r.length, p.getAddress(), p.getPort()));
                        }
                    }
                } catch (SocketTimeoutException ignored) { } catch (Exception e) { if (alive) Log.d(TAG, "control " + e); }
            }
        }

        private long rtp() { return (rtp0 + head + LATENCY) & 0xFFFFFFFFL; }

        private void sendSync(boolean firstSync) throws IOException {
            long h0 = head;
            long ntp = ntpOf(startNs + h0 * 1_000_000_000L / Pcm.RATE);
            byte[] s = new byte[20];
            s[0] = (byte) (firstSync ? 0x90 : 0x80); s[1] = (byte) 0xD4; s[2] = 0; s[3] = 7;
            put32(s, 4, (rtp0 + h0) & 0xFFFFFFFFL);
            put64(s, 8, ntp);
            put32(s, 16, (rtp0 + h0 + LATENCY) & 0xFFFFFFFFL);
            control.send(new DatagramPacket(s, s.length, host, controlPort));
        }

        /* ---- the stream ---- */

        private void stream() throws Exception {
            byte[] pcm = new byte[FPP * 4];
            startNs = System.nanoTime() - 1;
            long quietSince = 0, pausedAt = 0;
            while (alive) {
                if (!volSent) { volSent = true; int v = wantVol; if (v >= 0) try { rtsp("SET_PARAMETER", null, null, "text/parameters", ("volume: " + db(v) + "\r\n").getBytes(StandardCharsets.UTF_8)); } catch (Exception e) { Log.d(TAG, "volume " + e); } }
                if (flushPending) {
                    flushPending = false;
                    synchronized (backlog) { backlog.clear(); }
                    rtsp("FLUSH", null, hdr("Session", session, "RTP-Info", "seq=" + seq + ";rtptime=" + rtp()), null, null);
                    first = true;
                }
                Item it; boolean pz;
                synchronized (lock) { it = cur; pz = paused; }
                int n = 0;
                boolean silent = true;
                if (it != null && !pz && it.endAt < 0 && !it.failed) {
                    if (it.pcm == null) {
                        try { it.pcm = Pcm.Src.factory.open(it.url); if (it.dur <= 0) it.dur = it.pcm.duration(); if (it.pos0 > 0.2) it.pcm.seek(it.pos0); }
                        catch (Exception e) { Log.w(TAG, "open " + e); it.failed = true; }
                        startNs = System.nanoTime() - head * 1_000_000_000L / Pcm.RATE;   /* opening took time: keep pace from here */
                    }
                    if (it.pcm != null) {
                        n = it.pcm.read(pcm, FPP);
                        if (n > 0) { silent = false; if (it.headAt < 0) it.headAt = head; }
                        if (n < FPP) {
                            synchronized (lock) {
                                if (it.headAt < 0) it.headAt = head;
                                it.endAt = head + n;
                                try { it.pcm.close(); } catch (Exception ignored) { }
                                it.pcm = null;
                                Item q = nxt;
                                /* the queued sound follows at once, in this same packet */
                                if (q != null && cur == it && q.pcm != null) {
                                    int m = q.pcm.read(scratch, FPP - n);
                                    if (m > 0) { System.arraycopy(scratch, 0, pcm, n * 4, m * 4); q.headAt = head + n; n += m; silent = false; }
                                    prev = it; cur = q; nxt = null;
                                } else if (q != null && cur == it) { prev = it; cur = q; nxt = null; }   /* not open yet: it starts on the next packet */
                            }
                        }
                    }
                }
                if (pz) {   /* paused: nothing sent, the speaker's buffer was flushed; let go after 10 minutes */
                    if (pausedAt == 0) pausedAt = System.currentTimeMillis(); else if (System.currentTimeMillis() - pausedAt > 10 * 60000) break;
                    Thread.sleep(20); continue; }
                pausedAt = 0;
                if (n < FPP) java.util.Arrays.fill(pcm, n * 4, FPP * 4, (byte) 0);
                send(pcm);
                head += FPP;
                Item c2 = cur;
                boolean busy = c2 != null && (c2.endAt < 0 || head - LATENCY < c2.endAt);
                if (busy || !silent) quietSince = 0; else if (quietSince == 0) quietSince = System.currentTimeMillis(); else if (System.currentTimeMillis() - quietSince > 15000) break;
                /* real time: sleep until this packet is due */
                long due = startNs + (head - AHEAD) * 1_000_000_000L / Pcm.RATE, wait = due - System.nanoTime();
                if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                else if (wait < -250_000_000L) lates++;
                if (wait < -500_000_000L) startNs = System.nanoTime() - (head - AHEAD) * 1_000_000_000L / Pcm.RATE;   /* far behind (the frame was busy): don't rush */
            }
        }

        private final byte[] scratch = new byte[FPP * 4];
        private boolean held;
        private volatile int resends, lates;

        private void send(byte[] pcm) throws Exception {
            if (alac) pcm = alacRaw(pcm, FPP);
            byte[] hd = new byte[12];
            hd[0] = (byte) 0x80; hd[1] = (byte) (first ? 0xE0 : 0x60);
            hd[2] = (byte) (seq >> 8); hd[3] = (byte) seq;
            put32(hd, 4, rtp()); put32(hd, 8, ssrc);
            first = false;
            byte[] pk;
            if (v2) {
                long c = actr++;
                byte[] e = Hap.seal(aead, shk, c, java.util.Arrays.copyOfRange(hd, 4, 12), pcm, 0, pcm.length);
                pk = new byte[12 + e.length + 8];
                System.arraycopy(hd, 0, pk, 0, 12); System.arraycopy(e, 0, pk, 12, e.length);
                System.arraycopy(Hap.nonce(c), 4, pk, 12 + e.length, 8);
            } else {
                pk = new byte[12 + pcm.length];
                System.arraycopy(hd, 0, pk, 0, 12); System.arraycopy(pcm, 0, pk, 12, pcm.length);
            }
            audio.send(new DatagramPacket(pk, pk.length, host, dataPort));
            synchronized (backlog) { backlog.put(seq, pk); }
            seq = (seq + 1) & 0xFFFF;
        }

        void close() {
            if (closed) return;
            closed = true;
            synchronized (lock) { lock.notifyAll(); }
            new Thread(this::shut, "airplay-close").start();
        }

        private boolean shut;
        private synchronized void shut() {
            alive = false;
            if (shut) return; shut = true;
            try { if (sock != null && !sock.isClosed()) exchange("TEARDOWN", uri, "RTSP/1.0", hdr("Session", session), null, null, true); } catch (Exception ignored) { }
            try { if (sock != null) sock.close(); } catch (Exception ignored) { }
            try { if (events != null) events.close(); } catch (Exception ignored) { }
            if (audio != null) audio.close(); if (control != null) control.close(); if (timing != null) timing.close();
            Item a = cur, b = nxt;
            if (a != null && a.pcm != null) a.pcm.close();
            if (b != null && b.pcm != null) b.pcm.close();
        }
    }

    /** one uncompressed ALAC frame: a 55-bit header (stereo, has size, not compressed, the frame count), then the samples
        as they are, 16 bits each, most significant first */
    static byte[] alacRaw(byte[] be, int frames) {
        byte[] o = new byte[(55 + frames * 32 + 7) / 8];
        long acc = 0; int bits = 0, p = 0;
        long[][] head = { { 1, 3 }, { 0, 4 }, { 0, 8 }, { 0, 4 }, { 1, 1 }, { 0, 2 }, { 1, 1 }, { frames & 0xFFFFFFFFL, 32 } };
        for (long[] f : head) { acc = (acc << f[1]) | f[0]; bits += (int) f[1]; while (bits >= 8) { o[p++] = (byte) (acc >>> (bits - 8)); bits -= 8; } }
        for (int i = 0; i < frames * 4; i++) { acc = (acc << 8) | (be[i] & 0xFF); bits += 8; while (bits >= 8) { o[p++] = (byte) (acc >>> (bits - 8)); bits -= 8; } }
        if (bits > 0) o[p] = (byte) (acc << (8 - bits));
        return o;
    }

    /* ---------------- NTP time ---------------- */

    private static final long NTP_EPOCH = 0x83AA7E80L;   /* 1900 to 1970, seconds */
    private static final long WALL0 = System.currentTimeMillis() * 1_000_000L - System.nanoTime();

    static long ntpNow() { return ntpOf(System.nanoTime()); }

    /** an instant on System.nanoTime's clock, as 32.32 NTP time */
    static long ntpOf(long nano) {
        long wall = WALL0 + nano;   /* ns since 1970 */
        long sec = wall / 1_000_000_000L, ns = wall % 1_000_000_000L;
        return ((sec + NTP_EPOCH) << 32) | ((ns << 32) / 1_000_000_000L);
    }

    private static void put32(byte[] b, int at, long v) { b[at] = (byte) (v >>> 24); b[at + 1] = (byte) (v >>> 16); b[at + 2] = (byte) (v >>> 8); b[at + 3] = (byte) v; }
    private static void put64(byte[] b, int at, long v) { put32(b, at, v >>> 32); put32(b, at + 4, v); }
}
