package com.literdp.rdp;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RDP client state machine: X.224 negotiation, TLS/NLA, MCS, licensing,
 * capability exchange, session finalize, update reader loop, input, clipboard.
 * Pure Java (no Android imports) so it can be unit-tested on the JVM.
 */
public final class RdpClient {
    // connection states
    public static final int STATE_CONNECTING = 0;
    public static final int STATE_NEGOTIATING = 1;
    public static final int STATE_AUTHENTICATING = 2;
    public static final int STATE_MCS = 3;
    public static final int STATE_CAPS = 4;
    public static final int STATE_ACTIVE = 5;
    public static final int STATE_CLOSED = 6;

    // security modes
    public static final int SEC_MODE_AUTO = 0;
    public static final int SEC_MODE_NLA = 1;
    public static final int SEC_MODE_TLS = 2;
    public static final int SEC_MODE_RDP = 3;

    private static final int SHARE_ID = 0x04EF03AC;

    // slowpath PDU types
    private static final int PDU_TYPE_DEMAND_ACTIVE = 0x1;
    private static final int PDU_TYPE_CONFIRM_ACTIVE = 0x3;
    private static final int PDU_TYPE_DEACTIVATE_ALL = 0x6;
    private static final int PDU_TYPE_DATA = 0x7;

    // DATA PDU types
    private static final int DATA_PDU_TYPE_UPDATE = 0x02;
    private static final int DATA_PDU_TYPE_POINTER = 0x1B;
    private static final int DATA_PDU_TYPE_INPUT = 0x1C;
    private static final int DATA_PDU_TYPE_FONT_LIST = 0x27;
    private static final int DATA_PDU_TYPE_FONT_MAP = 0x28;
    private static final int DATA_PDU_TYPE_SET_ERROR_INFO = 0x2F;
    private static final int DATA_PDU_TYPE_STATUS_INFO = 0x36;

    // update types (slowpath)
    private static final int UPDATETYPE_ORDERS = 0x0;
    private static final int UPDATETYPE_BITMAP = 0x1;
    private static final int UPDATETYPE_PALETTE = 0x2;
    private static final int UPDATETYPE_SYNCHRONIZE = 0x3;

    private final RdpListener listener;
    private final Config cfg;
    public final FrameBuffer fb;
    private final Cache cache = new Cache();
    private final Orders orders;
    private final InputEvents inputEvents = new InputEvents();

    private Transport transport;
    private RdpSec sec;
    private CredSsp credSsp;
    private LicensePdu license;
    private Mcs mcs = new Mcs();
    private Capabilities caps = new Capabilities();
    private boolean standardSecurity;
    private int userId;
    private int ioChannelId = Mcs.MCS_GLOBAL_CHANNEL_ID;
    private int cliprdrChannelId = -1;
    private volatile boolean sessionActive;
    private int bitmapUpdates;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean clipboardEnabled;
    private String remoteClipboardText = "";

    public RdpClient(Config cfg, RdpListener listener) {
        this.cfg = cfg;
        this.listener = listener;
        this.fb = new FrameBuffer(cfg.width, cfg.height);
        this.fb.palette = new int[256];
        for (int i = 0; i < 256; i++) {
            int r = i & 0xE0;
            int g = (i & 0x1C) << 3;
            int b = (i & 0x03) << 6;
            b |= (b >> 6) | ((b >> 4) & 0x03);
            g |= (g >> 5) | ((g >> 3) & 0x03);
            r |= (r >> 3) | ((r >> 5) & 0x07);
            this.fb.palette[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        this.orders = new Orders(fb, cache);
    }

    /** 协议栈日志钩子 (由 Android 层注入; 纯 Java 测试环境保持 null)。 */
    public interface LogSink {
        void log(String level, String msg);
    }

    public static volatile LogSink logSink;

    static void log(String msg) {
        LogSink s = logSink;
        if (s != null) s.log("I", "[RDP] " + msg);
    }

    static void logW(String msg) {
        LogSink s = logSink;
        if (s != null) s.log("W", "[RDP] " + msg);
    }

    static void logE(String msg, Throwable t) {
        LogSink s = logSink;
        if (s != null) s.log("E", "[RDP] " + msg + (t != null ? ": " + t : ""));
    }

    public static final class Config {
        public String host;
        public int port = 3389;
        public String username;
        public String password;
        public String domain = "";
        public int width = 1280;
        public int height = 720;
        public int colorDepth = 32;
        public int securityMode = SEC_MODE_AUTO;
        public boolean trustAll = true;
        public boolean disableWallpaper;
        public boolean disableFullWindowDrag;
        public boolean disableMenuAnimations;
        public boolean disableTheming;
        public boolean enableFontSmoothing;
        public boolean disableCursorShadow;
        public String clientName = "LiteRDP";
    }

    // ---------- lifecycle ----------
    public void connect() {
        running.set(true);
        Thread t = new Thread(this::run, "rdp-connection");
        t.setDaemon(true);
        t.start();
    }

    public void disconnect(String reason) {
        if (!running.getAndSet(false)) return;
        sendShutdown();
        closeTransport();
        listener.onSessionEnded(reason);
    }

    private void shutdownInternal(String reason) {
        if (!running.getAndSet(false)) return;
        closeTransport();
        listener.onSessionEnded(reason);
    }

    /** 握手看门狗: 35 秒仍未激活则强制断开并报错, 避免"永久卡住无提示"。 */
    private void startHandshakeWatchdog() {
        Thread wd = new Thread(new Runnable() {
            public void run() {
                long deadline = System.currentTimeMillis() + 35000;
                try {
                    while (System.currentTimeMillis() < deadline) {
                        if (!running.get() || sessionActive) return;
                        Thread.sleep(500);
                    }
                } catch (InterruptedException e) {
                    return;
                }
                if (running.get() && !sessionActive) {
                    logE("握手超时: 35 秒内未完成, 最后状态=" + stateName(lastState), null);
                    shutdownInternal("连接超时 (服务器无响应), 请查看日志定位卡住的步骤");
                }
            }
        }, "rdp-watchdog");
        wd.setDaemon(true);
        wd.start();
    }

    private volatile int lastState = -1;

    private static String stateName(int s) {
        switch (s) {
            case STATE_CONNECTING: return "TCP";
            case STATE_NEGOTIATING: return "X.224协商";
            case STATE_AUTHENTICATING: return "认证";
            case STATE_MCS: return "MCS";
            case STATE_CAPS: return "能力/登录";
            case STATE_ACTIVE: return "活动";
            default: return "?";
        }
    }

    private void closeTransport() {
        try {
            if (transport != null) transport.close();
        } catch (Exception ignored) {}
    }

    private void setState(int state, String detail) {
        lastState = state;
        log("状态: " + stateName(state) + (detail == null || detail.isEmpty() ? "" : " - " + detail));
        listener.onStateChanged(state, detail);
    }

    private void run() {
        try {
            handshake();
            log("握手完成, 进入会话循环");
            readerLoop();
        } catch (Throwable t) {
            logE("连接过程异常", t);
            if (running.get()) {
                String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                listener.onError(msg, t);
                shutdownInternal(msg);
            }
        }
    }

    // ---------- handshake ----------
    private void handshake() throws IOException {
        setState(STATE_CONNECTING, cfg.host + ":" + cfg.port);
        log("开始连接 " + cfg.host + ":" + cfg.port
                + " 分辨率=" + cfg.width + "x" + cfg.height
                + " 色深=" + cfg.colorDepth + "bpp 安全模式=" + cfg.securityMode);
        transport = new Transport();
        transport.setReadTimeout(20000); // 握手期 20 秒读超时, 卡住会报错而不是永久等待
        try {
            transport.connect(cfg.host, cfg.port, 12000);
        } catch (IOException e) {
            logE("TCP 连接失败 " + cfg.host + ":" + cfg.port, e);
            throw new IOException("TCP 连接失败: " + e.getMessage() + " (检查 IP/端口/网络可达性)");
        }
        log("TCP 已连接");
        startHandshakeWatchdog();

        setState(STATE_NEGOTIATING, "X.224 协商");
        int selectedProtocol = negotiate();
        log("服务器选择协议: 0x" + Integer.toHexString(selectedProtocol)
                + (selectedProtocol == Gcc.PROTOCOL_HYBRID ? " (NLA/CredSSP)"
                : selectedProtocol == Gcc.PROTOCOL_SSL ? " (TLS)"
                : " (标准 RDP 安全)"));

        if (selectedProtocol == Gcc.PROTOCOL_HYBRID || selectedProtocol == Gcc.PROTOCOL_HYBRID_EX) {
            setState(STATE_AUTHENTICATING, "NLA/CredSSP 认证");
            doCredSsp();
        } else if (selectedProtocol == Gcc.PROTOCOL_SSL) {
            transport.startTls(cfg.trustAll);
            setState(STATE_AUTHENTICATING, "TLS 已建立");
        } else {
            standardSecurity = true;
            sec = new RdpSec();
            setState(STATE_AUTHENTICATING, "标准 RDP 安全层");
        }

        doMcs(selectedProtocol);
        doFinalize();
    }

    private int negotiate() throws IOException {
        int requested;
        if (cfg.securityMode == SEC_MODE_NLA) {
            requested = Gcc.PROTOCOL_HYBRID | Gcc.PROTOCOL_SSL;
        } else if (cfg.securityMode == SEC_MODE_TLS) {
            requested = Gcc.PROTOCOL_SSL;
        } else if (cfg.securityMode == SEC_MODE_RDP) {
            requested = Gcc.PROTOCOL_RDP;
        } else {
            requested = Gcc.PROTOCOL_HYBRID | Gcc.PROTOCOL_SSL;
        }

        Stream s = new Stream(128);
        byte[] cookie = ("Cookie: mstshash=" + cfg.clientName + "\r\n")
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        int li = 6 + cookie.length + 8; // type+dst+src+class(6) + cookie + neg req
        int total = 4 + 1 + li;
        s.w8(3); s.w8(0);
        s.w16be(total);
        s.w8(li);
        s.w8(0xE0); // connection request
        s.w16be(0); s.w16be(0); s.w8(0);
        s.writeBytes(cookie);
        s.w8(0x01); // TYPE_RDP_NEG_REQ
        s.w8(0x00);
        s.w16be(8);
        s.w32(requested);
        transport.write(s.trim());

        byte[] tpkt = transport.readFully(4);
        int len = Stream.u16be(tpkt, 2) - 4;
        byte[] cc = transport.readFully(len);
        int selected = Gcc.PROTOCOL_RDP;
        if (len >= 12) {
            int ccLi = cc[0] & 0xFF;
            int tail = len - 1 - ccLi;
            if (tail == 8) {
                int negType = cc[len - 8] & 0xFF;
                selected = Stream.u32(cc, len - 4);
            } else if (tail == 5) {
                int code = Stream.u32(cc, len - 4);
                throw new IOException("服务器拒绝请求的安全协议 (negotiation error " + code + ")");
            }
            // tail < 5: 服务器不支持协商 (老系统): standard RDP security
        }
        if (cfg.securityMode == SEC_MODE_NLA && selected != Gcc.PROTOCOL_HYBRID
                && selected != Gcc.PROTOCOL_HYBRID_EX) {
            throw new IOException("服务器未启用 NLA，请在连接设置中将安全模式改为自动");
        }
        return selected;
    }

    private void doCredSsp() throws IOException {
        try {
            transport.startTls(cfg.trustAll);
        } catch (IOException e) {
            logE("TLS 握手失败", e);
            throw new IOException("TLS 握手失败: " + e.getMessage() + " (可在设置中尝试调整证书策略)");
        }
        log("TLS 已建立");
        credSsp = new CredSsp(cfg.host, cfg.username, cfg.domain, cfg.password, cfg.trustAll);
        credSsp.captureServerPublicKey(transport.getSslSocket());
        log("已获取服务器公钥 " + (transport.getSslSocket() != null
                ? transport.getSslSocket().getSession().getProtocol() : "?"));
        byte[] negotiateMsg = credSsp.createNegotiate();
        transport.write(credSsp.encodeTsRequest(negotiateMsg, null, null, false));
        log("CredSSP: 已发送 NTLM NEGOTIATE");
        byte[] challengeTs = readTsRequest();
        credSsp.processChallenge(challengeTs);
        log("CredSSP: 收到 NTLM CHALLENGE");
        byte[][] finals = credSsp.createFinalRequests();
        transport.write(finals[0]);
        log("CredSSP: 已发送 AUTHENTICATE + pubKeyAuth");
        byte[] echo = readTsRequest();
        byte[] authInfo = credSsp.createAuthInfo(echo);
        transport.write(authInfo);
        log("CredSSP: 服务器公钥校验通过, 已发送凭据");
        setState(STATE_AUTHENTICATING, "认证成功");
    }

    private byte[] readTsRequest() throws IOException {
        byte[] tpkt = transport.readFully(4);
        if ((tpkt[0] & 0xFF) != 3) throw new IOException("CredSSP: bad TPKT");
        int len = Stream.u16be(tpkt, 2) - 4;
        return transport.readFully(len);
    }

    // ---------- MCS ----------
    private void doMcs(int selectedProtocol) throws IOException {
        setState(STATE_MCS, "MCS/GCC 建立中");
        int chanCount = 1;
        String[] names = {"cliprdr"};
        int[] options = {ClipRdr.CHANNEL_OPTION_INITIALIZED | ClipRdr.CHANNEL_OPTION_ENCRYPT_RDP
                | ClipRdr.CHANNEL_OPTION_COMPRESS_RDP};
        byte[] gccBlocks = Gcc.writeClientDataBlocks(cfg.width, cfg.height, cfg.colorDepth,
                cfg.clientName, selectedProtocol, chanCount, names, options);
        byte[] gccReq = Gcc.writeConferenceCreateRequest(gccBlocks);
        transport.write(Mcs.buildConnectInitial(gccReq));

        byte[] resp = readMcsPacket();
        Stream rs = new Stream(resp, resp.length);
        rs.pos = 3; // TPKT 已剥离; body = [X224 DT(3)] + MCS 数据
        int tag = Stream.u16be(rs.data, rs.pos);
        rs.pos += 2;
        int[] l = Ber.decodeLength(rs.data, rs.pos);
        rs.pos = l[1];
        if (tag != Mcs.MCS_TYPE_CONNECT_RESPONSE) throw new IOException("MCS: 响应类型错误");
        int resTag = rs.u8(); // 0x0A enumerated
        int resLen = rs.u8();
        int result = (resLen > 0) ? rs.u8() : 0;
        rs.u8(); // 0x02 integer (calledConnectId)
        int cLen = rs.u8();
        rs.skip(cLen);
        rs.u8(); // 0x30 SEQUENCE tag (domainParameters)
        int[] dp = Ber.decodeLength(rs.data, rs.pos);
        rs.pos = dp[1] + dp[0];
        rs.u8(); // 0x04 OCTET STRING tag (userData)
        int[] os = Ber.decodeLength(rs.data, rs.pos);
        rs.pos = os[1];
        byte[] gccResp = new byte[os[0]];
        System.arraycopy(rs.data, rs.pos, gccResp, 0, os[0]);
        Stream gcs = new Stream(gccResp, gccResp.length);
        byte[] serverData = Gcc.readConferenceCreateResponse(gcs);
        Gcc.ServerGcc sg = Gcc.readServerDataBlocks(serverData, serverData.length);
        ioChannelId = sg.ioChannelId > 0 ? sg.ioChannelId : Mcs.MCS_GLOBAL_CHANNEL_ID;
        log("GCC 解析完成: 服务器版本=0x" + Integer.toHexString(sg.serverVersion)
                + " IO通道=" + ioChannelId
                + " 加密方法=0x" + Integer.toHexString(sg.encryptionMethod)
                + " serverRandom=" + (sg.serverRandom != null ? "有" : "无")
                + " 静态通道=" + java.util.Arrays.toString(sg.channelNames));

        if (standardSecurity) {
            if (sg.serverRandom != null && sg.encryptionMethod != 0) {
                sec.encryptionMethod = sg.encryptionMethod;
                sec.serverRandom = sg.serverRandom;
                sec.establishKeys();
                license = new LicensePdu(sec, sg.serverCert);
            } else {
                // server without security data: no encryption at all
                standardSecurity = false;
                sec = null;
            }
        }

        if (result != 0) throw new IOException("MCS Connect 失败: " + result);

        transport.write(Mcs.buildErectDomain());
        transport.write(Mcs.buildAttachUserRequest());
        byte[] auc = readMcsPacket();
        userId = Mcs.parseAttachUserConfirm(auc);

        cliprdrChannelId = Mcs.MCS_GLOBAL_CHANNEL_ID + 1;
        int[] channels = {userId, ioChannelId, cliprdrChannelId};
        for (int ch : channels) {
            transport.write(Mcs.buildChannelJoinRequest(userId, ch));
            byte[] cjcf = readMcsPacket();
            Mcs.parseChannelJoinConfirm(cjcf);
        }
        log("MCS 完成: userId=" + userId + " 通道加入成功 (io=" + ioChannelId
                + ", cliprdr=" + cliprdrChannelId + ")");

        // 标准 RDP 安全: 发送 Client Random (RSA 加密, SEC_EXCHANGE_PKT)
        if (standardSecurity && sec != null && sec.encryptionMethod != 0) {
            if (license == null) {
                license = new LicensePdu(sec, sg.serverCert);
            }
            byte[] blob = license.encryptWithServerKey(sec.clientRandom);
            if (blob != null) {
                Stream s = new Stream(blob.length + 16);
                s.w16(RdpSec.SEC_EXCHANGE_PKT);
                s.w16(0);
                s.w32(blob.length);
                s.writeBytes(blob);
                sendMcsData(s.trim());
                log("已发送 Client Random 交换包 (" + blob.length + "B)");
            } else {
                logW("服务器证书缺失, 无法发送 Client Random 交换包");
            }
        }
    }

    private byte[] readMcsPacket() throws IOException {
        byte[] tpkt = transport.readFully(4);
        int len = Stream.u16be(tpkt, 2) - 4;
        return transport.readFully(len);
    }

    /** Read one MCS Send Data Indication; returns {channelId, dataPos, dataLen}. */
    private int[] readSdin() throws IOException {
        byte[] tpkt = transport.readFully(4);
        if ((tpkt[0] & 0xFF) != 3) throw new IOException("bad TPKT");
        int total = Stream.u16be(tpkt, 2);
        int xlen = total - 4;
        byte[] body = transport.readFully(xlen);
        int p = 3; // body 已剥离 TPKT: [X224 DT(3)] + MCS
        if ((body[p] & 0xFF) != Mcs.MCS_SDIN) {
            // ignore unexpected MCS PDU (e.g., disconnected) - treat as fatal only if channel closed
            throw new IOException("预期 MCS 数据指示，收到 0x" + Integer.toHexString(body[p] & 0xFF));
        }
        int q = p + 6;
        int len = body[q] & 0xFF;
        int dp = q + 1;
        if ((len & 0x80) != 0) {
            len = ((len & 0x7F) << 8) | (body[q + 1] & 0xFF);
            dp = q + 2;
        }
        int cid = Stream.u16be(body, p + 3);
        lastSdinBody = body;
        lastSdinLen = xlen;
        return new int[]{cid, dp, len};
    }

    private byte[] lastSdinBody;
    private int lastSdinLen;

    private Stream sdinStream() {
        return new Stream(lastSdinBody, lastSdinLen);
    }

    // ---------- finalize ----------
    private void doFinalize() throws IOException {
        setState(STATE_CAPS, "发送登录信息");
        sendClientInfo();
        while (running.get()) {
            int[] h = readSdin();
            Stream s = sdinStream();
            s.pos = h[1];
            s.length = h[1] + h[2];
            int channelId = h[0];
            if (channelId == cliprdrChannelId) {
                handleCliprdr(s);
                continue;
            }
            if (channelId != ioChannelId) continue;
            Pdu p = parseIoPdu(s);
            if (p == null) continue;
            if (p.secFlagsSet(RdpSec.SEC_LICENSE_PKT)) {
                handleLicense(p);
            } else {
                handleSlowpathPdu(p);
            }
            if (sessionActive) {
                setState(STATE_ACTIVE, "会话活动");
                return;
            }
        }
    }

    private static final class Pdu {
        Stream s;
        int secFlags;
        int pduType;
        int pduSource;

        boolean secFlagsSet(int f) { return (secFlags & f) != 0; }
    }

    /**
     * Parse the io-channel PDU: security header (standard sec) + share control header.
     */
    private Pdu parseIoPdu(Stream s) {
        Pdu p = new Pdu();
        p.s = s;
        if (standardSecurity && sec != null && sec.encryptionMethod != 0) {
            int flags = s.u16();
            s.u16(); // flagsHi
            p.secFlags = flags;
            if ((flags & RdpSec.SEC_ENCRYPT) != 0) {
                byte[] mac = s.readBytes(8);
                int rest = s.remaining();
                byte[] data = s.readBytes(rest);
                sec.decrypt(data, 0, rest);
                Stream d = new Stream(data, rest);
                p.s = d;
                s = d;
            }
        } else {
            int flags = s.u16();
            s.u16();
            p.secFlags = flags;
        }
        if (p.secFlagsSet(RdpSec.SEC_LICENSE_PKT)) {
            return p;
        }
        if (s.remaining() < 6) return null;
        int totalLen = s.u16();
        int tmp = s.u16();
        p.pduType = tmp & 0x0F;
        p.pduSource = s.u16();
        return p;
    }

    private void handleSlowpathPdu(Pdu p) throws IOException {
        Stream s = p.s;
        switch (p.pduType) {
            case PDU_TYPE_DEMAND_ACTIVE: {
                log("收到 Demand-Active (shareId=0x" + Integer.toHexString(caps.shareId)
                        + "), 发送 Confirm-Active 与最终化序列");
                caps.parseDemandActive(s);
                caps.desktopWidth = cfg.width;
                caps.desktopHeight = cfg.height;
                caps.bpp = cfg.colorDepth;
                sendConfirmActive();
                sendSynchronize();
                sendControl(1);
                sendControl(2);
                sendFontList();
                break;
            }
            case PDU_TYPE_DATA:
                handleDataPdu(s);
                break;
            case 0xF: // license-ish unexpected
                logW("收到未预期的慢速 PDU 类型 0xF");
                break;
            case PDU_TYPE_DEACTIVATE_ALL:
                setState(STATE_CAPS, "服务器停用会话");
                break;
            default:
                break;
        }
    }

    private void handleDataPdu(Stream s) throws IOException {
        if (s.remaining() < 11) return;
        s.u32(); // shareId
        s.u8();  // streamId
        s.u16(); // uncompressedLength
        int pduType2 = s.u8();
        s.u16(); // compressedLength
        switch (pduType2) {
            case DATA_PDU_TYPE_UPDATE:
                handleUpdate(s);
                break;
            case DATA_PDU_TYPE_FONT_MAP:
                if (!sessionActive) {
                    sessionActive = true;
                    log("收到 FontMap, 会话激活");
                }
                break;
            case DATA_PDU_TYPE_POINTER:
                handlePointer(s);
                break;
            case DATA_PDU_TYPE_SET_ERROR_INFO: {
                if (s.remaining() >= 4) {
                    int err = s.u32();
                    if (err != 0) listener.onError("服务器错误: 0x" + Integer.toHexString(err), null);
                }
                break;
            }
            case DATA_PDU_TYPE_STATUS_INFO:
                break;
            default:
                break;
        }
    }

    // ---------- updates ----------
    private void handleUpdate(Stream s) {
        if (s.remaining() < 2) return;
        int updateType = s.u16();
        switch (updateType) {
            case UPDATETYPE_BITMAP:
                handleBitmapUpdate(s);
                break;
            case UPDATETYPE_ORDERS:
                try {
                    orders.parseOrders(s);
                } catch (Exception ignored) {
                }
                notifyFrame();
                break;
            case UPDATETYPE_PALETTE: {
                try {
                    s.u16();
                    int numColors = s.u16();
                    int[] palette = new int[256];
                    for (int i = 0; i < Math.min(numColors, 256); i++) {
                        int b = s.u8(), g = s.u8(), r = s.u8();
                        palette[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                    fb.palette = palette;
                    fb.markAll();
                    notifyFrame();
                } catch (Exception ignored) {
                }
                break;
            }
            case UPDATETYPE_SYNCHRONIZE:
            default:
                break;
        }
    }

    private void handleBitmapUpdate(Stream s) {
        bitmapUpdates++;
        if (bitmapUpdates == 1) {
            log("收到第一帧位图更新, 开始显示画面");
        } else if (bitmapUpdates % 100 == 0) {
            log("已接收 " + bitmapUpdates + " 帧位图更新");
        }
        try {
            if (s.remaining() < 2) return;
            int numRects = s.u16();
            for (int i = 0; i < numRects; i++) {
                if (s.remaining() < 18) break;
                int destLeft = s.u16();
                int destTop = s.u16();
                int destRight = s.u16();
                int destBottom = s.u16();
                int width = s.u16();
                int height = s.u16();
                int bpp = s.u16();
                int flags = s.u16();
                int bitmapLength = s.u16();
                boolean compressed = (flags & 0x0001) != 0;
                if (compressed && (flags & 0x0400) == 0) {
                    // 8-byte compression header present
                    if (bitmapLength < 8 || s.remaining() < 8) break;
                    int cbCompMainBodySize = Stream.u16(s.data, s.pos + 2);
                    s.skip(8);
                    bitmapLength = cbCompMainBodySize;
                }
                if (bitmapLength <= 0 || s.remaining() < bitmapLength) break;
                byte[] data = s.readBytes(bitmapLength);
                int w = destRight - destLeft + 1;
                int h = destBottom - destTop + 1;
                if (w <= 0 || h <= 0 || width < w || height < h) continue;
                int ps = (bpp + 7) / 8;
                if (ps <= 0 || ps > 4) continue;
                byte[] raw;
                if (compressed) {
                    raw = new byte[width * height * ps];
                    if (!BitmapDecompress.decompress(data, data.length, raw, width, height, bpp)) {
                        continue;
                    }
                } else {
                    raw = data;
                }
                fb.blit(destLeft, destTop, w, h, raw, bpp, width);
            }
        } catch (Exception ignored) {
        }
        notifyFrame();
    }

    private void handlePointer(Stream s) {
        try {
            int messageType = s.u16();
            if (messageType == 0x0001) {
                s.u16(); // cacheIndex
                int xPos = s.u16();
                int yPos = s.u16();
                int width = s.u16();
                int height = s.u16();
                int lengthAndMask = s.u16();
                int lengthXorMask = s.u16();
                if (width <= 0 || height <= 0 || width > 96 || height > 96) return;
                if (lengthXorMask <= 0 || lengthAndMask <= 0) return;
                if (s.remaining() < lengthXorMask + lengthAndMask) return;
                byte[] xor = s.readBytes(lengthXorMask);
                byte[] and = s.readBytes(lengthAndMask);
                int[] argb = new int[width * height];
                int andStride = (width + 7) / 8;
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        int i = y * width * 3 + x * 3;
                        int color;
                        if (i + 3 <= xor.length) {
                            color = 0xFF000000 | ((xor[i] & 0xFF) << 16) | ((xor[i + 1] & 0xFF) << 8)
                                    | (xor[i + 2] & 0xFF);
                        } else {
                            color = 0xFF000000;
                        }
                        int ai = y * andStride + (x >> 3);
                        if (ai < and.length && (and[ai] & (0x80 >> (x & 7))) != 0) {
                            color = 0x00000000;
                        }
                        argb[y * width + x] = color;
                    }
                }
                listener.onPointer(xPos, yPos, 0, 0, argb, width, height, true);
            } else if (messageType == 0x0002) {
                listener.onPointer(-1, -1, 0, 0, null, 0, 0, false);
            }
        } catch (Exception ignored) {
        }
    }

    private void notifyFrame() {
        int[] d = new int[4];
        if (fb.takeDirty(d)) {
            listener.onFrameUpdated(d[0], d[1], d[2], d[3]);
        }
    }

    // ---------- licensing ----------
    private void handleLicense(Pdu p) {
        Stream s = p.s;
        try {
            if (s.remaining() < 4) return;
            int bMsgType = s.u8();
            int flags = s.u8();
            s.u16(); // wMsgSize
            switch (bMsgType) {
                case LicensePdu.LICENSE_REQUEST: {
                    byte[] payload = license.buildNewLicenseRequest(cfg.clientName);
                    sendLicenseMessage(LicensePdu.NEW_LICENSE_REQUEST, payload);
                    break;
                }
                case LicensePdu.PLATFORM_CHALLENGE: {
                    if (s.remaining() >= 4) {
                        int blobLen = s.u32();
                        byte[] challenge = new byte[Math.max(0, Math.min(blobLen, s.remaining()))];
                        System.arraycopy(s.data, s.pos, challenge, 0, challenge.length);
                        byte[] resp = license.buildPlatformChallengeResponse(challenge);
                        sendLicenseMessage(LicensePdu.PLATFORM_CHALLENGE_RESPONSE, resp);
                    }
                    break;
                }
                case LicensePdu.ERROR_ALERT:
                case LicensePdu.NEW_LICENSE:
                case LicensePdu.UPGRADE_LICENSE:
                default:
                    break;
            }
        } catch (Exception ignored) {
        }
    }

    private void sendLicenseMessage(int type, byte[] payload) {
        byte[] msg = LicensePdu.wrap((byte) type, (byte) LicensePdu.EXTENDED_ERROR_MSG_SUPPORTED, payload);
        sendOnIoChannel(msg, RdpSec.SEC_LICENSE_PKT | RdpSec.SEC_LICENSE_ENCRYPT_CS);
    }

    // ---------- outgoing PDUs ----------
    private void sendClientInfo() throws IOException {
        Stream s = new Stream(1024);
        s.w32(0); // CodePage
        int flags = 0x00000001 | 0x00000004 | 0x00000040 | 0x00000080
                | 0x00008000 | 0x00000400 | 0x00000100 | 0x00000200 | 0x00000020;
        s.w32(flags);
        byte[] dom = Ntlm.utf16(cfg.domain == null ? "" : cfg.domain);
        byte[] usr = Ntlm.utf16(cfg.username == null ? "" : cfg.username);
        byte[] pwd = Ntlm.utf16(cfg.password == null ? "" : cfg.password);
        s.w16(dom.length);
        s.w16(usr.length);
        s.w16(pwd.length);
        s.w16(0); // cbAlternateShell
        s.w16(0); // cbWorkingDir
        s.writeBytes(dom);
        s.w16(0);
        s.writeBytes(usr);
        s.w16(0);
        s.writeBytes(pwd);
        s.w16(0);
        // extended info
        s.w16(0x0001); // ADDRESS_FAMILY_INET
        s.w16(2);      // cbClientAddress (just the null terminator)
        s.w16(0);
        s.w16(8);      // cbClientDir ("C:\\" + nul)
        s.writeUtf16Nul("C:\\");
        writeTimeZone(s);
        s.w32(0); // clientSessionId
        int perf = 0;
        if (cfg.disableWallpaper) perf |= 0x01;
        if (cfg.disableFullWindowDrag) perf |= 0x02;
        if (cfg.disableMenuAnimations) perf |= 0x04;
        if (cfg.disableTheming) perf |= 0x08;
        if (cfg.enableFontSmoothing) perf |= 0x10;
        if (cfg.disableCursorShadow) perf |= 0x20;
        s.w32(perf);
        s.w16(0); // cbAutoReconnectCookie
        byte[] body = s.trim();
        int secFlags = RdpSec.SEC_INFO_PKT | (standardSecurity ? RdpSec.SEC_ENCRYPT : 0);
        sendOnIoChannel(body, secFlags);
    }

    private static void writeTimeZone(Stream s) {
        s.w32(-480); // bias (UTC+8)
        s.w32(0);    // biasExtra
        byte[] name = Ntlm.utf16("China Standard Time");
        s.writeBytes(name, 0, Math.min(name.length, 62));
        s.zeros(64 - Math.min(name.length, 62));
        s.zeros(16); // standard date
        s.w32(0);    // standard bias
        s.writeBytes(name, 0, Math.min(name.length, 62));
        s.zeros(64 - Math.min(name.length, 62));
        s.zeros(16); // daylight date
        s.w32(-3600); // daylight bias
    }

    /** Share-control + share-data header helper. */
    private byte[] ioPdu(int pduType, int dataPduType, byte[] body) {
        int total = 6 + 11 + body.length; // shareCtrl(6) + shareData(11) + body
        Stream s = new Stream(total);
        s.w16(total);
        s.w16(pduType | 0x10);
        s.w16(userId);
        s.w32(SHARE_ID);
        s.w8(0);            // streamId
        s.w16(body.length); // uncompressedLength
        s.w8(dataPduType);
        s.w16(0);           // compressedLength
        s.writeBytes(body);
        return s.trim();
    }

    private void sendConfirmActive() throws IOException {
        byte[] body = caps.buildConfirmActive();
        Stream s = new Stream(body.length + 32);
        int total = 6 + body.length;
        s.w16(total);
        s.w16(PDU_TYPE_CONFIRM_ACTIVE | 0x10);
        s.w16(userId);
        s.writeBytes(body);
        sendOnIoChannel(s.trim(), RdpSec.SEC_ENCRYPT);
    }

    private void sendSynchronize() throws IOException {
        Stream s = new Stream(16);
        int total = 6 + 4;
        s.w16(total);
        s.w16(0x13 | 0x10); // SYNCHRONIZE
        s.w16(userId);
        s.w16(1);        // messageType = SYNC
        s.w16(userId);   // targetUser
        sendOnIoChannel(s.trim(), RdpSec.SEC_ENCRYPT);
    }

    private void sendControl(int action) throws IOException {
        Stream s = new Stream(24);
        int total = 6 + 12;
        s.w16(total);
        s.w16(0x14 | 0x10); // CONTROL
        s.w16(userId);
        s.w16(action);      // CTRLACTION_COOPERATE=1 / GRANT=2
        s.w16(0);           // controlId
        s.w32(SHARE_ID);
        sendOnIoChannel(s.trim(), RdpSec.SEC_ENCRYPT);
    }

    private void sendFontList() throws IOException {
        // TS_FONT_LIST body: numberFonts(2) + totalNumFonts(2) + listFlags(4) + entrySize(4)
        Stream body = new Stream(16);
        body.w16(0); // numberFonts
        body.w16(0); // totalNumFonts
        body.w32(0x00000007); // FONTLIST_FIRST | FONTLIST_LAST
        body.w32(0);          // entrySize
        sendOnIoChannel(ioPdu(DATA_PDU_TYPE_FONT_LIST, DATA_PDU_TYPE_FONT_LIST, body.trim()),
                RdpSec.SEC_ENCRYPT);
    }

    public void sendInputSynchronize(int toggleFlags) {
        synchronized (inputEvents) {
            inputEvents.addSynchronizeEvent(toggleFlags);
            flushInput();
        }
    }

    public void sendKey(int flags, int scancode) {
        if (!sessionActive) return;
        synchronized (inputEvents) {
            inputEvents.addKeyboardEvent(flags, scancode);
            flushInput();
        }
    }

    public void sendUnicodeKey(int flags, int unicode) {
        if (!sessionActive) return;
        synchronized (inputEvents) {
            inputEvents.addUnicodeEvent(flags, unicode);
            flushInput();
        }
    }

    public void sendMouse(int flags, int x, int y) {
        if (!sessionActive) return;
        synchronized (inputEvents) {
            inputEvents.addMouseEvent(flags, x, y);
            flushInput();
        }
    }

    public void sendWheel(int flags, int delta, int x, int y) {
        if (!sessionActive) return;
        synchronized (inputEvents) {
            inputEvents.addWheelEvent(flags, delta, x, y);
            flushInput();
        }
    }

    private void flushInput() {
        byte[] body = inputEvents.finish();
        if (body == null) return;
        sendOnIoChannel(ioPdu(DATA_PDU_TYPE_INPUT, DATA_PDU_TYPE_INPUT, body), RdpSec.SEC_ENCRYPT);
    }

    private void sendShutdown() {
        try {
            Stream s = new Stream(32);
            int total = 6 + 11 + 4;
            s.w16(total);
            s.w16(0x24 | 0x10); // SHUTDOWN_REQUEST
            s.w16(userId);
            s.w32(SHARE_ID);
            s.w8(0);
            s.w16(4);
            s.w8(0x24);
            s.w16(0);
            s.w32(0); // reason
            sendMcsData(s.trim());
        } catch (Exception ignored) {
        }
    }

    private void sendOnIoChannel(byte[] data, int secFlags) {
        try {
            boolean std = standardSecurity && sec != null && sec.encryptionMethod != 0;
            if (std) {
                // 标准 RDP 安全: security header + RC4 加密
                Stream s = new Stream(data.length + 16);
                boolean encrypt = (secFlags & RdpSec.SEC_ENCRYPT) != 0;
                s.w16(secFlags);
                s.w16(0);
                if (encrypt) {
                    byte[] mac = sec.macSignature(sec.signKey(), data, 0, data.length);
                    s.writeBytes(mac);
                    byte[] enc = data.clone();
                    sec.encrypt(enc, 0, enc.length);
                    s.writeBytes(enc);
                } else {
                    s.writeBytes(data);
                }
                sendMcsData(s.trim());
            } else {
                // TLS/NLA: 无 security header
                sendMcsData(data);
            }
        } catch (Exception ignored) {
        }
    }

    private void sendMcsData(byte[] payload) throws IOException {
        transport.write(Mcs.buildSendDataRequest(userId, ioChannelId, payload, 0, payload.length));
    }

    public void sendChannelData(int channelId, byte[] data) {
        try {
            transport.write(Mcs.buildSendDataRequest(userId, channelId, data, 0, data.length));
        } catch (Exception ignored) {
        }
    }

    // ---------- clipboard ----------
    private void handleCliprdr(Stream s) {
        try {
            int[] h = ClipRdr.parseHeader(s.data, s.pos, s.remaining());
            if (h == null) return;
            int msgType = h[0];
            int flags = h[1];
            int dataLen = Math.min(h[2], s.length - h[3]);
            int dataPos = h[3];
            switch (msgType) {
                case ClipRdr.CB_MONITOR_READY:
                    sendChannelData(cliprdrChannelId, ClipRdr.buildFormatList(true));
                    clipboardEnabled = true;
                    break;
                case ClipRdr.CB_FORMAT_LIST:
                    // server announced formats; if CF_UNICODETEXT, request data
                    boolean hasText = false;
                    int p = dataPos;
                    while (p + 4 <= dataPos + dataLen) {
                        int formatId = Stream.u32(s.data, p);
                        if (formatId == 0) break;
                        if (formatId == ClipRdr.CF_UNICODETEXT) hasText = true;
                        // long format names: skip name
                        p += 4;
                        if ((flags & 0x0002) != 0) { // ASCII names? short list
                            break;
                        }
                        // find name terminator (UTF-16 double null) - nameLen field precedes in longNames mode
                        // our announce used long names; server may use short. Parse defensively:
                        if (p + 4 > dataPos + dataLen) break;
                        int nameLen = Stream.u16(s.data, p);
                        p += 2 + nameLen;
                    }
                    if (hasText) {
                        sendChannelData(cliprdrChannelId, ClipRdr.buildFormatDataRequest(ClipRdr.CF_UNICODETEXT));
                    }
                    sendChannelData(cliprdrChannelId, ClipRdr.buildFormatListResponse());
                    break;
                case ClipRdr.CB_FORMAT_DATA_REQUEST: {
                    if (dataPos + 4 <= s.length) {
                        int formatId = Stream.u32(s.data, dataPos);
                        if (formatId == ClipRdr.CF_UNICODETEXT) {
                            byte[] text = listener.onRequestClipboardText();
                            if (text == null) text = new byte[0];
                            sendChannelData(cliprdrChannelId, ClipRdr.buildFormatDataResponse(text));
                        }
                    }
                    break;
                }
                case ClipRdr.CB_FORMAT_DATA_RESPONSE: {
                    if (dataLen > 1) {
                        int chars = dataLen / 2;
                        StringBuilder sb = new StringBuilder(chars);
                        for (int i = 0; i < chars; i++) {
                            int c = Stream.u16(s.data, dataPos + i * 2);
                            if (c == 0) break;
                            sb.append((char) c);
                        }
                        remoteClipboardText = sb.toString();
                        listener.onClipboardText(remoteClipboardText);
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- reader loop ----------
    private void readerLoop() {
        transport.setReadTimeout(0); // 会话期恢复无限等待 (由看门狗/断线处理)
        log("进入会话数据循环");
        final long activeAt = System.currentTimeMillis();
        Thread noFrameWatch = new Thread(new Runnable() {
            public void run() {
                try { Thread.sleep(15000); } catch (InterruptedException e) { return; }
                if (running.get() && bitmapUpdates == 0) {
                    logW("会话已激活 15 秒但仍未收到任何画面数据 (可能仅黑屏); 请查看后续日志");
                }
            }
        }, "rdp-noframe-watch");
        noFrameWatch.setDaemon(true);
        noFrameWatch.start();
        while (running.get() && sessionActive) {
            try {
                int[] h = readSdin();
                Stream s = sdinStream();
                s.pos = h[1];
                s.length = Math.min(h[1] + h[2], lastSdinLen);
                int channelId = h[0];
                if (channelId == cliprdrChannelId) {
                    handleCliprdr(s);
                } else if (channelId == ioChannelId) {
                    Pdu p = parseIoPdu(s);
                    if (p != null) {
                        if (p.secFlagsSet(RdpSec.SEC_LICENSE_PKT)) {
                            handleLicense(p);
                        } else {
                            handleSlowpathPdu(p);
                        }
                    }
                }
            } catch (java.io.InterruptedIOException e) {
                // 读超时: 会话中长时间无数据, 属正常; 但连续超时说明链路异常
                if (running.get() && sessionActive) {
                    logW("会话读取超时 (20 秒无数据), 继续等待...");
                }
            } catch (IOException e) {
                logW("读取中断: " + e);
                if (running.get()) {
                    shutdownInternal("连接已断开: " + e.getMessage());
                }
                return;
            } catch (Exception e) {
                // single malformed PDU: continue
                logW("单个 PDU 解析异常已跳过: " + e);
            }
        }
    }

    public boolean isActive() { return sessionActive; }

    public void setRemoteClipboardText(String text) { remoteClipboardText = text; }
    public String getRemoteClipboardText() { return remoteClipboardText; }
    public int getCliprdrChannelId() { return cliprdrChannelId; }
}
