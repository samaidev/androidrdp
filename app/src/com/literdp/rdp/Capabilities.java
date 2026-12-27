package com.literdp.rdp;

/**
 * RDP capability sets: parse server Demand-Active, build client Confirm-Active.
 * Pure Java.
 */
public final class Capabilities {
    // capset types
    public static final int CAPSTYPE_GENERAL = 0x0001;
    public static final int CAPSTYPE_BITMAP = 0x0002;
    public static final int CAPSTYPE_ORDER = 0x0003;
    public static final int CAPSTYPE_BITMAPCACHE = 0x0004;
    public static final int CAPSTYPE_POINTER = 0x0008;
    public static final int CAPSTYPE_INPUT = 0x0009;
    public static final int CAPSTYPE_BRUSH = 0x000A;
    public static final int CAPSTYPE_GLYPH = 0x000B;
    public static final int CAPSTYPE_VIRTUAL_CHANNEL = 0x0014;

    public int bpp = 32;              // preferred bits per pixel
    public int desktopWidth, desktopHeight;
    public boolean desktopResize;
    public int shareId;

    public boolean serverSupportsClipboard;
    public int serverColorDepth = 16;

    public void parseDemandActive(Stream s) {
        // after shareControlHeader
        s.skip(2); // pduSource
        shareId = s.u32();
        int lenSource = s.u16();
        s.skip(lenSource);
        int numCaps = s.u16();
        int lenCaps = s.u16();
        int endCaps = s.pos + lenCaps;
        int bppSeen = 0;
        for (int i = 0; i < numCaps && s.pos + 4 <= endCaps; i++) {
            int type = s.u16();
            int len = s.u16();
            int capEnd = s.pos + len;
            if (capEnd > endCaps) capEnd = endCaps;
            if (type == CAPSTYPE_BITMAP && len >= 12) {
                bppSeen = s.u16(); // preferredBitsPerPixel
                s.skip(6);         // receive1/4/8 + pad
                desktopWidth = s.u16();
                desktopHeight = s.u16();
            } else if (type == CAPSTYPE_BITMAP) {
                // ignore
            }
            s.seek(Math.max(s.pos, capEnd));
        }
        s.seek(endCaps);
        s.skip(4); // sessionId
        if (bppSeen > 0) serverColorDepth = bppSeen;
    }

    /** Build Confirm Active PDU body (after shareControlHeader). */
    public byte[] buildConfirmActive() {
        Stream caps = new Stream(2048);
        writeGeneral(caps);
        writeBitmap(caps);
        writeOrders(caps);
        writeBitmapCache(caps);
        writePointer(caps);
        writeInput(caps);
        writeBrush(caps);
        writeGlyph(caps);
        writeVirtualChannel(caps);
        byte[] capBytes = caps.trim();

        Stream body = new Stream(capBytes.length + 64);
        body.w32(shareId);
        body.w16(0); // originatorId
        String source = "LITERDP";
        body.w16(source.length() * 2 + 2);
        body.writeUtf16Nul(source);
        body.w16(8); // numCapabilities
        body.w16(capBytes.length);
        body.writeBytes(capBytes);
        body.w32(shareId); // sessionId
        return body.trim();
    }

    private static void capHeader(Stream s, int type, int len) {
        s.w16(type);
        s.w16(len + 4);
    }

    private void writeGeneral(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_GENERAL, 24);
        s.w16(1);        // osMajorType (Windows)
        s.w16(3);        // osMinorType (NT)
        s.w16(0x0200);   // protocolVersion
        s.w16(0);        // pad2OctetsA
        s.w16(0);        // generalCompressionTypes
        s.w16(0x0204);   // extraFlags: AUTORECONNECT_SUPPORTED | LONG_CREDENTIALS_SUPPORTED
        s.w16(1);        // updateCapabilityFlag (bitmap)
        s.w16(0);        // remoteUnshareFlag
        s.w16(0);        // generalCompressionLevel
        s.w8(1);         // refreshRectSupport
        s.w8(1);         // suppressOutputSupport
        s.w16(0);        // pad (align to 24 content)
        fixLen(s, start);
    }

    private void writeBitmap(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_BITMAP, 28);
        s.w16(bpp);            // preferredBitsPerPixel
        s.w16(1);              // receive1BitPerPixel
        s.w16(1);              // receive4BitsPerPixel
        s.w16(1);              // receive8BitsPerPixel
        s.w16(desktopWidth);
        s.w16(desktopHeight);
        s.w16(0);              // pad2Octets
        s.w16(0);              // desktopResizeFlag (0: we handle scaling client-side)
        s.w16(1);              // bitmapCompressionFlag
        s.w8(0);               // highColorFlags
        s.w8(0);               // drawingFlags
        s.w16(1);              // multipleRectangleSupport
        s.w16(0);              // pad2OctetsB
        fixLen(s, start);
    }

    private void writeOrders(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_ORDER, 20 + 78);
        s.zeros(16);           // terminalDescriptor
        s.w32(0);              // pad4OctetsA
        s.w16(1);              // desktopSaveXGranularity
        s.w16(20);             // desktopSaveYGranularity
        s.w16(0);              // pad2OctetsA
        s.w16(1);              // maximumOrderLevel
        s.w16(0);              // numberFonts
        s.w16(0x0001);         // orderFlags (NEGOTIATE_ORDER_SUPPORT)
        // orderSupport[20]
        int[] support = new int[20];
        support[0] = 1;  // DstBlt
        support[1] = 1;  // PatBlt
        support[2] = 1;  // ScrBlt
        support[10] = 1; // OpaqueRect
        support[13] = 1; // MemBlt
        for (int i = 0; i < 20; i++) s.w8(support[i]);
        s.w16(0);              // textFlags
        s.w16(0);              // orderSupportExFlags
        s.w32(0);              // pad4OctetsB
        s.w32(230400);         // desktopSaveSize
        s.w16(0);              // pad2OctetsC
        s.w16(0);              // pad2OctetsD
        s.w16(0);              // textANSICodePage
        s.w16(0);              // pad2OctetsE
        fixLen(s, start);
    }

    private void writeBitmapCache(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_BITMAPCACHE, 44);
        s.w32(0); // pad1
        s.w32(0); // pad2
        s.w32(0); // pad3
        s.w32(0); // pad4
        s.w32(0); // pad5
        s.w32(0); // pad6
        int cellSize = ((bpp + 7) / 8) * 256;
        s.w16(200); s.w16(Math.min(cellSize, 0xFFFF)); // Cache0
        cellSize = ((bpp + 7) / 8) * 1024;
        s.w16(600); s.w16(Math.min(cellSize, 0xFFFF)); // Cache1
        cellSize = ((bpp + 7) / 8) * 4096;
        s.w16(1000); s.w16(Math.min(cellSize, 0xFFFF)); // Cache2
        fixLen(s, start);
    }

    private void writePointer(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_POINTER, 10);
        s.w16(1);  // colorPointerFlag
        s.w16(20); // colorPointerCacheSize
        s.w16(20); // pointerCacheSize
        fixLen(s, start);
    }

    private void writeInput(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_INPUT, 88);
        s.w16(0x0040 | 0x0100); // inputFlags: INPUT_FLAG_SCANCODES | INPUT_FLAG_MOUSEX
        s.w16(0);               // pad2Octets
        s.w32(0x00000409);      // keyboardLayout
        s.w32(4);               // keyboardType
        s.w32(0);               // keyboardSubType
        s.w32(12);              // keyboardFunctionKeys
        s.zeros(64);            // imeFileName
        fixLen(s, start);
    }

    private void writeBrush(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_BRUSH, 4);
        s.w32(1); // brushSupportLevel 1 (8x8 1bpp + indexed colored)
        fixLen(s, start);
    }

    private void writeGlyph(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_GLYPH, 56);
        s.w16(0); // glyphSupportLevel 0
        s.w16(0); // pad2OctetsA
        // glyphCache: 10 entries of {cacheEntries u16, maxCellSize u16}
        for (int i = 0; i < 10; i++) { s.w16(0); s.w16(0); }
        s.w32(0); // fragCache entries
        s.w16(0); // glyphSupportLevel (second copy, per spec)
        s.w16(0); // pad2OctetsB
        s.w32(0); // pad4Octets
        fixLen(s, start);
    }

    private void writeVirtualChannel(Stream s) {
        int start = s.pos;
        capHeader(s, CAPSTYPE_VIRTUAL_CHANNEL, 8);
        s.w32(0x00000001);     // VIRTUAL_CHANNELS_SUPPORTED? flags
        s.w32(16256);          // VCChunkSize
        fixLen(s, start);
    }

    private static void fixLen(Stream s, int start) {
        int len = (s.pos - start) - 4;
        Stream.w16At(s.data, start + 2, len + 4);
    }
}
