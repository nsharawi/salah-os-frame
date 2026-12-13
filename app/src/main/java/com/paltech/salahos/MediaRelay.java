package com.paltech.salahos;

import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Hands a sound to a speaker on the home network over plain http. Many DLNA speakers and receivers can't open https
 * (and some refuse the certificate), so the frame offers each public https file it sends to one at
 * http://<frame>:8644/m/<n>.mp3 and passes the speaker's requests (Range included, for seeking) on to the real address.
 * Only files the frame itself asked a speaker to play are served: it is not an open proxy.
 */
final class MediaRelay {
    private static final String TAG = "SalahRelay";
    private static MediaRelay one;

    private final Map<Integer, String> urls = new LinkedHashMap<Integer, String>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, String> e) { return size() > 24; }
    };
    private int next = 1;
    private ServerSocket ss;

    static synchronized MediaRelay get() { if (one == null) one = new MediaRelay(); return one; }

    private synchronized int port() {
        if (ss != null && !ss.isClosed()) return ss.getLocalPort();
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            try { ss.bind(new InetSocketAddress(8644)); } catch (IOException busy) { ss = new ServerSocket(0); }
            final ServerSocket s0 = ss;
            Thread t = new Thread(() -> {
                while (!s0.isClosed()) {
                    try { final Socket c = s0.accept(); new Thread(() -> serve(c), "relay-conn").start(); }
                    catch (IOException e) { if (!s0.isClosed()) Log.w(TAG, "accept " + e); }
                }
            }, "relay");
            t.setDaemon(true); t.start();
            return ss.getLocalPort();
        } catch (IOException e) { Log.w(TAG, "listen " + e); ss = null; return -1; }
    }

    /** the http address a speaker on the Wi-Fi can open for url; me = the frame's own address toward that speaker */
    synchronized String offer(String url, String me) {
        int p = port();
        if (p < 0 || me == null) return null;
        for (Map.Entry<Integer, String> e : urls.entrySet()) if (e.getValue().equals(url)) return "http://" + me + ":" + p + "/m/" + e.getKey() + ".mp3";
        int n = next++;
        urls.put(n, url);
        return "http://" + me + ":" + p + "/m/" + n + ".mp3";
    }

    /** the https address behind a relay address (or the address itself) */
    synchronized String real(String u) {
        if (u == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/m/(\\d+)\\.mp3$").matcher(u);
        if (m.find()) { String r = urls.get(Integer.parseInt(m.group(1))); if (r != null) return r; }
        return u;
    }

    private void serve(Socket c) {
        WifiHold.on();
        try { serve1(c); } finally { WifiHold.off(); }
    }

    private void serve1(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(15000);
            InputStream in = s.getInputStream();
            String rl = LanHttp.line(in);
            if (rl == null) return;
            String range = null;
            for (String l; (l = LanHttp.line(in)) != null && !l.isEmpty(); ) if (l.toLowerCase(Locale.ROOT).startsWith("range:")) range = l.substring(6).trim();
            String[] p = rl.split(" ");
            OutputStream out = s.getOutputStream();
            String url = null;
            if (p.length >= 2) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("^/m/(\\d+)\\.mp3").matcher(p[1]);
                if (m.find()) synchronized (this) { url = urls.get(Integer.parseInt(m.group(1))); }
            }
            boolean head = "HEAD".equals(p[0]);
            if (url == null || !(head || "GET".equals(p[0]))) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(8000); h.setReadTimeout(15000); h.setInstanceFollowRedirects(true);
            if (head) h.setRequestMethod("HEAD");
            if (range != null) h.setRequestProperty("Range", range);
            int code = h.getResponseCode();
            StringBuilder hd = new StringBuilder("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : code == 200 ? " OK" : " Error").append("\r\n");
            hd.append("Content-Type: audio/mpeg\r\nAccept-Ranges: bytes\r\nConnection: close\r\n");
            hd.append("transferMode.dlna.org: Streaming\r\ncontentFeatures.dlna.org: DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n");
            long len = h.getContentLengthLong();
            if (len >= 0) hd.append("Content-Length: ").append(len).append("\r\n");
            String cr = h.getHeaderField("Content-Range");
            if (cr != null) hd.append("Content-Range: ").append(cr).append("\r\n");
            hd.append("\r\n");
            out.write(hd.toString().getBytes(StandardCharsets.US_ASCII));
            if (!head && code < 400) {
                try (InputStream src = h.getInputStream()) { byte[] b = new byte[16384]; int n; while ((n = src.read(b)) > 0) out.write(b, 0, n); }
            }
            out.flush();
            h.disconnect();
        } catch (Exception e) { Log.d(TAG, "serve " + e); }
    }
}
