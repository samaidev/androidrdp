package com.literdp.rdp;

/**
 * Parses and executes RDP drawing orders against a FrameBuffer.
 * Pure Java. Implements the wire format of MS-RDPEGDI primary/secondary orders
 * (cross-checked against FreeRDP libfreerdp/core/orders.c).
 */
public final class Orders {
    // secondary order types (MS-RDPEGDI / FreeRDP ORDER_TYPE_*)
    public static final int SEC_BITMAP_UNCOMPRESSED = 0x00;      // Revision 1
    public static final int SEC_COLOR_TABLE = 0x01;
    public static final int SEC_BITMAP_COMPRESSED = 0x02;        // Revision 1
    public static final int SEC_GLYPH = 0x03;
    public static final int SEC_BITMAP_UNCOMPRESSED_V2 = 0x04;   // Revision 2
    public static final int SEC_BITMAP_COMPRESSED_V2 = 0x05;     // Revision 2
    public static final int SEC_BRUSH = 0x07;

    // order control flags (wire bits)
    public static final int ORDER_STANDARD = 0x01;
    public static final int ORDER_SECONDARY = 0x02;
    public static final int ORDER_BOUNDS = 0x04;
    public static final int ORDER_TYPE_CHANGE = 0x08;
    public static final int ORDER_DELTA_COORDINATES = 0x10;
    public static final int ORDER_ZERO_BOUNDS_DELTAS = 0x20;
    public static final int ORDER_ZERO_FIELD_BYTE_BIT0 = 0x40;
    public static final int ORDER_ZERO_FIELD_BYTE_BIT1 = 0x80;

    // bound field flags
    private static final int BOUND_LEFT = 0x01;
    private static final int BOUND_TOP = 0x02;
    private static final int BOUND_RIGHT = 0x04;
    private static final int BOUND_BOTTOM = 0x08;
    private static final int BOUND_DELTA_LEFT = 0x10;
    private static final int BOUND_DELTA_TOP = 0x20;
    private static final int BOUND_DELTA_RIGHT = 0x40;
    private static final int BOUND_DELTA_BOTTOM = 0x80;

    // primary order types (order type byte)
    public static final int ORDER_DSTBLT = 0;
    public static final int ORDER_PATBLT = 1;
    public static final int ORDER_SCRBLT = 2;
    public static final int ORDER_OPAQUE_RECT = 10;
    public static final int ORDER_SAVE_BITMAP = 11;
    public static final int ORDER_MEMBLT = 13;

    // fields: per-order persistent state
    private final int[] dst = new int[5];
    private final int[] pat = new int[5]; // l,t,w,h + rop
    private final int[] patColor = new int[2]; // back, fore
    private final int[] patBrush = new int[2]; // brushX, brushY
    private int patBrushStyle, patBrushHatch;
    private final byte[] patBrushData = new byte[8];
    private final int[] scr = new int[7]; // l,t,w,h,rop,xsrc,ysrc
    private final int[] mem = new int[9]; // cacheId,l,t,w,h,rop,xsrc,ysrc,cacheIndex
    private final int[] opaque = new int[5]; // l,t,w,h + color

    private final FrameBuffer fb;
    private final Cache cache;
    /** number of cached bitmap orders stored / MemBlt drawn (debug stats) */
    public volatile int dbgCachedBitmaps;
    public volatile int dbgMemBlts;
    public volatile int dbgPrimaryOrders;

    // ---------- detailed diagnostics (exposed over debug HTTP /orders) ----------
    public final int[] dbgTypeCounts = new int[16];
    public final int[] dbgSecCounts = new int[16];
    public final int[] dbgBppCounts = new int[33];
    public final int[] dbgRopCounts = new int[256];
    public volatile int dbgPlanarOk, dbgPlanarFail, dbgRleOk, dbgRleFail, dbgStoreFail;
    public volatile int dbgMembltHit, dbgMembltMiss, dbgMembltOffscreen;
    public volatile int dbgMaxNonBlack;
    public volatile int dbgFirstTileW, dbgFirstTileH, dbgFirstTileBpp, dbgFirstTileFlags, dbgFirstTileLen;
    public volatile boolean dbgFirstTileCompressed;
    public volatile String dbgFirstTileHex = "";
    public volatile int dbgStoppedType = -1;
    public volatile int dbgStoppedControl = -1;
    public volatile int dbgAltsecCount;
    public volatile String dbgMembltSample = "";
    private int membltSampleCount;
    public volatile byte[] dbgRawFirstBlock;
    public volatile int dbgRawFirstBlockOffset;
    public final java.util.ArrayList<byte[]> dbgRawBlocks = new java.util.ArrayList<byte[]>();
    public volatile int dbgCurrentBlockIndex = -1;
    public volatile int dbgAltsecPos = -1;
    public volatile int dbgAltsecPrevType = -1;
    public volatile int dbgAltsecPrevCtrl = -1;
    public volatile int dbgAltsecBlock = -1;
    public final int[] dbgDstRopCounts = new int[256];
    /** 当前主订单类型：ORDER_TYPE_CHANGE 未置位时跨订单、跨数据块沿用上一次的类型（协议规定） */
    private int curOrderType;
    // ---------- Frame Marker (altsec order 0x0D, 协商 ALTSEC_FRAME_MARKER_SUPPORT 后服务器发送) ----------
    /** 服务器已开始一帧、尚未发 Frame Marker END：期间先不呈现，避免扫描线式半帧刷新 */
    public volatile boolean frameOpen;
    /** 最近一次 Frame Marker START 的时刻 (ms), 用于丢失 END 时兜底放行。 */
    public volatile long frameOpenAtMs;
    public volatile boolean frameMarkerSeen;
    public volatile int dbgFrameStart, dbgFrameEnd;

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
        if (s.remaining() < 2) return;
        int numOrders = s.u16();
        if (hasPad) {
            if (s.remaining() < 2) return;
            s.skip(2); // pad2Octets
        }
        int orderType = curOrderType;
        int entryPos = s.pos;
        int prevCtrl = -1;
        int lastOrderType = -1;
        for (int i = 0; i < numOrders; i++) {
            if (s.remaining() < 1) break;
            int control = s.u8();
            if ((control & ORDER_STANDARD) == 0) {
                int altType = control >> 2;
                if (altType == 0x0D && s.remaining() >= 4) {
                    // alternate secondary Frame Marker：action 0=START, 1=END（只带 4 字节 action）
                    int action = s.u32();
                    frameMarkerSeen = true;
                    if (action == 0) {
                        frameOpenAtMs = System.currentTimeMillis();
                        frameOpen = true;
                        dbgFrameStart++;
                    } else if (action == 1) {
                        frameOpen = false;
                        dbgFrameEnd++;
                    }
                    continue;
                }
                // alternate secondary order: not negotiated by us; cannot skip safely
                dbgAltsecCount++;
                if (dbgAltsecPos < 0) {
                    dbgAltsecPos = (s.pos - 1) - entryPos;
                    dbgAltsecPrevType = lastOrderType;
                    dbgAltsecPrevCtrl = prevCtrl;
                    dbgAltsecBlock = dbgCurrentBlockIndex;
                }
                if (dbgStoppedControl < 0) dbgStoppedControl = control;
                break;
            }
            prevCtrl = control;
            lastOrderType = orderType;
            if ((control & ORDER_SECONDARY) != 0) {
                parseSecondary(s);
                continue;
            }
            if ((control & ORDER_TYPE_CHANGE) != 0) {
                if (s.remaining() < 1) break;
                orderType = s.u8();
            }
            int fieldBytes = fieldBytesFor(orderType);
            if (fieldBytes < 0) { // unsupported order type, cannot skip
                dbgStoppedType = orderType;
                dbgStoppedControl = control;
                break;
            }
            long fieldFlags = readFieldFlags(s, control, fieldBytes);
            if ((control & ORDER_BOUNDS) != 0 && (control & ORDER_ZERO_BOUNDS_DELTAS) == 0) {
                skipBounds(s);
            }
            boolean delta = (control & ORDER_DELTA_COORDINATES) != 0;
            curOrderType = orderType;
            dbgPrimaryOrders++;
            if (orderType >= 0 && orderType < dbgTypeCounts.length) dbgTypeCounts[orderType]++;
            parsePrimary(s, orderType, fieldFlags, delta);
        }
    }

    private static int fieldBytesFor(int orderType) {
        switch (orderType) {
            case ORDER_DSTBLT: return 1;
            case ORDER_PATBLT: return 2;
            case ORDER_SCRBLT: return 1;
            case ORDER_OPAQUE_RECT: return 1;
            case ORDER_MEMBLT: return 2;
            default: return -1;
        }
    }

    private static long readFieldFlags(Stream s, int control, int fieldBytes) {
        if ((control & ORDER_ZERO_FIELD_BYTE_BIT0) != 0) fieldBytes--;
        if ((control & ORDER_ZERO_FIELD_BYTE_BIT1) != 0) {
            if (fieldBytes > 1) fieldBytes -= 2;
            else fieldBytes = 0;
        }
        if (fieldBytes < 0) fieldBytes = 0;
        long flags = 0;
        for (int b = 0; b < fieldBytes; b++) {
            if (s.remaining() < 1) break;
            flags |= ((long) (s.u8() & 0xFF)) << (8 * b);
        }
        return flags;
    }

    private void skipBounds(Stream s) {
        if (s.remaining() < 1) return;
        int flags = s.u8();
        if ((flags & BOUND_LEFT) != 0) s.skip(2); else if ((flags & BOUND_DELTA_LEFT) != 0) s.skip(1);
        if ((flags & BOUND_TOP) != 0) s.skip(2); else if ((flags & BOUND_DELTA_TOP) != 0) s.skip(1);
        if ((flags & BOUND_RIGHT) != 0) s.skip(2); else if ((flags & BOUND_DELTA_RIGHT) != 0) s.skip(1);
        if ((flags & BOUND_BOTTOM) != 0) s.skip(2); else if ((flags & BOUND_DELTA_BOTTOM) != 0) s.skip(1);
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
                if (dst[4] >= 0 && dst[4] < dbgDstRopCounts.length) dbgDstRopCounts[dst[4]]++;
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
                if (has(fields, 6)) scr[5] = coord(s, scr[5], delta);
                if (has(fields, 7)) scr[6] = coord(s, scr[6], delta);
                fb.scrBlt(scr[5], scr[6], scr[0], scr[1], scr[2], scr[3], scr[4]);
                break;
            }
            case ORDER_MEMBLT: {
                // field order: cacheId(u16), left, top, width, height, rop(u8), xsrc, ysrc, cacheIndex(u16)
                if (has(fields, 1)) mem[7] = s.u16();
                if (has(fields, 2)) mem[0] = coord(s, mem[0], delta);
                if (has(fields, 3)) mem[1] = coord(s, mem[1], delta);
                if (has(fields, 4)) mem[2] = coord(s, mem[2], delta);
                if (has(fields, 5)) mem[3] = coord(s, mem[3], delta);
                if (has(fields, 6)) mem[4] = s.u8();
                if (has(fields, 7)) mem[5] = coord(s, mem[5], delta);
                if (has(fields, 8)) mem[6] = coord(s, mem[6], delta);
                if (has(fields, 9)) mem[8] = s.u16();
                int cacheId = mem[7] & 0xFF;
                int cacheIndex = mem[8];
                if (cacheId == 0xFF) { dbgMembltOffscreen++; break; } // offscreen bitmap cache: unsupported
                if (cacheIndex == 0x7FFF) cacheIndex = lastIndex(cacheId);
                Cache.CacheEntry e = cache.getBitmap(cacheId & 0x03, cacheIndex);
                if (e == null) {
                    dbgMembltMiss++;
                } else if (e.pixels != null && mem[2] > 0 && mem[3] > 0) {
                    // nYSrc is inverted: ActualYSrc = (SourceBitmapHeight - nHeight) - nYSrc
                    int sy = (e.height - mem[3]) - mem[6];
                    if (sy < 0) sy = 0;
                    if (sy >= e.height) sy = e.height - 1;
                    dbgMemBlts++;
                    dbgMembltHit++;
                    if (mem[4] >= 0 && mem[4] < dbgRopCounts.length) dbgRopCounts[mem[4]]++;
                    if (membltSampleCount < 12) {
                        membltSampleCount++;
                        dbgMembltSample += "[cid=" + cacheId + " idx=" + cacheIndex + " dst=" + mem[0] + "," + mem[1]
                                + " sz=" + mem[2] + "x" + mem[3] + " rop=0x" + Integer.toHexString(mem[4])
                                + " src=" + mem[5] + "," + mem[6] + " tile=" + e.width + "x" + e.height + "]\n";
                    }
                    fb.memBlt(mem[5], sy, mem[0], mem[1], mem[2], mem[3], mem[4],
                            e.pixels, e.width);
                } else {
                    dbgMembltMiss++;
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
            default:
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

    /** 3-byte color R,G,B -> 0x00BBGGRR stored form. */
    private static int color3(Stream s) {
        int r = s.u8();
        int g = s.u8();
        int b = s.u8();
        return r | (g << 8) | (b << 16);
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
        }
    }

    // ---------- secondary orders ----------
    private void parseSecondary(Stream s) {
        if (s.remaining() < 5) {
            s.pos = s.length;
            return;
        }
        int orderLength = s.u16(); // signed 16-bit
        if (orderLength > 32767) orderLength -= 65536;
        int extraFlags = s.u16();
        int type = s.u8();
        int start = s.pos;
        int end = start + orderLength + 7;
        if (end > s.length) end = s.length;
        if (end < start) end = start;
        if (type >= 0 && type < dbgSecCounts.length) dbgSecCounts[type]++;
        try {
            switch (type) {
                case SEC_BITMAP_UNCOMPRESSED:
                case SEC_BITMAP_COMPRESSED:
                    parseCacheBitmapV1(s, type == SEC_BITMAP_COMPRESSED, extraFlags);
                    break;
                case SEC_BITMAP_UNCOMPRESSED_V2:
                case SEC_BITMAP_COMPRESSED_V2:
                    parseCacheBitmapV2(s, type == SEC_BITMAP_COMPRESSED_V2, extraFlags);
                    break;
                case SEC_BRUSH:
                    parseCacheBrush(s);
                    break;
                case SEC_COLOR_TABLE:
                    parseCacheColorTable(s);
                    break;
                default:
                    break; // glyph etc: skip by end boundary
            }
        } catch (Exception e) {
            // malformed order: resync at end boundary
        }
        s.pos = end;
    }

    // Revision 1 cache bitmap: cacheId(1) pad(1) width(1) height(1) bpp(1) len(2) index(2)
    private void parseCacheBitmapV1(Stream s, boolean compressed, int extraFlags) {
        int cacheId = s.u8();
        s.skip(1);
        int width = s.u8();
        int height = s.u8();
        int bpp = s.u8();
        int bitmapLength = s.u16();
        int cacheIndex = s.u16();
        if (compressed && (extraFlags & 0x0400) == 0) {
            if (bitmapLength < 8 || s.remaining() < 8) return;
            int cbMain = Stream.u16(s.data, s.pos + 2);
            s.skip(8);
            bitmapLength = cbMain;
        }
        if (bitmapLength <= 0 || width <= 0 || height <= 0 || bitmapLength > s.remaining()) return;
        byte[] data = s.readBytes(bitmapLength);
        storeBitmap(cacheId, cacheIndex, width, height, bpp, data, compressed);
    }

    // Revision 2 cache bitmap: extraFlags carries cacheId/bpp/flags
    private void parseCacheBitmapV2(Stream s, boolean compressed, int extraFlags) {
        int cacheId = extraFlags & 0x07;
        int bppId = (extraFlags >> 3) & 0x0F;
        int flags = (extraFlags >> 7) & 0x1FF;
        int bpp;
        switch (bppId) {
            case 0x3: bpp = 8; break;
            case 0x4: bpp = 16; break;
            case 0x5: bpp = 24; break;
            case 0x6: bpp = 32; break;
            default: return;
        }
        if ((flags & 0x02) != 0) { // CBR2_PERSISTENT_KEY_PRESENT
            if (s.remaining() < 8) return;
            s.skip(8); // key1 + key2
        }
        int width = read2ByteUnsigned(s);
        int height = ((flags & 0x01) != 0) ? width : read2ByteUnsigned(s);
        int bitmapLength = read4ByteUnsigned(s);
        int cacheIndex = read2ByteUnsigned(s);
        if ((flags & 0x10) != 0) cacheIndex = 0x7FFF; // CBR2_DO_NOT_CACHE -> waiting list slot
        if (compressed && (flags & 0x08) == 0) { // CBR2_NO_BITMAP_COMPRESSION_HDR not set
            if (bitmapLength < 8 || s.remaining() < 8) return;
            int cbMain = Stream.u16(s.data, s.pos + 2);
            s.skip(8);
            bitmapLength = cbMain;
        }
        if (bitmapLength <= 0 || width <= 0 || height <= 0 || width > 256 || height > 256
                || bitmapLength > s.remaining()) return;
        byte[] data = s.readBytes(bitmapLength);
        if (dbgFirstTileLen == 0) {
            dbgFirstTileW = width; dbgFirstTileH = height; dbgFirstTileBpp = bpp;
            dbgFirstTileFlags = flags; dbgFirstTileLen = bitmapLength;
            dbgFirstTileCompressed = compressed;
            dbgFirstTileHex = hex(data, 96);
        }
        storeBitmap(cacheId, cacheIndex, width, height, bpp, data, compressed);
    }

    private static int read2ByteUnsigned(Stream s) {
        int b = s.u8();
        if ((b & 0x80) == 0) return b;
        int b2 = s.u8();
        return ((b & 0x7F) << 8) | b2;
    }

    private static int read4ByteUnsigned(Stream s) {
        int b = s.u8();
        int count = (b >> 6) & 3;
        int v = b & 0x3F;
        for (int i = 0; i < count; i++) v = (v << 8) | s.u8();
        return v;
    }

    private static int lastIndex(int cacheId) {
        switch (cacheId & 0x03) {
            case 2: return 335;
            default: return 119;
        }
    }

    public void storeBitmap(int cacheId, int cacheIndex, int width, int height, int bpp,
                            byte[] data, boolean compressed) {
        if (bpp >= 0 && bpp < dbgBppCounts.length) dbgBppCounts[bpp]++;
        if (data == null || width <= 0 || height <= 0 || width > 256 || height > 256) { dbgStoreFail++; return; }
        int ps = (bpp + 7) / 8;
        if (ps <= 0 || ps > 4) { dbgStoreFail++; return; }
        if (cacheIndex == 0x7FFF) cacheIndex = lastIndex(cacheId);
        byte[] raw;
        if (compressed) {
            raw = new byte[width * height * ps];
            boolean ok;
            if (bpp >= 32) {
                ok = PlanarDecompress.decompress(data, data.length, raw, width, height);
                if (ok) dbgPlanarOk++; else dbgPlanarFail++;
            } else {
                ok = BitmapDecompress.decompress(data, data.length, raw, width, height, bpp);
                if (ok) dbgRleOk++; else dbgRleFail++;
            }
            if (!ok) { dbgStoreFail++; return; }
        } else {
            raw = data;
        }
        int stride = width * ps;
        int[] pixels = new int[width * height];
        int[] pal = fb.palette;
        for (int y = 0; y < height; y++) {
            int rowBase = y * stride;
            int outBase = y * width;
            for (int x = 0; x < width; x++) {
                int i = rowBase + x * ps;
                if (i + ps > raw.length) break;
                int color;
                if (bpp == 8 && pal != null) {
                    int idx = raw[i] & 0xFF;
                    color = (idx < pal.length) ? pal[idx]
                            : 0xFF000000 | (idx << 16) | (idx << 8) | idx;
                } else {
                    color = FrameBuffer.convert(raw, i, bpp);
                }
                pixels[outBase + x] = color;
            }
        }
        cache.putBitmap(cacheId, cacheIndex, width, height, pixels);
        dbgCachedBitmaps++;
        int nonBlack = 0;
        for (int i = 0; i < pixels.length; i++) if (pixels[i] != 0xFF000000) nonBlack++;
        if (nonBlack > dbgMaxNonBlack) dbgMaxNonBlack = nonBlack;
    }

    public static String hex(byte[] d, int max) {
        if (d == null) return "";
        int n = Math.min(d.length, max);
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            int v = d[i] & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    // CACHE_BRUSH_ORDER: cacheIndex(1) bpp(1) cx(1) cy(1) style(1) length(1) data
    private void parseCacheBrush(Stream s) {
        int index = s.u8();
        int bpp = s.u8();
        int width = s.u8();
        int height = s.u8();
        int style = s.u8();
        int len = s.u8();
        if (len <= 0 || len > s.remaining()) return;
        byte[] data = s.readBytes(len);
        if (bpp == 1 && len == 8) {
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