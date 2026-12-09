package com.paltech.salahos.gecko;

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
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/* Proof of concept for Bluetooth setup (claude/mwe-ble-setup-design.md): can the MWE act as a Bluetooth LE
   peripheral that a phone connects to and writes into? Advertises a "Salah OS Setup" service with one
   characteristic: a phone writes text to it (as it would the Wi-Fi name and password), the frame logs it
   (tag SalahBLE) and answers on the same characteristic. No Wi-Fi is joined; this only proves the link. */
final class BlePoc {
    /* one field of a WIFI: string; \; \: \\ are escaped characters */
    static String field(String s, String k) {
        StringBuilder b = new StringBuilder(); boolean on = false;
        for (int i = 5; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!on) { if (s.startsWith(k + ":", i) && (i == 5 || s.charAt(i - 1) == ';')) { on = true; i += k.length(); } continue; }
            if (c == '\\' && i + 1 < s.length()) { b.append(s.charAt(++i)); continue; }
            if (c == ';') break;
            b.append(c);
        }
        return b.toString();
    }
    static final UUID SERVICE = UUID.fromString("5a1a0001-5a1a-4f53-9a00-5a1a05000001");
    static final UUID CHAR = UUID.fromString("5a1a0002-5a1a-4f53-9a00-5a1a05000001");
    static final String T = "SalahBLE";
    static BluetoothGattServer server;

    static void start(final Context c) {
        try {
            BluetoothManager m = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            if (a == null || !a.isEnabled()) { Log.w(T, "no adapter or Bluetooth off"); return; }
            Log.i(T, "multi-advertisement supported: " + a.isMultipleAdvertisementSupported()
                + ", le peripheral: " + (a.getBluetoothLeAdvertiser() != null));
            BluetoothLeAdvertiser adv = a.getBluetoothLeAdvertiser();
            if (adv == null) { Log.w(T, "this frame cannot advertise (no LE peripheral mode)"); return; }

            final BluetoothGattCharacteristic ch = new BluetoothGattCharacteristic(CHAR,
                BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE);
            ch.setValue("Salah OS frame ready".getBytes(StandardCharsets.UTF_8));
            BluetoothGattService svc = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            svc.addCharacteristic(ch);
            server = m.openGattServer(c, new BluetoothGattServerCallback() {
                @Override public void onConnectionStateChange(BluetoothDevice d, int status, int state) {
                    Log.i(T, "phone " + (state == 2 ? "connected" : "disconnected") + ": " + d.getAddress());
                }
                @Override public void onCharacteristicReadRequest(BluetoothDevice d, int id, int off, BluetoothGattCharacteristic x) {
                    byte[] v = ch.getValue(); if (v == null) v = new byte[0];
                    byte[] part = off >= v.length ? new byte[0] : java.util.Arrays.copyOfRange(v, off, v.length);
                    server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, part);
                }
                @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int id, BluetoothGattCharacteristic x,
                        boolean prep, boolean needResp, int off, byte[] v) {
                    final String s = new String(v, StandardCharsets.UTF_8);
                    if (needResp) server.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, off, v);
                    if (s.startsWith("WIFI:")) {          /* the Wi-Fi QR format: WIFI:S:<name>;T:<WPA|WEP|nopass>;P:<password>;; */
                        Log.i(T, "received Wi-Fi details for " + field(s, "S"));
                        ch.setValue(("joining " + field(s, "S")).getBytes(StandardCharsets.UTF_8));
                        new Thread(() -> {
                            String r = WifiJoin.join(c, field(s, "S"), field(s, "T"), field(s, "P"));
                            Log.i(T, "wifi: " + r);
                            ch.setValue(r.getBytes(StandardCharsets.UTF_8));
                        }).start();
                    } else {
                        Log.i(T, "received " + v.length + " bytes: " + s);
                        ch.setValue(("got: " + s).getBytes(StandardCharsets.UTF_8));
                    }
                }
            });
            server.addService(svc);
            a.setName("Salah OS Setup");
            AdvertiseSettings set = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).setTimeout(0)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).build();
            AdvertiseData data = new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).setIncludeDeviceName(false).build();
            AdvertiseData scan = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
            adv.startAdvertising(set, data, scan, new AdvertiseCallback() {
                @Override public void onStartSuccess(AdvertiseSettings s) { Log.i(T, "advertising as 'Salah OS Setup'"); }
                @Override public void onStartFailure(int e) { Log.w(T, "advertising failed: " + e); }
            });
        } catch (Throwable e) { Log.e(T, "BLE proof failed", e); }
    }
}
