package com.paltech.salahos;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

/**
 * Every kind of Wi-Fi speaker the frame plays on, behind the page's castXxx bridges (js/cast.js): Google Cast
 * (CastOut, ids as the speaker gives them), Sonos and DLNA (UpnpOut, "upnp:" ids) and AirPlay (RaopOut, "ap:" ids).
 * A call about a speaker goes to the kind its id belongs to; pause, seek, state and stop go to the kind that is
 * playing now. The list is all of them together, each entry with its kind.
 */
final class Speakers {
    final CastOut cast;
    final UpnpOut upnp;
    final RaopOut raop;
    private final SpeakerOut[] all;
    private final SharedPreferences prefs;
    private volatile SpeakerOut on;

    Speakers(Context c, SharedPreferences p) {
        prefs = p;
        WifiHold.init(c);
        cast = new CastOut(c, p);
        upnp = new UpnpOut(c, p);
        raop = new RaopOut(c, p);
        all = new SpeakerOut[]{ upnp, raop, cast };   /* cast last: it owns every id the others don't */
        on = cast;
        String id = p.getString("spkId", p.getString("castId", ""));
        if (!id.isEmpty()) of(id).scan();   /* a speaker is picked: keep it found */
    }

    SpeakerOut of(String id) { for (SpeakerOut s : all) if (s.owns(id)) return s; return cast; }

    void scan() { for (SpeakerOut s : all) s.scan(); }

    /* the same speaker can answer several ways (a Sonos speaker speaks UPnP and AirPlay, a TV DLNA and AirPlay): it is
       listed once, by the way that works best: Cast, then Sonos over UPnP, then AirPlay, then plain DLNA */
    private static int rank(String kind) { return "cast".equals(kind) ? 0 : "sonos".equals(kind) ? 1 : "airplay".equals(kind) ? 2 : 3; }

    String list() {
        JSONArray a = new JSONArray();
        for (SpeakerOut s : all) s.collect(a);
        java.util.Map<String, org.json.JSONObject> best = new java.util.LinkedHashMap<>();
        String picked = prefs.getString("spkId", "");
        for (int i = 0; i < a.length(); i++) {
            org.json.JSONObject o = a.optJSONObject(i); if (o == null) continue;
            String key = o.optString("name").trim().toLowerCase(java.util.Locale.ROOT);
            org.json.JSONObject b = best.get(key);
            boolean mine = o.optString("id").equals(picked), bMine = b != null && b.optString("id").equals(picked);
            if (b == null || (!bMine && (mine || rank(o.optString("kind")) < rank(b.optString("kind"))))) best.put(key, o);
        }
        JSONArray out = new JSONArray();
        for (org.json.JSONObject o : best.values()) out.put(o);
        return out.toString();
    }

    void pick(String id) {
        if (id == null) id = "";
        prefs.edit().putString("spkId", id).apply();
        for (SpeakerOut s : all) s.pick(!id.isEmpty() && s.owns(id) ? id : "");
    }

    /* Play on changed mid-sound: the kind of speaker playing now carries on until the new one plays */
    private volatile SpeakerOut leaving;
    private volatile long leaveBy;

    int play(String id, String url, String title, int vol, double start, String next) {
        SpeakerOut s = of(id);
        if (leaving == s) leaving = null;
        if (s != on) {
            SpeakerOut l0 = leaving; leaving = null; if (l0 != null) l0.stop();
            if (on.state().contains("\"st\":\"playing\"")) { leaving = on; leaveBy = System.currentTimeMillis() + 15000; } else on.stop();
            on = s;
        }
        return s.play(id, url, title, vol, start, next);
    }

    void pause() { on.pause(); }
    void resume() { on.resume(); }
    void seek(double sec) { on.seek(sec); }
    void rate(double r) { on.rate(r); }
    String state() {
        String st = Asked.on(on.state());
        SpeakerOut l = leaving;
        if (l != null && (st.contains("\"st\":\"playing\"") || st.contains("\"st\":\"error\"") || System.currentTimeMillis() > leaveBy)) { leaving = null; l.stop(); }
        return st;
    }
    void stop() { leaving = null; for (SpeakerOut s : all) s.stop(); }
    void volume(String id, int v) { of(id).volume(id, v); }
}
