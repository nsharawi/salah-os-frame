package com.paltech.salahos;

import android.content.Context;
import android.os.Environment;
import android.os.StatFs;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Quran recitations kept on the frame, so they play with no internet.
 *
 * The page hands over a plan (which reciters, in what order, each surah's file and size). One
 * worker thread fetches what is missing, one surah file at a time, into the app's own folder on the
 * frame's storage while it has room (keeping {@link #KEEP_FREE} free for Android), then onto a
 * microSD card when one is in. Each file is written to a .part file, resumed with an HTTP Range
 * after a cut, and renamed only once its size matches. A surah's word-timing file is kept beside it.
 *
 * The page plays a kept file from /qa/&lt;reciter&gt;/&lt;SSS&gt;.mp3 on its own address; the
 * WebView client hands those requests here ({@link #intercept}), with byte ranges so seeking in a
 * long surah works. Anything not kept falls through to the network as before.
 *
 * Folders are the app's own (getExternalFilesDirs): no storage permission, removed with the app.
 */
final class QuranStore {
    private static final String TAG = "SalahQuran";
    /** Room left free on the frame's own storage for Android and the app. */
    private static final long KEEP_FREE = 2L * 1024 * 1024 * 1024;
    /** Room left free on a card. */
    private static final long KEEP_FREE_CARD = 200L * 1024 * 1024;
    private static final Pattern PATH = Pattern.compile("^(?:/t/[^/]+)?/qa/([a-z0-9-]{1,40})/(\\d{3})\\.(mp3|json)$");
    private static final Pattern KEY = Pattern.compile("^[a-z0-9-]{1,40}$");

    private final Context ctx;
    private volatile JSONArray plan = new JSONArray();
    private volatile Thread worker;
    private volatile String phase = "idle", cur = "", why = "";
    private volatile long curDone, curSize;

    QuranStore(Context c) { ctx = c.getApplicationContext(); }

    /* ---- where files live ---- */

    /** The usable volumes: [0] the frame's own storage, then any card. */
    private File[] roots() {
        File[] d = ctx.getExternalFilesDirs(null);
        if (d == null) d = new File[0];
        java.util.ArrayList<File> out = new java.util.ArrayList<>();
        for (File f : d) {
            if (f == null) continue;
            try { if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(f))) continue; } catch (Throwable t) { continue; }
            out.add(new File(f, "quran"));
        }
        if (out.isEmpty()) out.add(new File(ctx.getFilesDir(), "quran"));
        return out.toArray(new File[0]);
    }

    private static String p3(int n) { return String.format(Locale.US, "%03d", n); }

    /** The kept file for a reciter's surah (mp3 or json), on whichever volume holds it, or null. */
    File find(String key, int n, String ext) {
        if (key == null || !KEY.matcher(key).matches() || n < 1 || n > 114) return null;
        for (File r : roots()) {
            File f = new File(new File(r, key), p3(n) + "." + ext);
            if (f.isFile() && f.length() > 0) return f;
        }
        return null;
    }

    private static long free(File dir) {
        try { File d = dir; while (d != null && !d.exists()) d = d.getParentFile(); if (d == null) return 0; StatFs s = new StatFs(d.getPath()); return s.getAvailableBytes(); }
        catch (Throwable t) { return 0; }
    }
    private static long total(File dir) {
        try { File d = dir; while (d != null && !d.exists()) d = d.getParentFile(); if (d == null) return 0; StatFs s = new StatFs(d.getPath()); return s.getTotalBytes(); }
        catch (Throwable t) { return 0; }
    }

    /** Bytes the kept recitations take, on every volume (Settings, System, Storage). */
    long bytes() {
        long n = 0;
        for (File r : roots()) n += du(r);
        return n;
    }
    static long du(File f) {
        if (f == null) return 0;
        if (f.isFile()) return f.length();
        File[] k = f.listFiles(); long n = 0;
        if (k != null) for (File x : k) n += du(x);
        return n;
    }

    /** The volume for a new file of this size: the frame first, then a card; null when none has room. */
    private File target(long size) {
        File[] r = roots();
        for (int i = 0; i < r.length; i++) {
            long keep = i == 0 ? KEEP_FREE : KEEP_FREE_CARD;
            if (free(r[i]) - size > keep) return r[i];
        }
        return null;
    }

    /* ---- the page's side (through SalahFrame) ---- */

    boolean has(String key, int n) { return find(key, n, "mp3") != null; }

    /** Take a new plan: [{k, url, words, files: [[n, size], ...]}, ...] in the order wanted; url and words are
     *  address templates where {n} is the surah ({n} in url as three digits, in words as the plain number). */
    synchronized void sync(String json) {
        try { plan = new JSONArray(json); } catch (Throwable t) { Log.w(TAG, "bad plan", t); return; }
        /* reciters no longer in the plan (hidden in the Library, or dropped) give their room back */
        java.util.HashSet<String> keep = new java.util.HashSet<>();
        for (int i = 0; i < plan.length(); i++) { JSONObject o = plan.optJSONObject(i); if (o != null) keep.add(o.optString("k")); }
        for (File r : roots()) {
            File[] ks = r.listFiles();
            if (ks != null) for (File k : ks) if (k.isDirectory() && !keep.contains(k.getName())) rm(k);
        }
        if (worker == null || !worker.isAlive()) {
            worker = new Thread(this::run, "quran-store");
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.start();
        }
    }

    void delete(String key) { if (key != null && KEY.matcher(key).matches()) for (File r : roots()) rm(new File(r, key)); }

    private static void rm(File f) {
        File[] c = f.listFiles(); if (c != null) for (File x : c) rm(x);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** {phase, why, cur, done, size, volumes: [{free, total, card}], have: {key: count}} */
    String state() {
        try {
            JSONObject o = new JSONObject();
            o.put("phase", phase); o.put("why", why); o.put("cur", cur); o.put("done", curDone); o.put("size", curSize);
            JSONArray v = new JSONArray(); File[] r = roots();
            for (int i = 0; i < r.length; i++) { JSONObject x = new JSONObject(); x.put("free", free(r[i])); x.put("total", total(r[i])); x.put("card", i > 0); v.put(x); }
            o.put("volumes", v);
            JSONObject have = new JSONObject();
            Map<String, Integer> cnt = new HashMap<>();
            for (File root : r) { File[] ks = root.listFiles(); if (ks == null) continue;
                for (File k : ks) { File[] fs = k.listFiles(); if (fs == null) continue; int c = 0; for (File f : fs) if (f.getName().endsWith(".mp3")) c++;
                    Integer was = cnt.get(k.getName()); cnt.put(k.getName(), (was == null ? 0 : was) + c); } }
            for (Map.Entry<String, Integer> e : cnt.entrySet()) have.put(e.getKey(), e.getValue());
            o.put("have", have);
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    /* ---- the worker ---- */

    private void run() {
        try {
            phase = "busy"; why = "";
            JSONArray p = plan;
            for (int i = 0; i < p.length(); i++) {
                JSONObject r = p.optJSONObject(i); if (r == null) continue;
                String key = r.optString("k"), url = r.optString("url"), words = r.optString("words");
                if (!KEY.matcher(key).matches() || !url.startsWith("https://")) continue;
                JSONArray files = r.optJSONArray("files"); if (files == null) continue;
                for (int j = 0; j < files.length(); j++) {
                    if (p != plan) { run(); return; }                 /* a new plan came: start over with it */
                    JSONArray f = files.optJSONArray(j); if (f == null) continue;
                    int n = f.optInt(0); long size = f.optLong(1);
                    if (n < 1 || n > 114 || size <= 0) continue;
                    File have = find(key, n, "mp3");
                    if (have != null && have.length() == size) {
                        if (!words.isEmpty() && find(key, n, "json") == null) fetchSmall(words.replace("{n}", String.valueOf(n)), new File(have.getParentFile(), p3(n) + ".json"));
                        continue;
                    }
                    File vol = target(size);
                    if (vol == null) { phase = "full"; why = "no room"; return; }
                    File dir = new File(vol, key);
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                    cur = key + "/" + n; curSize = size; curDone = 0;
                    if (!fetch(url.replace("{n}", p3(n)), new File(dir, p3(n) + ".mp3"), size)) { phase = "wait"; why = "network"; sleep(60_000); i = -1; break; }
                    if (!words.isEmpty()) fetchSmall(words.replace("{n}", String.valueOf(n)), new File(dir, p3(n) + ".json"));
                }
            }
            phase = "done"; cur = "";
        } catch (Throwable t) { Log.w(TAG, "worker", t); phase = "error"; why = String.valueOf(t.getMessage()); }
        finally { if (!"busy".equals(phase)) { /* finished one way or another */ } }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    /** Fetch one file to out, resuming a .part; true when it is whole (its size matches). */
    private boolean fetch(String url, File out, long size) {
        File part = new File(out.getPath() + ".part");
        for (int attempt = 0; attempt < 4; attempt++) {
            HttpURLConnection c = null;
            try {
                long from = part.isFile() ? part.length() : 0;
                if (from > size) { //noinspection ResultOfMethodCallIgnored
                    part.delete(); from = 0; }
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20_000); c.setReadTimeout(60_000);
                c.setRequestProperty("User-Agent", "SalahOS-frame");
                if (from > 0) c.setRequestProperty("Range", "bytes=" + from + "-");
                int code = c.getResponseCode();
                boolean append = from > 0 && code == 206;
                if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                if (!append) from = 0;
                curDone = from;
                try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part, append)) {
                    byte[] b = new byte[64 * 1024]; int k;
                    while ((k = in.read(b)) > 0) { o.write(b, 0, k); curDone += k; }
                }
                if (part.length() == size) { //noinspection ResultOfMethodCallIgnored
                    out.delete(); return part.renameTo(out); }
                if (part.length() > size) { //noinspection ResultOfMethodCallIgnored
                    part.delete(); }
            } catch (Throwable t) {
                Log.w(TAG, "fetch " + url + ": " + t.getMessage());
                sleep(5_000L * (attempt + 1));
            } finally { if (c != null) c.disconnect(); }
        }
        return false;
    }

    private static void fetchSmall(String url, File out) {
        if (!url.startsWith("https://")) return;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20_000); c.setReadTimeout(30_000);
            if (c.getResponseCode() != 200) return;
            File part = new File(out.getPath() + ".part");
            try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part)) {
                byte[] b = new byte[16 * 1024]; int k; while ((k = in.read(b)) > 0) o.write(b, 0, k);
            }
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            //noinspection ResultOfMethodCallIgnored
            part.renameTo(out);
        } catch (Throwable t) { Log.w(TAG, "fetch " + url + ": " + t.getMessage()); }
        finally { if (c != null) c.disconnect(); }
    }

    /* ---- serving kept files to the page ---- */

    /** A kept file for /qa/&lt;reciter&gt;/&lt;SSS&gt;.mp3|json on our address, with byte ranges; else null (network). */
    /** A kept recitation, ready to send: for the WebView (intercept) and for GeckoView's loopback (BridgeServer). */
    static final class Served {
        int status; String mime, charset; Map<String, String> headers; InputStream body;
    }

    WebResourceResponse intercept(WebResourceRequest req) {
        if (!"GET".equalsIgnoreCase(req.getMethod())) return null;
        String range = null;
        Map<String, String> rh = req.getRequestHeaders();
        if (rh != null) for (Map.Entry<String, String> e : rh.entrySet()) if ("range".equalsIgnoreCase(e.getKey())) range = e.getValue();
        Served s = serve(req.getUrl().getPath(), range);
        if (s == null) return null;
        String reason = s.status == 206 ? "Partial Content" : s.status == 416 ? "Range Not Satisfiable" : "OK";
        return new WebResourceResponse(s.mime, s.charset, s.status, reason, s.headers, s.body);
    }

    /** The kept file for a /qa/ path, with byte ranges; null when it isn't kept (the network serves it). */
    Served serve(String path, String range) {
        try {
            Matcher m = PATH.matcher(path == null ? "" : path);
            if (!m.matches()) return null;
            boolean mp3 = "mp3".equals(m.group(3));
            File f = find(m.group(1), Integer.parseInt(m.group(2)), m.group(3));
            if (f == null) return null;
            long len = f.length();
            Served s = new Served();
            Map<String, String> h = new HashMap<>();
            h.put("Accept-Ranges", "bytes");
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-store");
            s.headers = h;
            s.mime = mp3 ? "audio/mpeg" : "application/json";
            long start = 0, end = len - 1;
            Matcher r = range == null ? null : Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range.trim());
            if (r != null && r.matches()) {
                if (!r.group(1).isEmpty()) { start = Long.parseLong(r.group(1)); if (!r.group(2).isEmpty()) end = Math.min(len - 1, Long.parseLong(r.group(2))); }
                else if (!r.group(2).isEmpty()) { start = Math.max(0, len - Long.parseLong(r.group(2))); }
                if (start >= len || start > end) {
                    h.put("Content-Range", "bytes */" + len);
                    s.status = 416; s.body = new java.io.ByteArrayInputStream(new byte[0]);
                    return s;
                }
                h.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
                h.put("Content-Length", String.valueOf(end - start + 1));
                s.status = 206; s.body = slice(f, start, end - start + 1);
                return s;
            }
            h.put("Content-Length", String.valueOf(len));
            s.status = 200; s.charset = mp3 ? null : "utf-8"; s.body = new FileInputStream(f);
            return s;
        } catch (Throwable t) { Log.w(TAG, "serve", t); return null; }
    }

    /** count bytes of f from start. */
    private static InputStream slice(File f, long start, final long count) throws IOException {
        FileInputStream in = new FileInputStream(f);
        long s = start; while (s > 0) { long k = in.skip(s); if (k <= 0) break; s -= k; }
        return new FilterInputStream(in) {
            long left = count;
            @Override public int read() throws IOException { if (left <= 0) return -1; int b = super.read(); if (b >= 0) left--; return b; }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) return -1; int k = super.read(b, off, (int) Math.min(len, left)); if (k > 0) left -= k; return k; }
        };
    }
}
