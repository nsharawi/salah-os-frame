package com.paltech.salahos;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

/** Keeps the frame's Wi-Fi out of power saving while it sends sound to a speaker itself (AirPlay, or a Sonos / DLNA
    speaker reading through MediaRelay). In power saving the radio wakes only every few beacons, so packets leave and
    resend requests arrive in bursts, which a speaker hears as stutters. Counted: held while anything still sends. */
final class WifiHold {
    private static WifiManager.WifiLock perf, low;
    private static int users;

    static synchronized void init(Context c) {
        if (c == null || perf != null) return;
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            perf = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "salahos-speaker");
            perf.setReferenceCounted(false);
            if (Build.VERSION.SDK_INT >= 29) { low = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "salahos-speaker-ll"); low.setReferenceCounted(false); }
        } catch (Exception ignored) { }
    }

    static synchronized void on() {
        if (users++ > 0) return;
        try { if (perf != null) perf.acquire(); } catch (Exception ignored) { }
        try { if (low != null) low.acquire(); } catch (Exception ignored) { }
    }

    static synchronized void off() {
        if (users == 0 || --users > 0) return;
        try { if (perf != null && perf.isHeld()) perf.release(); } catch (Exception ignored) { }
        try { if (low != null && low.isHeld()) low.release(); } catch (Exception ignored) { }
    }
}
