package com.paltech.salahos;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Play on a Bluetooth speaker (Settings, Adhan & adhkar, Play on; an Echo works too, as any Bluetooth speaker).
 * Only frames with classic Bluetooth (the MWE): the Onn's chip is Bluetooth Low Energy only, so it says no.
 *
 * A Bluetooth speaker is the whole frame's sound output (Android sends all media to a connected A2DP speaker),
 * so nothing is cast: the page plays as usual and the sound comes out of the speaker. This class finds speakers
 * (discovery, audio devices only), pairs one (createBond, Just Works), connects it (A2DP connect: an
 * UnsupportedAppUsage method, reached by reflection) and keeps the picked one connected: every 30 s while it is
 * picked and not connected it asks again, so a speaker switched off and on comes back by itself. If it can't
 * connect, the sound simply plays on the frame.
 */
class BtOut {
    private static final String TAG = "SalahBt";
    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Map<String, String> found = new ConcurrentHashMap<>();
    private BluetoothA2dp a2dp;
    private boolean scanning, rcv;
    private volatile String bonding = "", failed = "";
    /** until when NavAccess may press Pair on Android's pairing box (a pairing this frame asked for) */
    static volatile long pairUntil;

    /** told what a person asked at the speaker: Asked.PAUSE or Asked.PLAY (its buttons, "Alexa, pause") */
    interface Ask { void did(String what); }
    private final Ask ask;
    private MediaSession ses;
    private boolean sounding;

    /* A Bluetooth speaker sends its buttons and its voice's "pause" to Android as media keys, and Android hands them to
       the media session of the app that plays. The WebView has none, so this one stands for the page's sound while a
       Bluetooth speaker is picked (Dean, Dec 2026). */
    private void session() {
        boolean want = !prefs.getString("btId", "").isEmpty();
        if (!want) { if (ses != null) ses.setActive(false); return; }
        if (ses == null) try {
            ses = new MediaSession(ctx, "SalahOS");
            ses.setCallback(new MediaSession.Callback() {
                @Override public void onPause() { asked(Asked.PAUSE); }
                @Override public void onStop() { asked(Asked.PAUSE); }
                @Override public void onPlay() { asked(Asked.PLAY); }
            }, h);
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            am.registerAudioPlaybackCallback(new AudioManager.AudioPlaybackCallback() {
                @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> l) { boolean on = !l.isEmpty(); if (on != sounding) { sounding = on; tellState(); } }
            }, h);
            sounding = !am.getActivePlaybackConfigurations().isEmpty();
        } catch (Throwable t) { Log.w(TAG, "session: " + t); return; }
        tellState(); ses.setActive(true);
    }

    private void asked(String w) { Log.i(TAG, "asked at the speaker: " + w); sounding = Asked.PLAY.equals(w) && sounding; tellState(); if (ask != null) ask.did(w); }

    private void tellState() {
        if (ses == null) return;
        ses.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
            .setState(sounding ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, sounding ? 1f : 0f).build());
    }

    BtOut(Context c, SharedPreferences p, Ask a) {
        ctx = c.getApplicationContext(); prefs = p; ask = a;
        if (!ok()) return;
        try {
            ad().getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
                @Override public void onServiceConnected(int profile, BluetoothProfile proxy) { a2dp = (BluetoothA2dp) proxy; keep(); }
                @Override public void onServiceDisconnected(int profile) { a2dp = null; }
            }, BluetoothProfile.A2DP);
        } catch (Throwable t) { Log.w(TAG, "proxy: " + t); }
        listen();
        h.post(this::session);
        h.postDelayed(keeper, 5000);
    }

    private static BluetoothAdapter ad() { return BluetoothAdapter.getDefaultAdapter(); }

    /** Classic Bluetooth audio here? The Onn (Allwinner, AIC8800DC) is BLE only. */
    static boolean ok() {
        try {
            if (ad() == null) return false;
            String hw = (Build.HARDWARE + " " + Build.BOARD).toLowerCase();
            return !hw.contains("sun50") && !hw.startsWith("sun");
        } catch (Throwable t) { return false; }
    }

    private void listen() {
        if (rcv) return; rcv = true;
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        ctx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (BluetoothDevice.ACTION_FOUND.equals(a) && d != null) {
                    if (audio(d)) { String n = d.getName(); if (n != null && !n.isEmpty()) found.put(d.getAddress(), n); }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(a)) {
                    scanning = false;
                } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(a)) {
                    if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == BluetoothAdapter.STATE_ON) keep();
                } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(a) && d != null) {
                    int s = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0);
                    if (d.getAddress().equals(bonding)) {
                        if (s == BluetoothDevice.BOND_BONDED) { bonding = ""; found.remove(d.getAddress()); pick(d.getAddress()); }
                        else if (s == BluetoothDevice.BOND_NONE) { failed = bonding; bonding = ""; }
                    }
                }
            }
        }, f);
        /* Android's pairing question, for a pairing this frame asked for. A privileged app (the MWE image installs
           Salah OS in priv-app with BLUETOOTH_PRIVILEGED allowed) answers it here, before Settings shows its box:
           the broadcast is ordered, so taking it stops the box. Otherwise NavAccess presses Pair on the box. */
        IntentFilter pf = new IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST);
        pf.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY - 1);
        ctx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                try {
                    BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d == null || System.currentTimeMillis() > pairUntil || !d.getAddress().equals(bonding)) return;
                    if (c.checkSelfPermission("android.permission.BLUETOOTH_PRIVILEGED") != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
                    int v = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                    if (v == BluetoothDevice.PAIRING_VARIANT_PIN) { d.setPin("0000".getBytes()); }
                    else d.setPairingConfirmation(true);
                    if (isOrderedBroadcast()) abortBroadcast();
                    Log.i(TAG, "paired without the box (variant " + v + ")");
                } catch (Throwable t) { Log.w(TAG, "pairing request: " + t); }
            }
        }, pf);
    }

    /** a speaker, headphones or anything that plays sound (an Echo says Audio/Video) */
    private static boolean audio(BluetoothDevice d) {
        try {
            BluetoothClass c = d.getBluetoothClass();
            if (c == null) return false;
            return c.getMajorDeviceClass() == BluetoothClass.Device.Major.AUDIO_VIDEO || c.hasService(BluetoothClass.Service.AUDIO)
                    || c.hasService(BluetoothClass.Service.RENDER);
        } catch (Throwable t) { return false; }
    }

    private boolean on() {
        BluetoothAdapter a = ad();
        if (a == null) return false;
        if (!a.isEnabled()) { try { a.enable(); } catch (Throwable t) { Log.w(TAG, "enable: " + t); } return false; }
        return true;
    }

    /** Look for speakers nearby for about 12 s (Android's own discovery). */
    void scan() {
        if (!ok()) return;
        new Thread(() -> {
            FrameWifi.ready(ctx);   /* Android shows nearby devices only to an app that may know the location */
            for (int i = 0; i < 30 && !on(); i++) try { Thread.sleep(200); } catch (InterruptedException e) { return; }
            h.post(() -> {
                try { BluetoothAdapter a = ad(); if (a.isDiscovering()) a.cancelDiscovery(); found.clear(); scanning = a.startDiscovery(); }
                catch (Throwable t) { scanning = false; Log.w(TAG, "scan: " + t); }
                h.postDelayed(() -> { try { ad().cancelDiscovery(); } catch (Throwable ignored) { } scanning = false; }, 12000);
            });
        }).start();
    }

    /** {ok, scanning, bonding, failed, paired: [{id, name, on}], found: [{id, name}]} */
    String list() {
        JSONObject o = new JSONObject();
        try {
            BluetoothAdapter a0 = ad(); o.put("enabled", a0 != null && a0.isEnabled());
            o.put("ok", ok()); o.put("scanning", scanning); o.put("bonding", bonding); o.put("failed", failed);
            JSONArray p = new JSONArray(), f = new JSONArray();
            BluetoothAdapter a = ad();
            /* every paired device that plays sound: Android's paired list, and whatever the A2DP side knows (some
               stacks give an app an empty paired list, or a paired device without its class) */
            java.util.LinkedHashMap<String, BluetoothDevice> all = new java.util.LinkedHashMap<>();
            int nb = -1;
            if (a != null && a.isEnabled()) {
                try { java.util.Set<BluetoothDevice> b = a.getBondedDevices(); nb = b == null ? -2 : b.size();
                    if (b != null) for (BluetoothDevice d : b) if (audio(d) || d.getBluetoothClass() == null) all.put(d.getAddress(), d); }
                catch (Throwable t) { Log.w(TAG, "bonded: " + t); }
                try { if (a2dp != null) for (BluetoothDevice d : a2dp.getDevicesMatchingConnectionStates(new int[] {
                        BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_CONNECTING, BluetoothProfile.STATE_DISCONNECTED, BluetoothProfile.STATE_DISCONNECTING }))
                    if (d.getBondState() == BluetoothDevice.BOND_BONDED) all.put(d.getAddress(), d); }
                catch (Throwable t) { Log.w(TAG, "a2dp devices: " + t); }
                String pick = prefs.getString("btId", "");
                if (!pick.isEmpty() && !all.containsKey(pick)) try { BluetoothDevice d = a.getRemoteDevice(pick); if (d.getBondState() == BluetoothDevice.BOND_BONDED) all.put(pick, d); } catch (Throwable ignored) { }
            }
            o.put("nb", nb);
            for (BluetoothDevice d : all.values()) {
                String nm = d.getName(); if (nm == null || nm.isEmpty()) nm = d.getAddress();
                p.put(new JSONObject().put("id", d.getAddress()).put("name", nm).put("on", connected(d)));
            }
            for (Map.Entry<String, String> e : found.entrySet()) {
                boolean bonded = false;
                for (int i = 0; i < p.length(); i++) if (p.getJSONObject(i).getString("id").equals(e.getKey())) bonded = true;
                if (!bonded) f.put(new JSONObject().put("id", e.getKey()).put("name", e.getValue()));
            }
            o.put("paired", p); o.put("found", f);
        } catch (Throwable t) { Log.w(TAG, "list: " + t); }
        return o.toString();
    }

    private boolean connected(BluetoothDevice d) {
        try { return a2dp != null && a2dp.getConnectionState(d) == BluetoothProfile.STATE_CONNECTED; } catch (Throwable t) { return false; }
    }

    /** Pair a speaker found by scan(); once paired it is picked and connected. */
    void pair(String mac) {
        if (!ok() || mac == null) return;
        try {
            BluetoothAdapter a = ad(); a.cancelDiscovery(); scanning = false; failed = "";
            BluetoothDevice d = a.getRemoteDevice(mac);
            if (d.getBondState() == BluetoothDevice.BOND_BONDED) { pick(mac); return; }
            bonding = mac;
            NavAccess.ensure(ctx);   /* it presses Pair on Android's pairing box */
            pairUntil = System.currentTimeMillis() + 60000;
            if (!d.createBond()) { bonding = ""; failed = mac; }
        } catch (Throwable t) { bonding = ""; failed = mac; Log.w(TAG, "pair: " + t); }
    }

    /** The speaker sounds go to (a paired one), or "" = the frame: the one connected now is let go. */
    void pick(String mac) {
        String was = prefs.getString("btId", "");
        prefs.edit().putString("btId", mac == null ? "" : mac).apply();
        if (ok()) h.post(this::session);
        if (!was.isEmpty() && !was.equals(mac)) call("disconnect", was);
        if (mac != null && !mac.isEmpty()) call("connect", mac);
    }

    /** Bluetooth on or off (Settings, Network & internet, Bluetooth). Off lets the speaker go; on, the picked one comes back. */
    void enable(boolean on) {
        if (!ok()) return;
        try { BluetoothAdapter a = ad(); if (on) a.enable(); else { a.cancelDiscovery(); scanning = false; a.disable(); } }
        catch (Throwable t) { Log.w(TAG, "enable: " + t); }
    }

    /** Forget a paired speaker (Android's Forget). */
    void forget(String mac) {
        if (!ok() || mac == null) return;
        if (mac.equals(prefs.getString("btId", ""))) pick("");
        try { BluetoothDevice d = ad().getRemoteDevice(mac); Method m = d.getClass().getMethod("removeBond"); m.invoke(d); }
        catch (Throwable t) { Log.w(TAG, "forget: " + t); }
    }

    private void call(String what, String mac) {
        try {
            if (a2dp == null || !on()) return;
            BluetoothDevice d = ad().getRemoteDevice(mac);
            Method m = BluetoothA2dp.class.getMethod(what, BluetoothDevice.class);
            Object r = m.invoke(a2dp, d);
            Log.i(TAG, what + " " + mac + " -> " + r);
        } catch (Throwable t) { Log.w(TAG, what + ": " + t); }
    }

    /** the picked speaker, connected if it can be */
    private void keep() {
        String id = prefs.getString("btId", "");
        if (id.isEmpty() || a2dp == null || !ok()) return;
        try {
            BluetoothDevice d = ad().getRemoteDevice(id);
            if (d.getBondState() != BluetoothDevice.BOND_BONDED) return;
            int s = a2dp.getConnectionState(d);
            if (s == BluetoothProfile.STATE_DISCONNECTED) call("connect", id);
        } catch (Throwable t) { Log.w(TAG, "keep: " + t); }
    }

    private final Runnable keeper = new Runnable() { @Override public void run() { keep(); h.postDelayed(this, 30000); } };
}
