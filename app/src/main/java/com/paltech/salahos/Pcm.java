package com.paltech.salahos;

import java.io.IOException;

/**
 * A sound decoded for AirPlay: 44.1 kHz, 16-bit, stereo, big-endian (as RAOP's L16 wants it). The frame decodes with
 * Android's own decoders (AndroidPcm); the factory can be swapped for tests off the frame.
 */
interface Pcm extends AutoCloseable {
    int RATE = 44100;

    /** fills buf (4 bytes a frame) with up to frames frames; returns how many, 0 at the end */
    int read(byte[] buf, int frames) throws IOException;

    /** goes to sec seconds from the start */
    void seek(double sec) throws IOException;

    /** length in seconds, or 0 when not known */
    double duration();

    @Override void close();

    interface Factory { Pcm open(String url) throws IOException; }

    final class Src { static volatile Factory factory = AndroidPcm::new; private Src() { } }
}
