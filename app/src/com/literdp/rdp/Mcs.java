package com.literdp.rdp;

/**
 * T.125 MCS layer for RDP: Connect Initial/Response, domain attach,
 * channel join, send data requests. Pure Java.
 */
public final class Mcs {
    public static final int MCS_GLOBAL_CHANNEL_ID = 1003;
    public static final int MCS_TYPE_CONNECT_INITIAL = 0x7F65;
    public static final int MCS_TYPE_CONNECT_RESPONSE = 0x7F66;
    public static final int MCS_EDRQ = 0x04;  // (1<<2)|0
    public static final int MCS_AURQ = 0x28;  // Attach User Request [APPLICATION 10]
    public static final int MCS_AUCF = 0x2E;  // (11<<2)|2
    public static final int MCS_CJRQ = 0x38;  // (14<<2)|0
    public static final int MCS_CJCF = 0x3E;  // (15<<2)|present|result 高位 (标准为 0x3e)
    public static final int MCS_SDRQ = 0x64;  // Send Data Request (25<<2)
    public static final int MCS_SDIN = 0x68;  // Send Data Indication (26<<2)
    public static final int MCS_USER_ID_BASE = 1001; // 用户通道 ID 在线路上相对 1001

    // Domain MCS PDU choice values (per MS-RDPBCGR): values sent as (pdu<<2)|options
    public static final int DOMAIN_MCS_ATTACH_USER_CONFIRM = 0x12; // (18<<2=0x48)

    public int userId = -1;
    public int ioChannelId = MCS_GLOBAL_CHANNEL_ID;

    // ---------- outgoing (all inside TPKT/X224 handled by caller for domain PDUs) ----------
    /** Build MCS Connect Initial (full packet incl. TPKT/X224). */
    public static byte[] buildConnectInitial(byte[] gccRequest) {
        // MCS CI inner content
        Stream inner = new Stream(2048);
        Ber.writeHeader(inner, Ber.TAG_OCTET_STRING, 1); inner.w8(0x01); // callingDomainSelector
        Ber.writeHeader(inner, Ber.TAG_OCTET_STRING, 1); inner.w8(0x01); // calledDomainSelector
        Ber.writeHeader(inner, Ber.TAG_BOOLEAN, 1); inner.w8(0xFF); // upwardFlag
        writeDomainParameters(inner, 34, 2, 0, 0xFFFF);
        writeDomainParameters(inner, 1, 1, 1, 0x420);
        writeDomainParameters(inner, 0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF);
        Ber.writeHeader(inner, Ber.TAG_OCTET_STRING, gccRequest.length);
        inner.writeBytes(gccRequest);
        byte[] innerBytes = inner.trim();

        Stream s = new Stream(innerBytes.length + 16);
        Ber.writeHeader(s, MCS_TYPE_CONNECT_INITIAL, innerBytes.length);
        s.writeBytes(innerBytes);
        return tpktX224(s.trim());
    }

    private static void writeDomainParameters(Stream s, int maxChannels, int maxUsers,
                                              int maxTokens, int maxPduSize) {
        int content = 0;
        int[] vals = {maxChannels, maxUsers, maxTokens, 1, 0, 1, maxPduSize, 2};
        for (int v : vals) content += berSizeOfInteger(v);
        Ber.writeHeader(s, Ber.TAG_SEQUENCE, content);
        for (int v : vals) berWriteInteger(s, v);
    }

    private static int berSizeOfInteger(int v) {
        if (v < 0x80) return 3;      // 02 01 vv
        if (v <= 0xFFFF) return 4;   // 02 02 vv vv
        return 6;                    // 02 04 vv vv vv vv
    }

    private static void berWriteInteger(Stream s, int v) {
        if (v < 0x80) {
            Ber.writeHeader(s, Ber.TAG_INTEGER, 1); s.w8(v);
        } else if (v <= 0xFFFF) {
            Ber.writeHeader(s, Ber.TAG_INTEGER, 2); s.w16be(v);
        } else {
            Ber.writeHeader(s, Ber.TAG_INTEGER, 4); s.w32be(v);
        }
    }

    /** Wrap payload in TPKT + X.224 DT TPDU. */
    public static byte[] tpktX224(byte[] payload) {
        int len = payload.length + 7;
        Stream s = new Stream(payload.length + 11);
        s.w8(3); s.w8(0); s.w16be(len); // TPKT
        s.w8(2); s.w8(0xF0); s.w8(0x80); // X.224 DT data
        s.writeBytes(payload);
        return s.trim();
    }

    /** Build Erect Domain Request (TPKT/X224 wrapped): PER 04 01 00 01 00. */
    public static byte[] buildErectDomain() {
        Stream s = new Stream(16);
        s.w8(0x04); // (1<<2)|0  erectDomainRequest
        s.w8(0x01); s.w8(0x00); // subHeight (未约束整数: 长度字节 1 + 值 0)
        s.w8(0x01); s.w8(0x00); // subInterval
        return tpktX224(s.trim());
    }

    public static byte[] buildAttachUserRequest() {
        Stream s = new Stream(8);
        s.w8(MCS_AURQ);
        return tpktX224(s.trim());
    }

    public static byte[] buildChannelJoinRequest(int userId, int channelId) {
        Stream s = new Stream(16);
        s.w8(MCS_CJRQ); // (14<<2)|0
        s.w16be(userId - MCS_USER_ID_BASE); // initiator 相对 1001
        s.w16be(channelId); // 完整通道号 (如 1003/1004)
        return tpktX224(s.trim());
    }

    public static byte[] buildSendDataRequest(int userId, int channelId, byte[] data, int off, int len) {
        Stream s = new Stream(len + 32);
        int perLenLen = (len < 128) ? 1 : 2;
        int total = len + perLenLen + 13; // TPKT头(4)+X224(3)+MCS(7)+PER长度(1-2)+数据
        s.w8(3); s.w8(0); s.w16be(total);
        s.w8(2); s.w8(0xF0); s.w8(0x80);
        s.w8(MCS_SDRQ);
        s.w16be(userId - MCS_USER_ID_BASE);
        s.w16be(channelId);
        s.w8(0x70); // dataPriority + segmentation (BEGIN|END)
        if (len < 128) {
            s.w8(len);
        } else {
            s.w8(0x80 | ((len >> 8) & 0x7F));
            s.w8(len & 0xFF);
        }
        s.writeBytes(data, off, len);
        return s.trim();
    }

    // ---------- parsing ----------
    /** Parse Attach User Confirm: returns userId. */
    public static int parseAttachUserConfirm(byte[] data) {
        // body 已剥离 TPKT: [X224 DT(3)] + 0x29 + result + userId
        int p = 3;
        if ((data[p] & 0xFF) != MCS_AUCF) throw new IllegalArgumentException("not AUCF len=" + data.length
                + " b=" + Integer.toHexString(data[0] & 0xFF) + "," + Integer.toHexString(data.length > 1 ? data[1] & 0xFF : 0)
                + "," + Integer.toHexString(data.length > 2 ? data[2] & 0xFF : 0)
                + "," + Integer.toHexString(data.length > 3 ? data[3] & 0xFF : 0));
        // 0x2e: index(6bit)=11, present(1bit)=1, result(4bit) 跨两字节: bit0 + 第二字节高 3 位
        int result = ((data[p] & 0x01) << 3) | ((data[p + 1] >> 5) & 0x07);
        if (result != 0) throw new IllegalArgumentException("AttachUser 失败: result=" + result);
        int initiator = Stream.u16be(data, p + 2);    // 相对 1001
        return initiator + MCS_USER_ID_BASE;
    }

    public static final int[] ParsedJoin = new int[3];

    /** Parse Channel Join Confirm: returns {userId, channelId, result}. */
    public static int[] parseChannelJoinConfirm(byte[] data) {
        int p = 3;
        if (((data[p] & 0xFF) >> 2) != 15) throw new IllegalArgumentException("not CJCF: 0x"
                + Integer.toHexString(data[p] & 0xFF));
        // 0x3e: index(6bit)=15, present(1bit)=1, result(4bit) 跨两字节
        int result = ((data[p] & 0x01) << 3) | ((data[p + 1] >> 5) & 0x07);
        int initiator = Stream.u16be(data, p + 2) + MCS_USER_ID_BASE;
        int requested = Stream.u16be(data, p + 4);
        int cid = Stream.u16be(data, p + 6);
        return new int[]{result, initiator, cid};
    }

    /** Parse Send Data Indication: returns {channelId, dataStart, dataLen}. */
    public static int[] parseSendDataIndication(byte[] data, int limit) {
        int p = 3; // body 已剥离 TPKT
        if ((data[p] & 0xFF) != MCS_SDIN && (data[p] & 0xFF) != MCS_SDRQ) throw new IllegalArgumentException("not SDIN: " + Integer.toHexString(data[p] & 0xFF));
        int uid = Stream.u16be(data, p + 1);
        int cid = Stream.u16be(data, p + 3);
        // p+5: dataPriority + segmentation (0x70), skip
        int q = p + 6;
        int len = data[q] & 0xFF;
        int dp = q + 1;
        if ((len & 0x80) != 0) {
            len = ((len & 0x7F) << 8) | (data[q + 1] & 0xFF);
            dp = q + 2;
        }
        return new int[]{cid, dp, len};
    }
}
