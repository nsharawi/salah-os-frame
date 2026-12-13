package com.paltech.salahos;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Apple binary property lists (bplist00), as AirPlay 2 speakers send and expect them in SETUP. Enough of the format
 * for that: dictionaries, arrays, strings, whole numbers, reals, true / false and data.
 */
final class BPlist {
    private BPlist() { }

    /* ---------------- writing ---------------- */

    static byte[] write(Object root) {
        List<Object> objs = new ArrayList<>();
        flatten(root, objs);
        int n = objs.size(), ref = n < 256 ? 1 : 2;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write('b'); b.write('p'); b.write('l'); b.write('i'); b.write('s'); b.write('t'); b.write('0'); b.write('0');
        long[] offs = new long[n];
        for (int i = 0; i < n; i++) {
            offs[i] = b.size();
            Object o = objs.get(i);
            if (o instanceof Boolean) b.write(((Boolean) o) ? 0x09 : 0x08);
            else if (o instanceof Double || o instanceof Float) {
                b.write(0x23); long v = Double.doubleToLongBits(((Number) o).doubleValue());
                for (int k = 7; k >= 0; k--) b.write((int) (v >>> (8 * k)));
            } else if (o instanceof Number) {
                long v = ((Number) o).longValue();
                if (v >= 0 && v < 256) { b.write(0x10); b.write((int) v); }
                else if (v >= 0 && v < 65536) { b.write(0x11); b.write((int) (v >> 8)); b.write((int) v); }
                else if (v >= 0 && v < 4294967296L) { b.write(0x12); for (int k = 3; k >= 0; k--) b.write((int) (v >>> (8 * k))); }
                else { b.write(0x13); for (int k = 7; k >= 0; k--) b.write((int) (v >>> (8 * k))); }
            } else if (o instanceof String) {
                String s = (String) o;
                boolean ascii = true; for (int k = 0; k < s.length(); k++) if (s.charAt(k) > 127) ascii = false;
                if (ascii) { head(b, 0x5, s.length()); byte[] x = s.getBytes(StandardCharsets.US_ASCII); b.write(x, 0, x.length); }
                else { head(b, 0x6, s.length()); byte[] x = s.getBytes(StandardCharsets.UTF_16BE); b.write(x, 0, x.length); }
            } else if (o instanceof byte[]) { byte[] x = (byte[]) o; head(b, 0x4, x.length); b.write(x, 0, x.length); }
            else if (o instanceof List) {
                List<?> l = (List<?>) o; head(b, 0xA, l.size());
                for (Object e : l) refw(b, index(objs, e), ref);
            } else if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o; head(b, 0xD, m.size());
                for (Object k : m.keySet()) refw(b, index(objs, k), ref);
                for (Object v : m.values()) refw(b, index(objs, v), ref);
            }
        }
        long top = b.size();
        int off = top < 256 ? 1 : top < 65536 ? 2 : 4;
        for (long o : offs) for (int k = off - 1; k >= 0; k--) b.write((int) (o >>> (8 * k)));
        byte[] tr = new byte[32];
        tr[6] = (byte) off; tr[7] = (byte) ref;
        put8(tr, 8, n); put8(tr, 16, 0); put8(tr, 24, top);
        b.write(tr, 0, tr.length);
        return b.toByteArray();
    }

    private static void put8(byte[] t, int at, long v) { for (int k = 0; k < 8; k++) t[at + k] = (byte) (v >>> (8 * (7 - k))); }

    private static void head(ByteArrayOutputStream b, int type, int len) {
        if (len < 15) { b.write((type << 4) | len); return; }
        b.write((type << 4) | 0xF);
        if (len < 256) { b.write(0x10); b.write(len); }
        else if (len < 65536) { b.write(0x11); b.write(len >> 8); b.write(len); }
        else { b.write(0x12); for (int k = 3; k >= 0; k--) b.write(len >>> (8 * k)); }
    }

    private static void refw(ByteArrayOutputStream b, int i, int ref) { if (ref == 2) b.write(i >> 8); b.write(i); }

    /* every object gets its own slot (identity), keys and values alike */
    private static void flatten(Object o, List<Object> objs) {
        objs.add(o);
        if (o instanceof List) for (Object e : (List<?>) o) flatten(e, objs);
        else if (o instanceof Map) { for (Object k : ((Map<?, ?>) o).keySet()) flatten(k, objs); for (Object v : ((Map<?, ?>) o).values()) flatten(v, objs); }
    }

    private static int index(List<Object> objs, Object o) { for (int i = 0; i < objs.size(); i++) if (objs.get(i) == o) return i; throw new IllegalStateException(); }

    /* ---------------- reading ---------------- */

    static Object read(byte[] d) {
        if (d == null || d.length < 40 || d[0] != 'b' || d[1] != 'p') return null;
        int t = d.length - 32;
        int off = d[t + 6] & 0xFF, ref = d[t + 7] & 0xFF;
        int n = (int) get(d, t + 8, 8), top = (int) get(d, t + 16, 8);
        long tab = get(d, t + 24, 8);
        long[] offs = new long[n];
        for (int i = 0; i < n; i++) offs[i] = get(d, (int) tab + i * off, off);
        return obj(d, offs, top, ref, 0);
    }

    private static long get(byte[] d, int at, int len) { long v = 0; for (int i = 0; i < len; i++) v = (v << 8) | (d[at + i] & 0xFF); return v; }

    private static Object obj(byte[] d, long[] offs, int i, int ref, int depth) {
        if (depth > 32) return null;
        int at = (int) offs[i], m = d[at] & 0xFF, type = m >> 4, info = m & 0xF;
        switch (type) {
            case 0x0: return info == 9 ? Boolean.TRUE : info == 8 ? Boolean.FALSE : null;
            case 0x1: { int len = 1 << info; long v = get(d, at + 1, len); return len == 8 ? v : v; }
            case 0x2: { int len = 1 << info; long v = get(d, at + 1, len); return len == 4 ? (double) Float.intBitsToFloat((int) v) : Double.longBitsToDouble(v); }
        }
        int len = info, p = at + 1;
        if (info == 0xF) { int il = 1 << (d[p] & 0xF); len = (int) get(d, p + 1, il); p += 1 + il; }
        switch (type) {
            case 0x4: { byte[] x = new byte[len]; System.arraycopy(d, p, x, 0, len); return x; }
            case 0x5: return new String(d, p, len, StandardCharsets.US_ASCII);
            case 0x6: return new String(d, p, len * 2, StandardCharsets.UTF_16BE);
            case 0xA: { List<Object> l = new ArrayList<>(); for (int k = 0; k < len; k++) l.add(obj(d, offs, (int) get(d, p + k * ref, ref), ref, depth + 1)); return l; }
            case 0xD: {
                Map<String, Object> mp = new LinkedHashMap<>();
                for (int k = 0; k < len; k++) {
                    Object key = obj(d, offs, (int) get(d, p + k * ref, ref), ref, depth + 1);
                    mp.put(String.valueOf(key), obj(d, offs, (int) get(d, p + (len + k) * ref, ref), ref, depth + 1));
                }
                return mp;
            }
        }
        return null;
    }
}
