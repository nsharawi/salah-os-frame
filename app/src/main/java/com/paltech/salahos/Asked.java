package com.paltech.salahos;

/**
 * What a person last asked for at the speaker itself: "Hey Google, pause", a tap on it, its maker's app, its buttons
 * (Dean, Dec 2026: pause the frame from every speaker). Every kind of speaker reports here; the page reads it with
 * castState() as "rem" (counts up with each ask) and "ex" (pause | play | stop), and its own player follows.
 */
final class Asked {
    static final String PAUSE = "pause", PLAY = "play", STOP = "stop";
    private static int n;
    private static String what = "";

    private Asked() { }

    static synchronized void did(String w) { what = w; n++; }

    /** state() of a speaker with what was asked added to it */
    static synchronized String on(String st) { return st.substring(0, st.length() - 1) + ",\"rem\":" + n + ",\"ex\":\"" + what + "\"}"; }
}
