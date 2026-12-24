package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayDeque;
import java.util.Calendar;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

/**
 * Pause the TV while the adhan or the adhkar plays (Settings, Adhan & adhkar, Play on, Pause the TV).
 * Google TV and Android TV first: they take remote presses from apps on the same Wi-Fi with Google's
 * "Android TV Remote" protocol v2, the one the Google TV phone app uses. Nothing is installed on the TV.
 *
 * - Found over mDNS (_androidtvremote2._tcp).
 * - Paired once (port 6467, TLS with this frame's own certificate): the TV shows a 6-character code, the owner types
 *   it on the frame, and both sides prove they saw it (a SHA-256 over both certificates' RSA keys and the code). The TV
 *   then trusts this frame's certificate, which lives in the Android keystore and never leaves the frame.
 * - Remote (port 6466, the same TLS): after the TV's hello (configure, set active) a key press is one message:
 *   MEDIA_PAUSE, or MEDIA_PLAY to carry on afterwards. The link stays open (pings answered) a few minutes, then closes.
 *   A key press wakes a sleeping TV (seen in a Google TV Streamer's own log, Dec 2026), so none is sent unless the TV
 *   says it is on: it does as the link opens and again on every change (remote_start).
 *   A pause also ends the TV's screensaver, and YouTube then plays the video that was paused (Dean's Google TV Streamer,
 *   23 Dec 2026), so none is sent while the screensaver is on either (see resting).
 * Messages are protobufs, encoded here by hand (as in CastOut), each with its length as a varint in front.
 */
class TvOut {
    private static final String TAG = "SalahTv";
    private static final String TYPE = "_androidtvremote2._tcp";
    private static final String ALIAS = "salahos-tv-remote";
    static final int KEY_PLAY = 126, KEY_PAUSE = 127;

    static final class Tv { String id, name, host; long seen; }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<String, Tv> tvs = new ConcurrentHashMap<>();
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;
    private WifiManager.MulticastLock mlock;
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private boolean resolving;
    private volatile boolean scanning;

    /* pairing: idle | busy (asking the TV) | code (the TV shows the code) | ok | bad (wrong code) | fail */
    private volatile String pairState = "idle", pairWho = "";
    private SSLSocket pairSock;
    private X509Certificate pairServer;

    /* Roku, Samsung and LG (TvBrands); Google TV and Android TV are this class's own */
    private final TvBrands brands;

    TvOut(Context c, SharedPreferences p) { ctx = c.getApplicationContext(); prefs = p; brands = new TvBrands(c, p); brands.onMove = this::moved; }

    /* ---------------- the paired TVs: prefs "tvs", [{id, name, host, kind, token, on}] ---------------- */

    /** The paired TVs; an older frame's single TV (tvId, tvName, tvHost, tvKind, tvToken) comes over once. */
    private synchronized JSONArray paired() {
        try {
            String j = prefs.getString("tvs", null);
            if (j != null) return new JSONArray(j);
            JSONArray a = new JSONArray();
            String id = prefs.getString("tvId", "");
            if (!id.isEmpty()) a.put(new JSONObject().put("id", id).put("name", prefs.getString("tvName", id)).put("host", prefs.getString("tvHost", ""))
                    .put("kind", prefs.getString("tvKind", "")).put("token", prefs.getString("tvToken", "")).put("on", true));
            prefs.edit().putString("tvs", a.toString()).remove("tvId").remove("tvName").remove("tvHost").remove("tvKind").remove("tvToken").apply();
            return a;
        } catch (Exception e) { return new JSONArray(); }
    }

    private synchronized void keep(JSONArray a) { prefs.edit().putString("tvs", a.toString()).apply(); }

    /** Adds a newly paired TV (or replaces it, when paired again), switched on. */
    private synchronized void add(String id, String name, String host, String kind, String token) {
        JSONArray a = paired(), b = new JSONArray();
        try {
            for (int i = 0; i < a.length(); i++) { JSONObject t = a.getJSONObject(i); if (!id.equals(t.optString("id"))) b.put(t); }
            b.put(new JSONObject().put("id", id).put("name", name).put("host", host).put("kind", kind).put("token", token == null ? "" : token).put("on", true));
        } catch (Exception ignored) { }
        keep(b);
    }

    /** A paired TV answered from an address: keep it, so its key press finds it. */
    private synchronized void moved(String id, String host) {
        JSONArray a = paired();
        for (int i = 0; i < a.length(); i++) {
            JSONObject t = a.optJSONObject(i);
            if (t != null && id.equals(t.optString("id")) && !host.equals(t.optString("host"))) { try { t.put("host", host); } catch (Exception ignored) { } keep(a); return; }
        }
    }

    /** Switches one paired TV on (paused with the others) or off (left alone). */
    synchronized void turn(String id, boolean on) {
        JSONArray a = paired();
        for (int i = 0; i < a.length(); i++) { JSONObject t = a.optJSONObject(i); if (t != null && id.equals(t.optString("id"))) try { t.put("on", on); } catch (Exception ignored) { } }
        keep(a);
    }

    /* ---------------- finding TVs (20 s at a time, like CastOut) ---------------- */

    private final Runnable stopScan = this::stopScan;

    synchronized void stopScan() {
        try { if (disc != null && nsd != null) nsd.stopServiceDiscovery(disc); } catch (Exception ignored) { }
        disc = null; scanning = false;
        try { if (mlock != null && mlock.isHeld()) mlock.release(); } catch (Exception ignored) { }
        mlock = null;
    }

    synchronized void scan() {
        brands.scan();
        h.removeCallbacks(stopScan); h.postDelayed(stopScan, 20000);
        try {
            if (nsd == null) nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
            if (disc != null) return;
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null && mlock == null) { mlock = wm.createMulticastLock("salahos-tv"); mlock.setReferenceCounted(false); mlock.acquire(); }
            disc = new NsdManager.DiscoveryListener() {
                @Override public void onStartDiscoveryFailed(String t, int e) { Log.w(TAG, "discovery failed " + e); synchronized (TvOut.this) { disc = null; scanning = false; } }
                @Override public void onStopDiscoveryFailed(String t, int e) { }
                @Override public void onDiscoveryStarted(String t) { }
                @Override public void onDiscoveryStopped(String t) { }
                @Override public void onServiceFound(NsdServiceInfo s) { synchronized (toResolve) { toResolve.add(s); } next(); }
                @Override public void onServiceLost(NsdServiceInfo s) { }
            };
            scanning = true;
            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) { Log.w(TAG, "scan", e); disc = null; scanning = false; }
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
        Tv t = new Tv();
        t.name = i.getServiceName(); t.id = t.name; t.host = i.getHost().getHostAddress(); t.seen = System.currentTimeMillis();
        tvs.put(t.id, t);
        /* the paired TV moved to a new address: follow it */
        moved(t.id, t.host);
    }

    /** {scanning, found: [{id, name, brand}], tvs: [{id, name, brand, on}], tv: the first of them | null, pair: idle|busy|code|allow|ok|bad|fail, who} */
    String list() {
        JSONObject o = new JSONObject();
        try {
            JSONArray a = new JSONArray();
            for (Tv t : tvs.values()) a.put(new JSONObject().put("id", t.id).put("name", t.name).put("brand", "Google TV"));
            for (TvBrands.Tv t : brands.found.values()) a.put(new JSONObject().put("id", t.id).put("name", t.name).put("brand", TvBrands.brand(t.kind)));
            o.put("scanning", scanning || brands.scanning).put("found", a).put("pair", pairState).put("who", pairWho);
            JSONArray p = paired(), mine = new JSONArray();
            for (int i = 0; i < p.length(); i++) {
                JSONObject t = p.getJSONObject(i);
                mine.put(new JSONObject().put("id", t.optString("id")).put("name", t.optString("name")).put("brand", TvBrands.brand(t.optString("kind"))).put("on", t.optBoolean("on", true)));
            }
            o.put("tvs", mine).put("tv", mine.length() > 0 ? mine.get(0) : JSONObject.NULL);
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** Forgets every paired TV. */
    void forget() { closeAll(); synchronized (this) { keep(new JSONArray()); } }

    /** Forgets one paired TV. */
    void forget(String id) {
        String host = "";
        synchronized (this) {
            JSONArray a = paired(), b = new JSONArray();
            for (int i = 0; i < a.length(); i++) { JSONObject t = a.optJSONObject(i); if (t == null) continue; if (id.equals(t.optString("id"))) host = t.optString("host"); else b.put(t); }
            keep(b);
        }
        if (!host.isEmpty()) closeRemote(host);
    }

    /* ---------------- this frame's certificate (Android keystore; made once) ---------------- */

    private static KeyStore ks() throws Exception { KeyStore k = KeyStore.getInstance("AndroidKeyStore"); k.load(null); return k; }

    private static synchronized void ensureKey() throws Exception {
        KeyStore k = ks();
        if (k.containsAlias(ALIAS)) return;
        Calendar from = Calendar.getInstance(), to = Calendar.getInstance(); from.add(Calendar.DAY_OF_YEAR, -1); to.add(Calendar.YEAR, 30);
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
        g.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(2048)
                .setCertificateSubject(new X500Principal("CN=atvremote/salahos, O=Salah OS"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(from.getTime()).setCertificateNotAfter(to.getTime())
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE, KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                .build());
        g.generateKeyPair();
    }

    private static X509Certificate mine() throws Exception { return (X509Certificate) ks().getCertificate(ALIAS); }

    private static SSLSocket open(String host, int port) throws Exception {
        ensureKey();
        final KeyStore k = ks();
        final java.security.PrivateKey key = (java.security.PrivateKey) k.getKey(ALIAS, null);
        final X509Certificate[] chain = { (X509Certificate) k.getCertificate(ALIAS) };
        javax.net.ssl.KeyManager[] km = { new javax.net.ssl.X509KeyManager() {   /* always this frame's own key */
            public String[] getClientAliases(String t, java.security.Principal[] i) { return new String[] { ALIAS }; }
            public String chooseClientAlias(String[] t, java.security.Principal[] i, java.net.Socket s) { return ALIAS; }
            public String[] getServerAliases(String t, java.security.Principal[] i) { return null; }
            public String chooseServerAlias(String t, java.security.Principal[] i, java.net.Socket s) { return null; }
            public X509Certificate[] getCertificateChain(String a) { return chain; }
            public java.security.PrivateKey getPrivateKey(String a) { return key; } } };
        TrustManager[] any = { new X509TrustManager() {   /* a TV's certificate is its own, self-made: pairing is what proves it */
            public void checkClientTrusted(X509Certificate[] c, String a) { }
            public void checkServerTrusted(X509Certificate[] c, String a) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; } } };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(km, any, null);
        SSLSocket s = (SSLSocket) sc.getSocketFactory().createSocket();
        s.connect(new InetSocketAddress(host, port), 5000);
        s.setSoTimeout(15000);
        s.startHandshake();
        return s;
    }

    /* ---------------- protobuf, by hand ---------------- */

    private static void varint(ByteArrayOutputStream o, long v) { while ((v & ~0x7FL) != 0) { o.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; } o.write((int) v); }
    private static void fInt(ByteArrayOutputStream o, int f, long v) { varint(o, (long) f << 3); varint(o, v); }
    private static void fBytes(ByteArrayOutputStream o, int f, byte[] b) { varint(o, ((long) f << 3) | 2); varint(o, b.length); o.write(b, 0, b.length); }
    private static void fStr(ByteArrayOutputStream o, int f, String s) { fBytes(o, f, s.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] msg(Object... kv) {   /* field, value pairs: Integer/Long = varint, String, byte[] = embedded */
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (int i = 0; i < kv.length; i += 2) {
            int f = (Integer) kv[i]; Object v = kv[i + 1];
            if (v instanceof Integer) fInt(o, f, (Integer) v); else if (v instanceof Long) fInt(o, f, (Long) v);
            else if (v instanceof String) fStr(o, f, (String) v); else fBytes(o, f, (byte[]) v);
        }
        return o.toByteArray();
    }

    private static void send(OutputStream out, byte[] m) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); varint(o, m.length); o.write(m, 0, m.length);
        out.write(o.toByteArray()); out.flush();
    }

    private static long readVarint(InputStream in) throws IOException {
        long v = 0; int s = 0;
        while (true) { int b = in.read(); if (b < 0) throw new IOException("closed"); v |= (long) (b & 0x7F) << s; if ((b & 0x80) == 0) return v; s += 7; if (s > 63) throw new IOException("varint"); }
    }

    private static byte[] read(InputStream in) throws IOException {
        int n = (int) readVarint(in); if (n < 0 || n > 65536) throw new IOException("size " + n);
        byte[] b = new byte[n]; int r = 0;
        while (r < n) { int k = in.read(b, r, n - r); if (k < 0) throw new IOException("closed"); r += k; }
        return b;
    }

    /** the top-level fields of a message: field number -> value (Long for varints, byte[] for the rest; last wins) */
    private static Map<Integer, Object> parse(byte[] b) {
        Map<Integer, Object> m = new java.util.HashMap<>();
        java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(b);
        try {
            while (in.available() > 0) {
                long key = readVarint(in); int f = (int) (key >>> 3), w = (int) (key & 7);
                if (w == 0) m.put(f, readVarint(in));
                else if (w == 2) { int n = (int) readVarint(in); byte[] v = new byte[n]; if (in.read(v, 0, n) != n && n > 0) break; m.put(f, v); }
                else if (w == 5) { in.skip(4); } else if (w == 1) { in.skip(8); } else break;
            }
        } catch (IOException ignored) { }
        return m;
    }

    /* ---------------- pairing (port 6467) ---------------- */

    private static byte[] pairing(int field, byte[] body) { return msg(1, 2, 2, 200, field, body); }   /* protocol_version 2, status OK */

    private static boolean okStatus(Map<Integer, Object> m) { Object s = m.get(2); return s == null || ((Long) s) == 200L; }

    /** Ask a TV to pair: it shows a code (pair state "code"), which tvCode() then sends. */
    void pair(final String id) {
        final TvBrands.Tv b = brands.found.get(id);
        if (b != null) {   /* Roku answers at once; Samsung and LG ask on the TV: "allow" while they wait */
            closePair(); pairState = "busy"; pairWho = b.name;
            brands.pair(b, (st, tok) -> {
                if ("ok".equals(st)) { add(b.id, b.name, b.host, b.kind, tok); Log.i(TAG, "paired with " + b.name + " (" + b.kind + ")"); }
                pairState = st;
            });
            return;
        }
        final Tv t = tvs.get(id);
        if (t == null) { pairState = "fail"; return; }
        closePair(); pairState = "busy"; pairWho = t.name;
        new Thread(() -> {
            try {
                SSLSocket s = open(t.host, 6467);
                s.setSoTimeout(120000);   /* the owner has two minutes to type the code */
                OutputStream out = s.getOutputStream(); InputStream in = s.getInputStream();
                byte[] enc = msg(1, 3, 2, 6);   /* hexadecimal, 6 symbols */
                send(out, pairing(10, msg(1, "atvremote", 2, "Salah OS")));
                if (!okStatus(parse(read(in)))) throw new IOException("request refused");
                send(out, pairing(20, msg(1, enc, 3, 1)));   /* we type the code (input role) */
                if (!okStatus(parse(read(in)))) throw new IOException("options refused");
                send(out, pairing(30, msg(1, enc, 2, 1)));
                if (!okStatus(parse(read(in)))) throw new IOException("configuration refused");
                Certificate[] pc = s.getSession().getPeerCertificates();
                synchronized (this) { pairSock = s; pairServer = (X509Certificate) pc[0]; }
                pairState = "code";
                Log.i(TAG, "pairing: the TV shows its code");
            } catch (Exception e) { Log.w(TAG, "pair: " + e); pairState = "fail"; closePair(); }
        }).start();
    }

    private static byte[] hex(String s) { if (s.length() % 2 == 1) s = "0" + s; byte[] b = new byte[s.length() / 2]; for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16); return b; }

    /** The code the TV shows (6 hex characters). Right, the TV is paired and becomes the one to pause. */
    void code(final String raw) {
        final String c = raw == null ? "" : raw.trim().toUpperCase().replaceAll("[^0-9A-F]", "");
        new Thread(() -> {
            SSLSocket s; X509Certificate srv;
            synchronized (this) { s = pairSock; srv = pairServer; }
            if (s == null || c.length() != 6) { pairState = "bad"; return; }
            try {
                RSAPublicKey me = (RSAPublicKey) mine().getPublicKey(), tv = (RSAPublicKey) srv.getPublicKey();
                MessageDigest d = MessageDigest.getInstance("SHA-256");
                d.update(hex(me.getModulus().toString(16))); d.update(hex(me.getPublicExponent().toString(16)));
                d.update(hex(tv.getModulus().toString(16))); d.update(hex(tv.getPublicExponent().toString(16)));
                d.update(hex(c.substring(2)));
                byte[] hash = d.digest();
                if ((hash[0] & 0xFF) != Integer.parseInt(c.substring(0, 2), 16)) { pairState = "bad"; return; }   /* a typo: the TV keeps its code up */
                send(s.getOutputStream(), pairing(40, msg(1, hash)));
                Map<Integer, Object> r = parse(read(s.getInputStream()));
                if (!okStatus(r)) { pairState = "bad"; return; }
                Tv t = tvs.get(pairWho);
                closeRemote(t != null ? t.host : "");
                add(pairWho, pairWho, t != null ? t.host : "", "", "");
                pairState = "ok";
                Log.i(TAG, "paired with " + pairWho);
            } catch (Exception e) { Log.w(TAG, "code: " + e); pairState = "fail"; }
            closePair();
        }).start();
    }

    synchronized void closePair() {
        try { if (pairSock != null) pairSock.close(); } catch (Exception ignored) { }
        pairSock = null; pairServer = null;
    }

    void cancelPair() { closePair(); pairState = "idle"; }

    /* ---------------- remote (port 6466), one link per Google TV ---------------- */

    private static final class Link { SSLSocket s; volatile boolean active; volatile Boolean on; /* the TV's word; null = not said yet */ volatile String app; /* the app in front, as the TV last said */ Runnable idle; }
    private final Map<String, Link> links = new ConcurrentHashMap<>();

    void closeRemote(String host) {
        Link l = links.remove(host);
        if (l == null) return;
        if (l.idle != null) h.removeCallbacks(l.idle);
        try { if (l.s != null) l.s.close(); } catch (Exception ignored) { }
        l.active = false;
    }

    void closeAll() { for (String k : links.keySet()) closeRemote(k); }

    /** Connects to this TV (if it isn't) and waits up to 6 s for its hello. */
    private Link ready(String host) {
        Link l = links.get(host);
        if (l != null && l.active) return l;
        if (host.isEmpty()) return null;
        try {
            final SSLSocket s = open(host, 6466);
            s.setSoTimeout(0);
            closeRemote(host);
            final Link n = new Link(); n.s = s;
            links.put(host, n);
            Thread rd = new Thread(() -> loop(host, n)); rd.setDaemon(true); rd.start();
            for (int i = 0; i < 60 && !n.active; i++) Thread.sleep(100);
            return n.active ? n : null;
        } catch (Exception e) {
            Log.w(TAG, "remote " + host + ": " + e);
            scan();   /* it may have a new address: look again, so the next press finds it */
            return null;
        }
    }

    private void loop(String host, Link l) {
        try {
            InputStream in = l.s.getInputStream(); OutputStream out = l.s.getOutputStream();
            while (true) {
                Map<Integer, Object> m = parse(read(in));
                if (m.containsKey(1)) {   /* remote_configure: answer with ours */
                    byte[] info = msg(1, "Salah OS", 2, "Salah OS", 3, 1, 4, "1", 5, "com.paltech.salahos", 6, "1.0");
                    synchronized (l) { send(out, msg(1, msg(1, 622, 2, info))); }
                } else if (m.containsKey(2)) {   /* remote_set_active */
                    synchronized (l) { send(out, msg(2, msg(1, 622))); }
                    l.active = true;
                } else if (m.containsKey(40)) {   /* remote_start: is the TV on (a false is left out of the message) */
                    Object v = m.get(40) instanceof byte[] ? parse((byte[]) m.get(40)).get(1) : null;
                    l.on = v instanceof Long && (Long) v != 0;
                } else if (m.containsKey(20)) {   /* remote_ime_key_inject: carries the app in front (app_info 1, app_package 12) */
                    Object a = m.get(20) instanceof byte[] ? parse((byte[]) m.get(20)).get(1) : null;
                    Object n = a instanceof byte[] ? parse((byte[]) a).get(12) : null;
                    if (n instanceof byte[]) { String s = new String((byte[]) n, StandardCharsets.UTF_8); if (!s.equals(l.app)) Log.i(TAG, "in front: " + s); l.app = s; }
                } else if (m.containsKey(8)) {   /* ping: answer with its number */
                    Map<Integer, Object> p = parse((byte[]) m.get(8));
                    Object v = p.get(1);
                    synchronized (l) { send(out, msg(9, msg(1, v == null ? 0L : (Long) v))); }
                } else if (m.containsKey(3)) { Log.w(TAG, "the TV answered with an error"); }
            }
        } catch (Exception e) {
            l.active = false;
            links.remove(host, l);
        }
    }

    /* TVs that got no pause, so get no play after it: the one the adhan itself was cast to (a pause would stop the adhan),
       and any that was off */
    private final java.util.Set<String> spared = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /** One key press (KEY_PAUSE or KEY_PLAY) on every paired TV that is switched on, all at once, but the one at castHost
        (our sound plays there; null = none). Off the main thread; true when any took it. */
    boolean key(int code, String castHost) {
        JSONArray a = paired();
        java.util.List<Thread> ts = new java.util.ArrayList<>();
        final boolean[] any = { false };
        for (int i = 0; i < a.length(); i++) {
            final JSONObject t = a.optJSONObject(i);
            if (t == null || !t.optBoolean("on", true)) continue;
            String id = t.optString("id");
            if (code == KEY_PAUSE) { if (castHost != null && castHost.equals(t.optString("host"))) { spared.add(id); continue; } spared.remove(id); }
            else if (spared.remove(id)) continue;
            Thread th = new Thread(() -> { if (keyOne(t, code)) synchronized (any) { any[0] = true; } });
            th.start(); ts.add(th);
        }
        for (Thread th : ts) try { th.join(15000); } catch (InterruptedException ignored) { }
        return any[0];
    }

    /** Is the TV on its screensaver? Nothing plays then, and a key would end it. Either the TV names the screensaver as the
        app in front, or it still names YouTube there while its Cast status lists no app: YouTube is always listed while it
        shows, and leaves the list as the screensaver starts. Other apps may never be listed, so for them that says nothing. */
    private static boolean resting(String host, Link l) {
        String a = l.app == null ? "" : l.app.toLowerCase(java.util.Locale.ROOT);
        if (a.contains("dream") || a.contains("screensaver") || a.contains("backdrop")) return true;
        int n = CastOut.appsAt(host);
        Log.i(TAG, "in front: " + (a.isEmpty() ? "not said" : a) + ", apps on Cast: " + (n < 0 ? "not said" : n));
        return n == 0 && a.startsWith("com.google.android.youtube.tv");
    }

    private boolean keyOne(JSONObject t, int code) {
        String kind = t.optString("kind"), host = t.optString("host"), id = t.optString("id");
        if (!kind.isEmpty()) {
            String[] tok = { t.optString("token") };
            boolean ok = brands.key(kind, host, tok, code == KEY_PAUSE);
            if (!tok[0].equals(t.optString("token"))) token(id, tok[0]);
            return ok;
        }
        Link l = ready(host);
        if (l == null) return false;
        try {
            for (int i = 0; i < 30 && l.on == null; i++) Thread.sleep(100);
            if (!Boolean.TRUE.equals(l.on)) {   /* off, or it didn't say: a key would turn it on. Nor a play after a pause that wasn't sent */
                Log.i(TAG, id + (l.on == null ? " didn't say if it is on" : " is off") + ": no key");
                if (code == KEY_PAUSE) spared.add(id);
                closeRemote(host);
                return false;
            }
            if (code == KEY_PAUSE && resting(host, l)) {
                Log.i(TAG, id + " shows its screensaver: no key");
                spared.add(id);
                return false;
            }
            synchronized (l) { send(l.s.getOutputStream(), msg(10, msg(1, code, 2, 3))); }   /* direction SHORT */
            Log.i(TAG, "key " + code + " to " + id);
            if (l.idle != null) h.removeCallbacks(l.idle);
            l.idle = () -> closeRemote(host);
            h.postDelayed(l.idle, 5 * 60000);   /* keep the link a few minutes, for the press after */
            return true;
        } catch (Exception e) { Log.w(TAG, "key: " + e); closeRemote(host); return false; }
    }

    /** A Samsung gave a new token: keep it with that TV. */
    private synchronized void token(String id, String tok) {
        JSONArray a = paired();
        for (int i = 0; i < a.length(); i++) { JSONObject t = a.optJSONObject(i); if (t != null && id.equals(t.optString("id"))) try { t.put("token", tok); } catch (Exception ignored) { } }
        keep(a);
    }

    static String model() { return Build.MODEL; }
}
