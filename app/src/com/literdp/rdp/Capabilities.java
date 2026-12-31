package com.literdp.rdp;

/**
 * RDP capability sets: parse server Demand-Active, build client Confirm-Active.
 * Layouts follow MS-RDPBCGR 2.2.1.13 / 2.2.7.
 */
public final class Capabilities {
    // capset types
    public static final int CAPSTYPE_GENERAL = 0x0001;
    public static final int CAPSTYPE_BITMAP = 0x0002;
    public static final int CAPSTYPE_ORDER = 0x0003;
    public static final int CAPSTYPE_CONTROL = 0x0005;
    public static final int CAPSTYPE_ACTIVATION = 0x0007;
    public static final int CAPSTYPE_POINTER = 0x0008;
    public static final int CAPSTYPE_SHARE = 0x0009;
    public static final int CAPSTYPE_COLORCACHE = 0x000A;
    public static final int CAPSTYPE_SOUND = 0x000C;
    public static final int CAPSTYPE_INPUT = 0x000D;
    public static final int CAPSTYPE_FONT = 0x000E;
    public static final int CAPSTYPE_BRUSH = 0x000F;
    public static final int CAPSTYPE_GLYPHCACHE = 0x0010;
    public static final int CAPSTYPE_BITMAPCACHE_V2 = 0x0013;
    public static final int CAPSTYPE_VIRTUALCHANNEL = 0x0014;

    public int bpp = 32;              // preferred bits per pixel
    public int desktopWidth, desktopHeight;
    public boolean desktopResize;
    public int shareId;
    public int originatorId = 0x03EA;
    public int serverCaps;            // bitmask of capability types the server advertised

    public boolean serverSupportsClipboard;
    public int serverColorDepth = 32;

    private int srcWidth = 1280, srcHeight = 720;

    /**
     * Parse Demand Active PDU body. Stream position must be right after the
     * Share Control Header (i.e. at shareId).
     */
    public void parseDemandActive(Stream s) {
        shareId = s.u32();
        int lenSource = s.u16();
        int lenCombined = s.u16();
        int sdStart = s.pos;
        s.skip(lenSource);
        int capsStart = s.pos;
        int numCaps = s.u16();
        s.skip(2); // pad2Octets
        int capsEnd = capsStart + lenCombined;
        if (capsEnd > sdStart + s.remaining() + (capsStart - sdStart) || capsEnd < s.pos) {
            capsEnd = s.length;
        }
        int bppSeen = 0;
        for (int i = 0; i < numCaps && s.pos + 4 <= capsEnd; i++) {
            int capStart = s.pos;
            int type = s.u16();
            int len = s.u16();
            int capEnd = capStart + len;
            if (len < 4 || capEnd > capsEnd) break;
            if (type < 32) serverCaps |= (1 << type);
            if (type == CAPSTYPE_BITMAP && len >= 16) {
                bppSeen = s.u16();       // preferredBitsPerPixel
                s.skip(6);               // receive1/4/8BitPerPixel
                srcWidth = s.u16();
                srcHeight = s.u16();
            }
            s.pos = capEnd;
        }
        s.pos = Math.min(capsEnd, s.length);
        if (bppSeen > 0) serverColorDepth = bppSeen;
        desktopWidth = srcWidth;
        desktopHeight = srcHeight;
    }

    /** Build Confirm Active PDU body (after shareControlHeader). */
    public byte[] buildConfirmActive() {
        Stream caps = new Stream(1024);
        putGeneral(caps);
        putBitmap(caps);
        putOrder(caps);
        putBitmapCacheV2(caps);
        putPointer(caps);
        putInput(caps);
        putBrush(caps);
        putGlyphCache(caps);
        putVirtualChannel(caps);
        putSound(caps);
        putControl(caps);
        putActivation(caps);
        putShare(caps);
        putColorCache(caps);
        putFont(caps);
        byte[] capBytes = caps.trim();
        int count = 15;

        Stream body = new Stream(capBytes.length + 32);
        body.w32(shareId);
        body.w16(originatorId);
        body.w16(6);                  // lengthSourceDescriptor ("MSTSC\0")
        body.w16(4 + capBytes.length); // lengthCombinedCapabilities
        body.writeBytes(new byte[]{ 'M', 'S', 'T', 'S', 'C', 0 });
        body.w16(count);              // numberCapabilities
        body.w16(0);                  // pad2Octets
        body.writeBytes(capBytes);
        return body.trim();
    }

    private static void capHeader(Stream s, int type, int len) {
        s.w16(type);
        s.w16(len);
    }

    private void putGeneral(Stream s) {
        capHeader(s, CAPSTYPE_GENERAL, 24);
        s.w16(1);        // osMajorType = WINDOWS
        s.w16(3);        // osMinorType = WINDOWSNT
        s.w16(0x0200);   // protocolVersion
        s.w16(0);        // pad2OctetsA
        s.w16(0);        // generalCompressionTypes
        s.w16(0x040D);   // extraFlags: FASTPATH | LONG_CRED | AUTORECONNECT | NO_BITMAP_COMPRESSION_HDR
        s.w16(0);        // updateCapabilityFlag
        s.w16(0);        // remoteUnshareFlag
        s.w16(0);        // generalCompressionLevel
        s.w8(0);         // refreshRectSupport
        s.w8(0);         // suppressOutputSupport
    }

    private void putBitmap(Stream s) {
        capHeader(s, CAPSTYPE_BITMAP, 28);
        s.w16(bpp);            // preferredBitsPerPixel
        s.w16(1);              // receive1BitPerPixel
        s.w16(1);              // receive4BitsPerPixel
        s.w16(1);              // receive8BitsPerPixel
        s.w16(desktopWidth);
        s.w16(desktopHeight);
        s.w16(0);              // pad2Octets
        s.w16(1);              // desktopResizeFlag
        s.w16(1);              // bitmapCompressionFlag
        s.w8(0);               // highColorFlags
        s.w8(0);               // drawingFlags
        s.w16(1);              // multipleRectangleSupport
        s.w16(0);              // pad2OctetsB
    }

    private void putOrder(Stream s) {
        capHeader(s, CAPSTYPE_ORDER, 88);
        s.zeros(16);           // terminalDescriptor
        s.w32(0);              // pad4OctetsA
        s.w16(1);              // desktopSaveXGranularity
        s.w16(20);             // desktopSaveYGranularity
        s.w16(0);              // pad2OctetsA
        s.w16(1);              // maximumOrderLevel
        s.w16(0);              // numberFonts
        s.w16(0x002A | 0x0080); // orderFlags: NEGOTIATE | ZEROBOUNDSDELTA | COLORINDEX | ORDER_FLAGS_EXTRA_SUPPORT
        int[] support = new int[32];
        support[0] = 1;   // DstBlt
        support[1] = 1;   // PatBlt / OpaqueRect (同一协商索引)
        support[2] = 1;   // ScrBlt
        support[3] = 1;   // MemBlt (位图缓存绘制) —— 标准 mstsc 依赖此项启用缓存订单
        for (int i = 0; i < 32; i++) s.w8(support[i]);
        s.w16(0);              // textFlags
        s.w16(0x0004);         // orderSupportExFlags: ALTSEC_FRAME_MARKER_SUPPORT (服务器按帧边界发 Frame Marker)
        s.w32(0);              // pad4OctetsB
        s.w32(230400);         // desktopSaveSize
        s.w16(0);              // pad2OctetsC
        s.w16(0);              // pad2OctetsD
        s.w16(1252);           // textANSICodePage
        s.w16(0);              // pad2OctetsE
    }

    private void putBitmapCacheV2(Stream s) {
        capHeader(s, CAPSTYPE_BITMAPCACHE_V2, 40);
        s.w16(0);      // cacheFlags
        s.w8(0);       // pad2
        s.w8(3);       // numCellCaches
        s.w32(0x78);   // cache0 entries
        s.w32(0x78);   // cache1 entries
        s.w32(0x150);  // cache2 entries
        s.w32(0);      // cache3
        s.w32(0);      // cache4
        s.zeros(12);   // pad to 40
    }

    private void putPointer(Stream s) {
        capHeader(s, CAPSTYPE_POINTER, 10);
        s.w16(1);  // colorPointerFlag
        s.w16(20); // colorPointerCacheSize
        s.w16(20); // pointerCacheSize
    }

    private void putInput(Stream s) {
        capHeader(s, CAPSTYPE_INPUT, 88);
        s.w16(0x0001 | 0x0004 | 0x0010); // SCANCODES | MOUSEX | UNICODE
        s.w16(0);               // pad2Octets
        s.w32(0x00000409);      // keyboardLayout
        s.w32(4);               // keyboardType
        s.w32(0);               // keyboardSubType
        s.w32(12);              // keyboardFunctionKey
        s.zeros(64);            // imeFileName
    }

    private void putBrush(Stream s) {
        capHeader(s, CAPSTYPE_BRUSH, 8);
        s.w32(1); // brushSupportLevel
    }

    private void putGlyphCache(Stream s) {
        capHeader(s, CAPSTYPE_GLYPHCACHE, 52);
        for (int i = 0; i < 10; i++) { s.w16(0); s.w16(0); } // glyphCache[10]
        s.w16(0); s.w16(0); // fragCache
        s.w16(0); // glyphSupportLevel = NONE
        s.w16(0); // pad2Octets
    }

    private void putVirtualChannel(Stream s) {
        capHeader(s, CAPSTYPE_VIRTUALCHANNEL, 8);
        s.w32(0); // flags: VCCAPS_NO_COMPR (客户端不压缩静态虚拟通道数据)
    }

    private void putSound(Stream s) {
        capHeader(s, CAPSTYPE_SOUND, 8);
        // SOUND_BEEPS_FLAG=1: 向 Windows 服务端声明客户端支持声音输出;
        // 若为 0, 服务端可能不启用 rdpsnd 音频重定向, 导致 rdpsnd 通道一直没有任何数据。
        s.w16(0x0001); // soundFlags = SOUND_BEEPS_FLAG
        s.w16(0); // pad2
    }

    private void putControl(Stream s) {
        capHeader(s, CAPSTYPE_CONTROL, 12);
        s.w16(0); // controlFlags
        s.w16(0); // remoteDetachFlag
        s.w16(2); // controlInterest = NEVER
        s.w16(2); // detachInterest = NEVER
    }

    private void putActivation(Stream s) {
        capHeader(s, CAPSTYPE_ACTIVATION, 12);
        s.zeros(8);
    }

    private void putShare(Stream s) {
        capHeader(s, CAPSTYPE_SHARE, 8);
        s.w16(0); // nodeId
        s.w16(0); // pad2
    }

    private void putColorCache(Stream s) {
        capHeader(s, CAPSTYPE_COLORCACHE, 8);
        s.w16(6); // colorTableCacheSize
        s.w16(0); // pad2
    }

    private void putFont(Stream s) {
        capHeader(s, CAPSTYPE_FONT, 8);
        s.w16(1); // fontSupportFlags = FONTSUPPORT_FONTLIST
        s.w16(0); // pad2
    }
}
