package com.paltech.salahos;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * Decodes an MP3 / M4A (a public https file) with Android's MediaExtractor and MediaCodec into what AirPlay plays:
 * 44.1 kHz 16-bit stereo, big-endian. A mono file is doubled to both sides, and another sample rate is resampled
 * (linear, which is plenty for speech and the adhan).
 */
final class AndroidPcm implements Pcm {
    private final MediaExtractor ex = new MediaExtractor();
    private final MediaCodec dec;
    private int srcRate = RATE, srcCh = 2;
    private final double dur;
    private boolean inDone, outDone;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    /* decoded samples waiting (interleaved stereo shorts at srcRate) */
    private short[] pend = new short[0]; private int pp;
    /* resampling: position in source frames */
    private double frac; private short lastL, lastR; private boolean haveLast;

    AndroidPcm(String url) throws IOException {
        ex.setDataSource(url);
        int tr = -1; MediaFormat f = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat g = ex.getTrackFormat(i);
            String mime = g.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { tr = i; f = g; break; }
        }
        if (tr < 0) { ex.release(); throw new IOException("no audio"); }
        ex.selectTrack(tr);
        srcRate = f.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : RATE;
        srcCh = f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
        dur = f.containsKey(MediaFormat.KEY_DURATION) ? f.getLong(MediaFormat.KEY_DURATION) / 1e6 : 0;
        dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        dec.configure(f, null, null, 0);
        dec.start();
    }

    @Override public double duration() { return dur; }

    @Override public void seek(double sec) {
        ex.seekTo((long) (sec * 1e6), MediaExtractor.SEEK_TO_CLOSEST_SYNC);
        dec.flush();
        inDone = false; outDone = false; pend = new short[0]; pp = 0; frac = 0; haveLast = false;
        /* MP3 frames are short, so the closest sync point is within a few ms; drop decoded audio before sec */
        long want = (long) (sec * 1e6);
        while (!outDone) {
            if (!decode()) continue;
            if (info.presentationTimeUs + 30000 >= want) break;
            pend = new short[0]; pp = 0;
        }
    }

    /** decodes one more buffer into pend; false when nothing came this time */
    private boolean decode() {
        if (!inDone) {
            int ii = dec.dequeueInputBuffer(10000);
            if (ii >= 0) {
                ByteBuffer ib = dec.getInputBuffer(ii);
                int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                if (n < 0) { dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                else { dec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
            }
        }
        int oi = dec.dequeueOutputBuffer(info, 10000);
        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            MediaFormat of = dec.getOutputFormat();
            if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            return false;
        }
        if (oi < 0) return false;
        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
        ByteBuffer ob = dec.getOutputBuffer(oi);
        if (ob != null && info.size > 0) {
            ob.position(info.offset); ob.limit(info.offset + info.size);
            ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
            int n = sb.remaining() / Math.max(1, srcCh);
            short[] s = new short[n * 2];
            for (int i = 0; i < n; i++) {
                short l = sb.get(i * srcCh), r = srcCh > 1 ? sb.get(i * srcCh + 1) : l;
                s[2 * i] = l; s[2 * i + 1] = r;
            }
            /* keep what was left of the last buffer in front */
            short[] all = new short[pend.length - pp + s.length];
            System.arraycopy(pend, pp, all, 0, pend.length - pp);
            System.arraycopy(s, 0, all, pend.length - pp, s.length);
            pend = all; pp = 0;
        }
        dec.releaseOutputBuffer(oi, false);
        return true;
    }

    @Override public int read(byte[] buf, int frames) {
        int got = 0;
        double step = srcRate / (double) RATE;
        while (got < frames) {
            if (srcRate == RATE) {
                if (pp + 1 < pend.length) { put(buf, got++, pend[pp], pend[pp + 1]); pp += 2; continue; }
            } else {
                /* linear between the source frame before (last) and the next one (pend[pp]); frac = where we are between them */
                if (!haveLast && pp + 1 < pend.length) { lastL = pend[pp]; lastR = pend[pp + 1]; pp += 2; haveLast = true; continue; }
                if (haveLast && frac >= 1 && pp + 1 < pend.length) { lastL = pend[pp]; lastR = pend[pp + 1]; pp += 2; frac -= 1; continue; }
                if (haveLast && frac < 1 && pp + 1 < pend.length) {
                    double t = frac;
                    put(buf, got++, (short) (lastL + (pend[pp] - lastL) * t), (short) (lastR + (pend[pp + 1] - lastR) * t));
                    frac += step; continue;
                }
            }
            if (outDone) break;
            decode();
        }
        return got;
    }

    private static void put(byte[] b, int i, short l, short r) {
        int o = i * 4; b[o] = (byte) (l >> 8); b[o + 1] = (byte) l; b[o + 2] = (byte) (r >> 8); b[o + 3] = (byte) r;
    }

    @Override public void close() {
        try { dec.stop(); } catch (Exception ignored) { }
        try { dec.release(); } catch (Exception ignored) { }
        try { ex.release(); } catch (Exception ignored) { }
    }
}
