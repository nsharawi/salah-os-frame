package com.paltech.salahos;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;
import android.view.View;

import org.mozilla.geckoview.AllowOrDeny;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoRuntimeSettings;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebRequestError;

/**
 * The pages in GeckoView, carried inside the app (the MWE build). Same behaviour as WebEngine: the site and the
 * app's own pages only, its first paint, its failure, the bridges (through BridgeServer + the salahext extension),
 * kept Quran recitations from storage. The app's own pages are served from the loopback as http://127.0.0.1:47610/a/…
 * and reported to MainActivity as file:///android_asset/…, so nothing else in the app has to know.
 */
final class GeckoEngine extends Engine {
    private static final String T = "SalahGecko";
    private static GeckoRuntime runtime;
    private final MainActivity act;
    private final GeckoView view;
    private final GeckoSession session;
    private final BridgeServer bridge;
    private final boolean overlay;
    private String current = "";
    private String first;   /* an overlay's own page: the only one it may show */

    GeckoEngine(MainActivity a, HostControl host, final Events ev, boolean overlay) {
        act = a;
        this.overlay = overlay;
        bridge = BridgeServer.get(a);
        if (runtime == null) {
            GeckoRuntimeSettings rs = new GeckoRuntimeSettings.Builder()
                    .consoleOutput(true)
                    .remoteDebuggingEnabled(true)
                    .aboutConfigEnabled(false)
                    .build();
            runtime = GeckoRuntime.create(a.getApplicationContext(), rs);
            runtime.getWebExtensionController()
                    .ensureBuiltIn("resource://android/assets/salahext/", "bridge@salahos.com")
                    .accept(e -> Log.i(T, "bridge extension ready"), e -> Log.e(T, "bridge extension failed", e));
        }
        session = new GeckoSession(new GeckoSessionSettings.Builder()
                .useTrackingProtection(false)
                .usePrivateMode(false)
                .allowJavascript(true)
                .build());

        /* a prayer frame plays the adhan by itself: sound and the like are allowed without a tap */
        session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
            @Override public GeckoResult<Integer> onContentPermissionRequest(GeckoSession s, ContentPermission p) {
                return GeckoResult.fromValue(ContentPermission.VALUE_ALLOW);
            }
        });
        session.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override public GeckoResult<AllowOrDeny> onLoadRequest(GeckoSession s, LoadRequest r) {
                String u = BridgeServer.fromServer(r.uri);
                boolean ok;
                if (GeckoEngine.this.overlay) ok = first != null && r.uri.startsWith(first.split("#")[0]);
                else ok = MainActivity.isOurs(u) || u.startsWith("file:///android_asset/") || u.startsWith("about:");
                return GeckoResult.fromValue(ok ? AllowOrDeny.ALLOW : AllowOrDeny.DENY);
            }
            @Override public GeckoResult<GeckoSession> onNewSession(GeckoSession s, String uri) { return null; }
            @Override public GeckoResult<String> onLoadError(GeckoSession s, String uri, WebRequestError error) {
                Log.w(T, "load error " + error.code + " " + uri);
                if (ev != null) act.runOnUiThread(ev::failed);
                return null;
            }
        });
        session.setProgressDelegate(new GeckoSession.ProgressDelegate() {
            @Override public void onPageStart(GeckoSession s, String url) {
                current = BridgeServer.fromServer(url);
                if (ev != null) ev.started(current);
            }
            @Override public void onPageStop(GeckoSession s, boolean success) {
                if (ev != null && success) ev.finished(current);
            }
        });
        session.setContentDelegate(new GeckoSession.ContentDelegate() {
            @Override public void onFirstContentfulPaint(GeckoSession s) { if (ev != null) ev.visible(current); }
            @Override public void onCrash(GeckoSession s) { Log.e(T, "content crashed"); if (ev != null) ev.gone(); }
            @Override public void onKill(GeckoSession s) { Log.e(T, "content killed"); if (ev != null) ev.gone(); }
        });

        view = new GeckoView(a);
        /* A TextureView, not a SurfaceView: the display fades up (alpha) and technician mode sits on top of it, and a
           SurfaceView does neither. */
        try { GeckoView.class.getMethod("setViewBackend", int.class).invoke(view, GeckoView.class.getField("BACKEND_TEXTURE_VIEW").getInt(null)); }
        catch (Throwable t) { Log.w(T, "no TextureView backend: " + t); }
        view.setBackgroundColor(overlay ? Color.BLACK : Color.TRANSPARENT);
        session.open(runtime);
        view.setSession(session);
        /* Until the page's first paint GeckoView shows its own white surface, which flashed white on every opening
           of technician mode (Dean, 11 Dec 2026). The overlay is covered in the technician page's background (M3 dark
           surface, tech.html --bg). The display is covered in black, like the boot animation before it: on the MWE it
           showed about 3 s of plain white between the boot animation and the first screen (Dean's boot video). */
        try { view.coverUntilFirstPaint(overlay ? 0xFF0F1416 : Color.BLACK); }
        catch (Throwable t) { Log.w(T, "no first-paint cover: " + t); }
    }

    @Override View view() { return view; }
    @Override void load(String url) {
        String u = BridgeServer.toServer(url);
        if (overlay && first == null) first = u;
        session.loadUri(u);
    }
    @Override void reload() { session.reload(); }
    @Override void expose(Object b, String name) { bridge.register(name, b); }
    @Override void clearCache() { runtime.getStorageController().clearData(StorageController.ClearFlags.ALL_CACHES); }
    @Override void clearAllData() { runtime.getStorageController().clearData(StorageController.ClearFlags.ALL); }
    @Override void resume() { session.setActive(true); }
    @Override void pause() { if (overlay) return; session.setActive(false); }
    @Override void destroy() { try { session.close(); } catch (Throwable ignored) { } }
    @Override void capture(final int tw, final int th, final Shot s) {
        try {
            view.capturePixels().accept(b -> {
                Bitmap out = b == null ? null : Bitmap.createScaledBitmap(b, tw, th, true);
                if (b != null && out != b) b.recycle();
                s.done(out);
            }, e -> s.done(null));
        } catch (Throwable t) { s.done(null); }
    }
}
