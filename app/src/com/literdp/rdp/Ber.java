package com.literdp.rdp;

/**
 * T.125 MCS BER primitives (subset used by RDP): lengths + the fixed tags.
 * Pure Java.
 */
public final class Ber {
    // T.125 application tags
    public static final int MCS_CONNECT_INITIAL = 0x7F65;
    public static final int MCS_CONNECT_RESPONSE = 0x7F66;
    public static final int MCS_ERECT_DOMAIN = 0x41;
    public static final int MCS_ATTACH_USER_REQUEST = 0x48;
    public static final int MCS_ATTACH_USER_CONFIRM = 0x49;
    public static final int MCS_CHANNEL_JOIN_REQUEST = 0x4A;
    public static final int MCS_CHANNEL_JOIN_CONFIRM = 0x4B;
    public static final int MCS_SEND_DATA_REQUEST = 0x64;
    public static final int MCS_SEND_DATA_INDICATION = 0x64; // same tag byte on wire

    // BER tags
    public static final int TAG_BOOLEAN = 0x01;
    public static final int TAG_INTEGER = 0x02;
    public static final int TAG_ENUMERATED = 0x0A;
    public static final int TAG_OCTET_STRING = 0x04;
    public static final int TAG_OBJECT_IDENTIFIER = 0x06;
    public static final int TAG_SEQUENCE = 0x30;

    // ---------- read ----------
    /** Decode BER length at pos; returns [value, newPos] style via int[2]: {length, afterLenPos}. */
    public static int[] decodeLength(byte[] d, int pos) {
        int b = d[pos++] & 0xFF;
        if (b < 0x80) return new int[]{b, pos};
        if (b == 0x80) throw new IllegalArgumentException("indefinite length unsupported");
        int n = b & 0x7F;
        int v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (d[pos++] & 0xFF);
        return new int[]{v, pos};
    }

    /** Returns int[]{tag(16bit), contentLength, contentPos} or null when d exhausted. */
    public static int[] readHeader(byte[] d, int pos, int end) {
        if (pos >= end) return null;
        int hi = d[pos++] & 0xFF;
        int tag = hi;
        if ((hi & 0x1F) == 0x1F) tag = (hi << 8) | (d[pos++] & 0xFF);
        int[] l = decodeLength(d, pos);
        return new int[]{tag, l[0], l[1]};
    }

    /** Read an INTEGER content (up to 4 bytes) starting at contentPos. */
    public static int readInt(byte[] d, int pos, int len) {
        int v = 0;
        for (int i = 0; i < len && i < 4; i++) v = (v << 8) | (d[pos + i] & 0xFF);
        return v;
    }

    // ---------- write ----------
    public static void writeLength(Stream s, int len) {
        if (len < 0x80) {
            s.w8(len);
        } else if (len < 0x100) {
            s.w8(0x81); s.w8(len);
        } else {
            s.w8(0x82); s.w16be(len);
        }
    }

    /** Write header, return position where content length must be patched (or -1 when single byte). */
    public static int writeHeader(Stream s, int tag, int len) {
        // BER 高 tag 号形式: 先写高位字节 (0x7F), 再写低位 (0x65), 如 Connect-Initial = 7F 65
        if ((tag & 0xFF00) != 0) s.w8((tag >> 8) & 0xFF);
        s.w8(tag & 0xFF);
        int at = s.pos;
        writeLength(s, len);
        return at;
    }
}
