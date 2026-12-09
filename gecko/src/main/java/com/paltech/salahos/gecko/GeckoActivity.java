package com.paltech.salahos.gecko;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;

/* Our display page in GeckoView, full screen. A built-in WebExtension (assets/ext) lets the page open the
   way a signed-in browser does (the access code and a frame's settings) and logs frames per second
   (tag GeckoConsole, "SALAH_FPS"). Open another address: adb shell am start -d 'salahgecko://open?u=<url>' */
public class GeckoActivity extends Activity {
    static final String HOME = "https://app.salahos.com/pd";
    static GeckoRuntime runtime;
    GeckoSession session;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        GeckoView view = new GeckoView(this);
        setContentView(view);
        immersive();
        if (runtime == null) {
            GeckoRuntimeSettings s = new GeckoRuntimeSettings.Builder()
                .consoleOutput(true).remoteDebuggingEnabled(true).build();
            runtime = GeckoRuntime.create(getApplicationContext(), s);
        }
        session = new GeckoSession();
        /* a prayer frame plays the adhan on its own: allow sound (and anything else a page asks) without a tap first */
        session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override public GeckoResult<Integer> onContentPermissionRequest(GeckoSession s, ContentPermission p) {
                return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
            }
        });
        session.open(runtime);
        view.setSession(session);
        BlePoc.start(getApplicationContext());   // Bluetooth setup proof of concept (logs to tag SalahBLE)
        final String url = target(getIntent());
        runtime.getWebExtensionController()
            .ensureBuiltIn("resource://android/assets/ext/", "salah-gecko-poc@paltechz.com")
            .accept(ext -> session.loadUri(url), e -> { Log.e("SalahGecko", "extension", e); session.loadUri(url); });
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); if (session != null) session.loadUri(target(i)); }

    static String target(Intent i) {
        Uri d = i == null ? null : i.getData();
        String u = d == null ? null : d.getQueryParameter("u");
        return u != null && u.startsWith("https://") ? u : HOME;
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }
}
