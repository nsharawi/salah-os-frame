package com.paltech.salahos;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Plain http to devices on the home network (speakers, TVs). The app forbids cleartext traffic
 * (usesCleartextTraffic="false"), which HttpURLConnection enforces, so LAN devices that only speak http are reached
 * over a plain socket here instead. Only for addresses found on the Wi-Fi: anything on the internet goes over https.
 */
final class LanHttp {
    static final class Res {
        int code; final Map<String, String> head = new LinkedHashMap<>(); byte[] body = new byte[0];
        String text() { return new String(body, StandardCharsets.UTF_8); }
        String header(String k) { String v = head.get(k.toLowerCase(Locale.ROOT)); return v == null ? "" : v; }
    }

    private LanHttp() { }

    static Res get(String url) throws IOException { return req("GET", url, null, null, 3000, 4000); }

    static Res req(String method, String url, Map<String, String> headers, byte[] body, int connectMs, int readMs) throws IOException {
        URL u = new URL(url);
        if (!"http".equals(u.getProtocol())) throw new IOException("http only");
        int port = u.getPort() < 0 ? 80 : u.getPort();
        String path = u.getFile().isEmpty() ? "/" : u.getFile();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(u.getHost(), port), connectMs);
            s.setSoTimeout(readMs);
            StringBuilder h = new StringBuilder();
            h.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            h.append("Host: ").append(u.getHost()).append(':').append(port).append("\r\n");
            h.append("Connection: close\r\nUser-Agent: SalahOS/1.0 UPnP/1.0\r\n");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            if (body != null) h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("\r\n");
            OutputStream o = s.getOutputStream();
            o.write(h.toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) o.write(body);
            o.flush();
            return read(s.getInputStream());
        }
    }

    /** the address this device uses to reach host (the frame's Wi-Fi address, for a speaker to call back) */
    static String localFor(String host, int port) {
        try (Socket s = new Socket()) { s.connect(new InetSocketAddress(host, port), 2000); return s.getLocalAddress().getHostAddress(); }
        catch (Exception e) { return null; }
    }

    static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) { if (c == '\n') break; if (c != '\r') b.write(c); if (b.size() > 8192) throw new IOException("line too long"); }
        if (c < 0 && b.size() == 0) return null;
        return b.toString("ISO-8859-1");
    }

    private static Res read(InputStream in) throws IOException {
        Res r = new Res();
        String st = line(in);
        if (st == null || !st.startsWith("HTTP/")) throw new IOException("no answer");
        String[] p = st.split(" ", 3);
        r.code = Integer.parseInt(p[1].trim());
        for (String l; (l = line(in)) != null && !l.isEmpty(); ) {
            int i = l.indexOf(':'); if (i > 0) r.head.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if ("chunked".equalsIgnoreCase(r.header("transfer-encoding"))) {
            while (true) {
                String sz = line(in); if (sz == null) break;
                int semi = sz.indexOf(';'); if (semi >= 0) sz = sz.substring(0, semi);
                int n = Integer.parseInt(sz.trim(), 16);
                if (n == 0) break;
                copy(in, b, n);
                line(in);
            }
        } else if (!r.header("content-length").isEmpty()) copy(in, b, Integer.parseInt(r.header("content-length")));
        else { byte[] x = new byte[4096]; int n; while ((n = in.read(x)) > 0 && b.size() < (1 << 20)) b.write(x, 0, n); }
        r.body = b.toByteArray();
        return r;
    }

    private static void copy(InputStream in, ByteArrayOutputStream b, int n) throws IOException {
        if (n > (1 << 20)) throw new IOException("too big");
        byte[] x = new byte[4096];
        while (n > 0) { int k = in.read(x, 0, Math.min(x.length, n)); if (k < 0) throw new IOException("cut short"); b.write(x, 0, k); n -= k; }
    }
}
