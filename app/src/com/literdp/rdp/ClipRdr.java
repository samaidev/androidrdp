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

    // msgFlags
    public static final int CB_RESPONSE_OK = 0x0001;
    public static final int CB_RESPONSE_FAIL = 0x0002;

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

    /**
     * CB_FORMAT_LIST: 告知对端“本端剪贴板现有这些格式”。
     * 使用标准的短格式名列表: uint32 格式号数组, 以 0 结尾 (4 字节对齐)。
     * 之前用的长格式名写法长度字段和内容对不上, Windows 解析失败, 剪贴板实际上一直没生效。
     */
    public static byte[] buildFormatList(boolean longNames) {
        Stream s = new Stream(8);
        s.w32(CF_UNICODETEXT);
        s.w32(0);
        return build(CB_FORMAT_LIST, 0, s.trim());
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

    public static byte[] buildFormatListRequest() {
        return build(CB_FORMAT_LIST_REQUEST, 0, null);
    }

    public static byte[] buildMonitorReady() {
        return build(CB_MONITOR_READY, 0, null);
    }
}