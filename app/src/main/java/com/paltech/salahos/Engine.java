package com.paltech.salahos;

import android.graphics.Bitmap;
import android.view.View;

/**
 * What draws the pages: Android's own WebView (WebEngine, every frame today), or GeckoView carried inside the app
 * (GeckoEngine, the MWE build only: its system WebView is Chrome 83, too old for the site). MainActivity and the
 * bridges (SalahFrame, Tech, SelfTest) work the same with either. An app built with GeckoEngine uses it; otherwise WebEngine.
 */
abstract class Engine {
    /** What the main page tells MainActivity, in the terms it always used (file:///android_asset/… for the app's own pages). */
    interface Events {
        void started(String url);      /* a page began to load */
        void visible(String url);      /* its first paint */
        void finished(String url);     /* it finished loading */
        void failed();                 /* the main page could not load */
        void gone();                   /* the engine's renderer died */
    }

    interface Shot { void done(Bitmap b); }

    abstract View view();
    abstract void load(String url);
    abstract void reload();
    /** The object's @JavascriptInterface methods, as window.<name> in the pages. */
    abstract void expose(Object bridge, String name);
    abstract void clearCache();
    /** Everything the pages kept: storage, cookies, cache. */
    abstract void clearAllData();
    abstract void resume();
    abstract void pause();
    abstract void destroy();
    /** Runs js in the main page and hands its result (JSON) to cb on the UI thread. An engine that cannot
        answers at once with a fixed value, so a caller waiting for the page to settle goes ahead. */
    void eval(String js, android.webkit.ValueCallback<String> cb) { cb.onReceiveValue("\"engine\""); }
    /** What the page shows, scaled to w x h (or null), handed to s on the UI thread. */
    abstract void capture(int w, int h, Shot s);

    /** The display. host answers Quran requests from storage and is told which page is showing. */
    static Engine main(MainActivity a, HostControl host, Events e) { return make(a, host, e, false); }
    /** A page of the app's own over the display (technician mode, self-test): no events, no leaving the page. */
    static Engine overlay(MainActivity a) { return make(a, null, null, true); }

    private static Engine make(MainActivity a, HostControl host, Events e, boolean overlay) {
        try {
            Class<?> g = Class.forName("com.paltech.salahos.GeckoEngine");
            return (Engine) g.getDeclaredConstructor(MainActivity.class, HostControl.class, Events.class, boolean.class)
                    .newInstance(a, host, e, overlay);
        } catch (ClassNotFoundException none) {
            return new WebEngine(a, host, e, overlay);
        } catch (Throwable t) {
            android.util.Log.e("SalahOS", "GeckoEngine failed; using WebView", t);
            return new WebEngine(a, host, e, overlay);
        }
    }
}
