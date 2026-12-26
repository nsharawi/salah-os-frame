package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Play on a Sonos speaker or any DLNA / UPnP speaker on the Wi-Fi (Settings, Adhan & adhkar, Play on; Dean, Dec 2026).
 *
 * Speakers are found with SSDP (MediaRenderer, and Sonos's ZonePlayer), and each one's description gives the
 * addresses of its AVTransport (play, pause, seek, what it is doing) and RenderingControl (volume). A sound is played by
 * SetAVTransportURI with the file's address and Play; the next sound (the Quran's next ayah) is queued with
 * SetNextAVTransportURI so it follows with no gap where the speaker supports it. The speaker opens the file through the
 * frame (MediaRelay, plain http), since many DLNA speakers can't open https. The page reads state() about twice a
 * second, as for Cast; this class asks the speaker what it is doing every half second while a sound is on.
 *
 * Sonos: a room is listed once (a stereo pair or a home theatre is several players with one room name), and a sound
 * for a room goes to the coordinator of the group the room is in now (ZoneGroupTopology), which plays it in every
 * room of that group. The speaker's own volume is set for the sound and put back afterwards.
 */
class UpnpOut implements SpeakerOut {
    private static final String TAG = "SalahUpnp";
    static final String P = "upnp:";
    private static final String AVT = ":service:AVTransport:", RC = ":service:RenderingControl:", ZGT = ":service:ZoneGroupTopology:";

    static final class Dev {
        String id, name = "", model = "", kind = "dlna", loc, udn, host;
        String avt, avtType, rc, rcType, zgt, zgtType;
        long seen;
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    /* every player found, by its description address; the list the page sees is built from these */
    private final Map<String, Dev> byLoc = new ConcurrentHashMap<>();
    /* the speakers to list, by id */
    private final Map<String, Dev> devs = new ConcurrentHashMap<>();
    private volatile boolean scanning;
    private volatile long scanUntil;

    UpnpOut(Context c, SharedPreferences p) { ctx = c == null ? null : c.getApplicationContext(); prefs = p; }

    @Override public boolean owns(String id) { return id != null && id.startsWith(P); }

    /* ---------------- finding speakers: SSDP, about 5 s, again while the picker is open ---------------- */

    private static final String[] ST = { "urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:ZonePlayer:1" };

    @Override public void scan() {
        scanUntil = System.currentTimeMillis() + 15000;
        if (scanning) return;
        scanning = true;
        new Thread(() -> {
            WifiManager.MulticastLock lock = null;
            try {
                WifiManager wm = ctx == null ? null : (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) { lock = wm.createMulticastLock("salahos-upnp"); lock.setReferenceCounted(false); lock.acquire(); }
                try (MulticastSocket s = new MulticastSocket()) {
                    s.setSoTimeout(700);
                    InetAddress grp = InetAddress.getByName("239.255.255.250");
                    long nextAsk = 0; int asks = 0;
                    while (System.currentTimeMillis() < Math.min(scanUntil, System.currentTimeMillis() + 20000) || asks < 2) {
                        long now = System.currentTimeMillis();
                        if (now >= nextAsk) {
                            asks++; nextAsk = now + (asks < 3 ? 1500 : 5000);
                            for (String st : ST) {
                                byte[] m = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: " + st + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                                s.send(new DatagramPacket(m, m.length, grp, 1900));
                            }
                        }
                        try {
                            byte[] buf = new byte[2048]; DatagramPacket p = new DatagramPacket(buf, buf.length); s.receive(p);
                            String loc = header(new String(buf, 0, p.getLength(), StandardCharsets.US_ASCII), "LOCATION");
                            if (!loc.isEmpty()) found(loc);
                        } catch (SocketTimeoutException ignored) { }
                    }
                }
            } catch (Exception e) { Log.w(TAG, "ssdp " + e); }
            try { if (lock != null && lock.isHeld()) lock.release(); } catch (Exception ignored) { }
            scanning = false;
        }, "upnp-scan").start();
    }

    private static String header(String r, String name) {
        Matcher m = Pattern.compile("(?im)^" + name + ":\\s*(.+?)\\s*$").matcher(r);
        return m.find() ? m.group(1) : "";
    }

    private final Map<String, Long> asked = new ConcurrentHashMap<>();

    /** a description address heard: read it (once a minute at most) and list the speaker */
    void found(final String loc) {
        Long t = asked.get(loc);
        if (t != null && System.currentTimeMillis() - t < 60000) { Dev d = byLoc.get(loc); if (d != null) d.seen = System.currentTimeMillis(); return; }
        asked.put(loc, System.currentTimeMillis());
        new Thread(() -> {
            Dev d = describe(loc);
            if (d == null || d.avt == null) return;
            byLoc.put(loc, d);
            if ("sonos".equals(d.kind)) rooms(d); else { devs.put(d.id, d); follow(d); }
        }, "upnp-desc").start();
    }

    /** reads a player's description: its name, model and control addresses */
    static Dev describe(String loc) {
        try {
            LanHttp.Res r = LanHttp.get(loc);
            if (r.code != 200) return null;
            String x = r.text();
            Dev d = new Dev();
            d.loc = loc; d.seen = System.currentTimeMillis();
            URL u = new URL(loc); d.host = u.getHost();
            String base = tag(x, "URLBase"); if (base.isEmpty()) base = u.getProtocol() + "://" + u.getHost() + ":" + (u.getPort() < 0 ? 80 : u.getPort()) + "/";
            d.udn = tag(x, "UDN").replaceFirst("^uuid:", "");
            d.name = tag(x, "friendlyName");
            d.model = tag(x, "modelName");
            String mf = tag(x, "manufacturer");
            Matcher m = Pattern.compile("<service>(.*?)</service>", Pattern.DOTALL).matcher(x);
            while (m.find()) {
                String sv = m.group(1), type = tag(sv, "serviceType"), ctl = tag(sv, "controlURL");
                if (ctl.isEmpty()) continue;
                String abs = new URL(new URL(base), ctl).toString();
                if (type.contains(AVT) && d.avt == null) { d.avt = abs; d.avtType = type; }
                else if (type.contains(RC) && d.rc == null) { d.rc = abs; d.rcType = type; }
                else if (type.contains(ZGT) && d.zgt == null) { d.zgt = abs; d.zgtType = type; }
            }
            if (mf.toLowerCase(java.util.Locale.ROOT).startsWith("sonos") || d.zgt != null) {
                d.kind = "sonos";
                String room = tag(x, "roomName"); if (!room.isEmpty()) d.name = room;
                String dn = tag(x, "displayName"); if (!dn.isEmpty()) d.model = "Sonos " + dn.replaceFirst("(?i)^sonos\\s*", "");
                else if (!d.model.toLowerCase(java.util.Locale.ROOT).startsWith("sonos")) d.model = "Sonos " + d.model;
            }
            d.id = P + d.udn;
            if (d.name.isEmpty()) d.name = d.model.isEmpty() ? d.host : d.model;
            return d;
        } catch (Exception e) { Log.d(TAG, "describe " + loc + ": " + e); return null; }
    }

    /** the Sonos rooms, from any player's ZoneGroupTopology: one entry per room (its first visible player) */
    private void rooms(Dev any) {
        List<String[]> ms = members(any);
        if (ms == null) { devs.put(any.id, any); follow(any); return; }
        Map<String, String[]> first = new LinkedHashMap<>();
        for (String[] mb : ms) {   /* {uuid, room, location, invisible, coordinator} */
            if ("1".equals(mb[3])) continue;
            String[] f = first.get(mb[1]);
            if (f == null || mb[0].compareTo(f[0]) < 0) first.put(mb[1], mb);
        }
        for (String[] mb : first.values()) {
            String id = P + mb[0];
            Dev d = devs.get(id);
            if (d == null) {
                d = new Dev(); d.id = id; d.udn = mb[0]; d.kind = "sonos"; d.loc = mb[2];
                Dev full = byLoc.get(mb[2]);
                d.model = full != null ? full.model : "Sonos";
                if (full == null) found(mb[2]);   /* read its model */
            }
            d.name = mb[1]; d.loc = mb[2]; d.seen = System.currentTimeMillis();
            Dev full = byLoc.get(mb[2]); if (full != null) d.model = full.model;
            devs.put(id, d);
            follow(d);
        }
    }

    /** every Sonos player in the household: {uuid, room, location, invisible, coordinator uuid}, or null */
    private static List<String[]> members(Dev any) {
        if (any.zgt == null) return null;
        try {
            Map<String, String> r = soap(any.zgt, any.zgtType, "GetZoneGroupState", new String[0]);
            String x = unesc(r.get("ZoneGroupState"));
            if (x.isEmpty()) return null;
            List<String[]> out = new ArrayList<>();
            Matcher g = Pattern.compile("<ZoneGroup\\b([^>]*)>(.*?)</ZoneGroup>", Pattern.DOTALL).matcher(x);
            while (g.find()) {
                String coord = attr(g.group(1), "Coordinator");
                Matcher m = Pattern.compile("<ZoneGroupMember\\b([^>]*?)/?>").matcher(g.group(2));
                while (m.find()) {
                    String a = m.group(1);
                    out.add(new String[]{ attr(a, "UUID"), unesc(attr(a, "ZoneName")), attr(a, "Location"), attr(a, "Invisible"), coord });
                }
            }
            return out;
        } catch (Exception e) { Log.d(TAG, "topology " + e); return null; }
    }

    /* the picked speaker moved to a new address: follow it */
    private void follow(Dev d) { if (prefs != null && d.id.equals(prefs.getString("upnpId", ""))) prefs.edit().putString("upnpLoc", d.loc).apply(); }

    @Override public void collect(JSONArray a) {
        try {
            for (Dev d : devs.values()) {
                if (System.currentTimeMillis() - d.seen > 10 * 60000) continue;
                a.put(new JSONObject().put("id", d.id).put("name", d.name).put("model", d.model).put("kind", d.kind).put("group", 0));
            }
        } catch (Exception ignored) { }
    }

    @Override public void pick(String id) {
        if (prefs == null) return;
        Dev d = id == null ? null : devs.get(id);
        SharedPreferences.Editor e = prefs.edit().putString("upnpId", owns(id) ? id : "");
        if (d != null) e.putString("upnpLoc", d.loc);
        e.apply();
    }

    /** where a sound for this speaker goes now: the player itself, or for a Sonos room its group's coordinator */
    Dev target(String id) {
        Dev d = devs.get(id);
        String loc = d != null ? d.loc : prefs != null && id.equals(prefs.getString("upnpId", "")) ? prefs.getString("upnpLoc", "") : "";
        if (loc == null || loc.isEmpty()) return null;
        Dev me = byLoc.get(loc);
        if (me == null || me.avt == null) { me = describe(loc); if (me == null || me.avt == null) return null; byLoc.put(loc, me); }
        if (!"sonos".equals(me.kind)) return me;
        List<String[]> ms = members(me);
        if (ms == null) return me;
        String uuid = id.substring(P.length()), coord = null;
        for (String[] mb : ms) if (mb[0].equals(uuid)) coord = mb[4];
        if (coord == null || coord.equals(me.udn)) return me;
        for (String[] mb : ms) if (mb[0].equals(coord)) {
            Dev c = byLoc.get(mb[2]);
            if (c == null || c.avt == null) { c = describe(mb[2]); if (c != null) byLoc.put(mb[2], c); }
            if (c != null && c.avt != null) return c;
        }
        return me;
    }

    /* ---------------- SOAP ---------------- */

    static final class Fault extends Exception { final int code; Fault(int c, String m) { super(m); code = c; } }

    /** calls action on a service; args are name, value pairs (in the order the service lists them); returns the answer's fields */
    static Map<String, String> soap(String ctl, String type, String action, String... args) throws Exception {
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:")
            .append(action).append(" xmlns:u=\"").append(type).append("\">");
        for (int i = 0; i + 1 < args.length; i += 2) b.append('<').append(args[i]).append('>').append(esc(args[i + 1])).append("</").append(args[i]).append('>');
        b.append("</u:").append(action).append("></s:Body></s:Envelope>");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "text/xml; charset=\"utf-8\"");
        h.put("SOAPACTION", "\"" + type + "#" + action + "\"");
        LanHttp.Res r = LanHttp.req("POST", ctl, h, b.toString().getBytes(StandardCharsets.UTF_8), 3000, 5000);
        String x = r.text();
        if (r.code >= 300) {
            String ec = tag(x, "errorCode");
            throw new Fault(ec.isEmpty() ? r.code : Integer.parseInt(ec.trim()), action + " " + r.code + " " + ec + " " + tag(x, "errorDescription"));
        }
        Map<String, String> out = new HashMap<>();
        Matcher m = Pattern.compile("<(?:\\w+:)?" + action + "Response[^>]*>(.*?)</(?:\\w+:)?" + action + "Response>", Pattern.DOTALL).matcher(x);
        if (m.find()) {
            Matcher f = Pattern.compile("<(\\w+)(?:\\s[^>]*)?>(.*?)</\\1>|<(\\w+)(?:\\s[^>]*)?/>", Pattern.DOTALL).matcher(m.group(1));
            while (f.find()) { if (f.group(1) != null) out.put(f.group(1), unesc(f.group(2))); else out.put(f.group(3), ""); }
        }
        return out;
    }

    static String tag(String x, String t) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + t + "(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?" + t + ">", Pattern.DOTALL).matcher(x);
        return m.find() ? unesc(m.group(1).trim()) : "";
    }
    private static String attr(String a, String n) { Matcher m = Pattern.compile("\\b" + n + "=\"([^\"]*)\"").matcher(a); return m.find() ? m.group(1) : ""; }
    static String esc(String s) { return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;"); }
    static String unesc(String s) { return s == null ? "" : s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'").replace("&amp;", "&"); }

    private static String didl(String url, String title) {
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
            + "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>" + esc(title == null || title.isEmpty() ? "Salah OS" : title) + "</dc:title>"
            + "<dc:creator>Salah OS</dc:creator><upnp:artist>Salah OS</upnp:artist><upnp:class>object.item.audioItem.musicTrack</upnp:class>"
            + "<res protocolInfo=\"http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000\">" + esc(url) + "</res></item></DIDL-Lite>";
    }

    static double secs(String t) {
        if (t == null) return -1;
        Matcher m = Pattern.compile("^(\\d+):(\\d{1,2}):(\\d{1,2})(?:\\.(\\d+))?").matcher(t.trim());
        if (!m.find()) return -1;
        double s = Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3));
        if (m.group(4) != null) s += Double.parseDouble("0." + m.group(4));
        return s;
    }
    static String hms(double s) { int t = (int) Math.max(0, Math.round(s)); return String.format(java.util.Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60); }

    /* ---------------- playing ---------------- */

    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private volatile Conn conn;
    private volatile int tok;

    @Override public int play(final String id, final String url, final String title, final int vol, final double start, final String next) {
        final int t = ++tok;
        Conn c0 = conn;
        if (c0 != null && c0.usable() && c0.id.equals(id)) c0.expect(t, url, start);
        else { if (c0 != null) c0.close(); Conn n = new Conn(id); n.expect(t, url, start); conn = n; }
        work.execute(() -> { Conn c = conn; if (c != null) c.load(t, url, title, vol, start, next); });
        return t;
    }

    @Override public void pause() { final Conn c = conn; if (c != null) work.execute(() -> c.act("Pause")); }
    @Override public void resume() { final Conn c = conn; if (c != null) work.execute(() -> c.act("Play")); }
    @Override public void seek(final double sec) { final Conn c = conn; if (c != null) work.execute(() -> c.seekTo(sec)); }
    @Override public void rate(double r) { /* DLNA speakers play at normal speed only; state() says rate 1, so the page keeps time */ }
    @Override public void stop() { ++tok; Conn c = conn; conn = null; if (c != null) c.close(); }

    @Override public String state() {
        Conn c = conn;
        if (c == null) return "{\"tok\":" + tok + ",\"st\":\"idle\"}";
        return "{\"tok\":" + c.tok + ",\"st\":\"" + c.st + "\",\"pos\":" + c.pos + ",\"at\":" + c.posAt + ",\"rate\":1,\"dur\":" + c.dur + "}";
    }

    @Override public void volume(final String id, final int vol) {
        Conn c = conn;
        if (c != null && c.alive && c.id.equals(id) && c.dev != null) { final Conn cc = c; work.execute(() -> cc.setVol(vol)); return; }   /* live, for this sound only: the speaker's own level comes back when our sound is over */
        work.execute(() -> {
            Dev d = target(id);
            if (d == null || d.rc == null) return;
            try { soap(d.rc, d.rcType, "SetVolume", "InstanceID", "0", "Channel", "Master", "DesiredVolume", String.valueOf(vol)); } catch (Exception e) { Log.w(TAG, "volume " + e); }
        });
    }

    /** one speaker while sounds play on it: what it was asked, and what it says it is doing */
    private final class Conn implements Runnable {
        final String id;
        volatile Dev dev;
        volatile boolean alive = true, closed;
        volatile int tok; volatile String url = "", st = "connecting";
        volatile double pos, dur; volatile long posAt;
        String me, curRelay = "", nextUrl = "", nextRelay = "";
        String rTrack = "", rs = "";
        double lastRel = -1;
        int before = -1, fails;
        boolean played; long loadAt, quietSince;
        /* A person paused, played on or stopped at the speaker (its app, its buttons, its voice; Dean, Dec 2026): it changed
           without us asking. cmdAt: when we last asked for something (its answer may lag, so nothing is read into it just
           after); playingAt: since when it has played steadily; taken: something else plays there now. */
        volatile boolean wantPause, held, taken; volatile long cmdAt, playingAt;
        volatile boolean starting;   /* seeking to the start point: what the speaker says until then is not reported */

        Conn(String i) { id = i; Thread th = new Thread(this, "upnp-conn"); th.setDaemon(true); th.start(); }

        void expect(int t, String u, double start) {
            tok = t; url = u;
            if (took(u)) { st = rs.isEmpty() ? "playing" : rs; }
            else { st = "connecting"; pos = start; posAt = System.currentTimeMillis(); dur = 0; }
        }

        /* the speaker already moved on to u by itself (the queued next sound) */
        boolean took(String u) { return !nextRelay.isEmpty() && u.equals(nextUrl) && rTrack.equals(nextRelay) && ("playing".equals(rs) || "buffering".equals(rs)); }

        /* still worth reusing: connecting, or the speaker is on a sound (it may already be on the queued next one) */
        boolean usable() {
            if (!alive || closed || dev == null) return false;
            String s0 = st, r0 = rs;
            return "connecting".equals(s0) || "playing".equals(s0) || "buffering".equals(s0) || "paused".equals(s0)
                || "playing".equals(r0) || "buffering".equals(r0) || "paused".equals(r0);
        }

        String relay(String u) { return u == null || u.isEmpty() ? "" : me == null ? u : MediaRelay.get().offer(u, me); }

        void setVol(int v) { Dev d = dev; if (d == null || d.rc == null) return; try { soap(d.rc, d.rcType, "SetVolume", "InstanceID", "0", "Channel", "Master", "DesiredVolume", String.valueOf(Math.max(0, Math.min(100, v)))); } catch (Exception e) { Log.d(TAG, "setVol " + e); } }

        void act(String a) {
            Dev d = dev; if (d == null) return;
            if ("Pause".equals(a) && !"playing".equals(st) && !"buffering".equals(st)) return;
            wantPause = "Pause".equals(a); if (!wantPause) held = false; playingAt = 0; cmdAt = System.currentTimeMillis();
            try { if ("Play".equals(a)) soap(d.avt, d.avtType, "Play", "InstanceID", "0", "Speed", "1"); else soap(d.avt, d.avtType, a, "InstanceID", "0"); }
            catch (Exception e) { Log.w(TAG, a + " " + e); }
            cmdAt = System.currentTimeMillis();
        }

        void seekTo(double s) {
            Dev d = dev; if (d == null) return;
            playingAt = 0; cmdAt = System.currentTimeMillis();
            try { soap(d.avt, d.avtType, "Seek", "InstanceID", "0", "Unit", "REL_TIME", "Target", hms(s)); pos = s; posAt = System.currentTimeMillis(); lastRel = -1; }
            catch (Exception e) { Log.w(TAG, "seek " + e); }
        }

        void load(int t, String u, String title, int vol, double start, String next) {
            if (t != tok || t != UpnpOut.this.tok) return;
            wantPause = false; held = false; playingAt = 0; cmdAt = System.currentTimeMillis();
            try {
                if (dev == null) {
                    Dev d = target(id);
                    if (d == null) { if (t == tok) st = "error"; return; }
                    me = LanHttp.localFor(d.host, new URL(d.avt).getPort() < 0 ? 80 : new URL(d.avt).getPort());
                    dev = d;
                }
                Dev d = dev;
                if (vol >= 0 && d.rc != null) {
                    if (before < 0) try { String v = soap(d.rc, d.rcType, "GetVolume", "InstanceID", "0", "Channel", "Master").get("CurrentVolume"); if (v != null && !v.isEmpty()) before = Integer.parseInt(v.trim()); } catch (Exception ignored) { }
                    setVol(vol);
                }
                if (took(u)) {   /* already playing it: just queue what follows */
                    curRelay = nextRelay; nextUrl = ""; nextRelay = "";
                } else {
                    String r = relay(u);
                    try { soap(d.avt, d.avtType, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", r, "CurrentURIMetaData", didl(r, title)); }
                    catch (Fault f) {
                        if (!"sonos".equals(d.kind)) throw f;
                        /* a Sonos player that is not its group's coordinator: let it play on its own */
                        soap(d.avt, d.avtType, "BecomeCoordinatorOfStandaloneGroup", "InstanceID", "0");
                        soap(d.avt, d.avtType, "SetAVTransportURI", "InstanceID", "0", "CurrentURI", r, "CurrentURIMetaData", didl(r, title));
                    }
                    curRelay = r; nextUrl = ""; nextRelay = ""; played = false; loadAt = System.currentTimeMillis(); lastRel = -1;
                    soap(d.avt, d.avtType, "Play", "InstanceID", "0", "Speed", "1");
                    if (start > 0.5) { starting = true; try { startAt(d, t, start); } finally { starting = false; } }
                }
                if (next != null && !next.isEmpty() && t == tok) {
                    String nr = relay(next);
                    try { soap(d.avt, d.avtType, "SetNextAVTransportURI", "InstanceID", "0", "NextURI", nr, "NextURIMetaData", didl(nr, title)); nextUrl = next; nextRelay = nr; }
                    catch (Exception e) { nextUrl = ""; nextRelay = ""; }   /* not supported: the page plays it when this one ends */
                }
            } catch (Exception e) { Log.w(TAG, "load " + e); if (t == tok) st = "error"; }
            cmdAt = System.currentTimeMillis();
        }

        private void asked(String w) { boolean play = Asked.PLAY.equals(w); wantPause = !play; held = !play; playingAt = 0; if (play) quietSince = 0; Log.i(TAG, "asked at the speaker: " + w); Asked.did(w); }

        /** what the speaker did by itself since the last look; true = our sound is over there (stopped, or something else plays) */
        private boolean asks(String ts, String track, String was, long now) {
            if (starting || now - cmdAt < 1500) return false;
            boolean ours = track.isEmpty() || track.equals(curRelay) || track.equals(nextRelay), on = "playing".equals(st);
            if (on && !ours && playingAt > 0) { taken = true; asked(Asked.STOP); st = "paused"; return true; }
            if (!ours) return false;
            if (on && "PAUSED_PLAYBACK".equals(ts) && !wantPause) asked(Asked.PAUSE);
            else if ("paused".equals(st) && "paused".equals(was) && "PLAYING".equals(ts) && wantPause) asked(Asked.PLAY);
            /* stopped in the middle, not at its end */
            else if (("STOPPED".equals(ts) || "NO_MEDIA_PRESENT".equals(ts)) && (on || "paused".equals(st)) && dur > 0 && pos < dur - 4
                     && (!on || (playingAt > 0 && pos + (now - posAt) / 1000.0 < dur - 4))) { asked(Asked.STOP); st = "paused"; return true; }
            return false;
        }

        /* starts from a point: many speakers ignore a Seek until the sound is actually playing, so wait for that, then
           seek, and check that it took */
        private void startAt(Dev d, int t, double start) throws Exception {
            for (int k = 0; k < 2 && t == tok; k++) {
                for (int i = 0; i < 24 && t == tok; i++) {
                    if ("PLAYING".equals(soap(d.avt, d.avtType, "GetTransportInfo", "InstanceID", "0").get("CurrentTransportState"))) break;
                    Thread.sleep(250);
                }
                try { soap(d.avt, d.avtType, "Seek", "InstanceID", "0", "Unit", "REL_TIME", "Target", hms(start)); } catch (Fault f) { Log.d(TAG, "seek " + f.getMessage()); }
                Thread.sleep(700);
                if (secs(soap(d.avt, d.avtType, "GetPositionInfo", "InstanceID", "0").get("RelTime")) >= start - 1.5) return;
            }
        }

        @Override public void run() {
            while (alive) {
                try { Thread.sleep(500); } catch (InterruptedException ignored) { }
                Dev d = dev;
                if (d == null || !alive) { if (System.currentTimeMillis() - posAt > 20000 && "connecting".equals(st)) break; continue; }
                long now = System.currentTimeMillis(), cmd0 = cmdAt;
                try {
                    String ts = soap(d.avt, d.avtType, "GetTransportInfo", "InstanceID", "0").get("CurrentTransportState");
                    Map<String, String> pi = soap(d.avt, d.avtType, "GetPositionInfo", "InstanceID", "0");
                    fails = 0;
                    if (cmd0 != cmdAt) continue;   /* we asked for something while it answered: look again */
                    String track = pi.get("TrackURI"); if (track == null) track = "";
                    if (!track.isEmpty() && !nextRelay.isEmpty() && track.equals(nextRelay) && !rTrack.equals(nextRelay)) {
                        /* the speaker moved on to the queued next sound: the page's sound has ended */
                        if (!"connecting".equals(st)) st = "ended";
                        lastRel = -1;
                    }
                    if (asks(ts, track, rs, now)) break;
                    if (!"PLAYING".equals(ts)) playingAt = 0; else if (playingAt == 0) playingAt = now;
                    rTrack = track;
                    if ("PLAYING".equals(ts)) rs = "playing";
                    else if ("TRANSITIONING".equals(ts)) { if (!"playing".equals(rs)) rs = "buffering"; }
                    else if ("PAUSED_PLAYBACK".equals(ts)) rs = "paused";
                    else rs = played ? "ended" : "";
                    double rel = secs(pi.get("RelTime")), td = secs(pi.get("TrackDuration"));
                    boolean mine = track.isEmpty() || track.equals(curRelay) || (took(url));
                    if (mine && !"ended".equals(st) && !starting) {
                        if (rel >= 0 && rel != lastRel) { pos = rel; posAt = now; lastRel = rel; }   /* whole seconds: stamped when the second turns */
                        if (td > 0) dur = td;
                        if ("playing".equals(rs)) { st = "playing"; played = true; }
                        else if ("buffering".equals(rs) && !"playing".equals(st)) st = "buffering";
                        else if ("paused".equals(rs)) st = "paused";
                        else if ("ended".equals(rs)) st = "ended";
                        else if (!played && now - loadAt > 15000 && loadAt > 0) st = "error";
                    }
                } catch (Exception e) {
                    if (++fails >= 4) { Log.w(TAG, "lost " + e); if (!"ended".equals(st)) st = "error"; break; }
                }
                boolean busy = "playing".equals(st) || "buffering".equals(st) || "connecting".equals(st);
                if (busy) quietSince = 0; else if (quietSince == 0) quietSince = now; else if (now - quietSince > (held ? 10 * 60000 : 30000)) break;   /* paused by a person: ours a while longer, so Play there carries on */
            }
            alive = false;
            if (conn == this) conn = null;
            close();
        }

        void close() {
            if (closed) return; closed = true; alive = false;
            final Dev d = dev; final int b = before;
            if (d == null) return;
            new Thread(() -> {
                if (!taken) try { soap(d.avt, d.avtType, "Stop", "InstanceID", "0"); } catch (Exception ignored) { }
                if (b >= 0 && d.rc != null) try { soap(d.rc, d.rcType, "SetVolume", "InstanceID", "0", "Channel", "Master", "DesiredVolume", String.valueOf(b)); } catch (Exception ignored) { }
            }, "upnp-close").start();
        }
    }
}
