package com.paltech.salahos;

import org.json.JSONArray;

/**
 * One kind of speaker on the Wi-Fi that the frame plays sounds on (Settings, Adhan & adhkar, Play on): Google Cast
 * (CastOut), Sonos and DLNA (UpnpOut), AirPlay (RaopOut). Speakers (the page's castXxx bridges) sends each call to
 * the kind the speaker's id belongs to. state() is the same JSON for all of them:
 * {"tok":n,"st":"connecting|buffering|playing|paused|ended|error|idle","pos":s,"at":ms,"rate":r,"dur":s}
 */
interface SpeakerOut {
    /** true when id is one of this kind's speakers */
    boolean owns(String id);
    /** looks for speakers for a while (about 20 s) */
    void scan();
    /** adds the speakers found: {id, name, model, kind, group} */
    void collect(JSONArray a);
    /** remembers the picked speaker's address, so playing never waits for a scan */
    void pick(String id);
    /** starts url on the speaker from start (s); next = the sound that follows (or ""), queued with no gap where it can be; vol 0-100, -1 leaves it */
    int play(String id, String url, String title, int vol, double start, String next);
    void pause();
    void resume();
    void seek(double sec);
    void rate(double r);
    /** ends whatever plays and lets the speaker go now */
    void stop();
    String state();
    void volume(String id, int vol);
}
