package com.literdp.rdp;

/**
 * MS-RDPECLIP: clipboard virtual channel (text only).
 * Pure Java.
 */
public final class ClipRdr {
    public static final int CHANNEL_NAME_LEN = 8;

    // clipboard PDU message types
    public static final int CB_MONITOR_READY = 0x0001;
    public static final int CB_FORMAT_LIST = 0x0002;
    public static final int CB_FORMAT_LIST_RESPONSE = 0x0003;
    public static final int CB_FORMAT_DATA_REQUEST = 0x0004;
    public static final int CB_FORMAT_DATA_RESPONSE = 0x0005;
    public static final int CB_TEMP_DIRECTORY = 0x0006;
    public static final int CB_FORMAT_LIST_REQUEST = 0x0007;

    // format ids
    public static final int CF_UNICODETEXT = 13;
    public static final int CF_TEXT = 1;

    public static final int CHANNEL_OPTION_INITIALIZED = 0x80000000;
    public static final int CHANNEL_OPTION_ENCRYPT_RDP = 0x40000000;
    public static final int CHANNEL_OPTION_COMPRESS_RDP = 0x00800000;

    /** Build a clipboard PDU with the channel header. */
    public static byte[] build(int msgType, int msgFlags, byte[] payload) {
        Stream s = new Stream(payload != null ? payload.length + 16 : 16);
        s.w16(msgType);
        s.w16(msgFlags);
        s.w32(payload != null ? payload.length : 0);
        if (payload != null) s.writeBytes(payload);
        return s.trim();
    }

    /** Parse: returns int[]{msgType, msgFlags, dataLen, dataPos}. */
    public static int[] parseHeader(byte[] data, int off, int len) {
        if (len < 8) return null;
        int msgType = Stream.u16(data, off);
        int msgFlags = Stream.u16(data, off + 2);
        int dataLen = Stream.u32(data, off + 4);
        return new int[]{msgType, msgFlags, dataLen, off + 8};
    }

    /** CB_FORMAT_LIST announce (text formats). */
    public static byte[] buildFormatList(boolean longNames) {
        if (longNames) {
            // nameLen is bytes of UTF-16 name
            Stream s = new Stream(64);
            s.w32(CF_UNICODETEXT);       // formatId
            s.w16("UnicodeText".length() * 2); // formatNameLen (bytes, wchar)
            s.writeUtf16Nul("UnicodeText");
            s.w32(0); // formatId (0 = end)
            byte[] body = s.trim();
            // trailing pad to 4-byte multiple
            int pad = (4 - (body.length % 4)) % 4;
            byte[] out = new byte[body.length + pad];
            System.arraycopy(body, 0, out, 0, body.length);
            return build(CB_FORMAT_LIST, 0, out);
        } else {
            Stream s = new Stream(16);
            s.w32(CF_UNICODETEXT); // formatId
            s.w16(CF_TEXT);        // second format? CF_TEXT
            s.w32(0);              // end marker
            byte[] body = s.trim();
            int pad = (4 - (body.length % 4)) % 4;
            byte[] out = new byte[body.length + pad];
            System.arraycopy(body, 0, out, 0, body.length);
            return build(CB_FORMAT_LIST, 0, out);
        }
    }

    public static byte[] buildFormatDataResponse(byte[] text) {
        return build(CB_FORMAT_DATA_RESPONSE, 0x0002 | 0x0001, text); // CB_RESPONSE_OK flag=1? status: 1=ok
    }

    public static byte[] buildFormatDataRequest(int formatId) {
        Stream s = new Stream(8);
        s.w32(formatId);
        return build(CB_FORMAT_DATA_REQUEST, 0, s.trim());
    }

    public static byte[] buildFormatListResponse() {
        return build(CB_FORMAT_LIST_RESPONSE, 0, null);
    }

    public static byte[] buildMonitorReady() {
        return build(CB_MONITOR_READY, 0, null);
    }
}
