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

    TvOut(Context c, SharedPreferences p) { ctx = c.getApplicationContext(); prefs = p; brands = new TvBrands(c, p); }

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
        if (t.id.equals(prefs.getString("tvId", ""))) prefs.edit().putString("tvHost", t.host).apply();
    }

    /** {scanning, found: [{id, name}], tv: {id, name} | null, pair: idle|busy|code|ok|bad|fail, who} */
    String list() {
        JSONObject o = new JSONObject();
        try {
            JSONArray a = new JSONArray();
            for (Tv t : tvs.values()) a.put(new JSONObject().put("id", t.id).put("name", t.name).put("brand", "Google TV"));
            for (TvBrands.Tv t : brands.found.values()) a.put(new JSONObject().put("id", t.id).put("name", t.name).put("brand", TvBrands.brand(t.kind)));
            o.put("scanning", scanning || brands.scanning).put("found", a).put("pair", pairState).put("who", pairWho);
            String id = prefs.getString("tvId", "");
            o.put("tv", id.isEmpty() ? JSONObject.NULL : new JSONObject().put("id", id).put("name", prefs.getString("tvName", id)).put("brand", TvBrands.brand(prefs.getString("tvKind", ""))));
        } catch (Exception ignored) { }
        return o.toString();
    }

    void forget() { closeRemote(); prefs.edit().remove("tvId").remove("tvName").remove("tvHost").remove("tvKind").remove("tvToken").apply(); }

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
                if ("ok".equals(st)) { closeRemote(); prefs.edit().putString("tvId", b.id).putString("tvName", b.name).putString("tvHost", b.host).putString("tvKind", b.kind).putString("tvToken", tok == null ? "" : tok).apply(); Log.i(TAG, "paired with " + b.name + " (" + b.kind + ")"); }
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
                prefs.edit().putString("tvId", pairWho).putString("tvName", pairWho).putString("tvHost", t != null ? t.host : prefs.getString("tvHost", "")).remove("tvKind").remove("tvToken").apply();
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

    /* ---------------- remote (port 6466) ---------------- */

    private SSLSocket rs;
    private volatile boolean active;
    private final Runnable idle = this::closeRemote;

    synchronized void closeRemote() {
        try { if (rs != null) rs.close(); } catch (Exception ignored) { }
        rs = null; active = false;
    }

    /** Connects (if it isn't) and waits up to 6 s for the TV's hello. */
    private boolean ready() {
        synchronized (this) { if (rs != null && active) return true; }
        String host = prefs.getString("tvHost", "");
        if (host.isEmpty()) return false;
        try {
            final SSLSocket s = open(host, 6466);
            s.setSoTimeout(0);
            synchronized (this) { closeRemote(); rs = s; }
            Thread rd = new Thread(() -> loop(s)); rd.setDaemon(true); rd.start();
            for (int i = 0; i < 60 && !active; i++) Thread.sleep(100);
            return active;
        } catch (Exception e) {
            Log.w(TAG, "remote: " + e);
            scan();   /* it may have a new address: look again, so the next press finds it */
            return false;
        }
    }

    private void loop(SSLSocket s) {
        try {
            InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream();
            while (true) {
                Map<Integer, Object> m = parse(read(in));
                if (m.containsKey(1)) {   /* remote_configure: answer with ours */
                    byte[] info = msg(1, "Salah OS", 2, "Salah OS", 3, 1, 4, "1", 5, "com.paltech.salahos", 6, "1.0");
                    synchronized (this) { send(out, msg(1, msg(1, 622, 2, info))); }
                } else if (m.containsKey(2)) {   /* remote_set_active */
                    synchronized (this) { send(out, msg(2, msg(1, 622))); }
                    active = true;
                } else if (m.containsKey(8)) {   /* ping: answer with its number */
                    Map<Integer, Object> p = parse((byte[]) m.get(8));
                    Object v = p.get(1);
                    synchronized (this) { send(out, msg(9, msg(1, v == null ? 0L : (Long) v))); }
                } else if (m.containsKey(3)) { Log.w(TAG, "the TV answered with an error"); }
            }
        } catch (Exception e) {
            synchronized (this) { if (rs == s) { rs = null; active = false; } }
        }
    }

    /** One key press on the paired TV (KEY_PAUSE or KEY_PLAY). Runs off the main thread; true when sent. */
    boolean key(int code) {
        String kind = prefs.getString("tvKind", "");
        if (!kind.isEmpty()) return brands.key(kind, prefs.getString("tvHost", ""), code == KEY_PAUSE);
        if (!ready()) return false;
        try {
            synchronized (this) { if (rs == null) return false; send(rs.getOutputStream(), msg(10, msg(1, code, 2, 3))); }   /* direction SHORT */
            Log.i(TAG, "key " + code);
            h.removeCallbacks(idle); h.postDelayed(idle, 5 * 60000);   /* keep the link a few minutes, for the press after */
            return true;
        } catch (Exception e) { Log.w(TAG, "key: " + e); closeRemote(); return false; }
    }

    static String model() { return Build.MODEL; }
}
