package com.paltech.salahos;

import android.app.admin.DevicePolicyManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Bench provisioning over USB (adb), for a tablet that Salah OS owns but the Flasher never touched.
 *
 * On a shipping frame the Flasher writes two files into the app's storage: the Salah OS serial
 * (serial.txt, shown in System) and the unit's technician secret (tech.otp, which the console's
 * one-time technician codes are computed against). A hand-set tablet has no Flasher, so those two
 * files are missing and the serial shows blank. This provider lets the bench write the same two
 * files once, over adb, so a tablet can be stood up the way a frame is.
 *
 * Reach it from the bench with:
 *   adb shell content call --uri content://com.paltech.salahos.provision --method provision \
 *       --extra serial:s:SOS-XXXXXX --extra otp:s:&lt;40 hex chars&gt;
 * (either extra may be omitted; pass force:s:1 to overwrite a value that is already set).
 *
 * Guards, all of which must hold or it refuses and writes nothing:
 *   1. the caller is the adb shell or root uid, so no installed app on the device can reach it;
 *   2. Salah OS is the device owner, so an ordinary install is untouched;
 *   3. a file that already exists is kept unless force:s:1 is passed, so a frame's Flasher-written
 *      serial or secret is never clobbered.
 * The provider exposes nothing else: query/insert/update/delete all no-op, so there is no data to read.
 */
public class ProvisionProvider extends ContentProvider {
    private static final String TAG = "SalahProvision";
    private static final int ROOT_UID = 0;
    private static final int SHELL_UID = 2000;   // android.os.Process.SHELL_UID is not public API

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        Context c = getContext();
        try {
            int uid = Binder.getCallingUid();
            if (uid != ROOT_UID && uid != SHELL_UID) { out.putString("result", "refused: adb only"); return out; }
            if (!"provision".equals(method) || extras == null || c == null) { out.putString("result", "refused: bad call"); return out; }

            DevicePolicyManager dpm = (DevicePolicyManager) c.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null || !dpm.isDeviceOwnerApp(c.getPackageName())) {
                out.putString("result", "refused: Salah OS is not the device owner");
                return out;
            }

            boolean force = "1".equals(extras.getString("force"));
            StringBuilder done = new StringBuilder();

            String serial = extras.getString("serial");
            if (serial != null) {
                serial = serial.trim();
                if (!serial.matches("[A-Z0-9-]{6,24}")) {
                    out.putString("result", "refused: serial must be 6-24 of A-Z 0-9 -");
                    return out;
                }
                File f = new File(c.getFilesDir(), "serial.txt");
                if (f.exists() && !force) done.append("serial kept (already set); ");
                else { Files.write(f.toPath(), serial.getBytes(StandardCharsets.UTF_8)); done.append("serial set; "); }
            }

            String otp = extras.getString("otp");
            if (otp != null) {
                otp = otp.trim().toLowerCase();
                if (!otp.matches("[0-9a-f]{40}")) {
                    out.putString("result", "refused: otp must be 40 hex chars");
                    return out;
                }
                File f = new File(c.getFilesDir(), "tech.otp");
                if (f.exists() && !force) done.append("otp kept (already set); ");
                else { Files.write(f.toPath(), otp.getBytes(StandardCharsets.UTF_8)); done.append("otp set; "); }
            }

            if (done.length() == 0) {
                out.putString("result", "refused: nothing to do (pass serial and/or otp)");
                return out;
            }
            Log.i(TAG, "bench provision: " + done);
            out.putString("result", "ok: " + done.toString().trim());
        } catch (Throwable t) {
            out.putString("result", "error: " + t.getClass().getSimpleName() + " " + t.getMessage());
        }
        return out;
    }

    // Nothing is queryable or writable through the normal surface; provisioning is call() only.
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
