package com.paltech.salahos;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * GeckoView has no addJavascriptInterface. This loopback server stands in for it, so the pages keep calling
 * SalahFrame / Tech / SelfTest synchronously, exactly as in a WebView:
 *   GET  /hello?u=<page>   the bridge objects that page gets, with their methods   (needs the extension's key)
 *   POST /c                {u, o, m, a} → the method's answer as {r}              (needs the key)
 *   GET  /a/<path>         the app's own pages and files (offline.html, tech.html, …)
 *   GET  /qa?o=<url>       a Quran recitation kept on the frame (QuranStore), else back to the network
 * The built-in extension (assets/salahext) defines the objects in the page; only it holds the key.
 * 127.0.0.1 only: nothing off the frame can reach it.
 */
final class BridgeServer {
    static final int PORT = 47610;
    static final String BASE = "http://127.0.0.1:" + PORT;
    static final String ASSETS = BASE + "/a/";
    private static final String KEY = "deeb930e5f9fb8721a08e5588a3d11dd";
    private static final String T = "SalahBridge";
    private static BridgeServer one;

    private final Context ctx;
    private final Map<String, Object> objs = new ConcurrentHashMap<>();
    private volatile HostControl host;

    static synchronized BridgeServer get(Context c) {
        if (one == null) { one = new BridgeServer(c.getApplicationContext()); one.start(); }
        return one;
    }
    private BridgeServer(Context c) { ctx = c; }

    void register(String name, Object o) { objs.put(name, o); if (o instanceof HostControl) host = (HostControl) o; }

    /** file:///android_asset/x  <->  http://127.0.0.1:47610/a/x */
    static String toServer(String url) { return url != null && url.startsWith("file:///android_asset/") ? ASSETS + url.substring(22) : url; }
    static String fromServer(String url) { return url != null && url.startsWith(ASSETS) ? "file:///android_asset/" + url.substring(ASSETS.length()) : url; }

    private void start() {
        Thread t = new Thread(() -> {
            try (ServerSocket ss = new ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))) {
                ss.setReuseAddress(true);
                Log.i(T, "listening on " + BASE);
                while (true) {
                    final Socket s = ss.accept();
                    new Thread(() -> serve(s), "bridge-req").start();
                }
            } catch (Throwable e) { Log.e(T, "bridge server stopped", e); }
        }, "bridge");
        t.setDaemon(true);
        t.start();
    }

    /** Which bridge object a page gets: the technician and self-test pages their own, everything else SalahFrame. */
    private static String objFor(String page) {
        String p = fromServer(page == null ? "" : page);
        if (p.startsWith("file:///android_asset/tech.html")) return "Tech";
        if (p.startsWith("file:///android_asset/selftest.html")) return "SelfTest";
        return "SalahFrame";
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String line = readLine(in);
            if (line == null) return;
            String[] rl = line.split(" ");
            if (rl.length < 2) return;
            String method = rl[0], target = rl[1];
            Map<String, String> h = new HashMap<>();
            for (String l; (l = readLine(in)) != null && !l.isEmpty(); ) {
                int i = l.indexOf(':');
                if (i > 0) h.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
            }
            byte[] body = new byte[0];
            if (h.containsKey("content-length")) {
                int n = Integer.parseInt(h.get("content-length"));
                body = new byte[n];
                int got = 0; while (got < n) { int k = in.read(body, got, n - got); if (k < 0) break; got += k; }
            }
            OutputStream out = sock.getOutputStream();
            String origin = h.get("origin");
            String path = target, query = "";
            int q = target.indexOf('?'); if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }

            if ("OPTIONS".equals(method)) { send(out, 204, "text/plain", new byte[0], origin, null); return; }
            if (path.startsWith("/a/")) { asset(out, path.substring(3), origin); return; }
            if (path.equals("/qa")) { quran(out, param(query, "o"), h.get("range"), origin); return; }
            if (!KEY.equals(h.get("x-salah-key"))) { send(out, 403, "text/plain", "no".getBytes(), origin, null); return; }
            if (path.equals("/hello")) {
                String page = param(query, "u"), name = objFor(page);
                JSONObject o = new JSONObject(), all = new JSONObject();
                Object bridge = objs.get(name);
                if (bridge != null) {
                    JSONArray ms = new JSONArray();
                    for (Method m : bridge.getClass().getMethods()) if (m.isAnnotationPresent(JavascriptInterface.class)) ms.put(m.getName());
                    all.put(name, ms);
                }
                o.put("objs", all);
                send(out, 200, "application/json", o.toString().getBytes(StandardCharsets.UTF_8), origin, null);
                return;
            }
            if (path.equals("/c") && "POST".equals(method)) {
                JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                String page = req.optString("u"), name = req.optString("o"), m = req.optString("m");
                JSONArray a = req.optJSONArray("a"); if (a == null) a = new JSONArray();
                JSONObject res = new JSONObject();
                if (!name.equals(objFor(page))) { send(out, 403, "text/plain", "no".getBytes(), origin, null); return; }
                Object r = call(name, m, a, page);
                res.put("r", r == null ? JSONObject.NULL : r);
                send(out, 200, "application/json", res.toString().getBytes(StandardCharsets.UTF_8), origin, null);
                return;
            }
            send(out, 404, "text/plain", "not found".getBytes(), origin, null);
        } catch (Throwable e) { Log.w(T, "request failed", e); }
    }

    /** The named method on the named bridge object, with the page's arguments converted as WebView would. */
    private Object call(String name, String m, JSONArray a, String page) throws Exception {
        Object o = objs.get(name);
        if (o == null) return null;
        for (Method x : o.getClass().getMethods()) {
            if (!x.getName().equals(m) || !x.isAnnotationPresent(JavascriptInterface.class)) continue;
            Class<?>[] pt = x.getParameterTypes();
            if (pt.length != a.length()) continue;
            Object[] args = new Object[pt.length];
            for (int i = 0; i < pt.length; i++) args[i] = conv(a.opt(i), pt[i]);
            if (o instanceof HostControl) {
                /* the same rule as a WebView's page start: what the site may do, what the app's own pages may do */
                String p = fromServer(page);
                HostControl hc = (HostControl) o;
                hc.trusted = MainActivity.isOurs(p);
                hc.local = p.startsWith("file:///android_asset/");
                return x.invoke(o, args);
            }
            return x.invoke(o, args);
        }
        Log.w(T, "no method " + name + "." + m + "/" + a.length());
        return null;
    }

    private static Object conv(Object v, Class<?> t) {
        if (v == null || v == JSONObject.NULL) {
            if (t == boolean.class) return false;
            if (t == int.class) return 0;
            if (t == long.class) return 0L;
            if (t == double.class) return 0d;
            if (t == float.class) return 0f;
            return null;
        }
        if (t == String.class) return String.valueOf(v);
        if (t == boolean.class || t == Boolean.class) return v instanceof Boolean ? v : Boolean.parseBoolean(String.valueOf(v));
        double d = v instanceof Number ? ((Number) v).doubleValue() : Double.parseDouble(String.valueOf(v));
        if (t == int.class || t == Integer.class) return (int) d;
        if (t == long.class || t == Long.class) return (long) d;
        if (t == float.class || t == Float.class) return (float) d;
        return d;
    }

    private void asset(OutputStream out, String rel, String origin) throws IOException {
        rel = URLDecoder.decode(rel, "UTF-8");
        if (rel.contains("..")) { send(out, 404, "text/plain", new byte[0], origin, null); return; }
        try (InputStream is = ctx.getAssets().open(rel)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384]; for (int k; (k = is.read(b)) > 0; ) bo.write(b, 0, k);
            send(out, 200, mime(rel), bo.toByteArray(), origin, null);
        } catch (IOException e) { send(out, 404, "text/plain", new byte[0], origin, null); }
    }

    private void quran(OutputStream out, String orig, String range, String origin) throws IOException {
        QuranStore.Served f = host == null || orig == null ? null : host.quran.serve(android.net.Uri.parse(orig).getPath(), range);
        if (f == null) {
            String back = orig == null ? "/" : orig + (orig.contains("?") ? "&" : "?") + "direct=1";
            Map<String, String> x = new HashMap<>(); x.put("Location", back);
            send(out, 302, "text/plain", new byte[0], origin, x);
            return;
        }
        StringBuilder hd = new StringBuilder("HTTP/1.1 " + f.status + " " + (f.status == 206 ? "Partial Content" : f.status == 416 ? "Range Not Satisfiable" : "OK") + "\r\n");
        for (Map.Entry<String, String> e : f.headers.entrySet()) hd.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        hd.append("Content-Type: ").append(f.mime).append("\r\nConnection: close\r\n\r\n");
        out.write(hd.toString().getBytes(StandardCharsets.UTF_8));
        try (InputStream is = f.body) { byte[] b = new byte[65536]; for (int k; (k = is.read(b)) > 0; ) out.write(b, 0, k); }
        out.flush();
    }

    private static void send(OutputStream out, int code, String type, byte[] body, String origin, Map<String, String> extra) throws IOException {
        StringBuilder sb = new StringBuilder("HTTP/1.1 " + code + " " + (code == 200 ? "OK" : code == 204 ? "No Content" : code == 302 ? "Found" : code == 403 ? "Forbidden" : "Not Found") + "\r\n");
        sb.append("Content-Type: ").append(type).append("\r\nContent-Length: ").append(body.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: ").append(origin == null ? "*" : origin).append("\r\n");
        sb.append("Access-Control-Allow-Headers: X-Salah-Key, Content-Type, Range\r\nAccess-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        sb.append("Cache-Control: no-store\r\nConnection: close\r\n");
        if (extra != null) for (Map.Entry<String, String> e : extra.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String mime(String p) {
        String l = p.toLowerCase(Locale.ROOT);
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".ttf")) return "font/ttf";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    private static String param(String q, String k) {
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0 && kv.substring(0, i).equals(k)) { try { return URLDecoder.decode(kv.substring(i + 1), "UTF-8"); } catch (Exception e) { return null; } }
        }
        return null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) { if (c == '\n') return b.toString("UTF-8"); if (c != '\r') b.write(c); }
        return b.size() == 0 ? null : b.toString("UTF-8");
    }
}
