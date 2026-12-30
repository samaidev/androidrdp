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
    public static final int CB_CLIP_CAPS = 0x0007;

    // capability constants
    public static final int CB_CAPSTYPE_GENERAL = 0x0001;
    public static final int CB_CAPS_VERSION_2 = 0x0002;
    public static final int CB_USE_LONG_FORMAT_NAMES = 0x0002;

    // msgFlags
    public static final int CB_RESPONSE_OK = 0x0001;
    public static final int CB_RESPONSE_FAIL = 0x0002;

    // format ids
    public static final int CF_UNICODETEXT = 13;
    public static final int CF_TEXT = 1;

    public static final int CHANNEL_OPTION_INITIALIZED = 0x80000000;
    public static final int CHANNEL_OPTION_ENCRYPT_RDP = 0x40000000;
    public static final int CHANNEL_OPTION_COMPRESS_RDP = 0x00800000;
    public static final int CHANNEL_OPTION_SHOW_PROTOCOL = 0x00200000;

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

    /**
     * CB_CLIP_CAPS: 声明客户端剪贴板能力 (MS-RDPECLIP 2.2.2.1)。
     * 必须在收到 CB_MONITOR_READY 后发给 Windows, 否则服务端不会完成剪贴板初始化。
     */
    public static byte[] buildClipCaps(boolean useLongNames) {
        Stream s = new Stream(16);
        s.w16(1); // cCapabilitiesSets
        s.w16(0); // pad1
        // CLIPRDR_GENERAL_CAPABILITY
        s.w16(CB_CAPSTYPE_GENERAL);
        s.w16(12); // lengthCapability
        s.w32(CB_CAPS_VERSION_2);
        s.w32(useLongNames ? CB_USE_LONG_FORMAT_NAMES : 0);
        return build(CB_CLIP_CAPS, 0, s.trim());
    }

    /** 解析服务端 CB_CLIP_CAPS 里的 generalFlags; 解析失败返回 -1。 */
    public static int parseServerClipCapsFlags(byte[] data, int off, int len) {
        if (len < 4) return -1;
        int count = Stream.u16(data, off);
        int p = off + 4;
        int end = off + len;
        for (int i = 0; i < count && p + 4 <= end; i++) {
            int type = Stream.u16(data, p);
            int clen = Stream.u16(data, p + 2);
            if (clen < 4 || p + clen > end) break;
            if (type == CB_CAPSTYPE_GENERAL && clen >= 12) {
                return Stream.u32(data, p + 8);
            }
            p += clen;
        }
        return -1;
    }

    /** 空的 CB_FORMAT_LIST (初始化握手用: 本端当前无文本时告知服务端已完成初始化)。 */
    public static byte[] buildEmptyFormatList() {
        return build(CB_FORMAT_LIST, 0, null);
    }

    /**
     * CB_FORMAT_LIST: 告知对端“本端剪贴板现有 CF_UNICODETEXT”。
     * - longNames=true  (MS-RDPECLIP 2.2.3.1.2): formatId(4) + 空 UTF-16LE 结尾(2) = 6 字节。
     * - longNames=false (MS-RDPECLIP 2.2.3.1.1): formatId(4) + formatName(32 字节) = 36 字节。
     */
    public static byte[] buildFormatList(boolean longNames) {
        if (longNames) {
            Stream s = new Stream(6);
            s.w32(CF_UNICODETEXT);
            s.w16(0); // null-terminated empty Unicode name for standard format
            return build(CB_FORMAT_LIST, 0, s.trim());
        } else {
            Stream s = new Stream(36);
            s.w32(CF_UNICODETEXT);
            s.zeros(32); // fixed 32-byte formatName
            return build(CB_FORMAT_LIST, 0, s.trim());
        }
    }

    /** 解析 CB_FORMAT_LIST 是否包含 CF_UNICODETEXT, 自动兼容长/短格式名。 */
    public static boolean parseFormatListHasUnicodeText(byte[] data, int off, int len, boolean longNames) {
        if (len <= 0) return false;
        int p = off;
        int end = off + len;
        if (longNames) {
            while (p + 6 <= end) {
                int formatId = Stream.u32(data, p);
                p += 4;
                if (formatId == CF_UNICODETEXT) return true;
                // skip null-terminated UTF-16LE format name
                boolean foundNull = false;
                while (p + 2 <= end) {
                    int ch = Stream.u16(data, p);
                    p += 2;
                    if (ch == 0) {
                        foundNull = true;
                        break;
                    }
                }
                if (!foundNull) break;
            }
        } else {
            while (p + 36 <= end) {
                int formatId = Stream.u32(data, p);
                if (formatId == CF_UNICODETEXT) return true;
                p += 36;
            }
        }
        return false;
    }

    /** CB_FORMAT_DATA_RESPONSE: 文本数据 (UTF-16LE, 以 0 结尾)。flags 必须是 CB_RESPONSE_OK。 */
    public static byte[] buildFormatDataResponse(byte[] text) {
        return build(CB_FORMAT_DATA_RESPONSE, CB_RESPONSE_OK, text);
    }

    /** CB_FORMAT_DATA_RESPONSE: 取不到数据时回失败, 避免对端拿到空内容。 */
    public static byte[] buildFormatDataFail() {
        return build(CB_FORMAT_DATA_RESPONSE, CB_RESPONSE_FAIL, null);
    }

    public static byte[] buildFormatDataRequest(int formatId) {
        Stream s = new Stream(8);
        s.w32(formatId);
        return build(CB_FORMAT_DATA_REQUEST, 0, s.trim());
    }

    public static byte[] buildFormatListResponse() {
        return build(CB_FORMAT_LIST_RESPONSE, CB_RESPONSE_OK, null);
    }

    public static byte[] buildMonitorReady() {
        return build(CB_MONITOR_READY, 0, null);
    }

    /** CB_TEMP_DIRECTORY (0x0006): 520 字节固定 UTF-16LE 临时目录路径。 */
    public static byte[] buildTempDirectory(String path) {
        byte[] buf = new byte[520];
        if (path != null) {
            for (int i = 0; i < path.length() && i < 259; i++) {
                char c = path.charAt(i);
                buf[i * 2] = (byte) c;
                buf[i * 2 + 1] = (byte) (c >> 8);
            }
        }
        return build(CB_TEMP_DIRECTORY, 0, buf);
    }
}