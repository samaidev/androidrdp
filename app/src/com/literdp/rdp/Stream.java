package com.literdp.rdp;

/**
 * Little-endian byte stream reader/writer used across the whole RDP stack.
 * Pure Java, no Android dependency (JVM-testable).
 */
public final class Stream {
    public byte[] data;
    public int pos;
    public int length; // valid bytes for reading / written bytes for writing

    public Stream(int capacity) {
        data = new byte[capacity];
        pos = 0;
        length = 0;
    }

    public Stream(byte[] d) {
        data = d;
        pos = 0;
        length = d.length;
    }

    public Stream(byte[] d, int len) {
        data = d;
        pos = 0;
        length = len;
    }

    /** 切片视图: 不复制数据, 读取区间 [off, off+len)。 */
    public Stream(byte[] d, int off, int len) {
        data = d;
        pos = off;
        length = off + len;
    }

    // ---------- static read helpers ----------
    public static int u8(byte[] d, int p) { return d[p] & 0xFF; }
    public static int u16(byte[] d, int p) { return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8); }
    public static int u32(byte[] d, int p) {
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8) | ((d[p + 2] & 0xFF) << 16) | ((d[p + 3] & 0xFF) << 24);
    }
    public static int u16be(byte[] d, int p) { return ((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF); }
    public static int u32be(byte[] d, int p) {
        return ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
    }
    public static void w16At(byte[] d, int p, int v) {
        d[p] = (byte) v;
        d[p + 1] = (byte) (v >> 8);
    }
    public static void w32At(byte[] d, int p, int v) {
        d[p] = (byte) v;
        d[p + 1] = (byte) (v >> 8);
        d[p + 2] = (byte) (v >> 16);
        d[p + 3] = (byte) (v >> 24);
    }

    // ---------- instance reads ----------
    public int remaining() { return length - pos; }
    public boolean hasMore() { return pos < length; }
    public int peek() { return data[pos] & 0xFF; }
    public int u8() { return data[pos++] & 0xFF; }
    public int u16() { int v = u16(data, pos); pos += 2; return v; }
    public int u16be() { int v = u16be(data, pos); pos += 2; return v; }
    public int u32() { int v = u32(data, pos); pos += 4; return v; }
    public int u32be() { int v = u32be(data, pos); pos += 4; return v; }
    public void skip(int n) { pos += n; }
    public void seek(int p) { pos = p; }

    public byte[] readBytes(int n) {
        if (n < 0 || pos + n > length) throw new IllegalArgumentException("readBytes overflow n=" + n + " pos=" + pos + " len=" + length);
        byte[] out = new byte[n];
        System.arraycopy(data, pos, out, 0, n);
        pos += n;
        return out;
    }

    /** Copy n bytes into dst starting at dstPos. */
    public void copyInto(byte[] dst, int dstPos, int n) {
        System.arraycopy(data, pos, dst, dstPos, n);
        pos += n;
    }

    // ---------- writes ----------
    public void ensure(int extra) {
        if (pos + extra > data.length) {
            int newCap = Math.max(pos + extra, data.length * 2 + 64);
            byte[] nd = new byte[newCap];
            System.arraycopy(data, 0, nd, 0, Math.max(length, pos));
            data = nd;
        }
    }

    public void w8(int v) { ensure(1); data[pos++] = (byte) v; }
    public void w16(int v) { ensure(2); data[pos++] = (byte) v; data[pos++] = (byte) (v >> 8); }
    public void w24(int v) { ensure(3); data[pos++] = (byte) v; data[pos++] = (byte) (v >> 8); data[pos++] = (byte) (v >> 16); }
    public void w32(int v) {
        ensure(4);
        data[pos++] = (byte) v; data[pos++] = (byte) (v >> 8);
        data[pos++] = (byte) (v >> 16); data[pos++] = (byte) (v >> 24);
    }
    public void w16be(int v) { ensure(2); data[pos++] = (byte) (v >> 8); data[pos++] = (byte) v; }
    public void w32be(int v) {
        ensure(4);
        data[pos++] = (byte) (v >> 24); data[pos++] = (byte) (v >> 16);
        data[pos++] = (byte) (v >> 8); data[pos++] = (byte) v;
    }

    public void writeBytes(byte[] src, int off, int len) {
        ensure(len);
        System.arraycopy(src, off, data, pos, len);
        pos += len;
    }

    public void writeBytes(byte[] src) { writeBytes(src, 0, src.length); }

    public void zeros(int n) {
        ensure(n);
        for (int i = 0; i < n; i++) data[pos++] = 0;
    }

    public void fill(int n, int v) {
        ensure(n);
        for (int i = 0; i < n; i++) data[pos++] = (byte) v;
    }

    /** Write a Java string as UTF-16LE with terminating null. */
    public void writeUtf16Nul(String s) {
        int n = s.length();
        ensure((n + 1) * 2);
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            data[pos++] = (byte) c;
            data[pos++] = (byte) (c >> 8);
        }
        data[pos++] = 0;
        data[pos++] = 0;
    }

    /** Read UTF-16LE string of given byte length (including the terminating 2 null bytes if present). */
    public String readUtf16(int byteLen) {
        int chars = byteLen / 2;
        StringBuilder sb = new StringBuilder(chars);
        for (int i = 0; i < chars; i++) {
            int c = u16();
            if (c == 0) { pos += (chars - i - 1) * 2; break; }
            sb.append((char) c);
        }
        return sb.toString();
    }

    /** Byte written so far (for writing flow: min(pos,length) treat pos as write head). */
    public int written() { return pos; }

    /** After writing, set length = pos and reset head to 0 for reading. */
    public byte[] finish() {
        length = pos;
        pos = 0;
        return data;
    }

    public byte[] trim() {
        byte[] out = new byte[pos];
        System.arraycopy(data, 0, out, 0, pos);
        return out;
    }
}
