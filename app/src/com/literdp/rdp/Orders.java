package com.literdp.rdp;

/**
 * Parses and executes RDP drawing orders against a FrameBuffer.
 * Pure Java. Per MS-RDPEGDI order state semantics.
 */
public final class Orders {
    // secondary order types
    public static final int SECONDARY_CACHE_BITMAP_UNCOMPRESSED = 0x03;
    public static final int SECONDARY_CACHE_BITMAP_COMPRESSED = 0x04;
    public static final int SECONDARY_CACHE_BRUSH = 0x01;
    public static final int SECONDARY_CACHE_COLOR_TABLE = 0x02;
    public static final int SECONDARY_CACHE_GLYPH = 0x05;
    public static final int SECONDARY_CACHE_GLYPH_V2 = 0x06;

    // order control flags
    public static final int ORDER_TYPE_CHANGE = 0x01;
    public static final int ORDER_BOUNDS = 0x02;
    public static final int ORDER_ZERO_BOUNDS_DELTAS = 0x04;
    public static final int ORDER_ZERO_FIELD_BYTE_BIT0 = 0x08;
    public static final int ORDER_ZERO_FIELD_BYTE_BIT1 = 0x10;
    public static final int ORDER_DELTA_COORDINATES = 0x40;
    public static final int ORDER_SECONDARY = 0x80;

    // primary order types
    public static final int ORDER_DSTBLT = 0;
    public static final int ORDER_PATBLT = 1;
    public static final int ORDER_SCRBLT = 2;
    public static final int ORDER_OPAQUE_RECT = 10;
    public static final int ORDER_SAVE_BITMAP = 9;
    public static final int ORDER_MEMBLT = 13;

    // fields: per-order persistent state
    private final int[] dst = new int[5];
    private final int[] pat = new int[5]; // l,t,w,h + rop
    private final int[] patColor = new int[2]; // back, fore
    private final int[] patBrush = new int[2]; // brushX, brushY
    private int patBrushStyle, patBrushHatch;
    private final byte[] patBrushData = new byte[8];
    private final int[] scr = new int[7]; // l,t,w,h,rop,xsrc,ysrc
    private final int[] mem = new int[9]; // l,t,w,h,rop,xsrc,ysrc,cacheId,cacheIndex
    private final int[] opaque = new int[5]; // l,t,w,h + color

    private final FrameBuffer fb;
    private final Cache cache;

    public Orders(FrameBuffer fb, Cache cache) {
        this.fb = fb;
        this.cache = cache;
    }

    /** Parse a block of orders (slowpath UPDATETYPE_ORDERS body). */
    public void parseOrders(Stream s) {
        parseOrders(s, true);
    }

    /** Parse a block of orders; fastpath orders have no pad2Octets field. */
    public void parseOrders(Stream s, boolean hasPad) {
        int numOrders = s.u16();
        if (hasPad) s.skip(2); // pad2Octets
        int orderType = 0;
        for (int i = 0; i < numOrders; i++) {
            int control = s.u8();
            if ((control & ORDER_SECONDARY) != 0) {
                parseSecondary(s, control);
                continue;
            }
            if ((control & ORDER_TYPE_CHANGE) != 0) {
                orderType = s.u8();
            }
            int fieldBytes = (control >> 5) & 0x07;
            if ((control & ORDER_ZERO_FIELD_BYTE_BIT0) != 0) fieldBytes--;
            if ((control & ORDER_ZERO_FIELD_BYTE_BIT1) != 0) fieldBytes -= 2;
            if (fieldBytes < 0) fieldBytes = 0;
            long fieldFlags = 0;
            for (int b = 0; b < fieldBytes; b++) {
                fieldFlags |= ((long) (s.u8() & 0xFF)) << (8 * b);
            }
            if ((control & ORDER_BOUNDS) != 0 && (control & ORDER_ZERO_BOUNDS_DELTAS) == 0) {
                skipBounds(s);
            }
            boolean delta = (control & ORDER_DELTA_COORDINATES) != 0;
            parsePrimary(s, orderType, fieldFlags, delta);
        }
    }

    private void skipBounds(Stream s) {
        int flags = s.u8();
        // bits: 0x02 LEFT, 0x04 TOP, 0x08 RIGHT, 0x01 BOTTOM (values);
        //       0x10 D_LEFT, 0x20 D_TOP, 0x40 D_RIGHT, 0x80 D_BOTTOM (deltas)
        if ((flags & 0x02) != 0) s.skip(2); else if ((flags & 0x10) != 0) s.skip(1);
        if ((flags & 0x04) != 0) s.skip(2); else if ((flags & 0x20) != 0) s.skip(1);
        if ((flags & 0x08) != 0) s.skip(2); else if ((flags & 0x40) != 0) s.skip(1);
        if ((flags & 0x01) != 0) s.skip(2); else if ((flags & 0x80) != 0) s.skip(1);
    }

    // ---------- primary orders ----------
    private void parsePrimary(Stream s, int type, long fields, boolean delta) {
        switch (type) {
            case ORDER_DSTBLT: {
                if (has(fields, 1)) dst[0] = coord(s, dst[0], delta);
                if (has(fields, 2)) dst[1] = coord(s, dst[1], delta);
                if (has(fields, 3)) dst[2] = coord(s, dst[2], delta);
                if (has(fields, 4)) dst[3] = coord(s, dst[3], delta);
                if (has(fields, 5)) dst[4] = s.u8();
                fb.dstBlt(dst[0], dst[1], dst[2], dst[3], dst[4]);
                break;
            }
            case ORDER_PATBLT: {
                if (has(fields, 1)) pat[0] = coord(s, pat[0], delta);
                if (has(fields, 2)) pat[1] = coord(s, pat[1], delta);
                if (has(fields, 3)) pat[2] = coord(s, pat[2], delta);
                if (has(fields, 4)) pat[3] = coord(s, pat[3], delta);
                if (has(fields, 5)) pat[4] = s.u8();
                if (has(fields, 6)) patColor[0] = color3(s);
                if (has(fields, 7)) patColor[1] = color3(s);
                int brushFields = (int) ((fields >> 7) & 0x1F);
                if (brushFields != 0) parseBrush(s, brushFields);
                int bg = argb(patColor[0]);
                int fg = argb(patColor[1]);
                byte[] bdata = (patBrushStyle & 0x80) != 0 ? cachedBrush(patBrushHatch) : patBrushData;
                int bbpp = (patBrushStyle & 0x80) != 0 ? cachedBrushBpp(patBrushHatch) : 1;
                fb.patBlt(pat[0], pat[1], pat[2], pat[3], pat[4], fg, bg, bdata, bbpp,
                        patBrush[0], patBrush[1]);
                break;
            }
            case ORDER_SCRBLT: {
                if (has(fields, 1)) scr[0] = coord(s, scr[0], delta);
                if (has(fields, 2)) scr[1] = coord(s, scr[1], delta);
                if (has(fields, 3)) scr[2] = coord(s, scr[2], delta);
                if (has(fields, 4)) scr[3] = coord(s, scr[3], delta);
                if (has(fields, 5)) scr[4] = s.u8();
                if (has(fields, 6)) scr[5] = s.u16();
                if (has(fields, 7)) scr[6] = s.u16();
                fb.scrBlt(scr[5], scr[6], scr[0], scr[1], scr[2], scr[3], scr[4]);
                break;
            }
            case ORDER_MEMBLT: {
                if (has(fields, 1)) mem[0] = coord(s, mem[0], delta);
                if (has(fields, 2)) mem[1] = coord(s, mem[1], delta);
                if (has(fields, 3)) mem[2] = coord(s, mem[2], delta);
                if (has(fields, 4)) mem[3] = coord(s, mem[3], delta);
                if (has(fields, 5)) mem[4] = s.u8();
                if (has(fields, 6)) mem[5] = s.u16();
                if (has(fields, 7)) mem[6] = s.u16();
                if (has(fields, 8)) mem[7] = s.u8();
                if (has(fields, 9)) mem[8] = s.u16();
                if (mem[8] != 0xFFFF) {
                    Cache.CacheEntry e = cache.getBitmap(mem[7] & 0x03, mem[8]);
                    if (e != null && e.pixels != null) {
                        fb.memBlt(mem[5], mem[6], mem[0], mem[1], mem[2], mem[3], mem[4],
                                e.pixels, e.width);
                    }
                }
                break;
            }
            case ORDER_OPAQUE_RECT: {
                if (has(fields, 1)) opaque[0] = coord(s, opaque[0], delta);
                if (has(fields, 2)) opaque[1] = coord(s, opaque[1], delta);
                if (has(fields, 3)) opaque[2] = coord(s, opaque[2], delta);
                if (has(fields, 4)) opaque[3] = coord(s, opaque[3], delta);
                if (has(fields, 5)) opaque[4] = (opaque[4] & 0xFFFF00) | (s.u8() & 0xFF);
                if (has(fields, 6)) opaque[4] = (opaque[4] & 0xFF00FF) | ((s.u8() & 0xFF) << 8);
                if (has(fields, 7)) opaque[4] = (opaque[4] & 0x00FFFF) | ((s.u8() & 0xFF) << 16);
                fb.fillRect(opaque[0], opaque[1], opaque[2], opaque[3], argb(opaque[4]));
                break;
            }
            case ORDER_SAVE_BITMAP:
            default:
                // unsupported order: cannot reliably skip field data; server should not send it
                break;
        }
    }

    private static boolean has(long fields, int n) {
        return (fields & (1L << (n - 1))) != 0;
    }

    private int coord(Stream s, int prev, boolean delta) {
        if (delta) {
            int d = s.u8();
            if (d > 127) d -= 256;
            return clamp16(prev + d);
        } else {
            int v = s.u16();
            if (v > 32767) v -= 65536;
            return clamp16(v);
        }
    }

    private static int clamp16(int v) {
        return Math.max(-32768, Math.min(32767, v));
    }

    /** 3-byte color 0x00BBGGRR -> 0x00RRGGBB stored form. */
    private static int color3(Stream s) {
        int b0 = s.u8();
        int b1 = s.u8();
        int b2 = s.u8();
        return b0 | (b1 << 8) | (b2 << 16);
    }

    private static int argb(int color) {
        int r = color & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = (color >> 16) & 0xFF;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private int cachedBrushBpp(int idx) {
        Cache.Brush b = cache.getBrush(idx);
        return b != null ? b.bpp : 1;
    }

    private byte[] cachedBrush(int idx) {
        Cache.Brush b = cache.getBrush(idx);
        if (b != null && b.data != null) return b.data;
        // fallback: 50% dither
        byte[] d = new byte[8];
        for (int i = 0; i < 8; i++) d[i] = (byte) ((i & 1) == 0 ? 0xAA : 0x55);
        return d;
    }

    private void parseBrush(Stream s, int fields) {
        if ((fields & 0x01) != 0) patBrush[0] = s.u8();
        if ((fields & 0x02) != 0) patBrush[1] = s.u8();
        if ((fields & 0x04) != 0) patBrushStyle = s.u8();
        if ((fields & 0x08) != 0) patBrushHatch = s.u8();
        if ((fields & 0x10) != 0) {
            // 8x8 mono pattern, rows in reverse order
            patBrushData[7] = (byte) s.u8();
            patBrushData[6] = (byte) s.u8();
            patBrushData[5] = (byte) s.u8();
            patBrushData[4] = (byte) s.u8();
            patBrushData[3] = (byte) s.u8();
            patBrushData[2] = (byte) s.u8();
            patBrushData[1] = (byte) s.u8();
            patBrushData[0] = (byte) (patBrushHatch & 0xFF);
            if ((patBrushStyle & 0x80) == 0) {
                // inline brush: data[0] replaced with hatch byte (already done)
            }
        }
    }

    // ---------- secondary orders ----------
    private void parseSecondary(Stream s, int control) {
        int orderLength = s.u16(); // signed, includes header offset adjustments
        int extraFlags = s.u16();
        int type = s.u8();
        int start = s.pos;
        int end = s.pos + orderLength + 7;
        try {
            switch (type) {
                case SECONDARY_CACHE_BITMAP_UNCOMPRESSED:
                case SECONDARY_CACHE_BITMAP_COMPRESSED: {
                    boolean compressed = (type == SECONDARY_CACHE_BITMAP_COMPRESSED);
                    parseCacheBitmap(s, compressed, extraFlags);
                    break;
                }
                case SECONDARY_CACHE_BRUSH: {
                    parseCacheBrush(s, extraFlags);
                    break;
                }
                case SECONDARY_CACHE_COLOR_TABLE: {
                    parseCacheColorTable(s);
                    break;
                }
                default:
                    break; // glyph etc: skip
            }
        } catch (Exception e) {
            // malformed order: resync at end boundary
        }
        if (s.pos < end) s.seek(end);
        else if (s.pos > end) s.pos = Math.min(end, s.length);
    }

    private void parseCacheBitmap(Stream s, boolean compressed, int extraFlags) {
        int cacheId = s.u8();
        s.skip(1); // pad
        int width = s.u8();
        int height = s.u8();
        int bpp = s.u8();
        int bitmapLength = s.u16();
        int cacheIndex = s.u16();
        int compHeaderSize = 0;
        if (compressed && (extraFlags & 0x0001) == 0) { // NO_BITMAP_COMPRESSION_HDR not set
            if (bitmapLength >= 8) {
                compHeaderSize = 8;
                bitmapLength -= 8;
            }
        }
        s.skip(compHeaderSize);
        if (bitmapLength <= 0 || width <= 0 || height <= 0 || bitmapLength > s.remaining()) return;
        byte[] data = s.readBytes(bitmapLength);
        storeBitmap(cacheId, cacheIndex, width, height, bpp, data, compressed);
    }

    public void storeBitmap(int cacheId, int cacheIndex, int width, int height, int bpp,
                            byte[] data, boolean compressed) {
        int ps = (bpp + 7) / 8;
        int stride = width * ps;
        if ((bpp & 0x01) != 0 && bpp > 8) stride = ((width + 3) & ~3) * ps; // aligned rows
        byte[] raw = data;
        if (compressed) {
            raw = new byte[width * height * ps];
            if (!BitmapDecompress.decompress(data, data.length, raw, width, height, bpp)) {
                return;
            }
        }
        int[] pixels = new int[width * height];
        int s2 = stride;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = y * s2 + x * ps;
                if (i + ps > raw.length) break;
                int color;
                if (bpp == 8 && fb.palette != null) {
                    int idx = raw[i] & 0xFF;
                    color = (idx < fb.palette.length) ? fb.palette[idx] : 0xFF000000 | (idx << 16) | (idx << 8) | idx;
                } else {
                    color = FrameBuffer.convert(raw, i, bpp);
                }
                pixels[y * width + x] = color;
            }
        }
        cache.putBitmap(cacheId, cacheIndex, width, height, pixels);
    }

    private void parseCacheBrush(Stream s, int extraFlags) {
        int index = s.u8();
        int bpp = 1;
        int width = 8, height = 8;
        int style = 0;
        int len = 8;
        boolean v2 = (extraFlags & 0x0001) != 0; // CBR2_8X8? brush v2 flag: BRUSH_V2? use header heuristics
        if ((extraFlags & 0x0004) != 0) { // brush has bpp/width/height/style/len fields
            bpp = s.u8();
            width = s.u8();
            height = s.u8();
            style = s.u8();
            len = s.u8();
        } else {
            s.skip(1); // index in v1
        }
        if (len <= 0 || len > s.remaining()) return;
        byte[] data = s.readBytes(len);
        if (bpp == 1 && len == 8) {
            // rows are reversed; keep as-is (patblt reads row by index, reverse order)
            byte[] rev = new byte[8];
            for (int i = 0; i < 8; i++) rev[i] = data[7 - i];
            cache.putBrush(index, 1, rev);
        } else {
            cache.putBrush(index, bpp, data);
        }
    }

    private void parseCacheColorTable(Stream s) {
        int cacheId = s.u8();
        int numColors = s.u16();
        if (numColors != 256 || numColors * 4 > s.remaining()) return;
        int[] palette = new int[256];
        for (int i = 0; i < 256; i++) {
            int b = s.u8(), g = s.u8(), r = s.u8();
            s.skip(1);
            palette[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        if (cacheId == 0) fb.palette = palette;
    }
}
