package com.literdp.rdp;

/** RC4 stream cipher (standard RDP security, NTLM legacy cases). Pure Java. */
public final class Rc4 {
    private final int[] s = new int[256];
    private int i, j;

    public Rc4(byte[] key) {
        for (int k = 0; k < 256; k++) s[k] = k;
        int jv = 0;
        for (int k = 0; k < 256; k++) {
            jv = (jv + s[k] + (key[k % key.length] & 0xFF)) & 0xFF;
            int t = s[k]; s[k] = s[jv]; s[jv] = t;
        }
        i = 0; j = 0;
    }

    public void crypt(byte[] in, int off, int len, byte[] out, int outOff) {
        for (int n = 0; n < len; n++) {
            i = (i + 1) & 0xFF;
            j = (j + s[i]) & 0xFF;
            int t = s[i]; s[i] = s[j]; s[j] = t;
            out[outOff + n] = (byte) (in[off + n] ^ s[(s[i] + s[j]) & 0xFF]);
        }
    }

    public byte[] crypt(byte[] in) {
        byte[] out = new byte[in.length];
        crypt(in, 0, in.length, out, 0);
        return out;
    }
}
