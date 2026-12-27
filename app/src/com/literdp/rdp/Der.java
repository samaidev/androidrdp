package com.literdp.rdp;

/**
 * Minimal DER (ASN.1) writer/reader for CredSSP TSRequest structures.
 * Pure Java.
 */
public final class Der {
    private Der() {}

    // ---------- writer ----------
    public static int lengthOfLength(int len) {
        if (len < 0x80) return 1;
        if (len < 0x100) return 2;
        return 3;
    }

    public static int sizeOf(int tag, int contentLen) {
        return 1 + lengthOfLength(contentLen) + contentLen;
    }

    public static void writeHeader(Stream s, int tag, int contentLen) {
        s.w8(tag);
        if (contentLen < 0x80) {
            s.w8(contentLen);
        } else if (contentLen < 0x100) {
            s.w8(0x81); s.w8(contentLen);
        } else {
            s.w8(0x82); s.w16be(contentLen);
        }
    }

    public static int sizeOfInteger(int value) {
        // our integers are small positives
        if (value < 0x80) return sizeOf(0x02, 1);
        if (value < 0x8000) return sizeOf(0x02, 2);
        return sizeOf(0x02, 4);
    }

    public static void writeInteger(Stream s, int value) {
        if (value < 0x80) {
            writeHeader(s, 0x02, 1);
            s.w8(value);
        } else if (value < 0x8000) {
            writeHeader(s, 0x02, 2);
            s.w16be(value);
        } else {
            writeHeader(s, 0x02, 4);
            s.w32be(value);
        }
    }

    public static int sizeOfOctetString(byte[] data) {
        return sizeOf(0x04, data.length);
    }

    public static void writeOctetString(Stream s, byte[] data) {
        writeHeader(s, 0x04, data.length);
        s.writeBytes(data);
    }

    /** Explicit context tag wrapper: [n] EXPLICIT { inner }. */
    public static int sizeOfContextualExplicit(int n, int innerSize) {
        return sizeOf(0xA0 | n, innerSize);
    }

    public static void writeContextualExplicit(Stream s, int n, byte[] inner, int innerLen) {
        writeHeader(s, 0xA0 | n, innerLen);
        s.writeBytes(inner, 0, innerLen);
    }

    // ---------- reader ----------
    /** Parse header at pos: returns int[]{tag, contentLen, contentPos}; throws on error. */
    public static int[] parseHeader(byte[] d, int pos, int end) {
        if (pos + 2 > end) throw new IllegalArgumentException("DER truncated");
        int tag = d[pos++] & 0xFF;
        int b = d[pos++] & 0xFF;
        int len;
        if (b < 0x80) len = b;
        else if (b == 0x81) { len = d[pos++] & 0xFF; }
        else if (b == 0x82) { len = ((d[pos] & 0xFF) << 8) | (d[pos + 1] & 0xFF); pos += 2; }
        else throw new IllegalArgumentException("DER long length unsupported " + b);
        if (pos + len > end) throw new IllegalArgumentException("DER length exceeds buffer");
        return new int[]{tag, len, pos};
    }
}
