package com.literdp.rdp;

/** Pure Java MD4 (needed for the NTLM hash in NLA authentication). */
public final class Md4 {
    private final int[] state = {0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476};
    private final int[] x = new int[16];
    private final byte[] buffer = new byte[64];
    private int bufLen;
    private long total;

    public Md4() {}

    public static byte[] digest(byte[] input) {
        Md4 m = new Md4();
        m.update(input, 0, input.length);
        return m.finish();
    }

    public void update(byte[] in, int off, int len) {
        total += len;
        while (len > 0) {
            if (bufLen > 0) {
                int take = Math.min(len, 64 - bufLen);
                System.arraycopy(in, off, buffer, bufLen, take);
                bufLen += take;
                off += take;
                len -= take;
                if (bufLen == 64) { process(buffer, 0); bufLen = 0; }
            } else if (len >= 64) {
                process(in, off);
                off += 64;
                len -= 64;
            } else {
                System.arraycopy(in, off, buffer, 0, len);
                bufLen = len;
                len = 0;
            }
        }
    }

    public byte[] finish() {
        long bits = total * 8L;
        byte[] pad = new byte[72];
        pad[0] = (byte) 0x80;
        int padLen = (bufLen < 56) ? (56 - bufLen) : (120 - bufLen);
        long t = total;
        update(pad, 0, padLen);
        // length little-endian
        byte[] lenB = new byte[8];
        for (int i = 0; i < 8; i++) lenB[i] = (byte) (bits >>> (i * 8));
        update(lenB, 0, 8);
        if (bufLen > 0) { process(buffer, 0); bufLen = 0; }
        byte[] out = new byte[16];
        for (int i = 0; i < 4; i++) {
            out[i * 4] = (byte) state[i];
            out[i * 4 + 1] = (byte) (state[i] >>> 8);
            out[i * 4 + 2] = (byte) (state[i] >>> 16);
            out[i * 4 + 3] = (byte) (state[i] >>> 24);
        }
        return out;
    }

    private void process(byte[] blk, int off) {
        for (int i = 0; i < 16; i++) {
            x[i] = (blk[off + i * 4] & 0xFF)
                    | ((blk[off + i * 4 + 1] & 0xFF) << 8)
                    | ((blk[off + i * 4 + 2] & 0xFF) << 16)
                    | ((blk[off + i * 4 + 3] & 0xFF) << 24);
        }
        int a = state[0], b = state[1], c = state[2], d = state[3];

        for (int i = 0; i < 16; i += 4) {
            a = rotl(a + f(b, c, d) + x[i], 3);
            d = rotl(d + f(a, b, c) + x[i + 1], 7);
            c = rotl(c + f(d, a, b) + x[i + 2], 11);
            b = rotl(b + f(c, d, a) + x[i + 3], 19);
        }
        for (int i = 0; i < 4; i++) {
            a = rotl(a + g(b, c, d) + x[i] + 0x5a827999, 3);
            d = rotl(d + g(a, b, c) + x[i + 4] + 0x5a827999, 5);
            c = rotl(c + g(d, a, b) + x[i + 8] + 0x5a827999, 9);
            b = rotl(b + g(c, d, a) + x[i + 12] + 0x5a827999, 13);
        }
        a = rotl(a + h(b, c, d) + x[0] + 0x6ed9eba1, 3);
        d = rotl(d + h(a, b, c) + x[8] + 0x6ed9eba1, 9);
        c = rotl(c + h(d, a, b) + x[4] + 0x6ed9eba1, 11);
        b = rotl(b + h(c, d, a) + x[12] + 0x6ed9eba1, 15);
        a = rotl(a + h(b, c, d) + x[2] + 0x6ed9eba1, 3);
        d = rotl(d + h(a, b, c) + x[10] + 0x6ed9eba1, 9);
        c = rotl(c + h(d, a, b) + x[6] + 0x6ed9eba1, 11);
        b = rotl(b + h(c, d, a) + x[14] + 0x6ed9eba1, 15);
        a = rotl(a + h(b, c, d) + x[1] + 0x6ed9eba1, 3);
        d = rotl(d + h(a, b, c) + x[9] + 0x6ed9eba1, 9);
        c = rotl(c + h(d, a, b) + x[5] + 0x6ed9eba1, 11);
        b = rotl(b + h(c, d, a) + x[13] + 0x6ed9eba1, 15);
        a = rotl(a + h(b, c, d) + x[3] + 0x6ed9eba1, 3);
        d = rotl(d + h(a, b, c) + x[11] + 0x6ed9eba1, 9);
        c = rotl(c + h(d, a, b) + x[7] + 0x6ed9eba1, 11);
        b = rotl(b + h(c, d, a) + x[15] + 0x6ed9eba1, 15);

        state[0] += a; state[1] += b; state[2] += c; state[3] += d;
    }

    private static int f(int b, int c, int d) { return (b & c) | (~b & d); }
    private static int g(int b, int c, int d) { return (b & c) | (b & d) | (c & d); }
    private static int h(int b, int c, int d) { return b ^ c ^ d; }
    private static int rotl(int v, int s) { return (v << s) | (v >>> (32 - s)); }
}
