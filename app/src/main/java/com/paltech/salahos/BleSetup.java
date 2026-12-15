package com.paltech.salahos;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Setup over Bluetooth (claude/mwe-ble-setup-design.md): while a frame has never been on Wi-Fi it advertises
 * "Salah OS Setup", and a phone (Android Chrome, Web Bluetooth: app.salahos.com/ble) hands it the Wi-Fi over a
 * single read/write characteristic carrying JSON.
 *
 *   phone → {t:"hello"}                 frame → {t:"info", v:2, name, pub, nonce, nets:[{s, sec, lvl}]}   (a new key pair each time)
 *   phone → {t:"pair", pub}             frame → {t:"status", state:"compare"}   both ends derive the same 6 figures and show them
 *   phone → {t:"match", ok}             frame → {t:"status", state:"matched"}   (ok false: back to the QR, a new code next time)
 *   phone → {t:"wifi", iv, ct}          frame → {t:"status", state:"joining" | "joined" (+ pair) | "failed"}
 *
 * Numeric comparison, as Bluetooth's own pairing and the Nest Hub do it: ECDH P-256 → HKDF-SHA256 (salt nonce;
 * "salahos-ble-v2|key" → the AES-256-GCM key, "salahos-ble-v2|code" → 4 bytes → 6 figures). The buyer sees the same
 * figures on the frame and the phone and taps Yes; a phone in the middle would get different figures. Nothing secret
 * goes in the clear, and a frame that's set up advertises nothing.
 */
final class BleSetup {
    static final java.util.UUID SERVICE = java.util.UUID.fromString("5a1a0001-5a1a-4f53-9a00-5a1a05000001");
    static final java.util.UUID CHAR = java.util.UUID.fromString("5a1a0002-5a1a-4f53-9a00-5a1a05000001");
    private static final String T = "SalahBLE";
    private static final int TRIES = 5;

    interface Joined { void joined(String ssid); }

    private static BleSetup on;

    private final Context ctx;
    private final HostControl host;
    private final Joined after;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser adv;
    private AdvertiseCallback advCb;
    private BluetoothGattCharacteristic ch;
    private KeyPair keys;
    private byte[] nonce;
    private volatile String code = "";
    private volatile boolean phone;      /* a phone has said hello: the frame shows the code */
    private volatile String state = "";  /* joining, joined, failed, badcode, locked */
    private volatile String joining = "";
    private volatile boolean failed;
    private volatile boolean unlocked;   /* the buyer said the code on the phone matches this one: "Connected" */
    private volatile boolean comparing;
    private volatile boolean noscan;     /* the phone can't scan: the frame shows the 6 figures large instead of its QR */
    private volatile String picked = ""; /* the network chosen on the phone: "Waiting for Wi-Fi password..." */
    private volatile String lastFail = "";
    private byte[] key;                  /* this attempt's AES key, from the key exchange with the phone */     /* the last try did not join: the frame says so under its code */
    private int tries;
    private String oldName;
    private volatile byte[] outbox = "{}".getBytes(StandardCharsets.UTF_8);
    private final Map<String, ByteArrayOutputStream> prepared = new HashMap<>();

    private BleSetup(Context c, HostControl h, Joined j) { ctx = c.getApplicationContext(); host = h; after = j; }

    /** Starts advertising if Bluetooth can (idempotent). */
    static synchronized void start(Context c, HostControl h, Joined j) {
        if (on != null) return;
        /* Bluetooth switched off (Settings, or a reset): setup needs it, so the frame turns it on and tries again once it is up
           (bench MWE, 14 Dec 2026: "Set up with your phone" fell to the hotspot, which Android refuses on the MWE). */
        try {
            BluetoothManager m = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            if (a != null && !a.isEnabled()) {
                if (waking) return;
                waking = true;
                try { a.enable(); } catch (Throwable t) { Log.w(T, "could not turn Bluetooth on", t); }
                new Thread(() -> {
                    for (int i = 0; i < 40 && !a.isEnabled(); i++) { try { Thread.sleep(250); } catch (InterruptedException e) { break; } }
                    try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                    synchronized (BleSetup.class) { waking = false; if (on == null && a.isEnabled()) { BleSetup b = new BleSetup(c, h, j); if (b.open()) on = b; } }
                }, "ble-wake").start();
                return;
            }
        } catch (Throwable t) { Log.w(T, "Bluetooth check failed", t); }
        BleSetup b = new BleSetup(c, h, j);
        if (b.open()) on = b;
    }
    private static volatile boolean waking;
    /** True while the frame is turning Bluetooth on for setup (the page waits rather than falling to the hotspot). */
    static boolean waking() { return waking; }

    static synchronized void stop() { if (on != null) { on.close(); on = null; } }

    /** For the frame's own screen (HostControl.bleState): on, a phone connected, the code to show, what's happening. */
    static String state() {
        JSONObject o = new JSONObject();
        BleSetup b = on;
        try {
            o.put("on", b != null); o.put("waking", waking); if (b != null) { o.put("fp", b.fp); o.put("tag", tag(b.ctx)); }
            if (b != null) { o.put("phone", b.phone); o.put("code", b.phone && b.comparing ? b.code : ""); o.put("comparing", b.comparing); o.put("noscan", b.noscan); o.put("picked", b.picked); o.put("lastFail", b.lastFail); o.put("state", b.state); o.put("joining", b.joining); o.put("failed", b.failed); o.put("unlocked", b.unlocked); }
        } catch (Throwable ignored) { }
        return o.toString();
    }

    private boolean open() {
        try {
            BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            if (a == null || !a.isEnabled()) { Log.i(T, "Bluetooth off or absent: no Bluetooth setup"); return false; }
            adv = a.getBluetoothLeAdvertiser();
            if (adv == null) { Log.i(T, "no LE peripheral mode: no Bluetooth setup"); return false; }
            newSession();
            ch = new BluetoothGattCharacteristic(CHAR,
                    BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE,
                    BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE);
            BluetoothGattService svc = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            svc.addCharacteristic(ch);
            server = m.openGattServer(ctx, new Callback());
            if (server == null) { Log.w(T, "no GATT server: no Bluetooth setup"); return false; }
            server.addService(svc);
            /* the name a phone's chooser shows; the frame's own name goes back when setup ends */
            oldName = a.getName();
            /* Chrome's pairing list shows this name (the bench MWE showed its chip's "rk3326"). The name is set before
               advertising starts and waited on (up to 2 s), so the very first scan already carries it. */
            final String nm = "Salah OS " + tag(ctx);   /* "Salah OS 1A2B": the QR carries the same 4 characters, so the phone's list shows this frame alone */
            try { a.setName(nm); for (int i = 0; i < 20 && !nm.equals(a.getName()); i++) Thread.sleep(100); } catch (Throwable ignored) { }
            AdvertiseSettings set = new AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).setConnectable(true).setTimeout(0)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build();
            AdvertiseData data = new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).setIncludeDeviceName(false).build();
            AdvertiseData scan = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
            advCb = new AdvertiseCallback() {
                @Override public void onStartSuccess(AdvertiseSettings s) { Log.i(T, "advertising"); }
                @Override public void onStartFailure(int e) { Log.w(T, "advertising failed: " + e); }
            };
            adv.startAdvertising(set, data, scan, advCb);
            return true;
        } catch (Throwable t) { Log.w(T, "Bluetooth setup unavailable", t); return false; }
    }

    private void close() {
        try { if (adv != null && advCb != null) adv.stopAdvertising(advCb); } catch (Throwable ignored) { }
        try { if (server != null) server.close(); } catch (Throwable ignored) { }
        try {
            BluetoothAdapter a = ((BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
            if (a != null && oldName != null && !oldName.equals("Salah OS Setup")) a.setName(oldName);
        } catch (Throwable ignored) { }
        Log.i(T, "Bluetooth setup closed");
    }

    /* One QR code (Dean, Dec 2026): the welcome QR carries a fingerprint of this key pair (fp), so the phone that scanned
       it knows it reached this frame and needs no second scan or code to compare. The key pair stays while that QR is up
       and changes when an attempt fails or is turned down (the QR changes with it); each hello gets a fresh nonce, so each
       attempt still derives its own key and figures. */
    private volatile String fp = "";
    /** 4 characters that stay with this frame (from its Android ID), shown in its Bluetooth name and carried in the QR. */
    static String tag(Context c) {
        String id = "";
        try { id = android.provider.Settings.Secure.getString(c.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID); } catch (Throwable ignored) { }
        if (id == null || id.length() < 4) id = "0000";
        return id.substring(id.length() - 4).toUpperCase(java.util.Locale.ROOT);
    }
    private void newSession() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        keys = g.generateKeyPair();
        byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(raw((ECPublicKey) keys.getPublic()));
        fp = Base64.encodeToString(Arrays.copyOf(h, 16), Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
        freshAttempt();
    }
    private void freshAttempt() {
        nonce = new byte[16];
        SecureRandom r = new SecureRandom();
        r.nextBytes(nonce);
        code = ""; key = null; comparing = false; unlocked = false; noscan = false; picked = ""; lastFail = "";
        tries = 0;
    }

    private void reply(JSONObject o) { outbox = o.toString().getBytes(StandardCharsets.UTF_8); }

    private void handle(byte[] v) {
        try {
            JSONObject in = new JSONObject(new String(v, StandardCharsets.UTF_8));
            String t = in.optString("t");
            if ("hello".equals(t) || "scan".equals(t)) {
                /* The answer comes once the frame has looked around (about 4 s); the phone reads until it sees "info".
                   A GATT value holds at most 512 bytes, so the weakest networks are left off when the list is long. */
                /* Every attempt starts with a hello and gets a code of its own (Dean, Dec 2026): never the code
                   of the try before. "scan" is the same attempt looking again, so it keeps its code. */
                if ("hello".equals(t)) freshAttempt();
                phone = true; state = ""; joining = ""; failed = false;
                reply(new JSONObject().put("t", "wait"));
                new Thread(() -> {
                    try {
                        JSONArray n = nets();
                        JSONObject o = new JSONObject();
                        o.put("t", "info"); o.put("v", 2); o.put("name", host == null ? "" : host.frameId());
                        o.put("pub", b64(raw((ECPublicKey) keys.getPublic()))); o.put("nonce", b64(nonce));
                        o.put("nets", n);
                        while (o.toString().getBytes(StandardCharsets.UTF_8).length > 500 && n.length() > 0) n.remove(n.length() - 1);
                        reply(o);
                    } catch (Throwable e) { Log.w(T, "info", e); }
                }, "ble-scan").start();
                return;
            }
            /* v2 (Dean, Dec 2026, the Nest Hub way): the phone sends its half of the key exchange, and both ends
               work out the same 6 figures from it. The frame shows them, the phone shows them and asks "Do you see this
               code on your device?" - one tap instead of typing. A phone in the middle would get different figures. */
            if ("pair".equals(t)) {
                byte[] z = agree(unb64(in.getString("pub")));
                key = hkdf(z, nonce, "salahos-ble-v2|key".getBytes(StandardCharsets.UTF_8), 32);
                byte[] c = hkdf(z, nonce, "salahos-ble-v2|code".getBytes(StandardCharsets.UTF_8), 4);
                long n = ((c[0] & 0xFFL) << 24) | ((c[1] & 0xFFL) << 16) | ((c[2] & 0xFFL) << 8) | (c[3] & 0xFFL);
                code = String.format(java.util.Locale.US, "%06d", n % 1000000L);
                comparing = true; unlocked = false;
                status("compare", null);
                return;
            }
            if ("noscan".equals(t)) { noscan = true; return; }
            if ("picked".equals(t)) { picked = in.optString("s"); lastFail = ""; return; }
            if ("match".equals(t)) {
                if (in.optBoolean("ok") && key != null) { comparing = false; unlocked = true; status("matched", null); }
                else { newSession(); phone = false; state = ""; }   /* not the same: back to the QR, a new code next time */
                return;
            }
            if ("wifi".equals(t)) {
                if (!unlocked || key == null) { status("locked", null); return; }
                byte[] plain;
                try { plain = unseal(unb64(in.getString("iv")), unb64(in.getString("ct"))); }
                catch (Throwable bad) { Log.w(T, "could not open the Wi-Fi from the phone"); status("failed", null); return; }
                JSONObject w = new JSONObject(new String(plain, StandardCharsets.UTF_8));
                final String ssid = w.optString("s"), sec = w.optString("sec", "wpa2"), pass = w.optString("p");
                joining = ssid; picked = ssid;
                status("joining", null);
                new Thread(() -> join(ssid, sec, pass), "ble-join").start();
            }
        } catch (Throwable e) { Log.w(T, "bad message", e); }
    }

    private void status(String s, JSONObject extra) {
        state = s;
        try {
            JSONObject o = extra == null ? new JSONObject() : extra;
            o.put("t", "status"); o.put("state", s);
            if (!joining.isEmpty()) o.put("ssid", joining);
            reply(o);
        } catch (Throwable ignored) { }
    }

    private void join(String ssid, String sec, String pass) {
        /* Not the device owner (the MWE): Android asks on the frame's own screen, "Save this network?" - one tap on Save. */
        if (android.os.Build.VERSION.SDK_INT >= 30 && !FrameWifi.isOwner(ctx)) status("confirm", null);
        String r = FrameWifi.connect(ctx, ssid, sec, pass);
        boolean ok = r.contains("Wifi is connected to \"" + ssid + "\"");   /* on the MWE, after one tap on Android's "Save this network?" sheet */
        if (ok) {
            try {
                JSONObject o = new JSONObject();
                if (host != null) o.put("pair", host.pairCode());   /* the phone carries on at salahos.com/s#<pair> */
                status("joined", o);
            } catch (Throwable ignored) { }
            if (after != null) after.joined(ssid);
        } else {
            /* (Dean's spec, Dec 2026) A wrong password goes back to the password on the phone, with the error, and the
               frame back to "Waiting for Wi-Fi password..." - the pairing stands, so it's just a retype. */
            String failedOn = joining;
            try { JSONObject o = new JSONObject(); o.put("reason", "join"); status("failed", o); } catch (Throwable ignored) { }
            state = ""; joining = ""; lastFail = failedOn; picked = failedOn;
        }
    }

    /** The networks the frame can see, strongest first: name, security, signal 0-4. Takes a fresh look (about 4 s). */
    private JSONArray nets() {
        JSONArray a = new JSONArray();
        try {
            android.net.wifi.WifiManager w = (android.net.wifi.WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (w == null) return a;
            if (!w.isWifiEnabled()) { w.setWifiEnabled(true); android.os.SystemClock.sleep(2500); }
            w.startScan();
            android.os.SystemClock.sleep(3500);
            Map<String, android.net.wifi.ScanResult> best = new HashMap<>();
            java.util.List<android.net.wifi.ScanResult> found = w.getScanResults();
            if (found != null) for (android.net.wifi.ScanResult r : found) {
                if (r.SSID == null || r.SSID.isEmpty()) continue;
                android.net.wifi.ScanResult b = best.get(r.SSID);
                if (b == null || b.level < r.level) best.put(r.SSID, r);
            }
            java.util.List<android.net.wifi.ScanResult> list = new java.util.ArrayList<>(best.values());
            list.sort((x, y) -> y.level - x.level);
            for (android.net.wifi.ScanResult r : list) {
                String caps = r.capabilities == null ? "" : r.capabilities;
                JSONObject o = new JSONObject();
                o.put("s", r.SSID);
                o.put("sec", caps.contains("SAE") && !caps.contains("PSK") ? "wpa3" : caps.contains("PSK") ? "wpa2"
                        : caps.contains("WEP") ? "wep" : caps.contains("EAP") ? "eap" : caps.contains("OWE") ? "owe" : "open");
                int l = r.level;
                o.put("lvl", l >= -55 ? 4 : l >= -65 ? 3 : l >= -75 ? 2 : l >= -85 ? 1 : 0);
                a.put(o);
            }
        } catch (Throwable t) { Log.w(T, "scan for the phone failed", t); }
        return a;
    }

    // ---- crypto --------------------------------------------------------------------------------

    private byte[] agree(byte[] phonePub) throws Exception {
        java.security.spec.ECParameterSpec params = ((ECPublicKey) keys.getPublic()).getParams();
        if (phonePub.length != 65 || phonePub[0] != 4) throw new IllegalArgumentException("key");
        ECPoint pt = new ECPoint(new BigInteger(1, Arrays.copyOfRange(phonePub, 1, 33)), new BigInteger(1, Arrays.copyOfRange(phonePub, 33, 65)));
        java.security.PublicKey theirs = KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(pt, params));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(keys.getPrivate());
        ka.doPhase(theirs, true);
        return ka.generateSecret();
    }

    private byte[] unseal(byte[] iv, byte[] ct) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return c.doFinal(ct);
    }

    private static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = m.doFinal(ikm);
        m.init(new SecretKeySpec(prk, "HmacSHA256"));
        m.update(info);
        m.update((byte) 1);
        return Arrays.copyOf(m.doFinal(), len);
    }

    /** X9.62 uncompressed: 04 || X || Y, what WebCrypto's "raw" export and import use. */
    private static byte[] raw(ECPublicKey k) {
        byte[] out = new byte[65];
        out[0] = 4;
        put(k.getW().getAffineX(), out, 1);
        put(k.getW().getAffineY(), out, 33);
        return out;
    }
    private static void put(BigInteger v, byte[] out, int at) {
        byte[] b = v.toByteArray();
        int n = Math.min(b.length, 32);
        System.arraycopy(b, b.length - n, out, at + 32 - n, n);
    }
    private static String b64(byte[] b) { return Base64.encodeToString(b, Base64.NO_WRAP); }
    private static byte[] unb64(String s) { return Base64.decode(s, Base64.DEFAULT); }

    // ---- GATT ----------------------------------------------------------------------------------

    private final class Callback extends BluetoothGattServerCallback {
        @Override public void onConnectionStateChange(BluetoothDevice d, int status, int st) {
            Log.i(T, "phone " + (st == 2 ? "connected" : "disconnected"));
            if (st != 2) synchronized (prepared) { prepared.remove(d.getAddress()); }
        }
        @Override public void onCharacteristicReadRequest(BluetoothDevice d, int id, int off, BluetoothGattCharacteristic x) {
            byte[] v = outbox;
            byte[] part = off >= v.length ? new byte[0] : Arrays.copyOfRange(v, off, v.length);
            server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, part);
        }
        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int id, BluetoothGattCharacteristic x,
                                                           boolean prep, boolean needResp, int off, byte[] v) {
            if (prep) {   /* a long write in pieces, put together on execute */
                synchronized (prepared) {
                    ByteArrayOutputStream b = prepared.get(d.getAddress());
                    if (b == null || off == 0) { b = new ByteArrayOutputStream(); prepared.put(d.getAddress(), b); }
                    b.write(v, 0, v.length);
                }
                if (needResp) server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, v);
                return;
            }
            if (needResp) server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, v);
            handle(v);
        }
        @Override public void onExecuteWrite(BluetoothDevice d, int id, boolean execute) {
            ByteArrayOutputStream b;
            synchronized (prepared) { b = prepared.remove(d.getAddress()); }
            server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, 0, null);
            if (execute && b != null) handle(b.toByteArray());
        }
    }
}
