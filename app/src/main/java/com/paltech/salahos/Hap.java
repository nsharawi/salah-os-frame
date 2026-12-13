package com.paltech.salahos;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The pieces of HomeKit Accessory Protocol pairing that AirPlay 2 speakers (HomePod, Apple TV, a Mac's AirPlay
 * Receiver, most AirPlay 2 speakers) ask of a sender before they take sound from it: "transient" pair-setup (SRP-6a
 * over the 3072-bit group with SHA-512 and the fixed PIN 3939, no stored keys, nothing to type), the keys derived from
 * it with HKDF-SHA512, and ChaCha20-Poly1305 for the control link (1024-byte frames) and the audio packets.
 */
final class Hap {
    private Hap() { }

    /* ---------------- TLV8 ---------------- */

    static final int T_METHOD = 0, T_SALT = 2, T_PUBKEY = 3, T_PROOF = 4, T_STATE = 6, T_ERROR = 7, T_FLAGS = 0x13;

    static byte[] tlv(Object... kv) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            int t = (Integer) kv[i]; byte[] v = (byte[]) kv[i + 1];
            int p = 0;
            do { int n = Math.min(255, v.length - p); b.write(t); b.write(n); b.write(v, p, n); p += n; } while (p < v.length);
        }
        return b.toByteArray();
    }

    static Map<Integer, byte[]> tlv(byte[] d) {
        Map<Integer, byte[]> m = new LinkedHashMap<>();
        int i = 0, last = -1;
        while (i + 2 <= d.length) {
            int t = d[i] & 0xFF, n = d[i + 1] & 0xFF;
            byte[] v = Arrays.copyOfRange(d, i + 2, Math.min(d.length, i + 2 + n));
            if (t == last && m.containsKey(t)) { byte[] o = m.get(t), c = Arrays.copyOf(o, o.length + v.length); System.arraycopy(v, 0, c, o.length, v.length); m.put(t, c); }
            else m.put(t, v);
            last = t; i += 2 + n;
        }
        return m;
    }

    /* ---------------- SRP-6a, as the speakers do it (RFC 5054 group, SHA-512) ---------------- */

    private static final BigInteger N = new BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD"
      + "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
      + "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F"
      + "83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
      + "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA0510"
      + "15728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
      + "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C"
      + "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16);
    private static final BigInteger G = BigInteger.valueOf(5);

    /** the client side of one SRP exchange */
    static final class Srp {
        final BigInteger a = new BigInteger(1, rand(32));
        byte[] A, M1, K;

        /** given the speaker's salt and B: our A and proof M1, and the shared key K */
        void step(byte[] salt, byte[] Bb, String user, String pass) throws Exception {
            BigInteger B = new BigInteger(1, Bb);
            if (B.mod(N).signum() == 0) throw new IOException("bad B");
            BigInteger Ai = G.modPow(a, N);
            A = bytes(Ai);
            BigInteger k = new BigInteger(1, h(bytes(N), pad(G)));
            BigInteger u = new BigInteger(1, h(pad(Ai), pad(B)));
            BigInteger x = new BigInteger(1, h(salt, h((user + ":" + pass).getBytes(StandardCharsets.UTF_8))));
            BigInteger S = B.subtract(k.multiply(G.modPow(x, N))).mod(N).modPow(a.add(u.multiply(x)), N);
            K = h(bytes(S));
            byte[] hn = h(bytes(N)), hg = h(bytes(G));
            BigInteger hx = new BigInteger(1, hn).xor(new BigInteger(1, hg));
            M1 = h(bytes(hx), h(user.getBytes(StandardCharsets.UTF_8)), salt, A, Bb.length > 0 ? bytes(B) : Bb, K);
        }
    }

    static byte[] bytes(BigInteger v) { byte[] b = v.toByteArray(); return b.length > 1 && b[0] == 0 ? Arrays.copyOfRange(b, 1, b.length) : b; }
    private static byte[] pad(BigInteger v) { byte[] b = bytes(v), o = new byte[bytes(N).length]; System.arraycopy(b, 0, o, o.length - b.length, b.length); return o; }

    static byte[] h(byte[]... parts) throws Exception { MessageDigest md = MessageDigest.getInstance("SHA-512"); for (byte[] p : parts) md.update(p); return md.digest(); }

    static byte[] rand(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b; }

    /** HKDF-SHA512, 32 bytes */
    static byte[] hkdf(String salt, String info, byte[] ikm) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(salt.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA512"));
        mac.update(info.getBytes(StandardCharsets.UTF_8)); mac.update((byte) 1);
        return Arrays.copyOf(mac.doFinal(), 32);
    }

    /* ---------------- ChaCha20-Poly1305 ---------------- */

    static Cipher chacha() throws Exception {
        try { return Cipher.getInstance("ChaCha20/Poly1305/NoPadding"); }   /* Android 9+ */
        catch (Exception e) { return Cipher.getInstance("ChaCha20-Poly1305"); }   /* desktop Java 11+ */
    }

    /** nonce = 4 zero bytes, then the counter as 8 little-endian bytes */
    static byte[] nonce(long ctr) { byte[] n = new byte[12]; for (int i = 0; i < 8; i++) n[4 + i] = (byte) (ctr >>> (8 * i)); return n; }

    static byte[] seal(Cipher c, byte[] key, long ctr, byte[] aad, byte[] data, int off, int len) throws Exception {
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce(ctr)));
        if (aad != null) c.updateAAD(aad);
        return c.doFinal(data, off, len);
    }

    static byte[] open(Cipher c, byte[] key, long ctr, byte[] aad, byte[] data) throws Exception {
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce(ctr)));
        if (aad != null) c.updateAAD(aad);
        return c.doFinal(data);
    }

    /* ---------------- an encrypted link: frames of at most 1024 bytes, each with its 2-byte length as AAD ---------------- */

    static final class Out extends OutputStream {
        private final OutputStream o; private final byte[] key; private long ctr; private final Cipher c;
        Out(OutputStream o, byte[] key) throws Exception { this.o = o; this.key = key; c = chacha(); }
        @Override public void write(int b) throws IOException { write(new byte[]{ (byte) b }, 0, 1); }
        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            try {
                while (len > 0) {
                    int n = Math.min(1024, len);
                    byte[] l = { (byte) n, (byte) (n >> 8) };
                    byte[] e = seal(c, key, ctr++, l, b, off, n);
                    o.write(l); o.write(e);
                    off += n; len -= n;
                }
                o.flush();
            } catch (IOException e) { throw e; } catch (Exception e) { throw new IOException(e); }
        }
        @Override public void flush() throws IOException { o.flush(); }
    }

    static final class In extends InputStream {
        private final InputStream i; private final byte[] key; private long ctr; private final Cipher c;
        private byte[] buf = new byte[0]; private int pos;
        In(InputStream i, byte[] key) throws Exception { this.i = i; this.key = key; c = chacha(); }
        private boolean fill() throws IOException {
            if (pos < buf.length) return true;
            int lo = i.read(); if (lo < 0) return false;
            int hi = i.read(); if (hi < 0) return false;
            int n = lo | (hi << 8);
            byte[] e = new byte[n + 16]; int got = 0;
            while (got < e.length) { int k = i.read(e, got, e.length - got); if (k < 0) throw new IOException("cut short"); got += k; }
            try { buf = open(c, key, ctr++, new byte[]{ (byte) lo, (byte) hi }, e); pos = 0; }
            catch (Exception x) { throw new IOException("decrypt", x); }
            return true;
        }
        @Override public int read() throws IOException { if (!fill()) return -1; return buf[pos++] & 0xFF; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (!fill()) return -1;
            int n = Math.min(len, buf.length - pos); System.arraycopy(buf, pos, b, off, n); pos += n; return n;
        }
    }
}
