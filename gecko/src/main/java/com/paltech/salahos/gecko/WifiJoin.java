package com.paltech.salahos.gecko;

import android.content.Context;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.SystemClock;
import android.util.Log;

import java.util.Collections;

/* Proof only: join the Wi-Fi that arrived over Bluetooth, the way the frame app does (addNetwork), and if
   Android refuses that to an app that isn't device owner, by a network suggestion. Answers what happened. */
final class WifiJoin {
    @SuppressWarnings("deprecation")
    static String join(Context c, String ssid, String type, String pass) {
        WifiManager w = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (w == null || ssid.isEmpty()) return "failed: no Wi-Fi or no name";
        boolean open = "nopass".equalsIgnoreCase(type) || pass.isEmpty();
        try {
            WifiConfiguration cfg = new WifiConfiguration();
            cfg.SSID = "\"" + ssid + "\"";
            if (open) cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
            else { cfg.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK); cfg.preSharedKey = "\"" + pass + "\""; }
            int id = w.addNetwork(cfg);
            Log.i(BlePoc.T, "addNetwork -> " + id);
            if (id != -1) {
                w.enableNetwork(id, true);
                if (wait(w, ssid)) return "joined " + ssid + " (addNetwork)";
                w.removeNetwork(id);
                return "failed: could not join " + ssid + " (wrong password?)";
            }
            WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder().setSsid(ssid);
            if (!open) b.setWpa2Passphrase(pass);
            int r = w.addNetworkSuggestions(Collections.singletonList(b.build()));
            Log.i(BlePoc.T, "addNetworkSuggestions -> " + r);
            if (r != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) return "failed: Android refused the network (" + r + ")";
            if (wait(w, ssid)) return "joined " + ssid + " (suggestion)";
            return "saved " + ssid + " as a suggestion; not joined yet (Android may ask on the frame)";
        } catch (Throwable t) { return "failed: " + t; }
    }

    @SuppressWarnings("deprecation")
    static boolean wait(WifiManager w, String ssid) {
        for (int i = 0; i < 40; i++) {
            SystemClock.sleep(500);
            WifiInfo i2 = w.getConnectionInfo();
            String now = i2 == null ? "" : i2.getSSID().replace("\"", "");
            if (ssid.equals(now) && i2.getIpAddress() != 0) return true;
        }
        return false;
    }
}
