package com.paltech.salahos;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** The pages in Android's own WebView: what MainActivity did itself before Engine existed, unchanged. */
final class WebEngine extends Engine {
    private final WebView web;

    WebEngine(MainActivity a, final HostControl host, final Events ev, boolean overlay) {
        web = new WebView(a);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setSupportZoom(false);
        if (overlay) {
            web.setBackgroundColor(Color.BLACK);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            });
            return;
        }
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setBuiltInZoomControls(false);
        WebView.setWebContentsDebuggingEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            /* A Quran recitation kept on the frame plays from storage (QuranStore), with byte ranges;
               anything else, or a surah not kept yet, goes to the network as before. */
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                if (MainActivity.isOurs(u) && u.contains("/qa/")) { WebResourceResponse r = host.quran.intercept(request); if (r != null) return r; }
                return super.shouldInterceptRequest(view, request);
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) { ev.started(url); }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request.getUrl().toString();
                return !(MainActivity.isOurs(u) || u.startsWith("file:///android_asset/"));
            }
            /* The first paint, which is when there is something worth showing. */
            @Override public void onPageCommitVisible(WebView view, String url) { ev.visible(url); }
            @Override public void onPageFinished(WebView view, String url) { ev.finished(url); }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) ev.failed();
            }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) { ev.gone(); return true; }
        });
        /* A service worker's own requests never reach the client above; Android hands them to this one. So a kept Quran
           recitation (/qa/...) is answered from the frame even when the site's service worker asks for it. */
        try {
            android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(new android.webkit.ServiceWorkerClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                    String u = request.getUrl().toString();
                    if (MainActivity.isOurs(u) && u.contains("/qa/") && host != null) { WebResourceResponse r = host.quran.intercept(request); if (r != null) return r; }
                    return null;
                }
            });
        } catch (Throwable ignored) { }
    }

    @Override View view() { return web; }
    @Override void load(String url) { web.loadUrl(url); }
    @Override void reload() { web.reload(); }
    @Override void eval(String js, android.webkit.ValueCallback<String> cb) { web.evaluateJavascript(js, cb); }
    @Override void expose(Object bridge, String name) { web.addJavascriptInterface(bridge, name); }
    @Override void clearCache() { web.clearCache(true); }
    @Override void clearAllData() {
        try {
            WebStorage.getInstance().deleteAllData();
            CookieManager cm = CookieManager.getInstance();
            cm.removeAllCookies(null); cm.flush();
            web.clearCache(true); web.clearHistory();
        } catch (Throwable ignored) { }
    }
    @Override void resume() { web.onResume(); }
    @Override void pause() { web.onPause(); }
    @Override void destroy() { web.destroy(); }
    @Override void capture(int tw, int th, Shot s) {
        int w = web.getWidth(), h = web.getHeight();
        if (w <= 0 || h <= 0) { s.done(null); return; }
        Bitmap b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.scale(tw / (float) w, th / (float) h);
        web.draw(c);
        s.done(b);
    }
}
