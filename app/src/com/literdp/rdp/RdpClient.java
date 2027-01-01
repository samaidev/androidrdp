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
    public final Orders orders;
    private final InputEvents inputEvents = new InputEvents();
    // debug counters (read by DebugServer)
    public volatile long dbgInputMouse = 0;
    public volatile long dbgInputKey = 0;
    public volatile long dbgInputWheel = 0;
    public volatile String dbgLastInput = "";
    public volatile boolean dbgSessionActive = false;
    public volatile int dbgPointerPosX = -1;
    public volatile int dbgPointerPosY = -1;
    public volatile long dbgPointerUpdates = 0;
    public volatile String dbgPointerKind = "";
    public volatile int dbgKeyboardIndicators = -1;
    public final java.util.Set<Integer> dbgDataPduTypes = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    public final java.util.Set<Integer> dbgFastpathCodes = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    public final java.util.Set<Integer> dbgPointerMsgTypes = java.util.Collections.synchronizedSet(new java.util.HashSet<Integer>());
    private static final int DATA_PDU_TYPE_SET_KEYBOARD_INDICATORS = 0x03;
    private static final int DATA_PDU_TYPE_REFRESH_RECT = 0x21;

    // ---------- 网络延时探测 (按需): 菜单展开时才测, 收起即停; 每 ~1 秒发一个"刷新左上角 8x8 小方块"请求, 服务器回帧即得出往返延时 ----------
    private volatile long probeSentNs;
    private volatile boolean probeInFlight;
    private volatile int dbgLatencyMs = -1;
    private volatile int probeReplies;
    private volatile boolean probeEnabled;
    private final Object probeLock = new Object();
    private Thread probeThread;

    /** 最近一次测得的网络+服务器往返延时 (毫秒), -1 表示还没测到。 */
    public int getLatencyMs() {
        return dbgLatencyMs;
    }

    /** 服务器是否正处于一帧中间 (Frame Marker START 已到、END 未到)：此时暂缓呈现，攒完整帧再画。 */
    public boolean isFrameOpen() {
        return orders.frameOpen;
    }

    /** 菜单展开时开启延时测速, 收起时关闭 (关闭后不发任何探测包, 不占资源)。 */
    public void setLatencyProbeEnabled(boolean on) {
        if (probeEnabled == on) return;
        probeEnabled = on;
        if (on) {
            dbgLatencyMs = -1; // 每次展开重新测
            synchronized (probeLock) {
                probeLock.notifyAll();
            }
        } else {
            probeInFlight = false;
        }
    }

    private void startLatencyProbe() {
        if (probeThread != null) return;
        probeThread = new Thread(new Runnable() {
            public void run() {
                while (running.get()) {
                    if (!probeEnabled || !sessionActive) {
                        synchronized (probeLock) {
                            try {
                                probeLock.wait(300);
                            } catch (InterruptedException e) {
                                return;
                            }
                        }
                        continue;
                    }
                    try {
                        // TS_REFRESH_RECT_PDU: numberOfAreas(1) + pad3Octets(3) + TS_RECTANGLE_16(8)
                        Stream body = new Stream(20);
                        body.w8(1);
                        body.w8(0); body.w8(0); body.w8(0);
                        body.w16(0); body.w16(0); body.w16(7); body.w16(7);
                        probeInFlight = true;
                        probeSentNs = System.nanoTime();
                        sendOnIoChannel(ioPdu(PDU_TYPE_DATA, DATA_PDU_TYPE_REFRESH_RECT, body.trim()), RdpSec.SEC_ENCRYPT);
                    } catch (Throwable ignored) {
                    }
                    // 等回帧: 期间一旦 handleBitmapUpdate 收到帧就会清掉 probeInFlight 并记下延时
                    long deadline = System.currentTimeMillis() + 400;
                    while (probeInFlight && running.get() && probeEnabled && System.currentTimeMillis() < deadline) {
                        try {
                            Thread.sleep(10);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    boolean replied = !probeInFlight;
                    probeInFlight = false;
                    if (!replied && running.get() && sessionActive && probeEnabled) {
                        // 服务器没回帧(或当时本来没画面变化): 用 TCP 握手估纯网络往返兜底
                        int rtt = measureTcpRtt(cfg.host, cfg.port);
                        if (rtt >= 0 && probeEnabled) dbgLatencyMs = rtt;
                    }
                    // 每隔约 1 秒测一次; 收起菜单后最多 100ms 内停止
                    for (int i = 0; i < 10 && running.get() && probeEnabled; i++) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
            }
        }, "rdp-latency-probe");
        probeThread.setDaemon(true);
        probeThread.start();
    }

    /** 兜底测延时: 对 RDP 端口做一次 TCP 握手再立刻关闭, 时间≈纯网络往返 (只握手不发数据)。 */
    private static int measureTcpRtt(String host, int port) {
        if (host == null || host.isEmpty()) return -1;
        long t0 = System.nanoTime();
        java.net.Socket sk = new java.net.Socket();
        try {
            sk.connect(new java.net.InetSocketAddress(host, port), 800);
            return (int) ((System.nanoTime() - t0) / 1000000);
        } catch (Throwable ignored) {
            return -1;
        } finally {
            try { sk.close(); } catch (Throwable ignored) {}
        }
    }

    // 指针缓存 (服务端可能只发 cached pointer 引用)
    private static final int PTR_CACHE_SIZE = 32;
    private final int[][] ptrCacheArgb = new int[PTR_CACHE_SIZE][];
    private final int[] ptrCacheW = new int[PTR_CACHE_SIZE];
    private final int[] ptrCacheH = new int[PTR_CACHE_SIZE];
    private final int[] ptrCacheHotX = new int[PTR_CACHE_SIZE];
    private final int[] ptrCacheHotY = new int[PTR_CACHE_SIZE];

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
    private int rdpdrChannelId = -1;
    private int rdpsndChannelId = -1;
    public volatile int dbgRdpsndRx;
    public volatile int dbgRdpsndTx;
    private int dbgRdpsndLog;
    private RdpDr rdpDr;
    private RdpSnd rdpSnd;
    /** rdpdr / cliprdr / rdpsnd 通道分片重组缓冲 (CHANNEL_PDU_HEADER 分包时使用)。 */
    private final java.io.ByteArrayOutputStream rdpdrIn = new java.io.ByteArrayOutputStream();
    private final java.io.ByteArrayOutputStream cliprdrIn = new java.io.ByteArrayOutputStream();
    private final java.io.ByteArrayOutputStream rdpsndIn = new java.io.ByteArrayOutputStream();
    private boolean rdpdrFragActive;
    private boolean cliprdrFragActive;
    private boolean rdpsndFragActive;
    private volatile boolean sessionActive;
    private int bitmapUpdates;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean clipboardEnabled;
    private volatile boolean clipLongNames;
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

    static String exBrief(Throwable e) {
        StringBuilder sb = new StringBuilder(String.valueOf(e));
        StackTraceElement[] st = e.getStackTrace();
        if (st != null) {
            for (int i = 0; i < st.length && i < 4; i++) {
                sb.append(" @ ").append(st[i].getClassName()).append('.').append(st[i].getMethodName())
                        .append(':').append(st[i].getLineNumber());
            }
        }
        return sb.toString();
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
        /** 磁盘重定向: 本地目录路径与在远程显示的盘符名 (如电视 U 盘), 为空则不启用。 */
        public String[] drivePaths;
        public String[] driveNames;
        /** 远程桌面声音重定向 (rdpsnd): 默认开启, 在电视端输出远程 Windows 声音。 */
        public boolean audioEnabled = true;
    }

    // ---------- lifecycle ----------
    public void connect() {
        running.set(true);
        startWriter();
        Thread t = new Thread(this::run, "rdp-connection");
        t.setDaemon(true);
        t.start();
    }

    /** 独立发送线程: 所有业务 PDU 都在这里写 socket, 避免主线程 (触摸/按键) 写网络触发 NetworkOnMainThreadException。 */
    private final java.util.concurrent.BlockingQueue<byte[]> outQueue =
            new java.util.concurrent.LinkedBlockingQueue<byte[]>();
    private volatile boolean writerRunning = false;
    private Thread writerThread = null;

    private synchronized void startWriter() {
        if (writerRunning) return;
        writerRunning = true;
        writerThread = new Thread(new Runnable() {
            public void run() {
                while (writerRunning) {
                    byte[] pkt;
                    try {
                        pkt = outQueue.take();
                    } catch (InterruptedException ie) {
                        break;
                    }
                    try {
                        Transport tr = transport;
                        if (tr != null) tr.write(pkt);
                    } catch (Throwable e) {
                        long n = dbgIoErrors.incrementAndGet();
                        if (n <= 10 || (n % 100) == 0) logE("发送线程异常 #" + n, e);
                    }
                }
            }
        }, "rdp-writer");
        writerThread.setDaemon(true);
        writerThread.start();
    }

    private synchronized void stopWriter() {
        writerRunning = false;
        if (writerThread != null) {
            writerThread.interrupt();
            writerThread = null;
        }
        outQueue.clear();
    }

    private void drainOutput(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (!outQueue.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    public void disconnect(String reason) {
        if (!running.getAndSet(false)) return;
        sendShutdown();
        drainOutput(200);
        closeAudio();
        closeRdpDr();
        closeTransport();
        listener.onSessionEnded(reason);
    }

    private void shutdownInternal(String reason) {
        if (!running.getAndSet(false)) return;
        closeAudio();
        closeRdpDr();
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
        stopWriter();
        probeInFlight = false;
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
        s.w16(8); // length 为小端 (0x0008 -> 08 00)
        s.w32(requested);
        transport.write(s.trim());

        byte[] tpkt = transport.readFully(4);
        int len = Stream.u16be(tpkt, 2) - 4;
        byte[] cc = transport.readFully(len);
        int selected = Gcc.PROTOCOL_RDP;
        // CC TPDU 固定头: LI(1) + code(1) + dst(2) + src(2) + class(1) = 7 字节
        // 之后是可选 variable part: RDP_NEG_RSP/TYPE(1) flags(1) length(2 小端) data(4)
        int negOff = 7;
        if (len >= negOff + 8) {
            int negType = cc[negOff] & 0xFF;
            if (negType == 0x02) { // TYPE_RDP_NEG_RSP
                selected = Stream.u32(cc, negOff + 4);
            } else if (negType == 0x03) { // TYPE_RDP_NEG_FAILURE
                int code = Stream.u32(cc, negOff + 4);
                throw new IOException("服务器拒绝请求的安全协议 (negotiation error " + code + ")");
            }
            // negType == 0: 老系统无协商数据, 走标准 RDP 安全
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

    /** CredSSP 报文是裸 DER SEQUENCE (无 TPKT 头): 30 [len] [content]. */
    private byte[] readTsRequest() throws IOException {
        byte[] h = new byte[4];
        transport.readFully(h, 0, 2);
        if ((h[0] & 0xFF) != 0x30) throw new IOException("CredSSP: bad TSRequest tag 0x" + Integer.toHexString(h[0] & 0xFF));
        int len = h[1] & 0xFF;
        int headerLen = 2;
        if (len == 0x81) {
            transport.readFully(h, 2, 1);
            len = h[2] & 0xFF;
            headerLen = 3;
        } else if (len == 0x82) {
            transport.readFully(h, 2, 2);
            len = ((h[2] & 0xFF) << 8) | (h[3] & 0xFF);
            headerLen = 4;
        } else if (len >= 0x80) {
            throw new IOException("CredSSP: bad DER length 0x" + Integer.toHexString(len));
        }
        byte[] out = new byte[headerLen + len];
        System.arraycopy(h, 0, out, 0, headerLen);
        transport.readFully(out, headerLen, len);
        return out;
    }

    // ---------- MCS ----------
    private void doMcs(int selectedProtocol) throws IOException {
        setState(STATE_MCS, "MCS/GCC 建立中");
        boolean wantDrive = cfg.drivePaths != null && cfg.drivePaths.length > 0;
        boolean wantAudio = cfg.audioEnabled;
        // MS-RDPEA 明确规定: Windows 服务端只有在客户端同时宣告了 RDPDR 静态虚拟通道时,
        // 才会在 RDPSND 通道上发送音频数据 ("If RDPDR is not advertised, the server will not
        // issue any communication on the RDPSND channel")。因此开声音必须同时带 rdpdr 通道;
        // 反过来为保持已验证的磁盘重定向行为, 开磁盘时也保留 rdpsnd 通道。
        boolean wantRdpdr = wantDrive || wantAudio;
        boolean wantSndChan = wantAudio || wantDrive;
        int chanCount = 1 + (wantRdpdr ? 1 : 0) + (wantSndChan ? 1 : 0);
        int baseOpt = ClipRdr.CHANNEL_OPTION_INITIALIZED | ClipRdr.CHANNEL_OPTION_ENCRYPT_RDP
                | ClipRdr.CHANNEL_OPTION_COMPRESS_RDP;
        // cliprdr 需要 SHOW_PROTOCOL; rdpdr/rdpsnd 与 FreeRDP 一致不带该选项
        int clipOpt = baseOpt | ClipRdr.CHANNEL_OPTION_SHOW_PROTOCOL;
        // 与 FreeRDP 一致: rdpsnd 只带 INITIALIZED|ENCRYPT_RDP, 不带 COMPRESS_RDP/SHOW_PROTOCOL,
        // 否则 Windows 服务端的音频组件可能不启动、rdpsnd 通道一直收不到任何数据
        int sndOpt = ClipRdr.CHANNEL_OPTION_INITIALIZED | ClipRdr.CHANNEL_OPTION_ENCRYPT_RDP;
        int chanOpt = clipOpt;
        String[] names = new String[chanCount];
        int[] options = new int[chanCount];
        int ci = 0;
        names[ci] = "cliprdr"; options[ci++] = clipOpt;
        if (wantRdpdr) { names[ci] = "rdpdr"; options[ci++] = baseOpt; }
        if (wantSndChan) { names[ci] = "rdpsnd"; options[ci++] = sndOpt; }
        log("GCC 申请虚拟通道: " + java.util.Arrays.toString(names)
                + " opt=" + channelOptsHex(names, options));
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
                + " 静态通道=" + java.util.Arrays.toString(sg.channelIds));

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

        int[] srvChans = sg.channelIds;
        int srvCount = srvChans == null ? 0 : srvChans.length;
        cliprdrChannelId = srvCount > 0 ? srvChans[0] : Mcs.MCS_GLOBAL_CHANNEL_ID + 1;
        int chanIdx = 1;
        rdpdrChannelId = -1;
        rdpsndChannelId = -1;
        if (wantRdpdr) {
            if (srvCount > chanIdx) rdpdrChannelId = srvChans[chanIdx];
            chanIdx++;
        }
        if (wantSndChan) {
            if (srvCount > chanIdx) rdpsndChannelId = srvChans[chanIdx];
            chanIdx++;
        }
        if (wantRdpdr && rdpdrChannelId <= 0) {
            logW("服务器未分配 rdpdr 通道, 本次会话不启用磁盘/远程声音");
        }
        if (wantSndChan && rdpsndChannelId <= 0) {
            logW("服务器未分配 rdpsnd 通道, 本次会话无远程声音");
        }
        if (rdpdrChannelId > 0) {
            rdpDr = new RdpDr(cfg.driveNames, cfg.drivePaths, new RdpDr.Sender() {
                public void send(byte[] data) {
                    sendChannelPacket(rdpdrChannelId, data);
                }
            });
            rdpDr.setClientName(cfg.clientName);
            rdpDr.startMonitor();
            // 即使没有本地磁盘也要保留 RdpDr 完成协议握手: 服务端 RDPSND 依赖 RDPDR 通道被宣告/响应
            log("RDPDR 初始化: " + (rdpDr.hasDevices() ? "磁盘 " + rdpDr.describe() : "无磁盘(仅用于满足 RDPSND 依赖)"));
        }
        if (rdpsndChannelId > 0 && wantAudio) {
            rdpSnd = new RdpSnd(new RdpSnd.Sender() {
                public void send(byte[] pdu) {
                    sendChannelPacket(rdpsndChannelId, pdu);
                }
            });
            log("RDPSND 初始化: 音频重定向已启用 (cid=" + rdpsndChannelId + ")");
        } else if (rdpsndChannelId > 0) {
            log("RDPSND 通道已加入但音频开关关闭");
        } else {
            logW("RDPSND 未启用: channelId=" + rdpsndChannelId + " audio=" + wantAudio);
        }
        java.util.ArrayList<Integer> joinList = new java.util.ArrayList<Integer>();
        joinList.add(userId);
        joinList.add(ioChannelId);
        joinList.add(cliprdrChannelId);
        if (rdpdrChannelId > 0) joinList.add(rdpdrChannelId);
        if (rdpsndChannelId > 0) joinList.add(rdpsndChannelId);
        int[] channels = new int[joinList.size()];
        for (int i = 0; i < channels.length; i++) channels[i] = joinList.get(i);
        for (int ch : channels) {
            transport.write(Mcs.buildChannelJoinRequest(userId, ch));
            byte[] cjcf = readMcsPacket();
            int[] r = Mcs.parseChannelJoinConfirm(cjcf);
            log("Join " + ch + " -> result=" + r[0] + " initiator=" + r[1] + " cid=" + r[2]);
        }
        log("MCS 完成: userId=" + userId + " 通道加入成功 (io=" + ioChannelId
                + ", cliprdr=" + cliprdrChannelId + ", rdpdr=" + rdpdrChannelId
                + ", rdpsnd=" + rdpsndChannelId + ")");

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

    private byte[] fastBuf;
    private int fastLen;
    private final byte[] oneByte = new byte[1];
    private final byte[] tpktBuf = new byte[4];
    private final int[] sdinHdr = new int[3];

    /**
     * Read one slow-path MCS Send Data Indication (TPKT) or fast-path packet.
     * Returns {channelId, dataPos, dataLen}; channelId -1 means fast-path data
     * is in fastBuf/fastLen.
     */
    private int[] readSdin() throws IOException {
        transport.readFully(oneByte, 0, 1);
        if ((oneByte[0] & 0xFF) != 3) {
            // Fast-path output packet: actionFlags(1) + length(1-2) + data
            int actionByte = oneByte[0] & 0xFF;
            transport.readFully(oneByte, 0, 1);
            int l1 = oneByte[0] & 0xFF;
            int len;
            int lenBytes;
            if ((l1 & 0x80) != 0) {
                transport.readFully(oneByte, 0, 1);
                int l2 = oneByte[0] & 0xFF;
                len = ((l1 & 0x7F) << 8) | l2;
                lenBytes = 2;
            } else {
                len = l1;
                lenBytes = 1;
            }
            // length 包含 action 字节与长度字节自身
            int dataLen = len - 1 - lenBytes;
            if (dataLen < 0) throw new IOException("bad fastpath length");
            if (fastBuf == null || fastBuf.length < dataLen) {
                fastBuf = new byte[Math.max(dataLen, 64 * 1024)];
            }
            transport.readFully(fastBuf, 0, dataLen);
            fastLen = dataLen;
            if (Boolean.getBoolean("rdp.dump")) {
                StringBuilder hx = new StringBuilder();
                for (int i = 0; i < Math.min(fastLen, 64); i++) hx.append(String.format("%02x", fastBuf[i] & 0xFF));
                log("fastpath action=0x" + Integer.toHexString(actionByte) + " len=" + len + " dataLen=" + fastLen + " head: " + hx);
            }
            sdinHdr[0] = -1;
            sdinHdr[1] = 0;
            sdinHdr[2] = 0;
            return sdinHdr;
        }
        tpktBuf[0] = oneByte[0];
        transport.readFully(tpktBuf, 1, 3);
        int total = Stream.u16be(tpktBuf, 2);
        int xlen = total - 4;
        byte[] body = transport.readFully(xlen);
        if (Boolean.getBoolean("rdp.dump")) {
            StringBuilder hx = new StringBuilder();
            for (int i = 0; i < body.length; i++) hx.append(String.format("%02x", body[i] & 0xFF));
            log("readSdin body " + body.length + "B: " + hx);
        }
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
        sdinHdr[0] = cid;
        sdinHdr[1] = dp;
        sdinHdr[2] = len;
        return sdinHdr;
    }

    private byte[] lastSdinBody;
    private int lastSdinLen;

    private Stream sdinStream() {
        if (lastSdinBody == null || lastSdinLen <= 0) return new Stream(new byte[0], 0);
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
            if (channelId == rdpdrChannelId && rdpdrChannelId > 0) {
                handleRdpdrChannel(s);
                continue;
            }
            if (channelId == rdpsndChannelId && rdpsndChannelId > 0) {
                handleRdpsndChannel(s);
                continue;
            }
            if (channelId < 0) {
                handleFastpath();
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
            // TLS/NLA (增强安全): 普通慢速 PDU 无 security header, 直接从 ShareControlHeader 开始。
            // 例外: licensing PDU 前置 4 字节基本安全头 (flags = SEC_LICENSE_PKT 0x0080)。
            int peek = (s.remaining() >= 2)
                    ? ((s.data[s.pos] & 0xFF) | ((s.data[s.pos + 1] & 0xFF) << 8)) : 0;
            if (peek == RdpSec.SEC_LICENSE_PKT) {
                p.secFlags = s.u16();
                s.u16(); // flagsHi
                return p;
            }
            p.secFlags = 0;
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
                caps.parseDemandActive(s);
                caps.originatorId = p.pduSource;
                log("收到 Demand-Active (shareId=0x" + Integer.toHexString(caps.shareId)
                        + ", originator=0x" + Integer.toHexString(caps.originatorId)
                        + ", 服务器色深=" + caps.serverColorDepth + ")");
                caps.desktopWidth = cfg.width;
                caps.desktopHeight = cfg.height;
                caps.bpp = cfg.colorDepth;
                sendConfirmActive();
                sendSynchronize();
                sendControl(4); // CTRLACTION_COOPERATE
                sendControl(1); // CTRLACTION_REQUEST_CONTROL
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
        if (s.remaining() < 12) return;
        s.u32(); // shareId
        s.u8();  // pad1
        s.u8();  // streamId
        s.u16(); // uncompressedLength
        int pduType2 = s.u8();
        int compressedType = s.u8();
        int compressedLength = s.u16();
        if (dbgDataPduTypes.add(pduType2)) {
            log("首次收到 Data PDU type2=0x" + Integer.toHexString(pduType2));
        }
        if ((compressedType & 0x20) != 0) {
            // compressed with MPPC: not supported here
            logW("收到压缩数据 PDU (type2=0x" + Integer.toHexString(pduType2) + ", len=" + compressedLength + "), 跳过");
            return;
        }
        switch (pduType2) {
            case DATA_PDU_TYPE_SET_KEYBOARD_INDICATORS: {
                // 服务器同步键盘指示灯 (大写锁定等). 能收到说明我们的键盘输入已被服务器接受!
                if (s.remaining() >= 4) {
                    int unitId = s.u16();
                    int ledFlags = s.u16();
                    dbgKeyboardIndicators = ledFlags;
                    log("服务器下发键盘指示灯状态: led=0x" + Integer.toHexString(ledFlags) + " (unit=" + unitId + ")");
                }
                break;
            }
            case DATA_PDU_TYPE_UPDATE:
                handleUpdate(s);
                break;
            case DATA_PDU_TYPE_FONT_MAP:
                if (!sessionActive) {
                    sessionActive = true;
                    dbgSessionActive = true;
                    log("收到 FontMap, 会话激活");
                    sendFocusInEvents();
                    startLatencyProbe();
                }
                break;
            case DATA_PDU_TYPE_POINTER:
                handlePointer(s);
                break;
            case 0x26: // SAVE_SESSION_INFO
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
                log("忽略未处理的 Data PDU type2=0x" + Integer.toHexString(pduType2)
                        + " (剩余 " + s.remaining() + " 字节)");
                break;
        }
    }

    /**
     * 会话激活后模拟 mstsc/FreeRDP 的"获得焦点"输入:
     * Tab 抬起 + 同步键盘 toggle 状态 + Tab 抬起。
     * 某些服务器在收到同步事件前会忽略键盘/鼠标输入。
     */
    private void sendFocusInEvents() {
        try {
            sendKey(InputEvents.KBD_RELEASE, 0x0F);
            sendInputSynchronize(0);
            sendKey(InputEvents.KBD_RELEASE, 0x0F);
            log("已发送焦点同步输入序列 (Tab-up + Sync + Tab-up)");
        } catch (Throwable t) {
            logW("发送焦点同步输入失败: " + t);
        }
    }

    // ---------- fast-path updates ----------
    private boolean warnedFpComp;
    private boolean loggedSlowOrders;

    private void handleFastpath() {
        if (fastBuf == null || fastLen < 3) return;
        Stream s = new Stream(fastBuf, fastLen);
        try {
            while (s.remaining() >= 3) {
                int hdr = s.u8();
                int updateCode = hdr & 0x0F;
                int frag = (hdr >> 4) & 0x03;
                int comp = (hdr >> 6) & 0x03;
                if (dbgFastpathCodes.add(updateCode)) {
                    log("首次收到 fastpath update code=0x" + Integer.toHexString(updateCode));
                }
                int compFlags = 0;
                if (comp != 0) {
                    if (s.remaining() < 1) return;
                    compFlags = s.u8();
                }
                if (s.remaining() < 2) return;
                int size = s.u16();
                if (size > s.remaining()) {
                    logW("fastpath 更新长度越界 (code=" + updateCode + " size=" + size + " remain=" + s.remaining() + ")");
                    return;
                }
                int dataOff = s.pos;
                s.skip(size);
                if (frag != 0) {
                    logW("fastpath 分片更新暂不支持 (code=" + updateCode + " frag=" + frag + ")，已跳过");
                    continue;
                }
                if (comp != 0) {
                    if (!warnedFpComp) {
                        warnedFpComp = true;
                        logW("fastpath 压缩更新暂不支持 (flags=0x" + Integer.toHexString(compFlags) + ")");
                    }
                    continue;
                }
                Stream u = new Stream(fastBuf, dataOff, size);
                switch (updateCode) {
                    case 0x0: // orders (无 pad2Octets)
                        long ot0 = System.nanoTime();
                        try {
                            if (orders.dbgRawFirstBlock == null) {
                                int rn = Math.min(size, 16000);
                                byte[] rb = new byte[rn];
                                System.arraycopy(fastBuf, dataOff, rb, 0, rn);
                                orders.dbgRawFirstBlock = rb;
                                orders.dbgRawFirstBlockOffset = 0;
                            }
                            if (orders.dbgRawBlocks.size() < 8) {
                                int rn = Math.min(size, 16000);
                                byte[] rb = new byte[rn];
                                System.arraycopy(fastBuf, dataOff, rb, 0, rn);
                                synchronized (orders.dbgRawBlocks) {
                                    orders.dbgRawBlocks.add(rb);
                                    orders.dbgCurrentBlockIndex = orders.dbgRawBlocks.size() - 1;
                                }
                            }
                            orders.parseOrders(u, false);
                        } catch (Exception e) {
                            logW("orders 解析异常: " + exBrief(e));
                        }
                        noteOrdersParse(ot0);
                        notifyFrame();
                        break;
                    case 0x1: // bitmap: data = updateType(2) + bitmap update
                    case 0x2: // palette
                        handleUpdate(u);
                        break;
                    case 0x3: // synchronize
                        break;
                    case 0x5: { // hidden pointer (system pointer null)
                        notePointerKind("fastpath-null");
                        listener.onPointer(-1, -1, 0, 0, null, 0, 0, false);
                        break;
                    }
                    case 0x6: { // default system pointer
                        notePointerKind("fastpath-default");
                        listener.onPointer(-1, -1, 0, 0, null, 0, 0, true);
                        break;
                    }
                    case 0x8: { // pointer position: x(2), y(2)
                        notePointerKind("fastpath-pos");
                        if (u.remaining() >= 4) {
                            int px = u.u16();
                            int py = u.u16();
                            onPointerPosition(px, py);
                        }
                        break;
                    }
                    case 0x9: { // fastpath color pointer (xorBpp=24), same layout as TS_COLORPOINTERATTRIBUTE
                        notePointerKind("fastpath-color24");
                        readColorPointer(u, 24);
                        break;
                    }
                    case 0xA: { // cached pointer: cacheIndex(2)
                        notePointerKind("fastpath-cached");
                        if (u.remaining() >= 2) useCachedPointer(u.u16());
                        break;
                    }
                    case 0xB: { // new pointer: xorBpp(2) + TS_COLORPOINTERATTRIBUTE
                        notePointerKind("fastpath-new");
                        if (u.remaining() >= 2) {
                            int xorBpp = u.u16();
                            readColorPointer(u, xorBpp);
                        }
                        break;
                    }
                    default:
                        log("忽略 fastpath update code=0x" + Integer.toHexString(updateCode)
                                + " (" + size + " 字节)");
                        break;
                }
            }
        } catch (Exception e) {
            logW("fastpath 解析异常: " + e);
        }
    }

    private final java.util.Set<String> noteSeen = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private void notePointerKind(String kind) {
        dbgPointerKind = kind;
        if (noteSeen.add(kind)) log("收到指针更新: " + kind);
    }

    /** 服务器报告的光标位置 (远程桌面坐标, 左上角原点, 已经过用户重定位的主光标坐标)。 */
    private void onPointerPosition(int x, int y) {
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        dbgPointerPosX = x;
        dbgPointerPosY = y;
        dbgPointerUpdates++;
        listener.onPointer(x, y, -1, -1, null, 0, 0, true);
    }

    private void useCachedPointer(int idx) {
        if (idx < 0 || idx >= PTR_CACHE_SIZE) return;
        int[] argb = ptrCacheArgb[idx];
        if (argb == null) return;
        dbgPointerUpdates++;
        listener.onPointer(-1, -1, ptrCacheHotX[idx], ptrCacheHotY[idx], argb, ptrCacheW[idx], ptrCacheH[idx], true);
    }

    /**
     * 解析 TS_COLORPOINTERATTRIBUTE (慢速 0x0006/0x0008 与快速 0x0009/0x000B 布局相同):
     * cacheIndex(2) hotSpot(4) width(2) height(2) lengthAndMask(2) lengthXorMask(2)
     * xorMaskData(lengthXorMask) andMaskData(lengthAndMask)
     * 像素按 bottom-up 扫描行存储, 每行按 2 字节对齐.
     */
    private void readColorPointer(Stream s, int xorBpp) {
        try {
            if (s.remaining() < 16) return;
            int cacheIndex = s.u16();
            int hotX = s.u16();
            int hotY = s.u16();
            int width = s.u16();
            int height = s.u16();
            int lenAnd = s.u16();
            int lenXor = s.u16();
            if (width <= 0 || height <= 0 || width > 384 || height > 384) {
                logW("指针尺寸异常 " + width + "x" + height + ", 忽略");
                return;
            }
            if (lenXor < 0 || lenAnd < 0 || s.remaining() < lenXor + lenAnd) {
                logW("指针数据长度不足 xor=" + lenXor + " and=" + lenAnd + " 剩余=" + s.remaining());
                return;
            }
            byte[] xor = s.readBytes(lenXor);
            byte[] and = s.readBytes(lenAnd);
            if (hotX >= width) hotX = 0;
            if (hotY >= height) hotY = 0;
            int[] argb = decodeCursor(xor, xor.length, and, and.length, width, height, xorBpp);
            if (argb == null) {
                logW("指针解码失败 bpp=" + xorBpp + " " + width + "x" + height);
                return;
            }
            if (cacheIndex >= 0 && cacheIndex < PTR_CACHE_SIZE) {
                ptrCacheArgb[cacheIndex] = argb;
                ptrCacheW[cacheIndex] = width;
                ptrCacheH[cacheIndex] = height;
                ptrCacheHotX[cacheIndex] = hotX;
                ptrCacheHotY[cacheIndex] = hotY;
            }
            dbgPointerUpdates++;
            dbgPointerKind = "image bpp=" + xorBpp + " " + width + "x" + height + " hot=" + hotX + "," + hotY;
            log("收到光标图像 bpp=" + xorBpp + " " + width + "x" + height + " hot=" + hotX + "," + hotY
                    + " cache=" + cacheIndex);
            listener.onPointer(-1, -1, hotX, hotY, argb, width, height, true);
        } catch (Throwable t) {
            logW("解析指针异常: " + t);
        }
    }

    /** 解码 RDP 光标 (XOR 颜色掩码 + 1bpp AND 掩码) 为 ARGB 像素数组, 行序 top-down. */
    private static int[] decodeCursor(byte[] xor, int xorLen, byte[] and, int andLen, int width, int height, int bpp) {
        if (bpp <= 0 || bpp > 32) return null;
        int bytesPerPix = (bpp + 7) / 8;
        if (bytesPerPix < 1) return null;
        int xorStride = ((width * bpp + 7) / 8 + 1) & ~1;
        int andStride = (((width + 7) / 8) + 1) & ~1;
        if (xorStride * height > xorLen) {
            // 某些服务器行对齐无 padding 或长度略小: 放宽为最小长度
            xorStride = (width * bpp + 7) / 8;
            if (xorStride * height > xorLen) return null;
        }
        if (andStride * height > andLen) {
            andStride = (width + 7) / 8;
            if (andStride * height > andLen) andStride = 0; // 没有 AND 掩码则全不透明
        }
        int[] argb = new int[width * height];
        // 32bpp 光标: 透明信息可能在 XOR 的 alpha 字节里, 也可能在 AND 掩码里, 先探测
        boolean xorHasAlpha = false;
        if (bpp == 32) {
            for (int i = 3; i < xor.length && i < width * height * 4; i += 4) {
                if ((xor[i] & 0xFF) != 0) { xorHasAlpha = true; break; }
            }
        }
        for (int y = 0; y < height; y++) {
            int sy = height - 1 - y; // bottom-up
            int ro = sy * xorStride;
            int ao = sy * andStride;
            for (int x = 0; x < width; x++) {
                int r, g, b, a = 0xFF;
                if (bpp == 32) {
                    int o = ro + x * 4;
                    if (o + 4 > xor.length) { argb[y * width + x] = 0; continue; }
                    b = xor[o] & 0xFF;
                    g = xor[o + 1] & 0xFF;
                    r = xor[o + 2] & 0xFF;
                    a = xorHasAlpha ? (xor[o + 3] & 0xFF) : 0xFF;
                } else if (bpp == 24) {
                    int o = ro + x * 3;
                    if (o + 3 > xor.length) { argb[y * width + x] = 0; continue; }
                    b = xor[o] & 0xFF;
                    g = xor[o + 1] & 0xFF;
                    r = xor[o + 2] & 0xFF;
                } else if (bpp == 16) {
                    int o = ro + x * 2;
                    if (o + 2 > xor.length) { argb[y * width + x] = 0; continue; }
                    int v = (xor[o] & 0xFF) | ((xor[o + 1] & 0xFF) << 8);
                    r = ((v >> 11) & 0x1F) << 3;
                    g = ((v >> 5) & 0x3F) << 2;
                    b = (v & 0x1F) << 3;
                } else if (bpp == 15) {
                    int o = ro + x * 2;
                    if (o + 2 > xor.length) { argb[y * width + x] = 0; continue; }
                    int v = (xor[o] & 0xFF) | ((xor[o + 1] & 0xFF) << 8);
                    r = ((v >> 10) & 0x1F) << 3;
                    g = ((v >> 5) & 0x1F) << 3;
                    b = (v & 0x1F) << 3;
                } else {
                    // 1bpp/8bpp 光标少见: 简单回退
                    int o = ro + (x * bpp) / 8;
                    if (o >= xor.length) { argb[y * width + x] = 0; continue; }
                    int bit = ((xor[o] & 0xFF) >> (7 - ((x * bpp) & 7))) & 1;
                    r = g = b = bit != 0 ? 0xFF : 0x00;
                }
                if (andStride > 0) {
                    int ai = ao + (x >> 3);
                    if (ai < and.length && (and[ai] & (0x80 >> (x & 7))) != 0) {
                        a = 0; // AND 掩码 1 = 透明
                    }
                }
                argb[y * width + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return argb;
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
                long sot0 = System.nanoTime();
                try {
                    if (!loggedSlowOrders) {
                        loggedSlowOrders = true;
                        log("首次收到慢速通道 orders 更新");
                    }
                    if (orders.dbgRawFirstBlock == null && s.remaining() > 0) {
                        int rn = Math.min(s.remaining(), 16000);
                        byte[] rb = new byte[rn];
                        System.arraycopy(s.data, s.pos, rb, 0, rn);
                        orders.dbgRawFirstBlock = rb;
                        orders.dbgRawFirstBlockOffset = 1;
                    }
                    if (orders.dbgRawBlocks.size() < 8 && s.remaining() > 0) {
                        int rn = Math.min(s.remaining(), 16000);
                        byte[] rb = new byte[rn];
                        System.arraycopy(s.data, s.pos, rb, 0, rn);
                        synchronized (orders.dbgRawBlocks) {
                            orders.dbgRawBlocks.add(rb);
                            orders.dbgCurrentBlockIndex = orders.dbgRawBlocks.size() - 1;
                        }
                    }
                    orders.parseOrders(s);
                } catch (Exception e) {
                    logW("慢速 orders 解析异常: " + exBrief(e));
                }
                noteOrdersParse(sot0);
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

    private byte[] rawScratch;
    private long perfFrames, perfBytes, perfNs;
    public volatile String dbgPerf = "";

    private void handleBitmapUpdate(Stream s) {
        bitmapUpdates++;
        if (probeInFlight) {
            // 刷新矩形请求发出后, 服务器回的第一帧就是往返延时 (回帧区域不一定是请求的那个小方块, 可能是合并后的大区域)
            long el = (System.nanoTime() - probeSentNs) / 1000000;
            if (el >= 0 && el < 2000) {
                dbgLatencyMs = (int) el;
                probeInFlight = false;
                int n = ++probeReplies;
                if (n <= 3 || (n % 50) == 0) log("延时探测: 往返 " + el + " ms (第" + n + "次)");
            }
        }
        if (bitmapUpdates == 1) {
            log("收到第一帧位图更新, 开始显示画面");
        } else if (bitmapUpdates % 100 == 0) {
            log("已接收 " + bitmapUpdates + " 帧位图更新");
        }
        long t0 = System.nanoTime();
        int bytesIn = 0;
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
                bytesIn += bitmapLength;
                if (bitmapLength <= 0 || s.remaining() < bitmapLength) break;
                int w = destRight - destLeft + 1;
                int h = destBottom - destTop + 1;
                if (w <= 0 || h <= 0 || width < w || height < h) {
                    s.skip(bitmapLength);
                    continue;
                }
                int ps = (bpp + 7) / 8;
                if (ps <= 0 || ps > 4) {
                    s.skip(bitmapLength);
                    continue;
                }
                if (!compressed) {
                    // 不复制整块数据, 直接按切片 blit 到帧缓冲
                    int dataOff = s.pos;
                    s.skip(bitmapLength);
                    fb.blitSlice(destLeft, destTop, w, h, s.data, dataOff, bpp, width);
                } else {
                    byte[] data = s.readBytes(bitmapLength);
                    int need = width * height * ps;
                    if (rawScratch == null || rawScratch.length < need) {
                        rawScratch = new byte[Math.max(need, 128 * 1024)];
                    }
                    boolean ok;
                    if (bpp >= 32) {
                        ok = PlanarDecompress.decompress(data, data.length, rawScratch, width, height);
                    } else {
                        ok = BitmapDecompress.decompress(data, data.length, rawScratch, width, height, bpp);
                    }
                    if (!ok) continue;
                    fb.blitSlice(destLeft, destTop, w, h, rawScratch, 0, bpp, width);
                }
            }
        } catch (Exception ignored) {
        }
        long dt = System.nanoTime() - t0;
        perfFrames++;
        perfBytes += bytesIn;
        perfNs += dt;
        if (perfFrames >= 100) {
            long avgMs = perfNs / 100 / 1000000;
            long avgKb = perfBytes / 100 / 1024;
            dbgPerf = "每100帧: 平均处理 " + avgMs + " ms, 平均 " + avgKb + " KB/帧";
            log("性能: " + dbgPerf);
            perfFrames = 0;
            perfBytes = 0;
            perfNs = 0;
        }
        notifyFrame();
    }

    /**
     * 慢速 Pointer Update PDU (TS_POINTER_PDU):
     * messageType(2) + pad2Octets(2) + pointerAttributeData
     * 0x0001 SYSTEM(4B) / 0x0003 POSITION(x2 y2) / 0x0006 COLOR / 0x0007 CACHED(2B) / 0x0008 NEW(xorBpp2 + COLOR)
     */
    private void handlePointer(Stream s) {
        try {
            if (s.remaining() < 4) return;
            int messageType = s.u16();
            s.u16(); // pad2Octets
            switch (messageType) {
                case 0x0001: { // system pointer
                    notePointerKind("slowpath-system");
                    if (s.remaining() >= 4) {
                        int sysType = s.u32();
                        if (sysType == 0) {
                            listener.onPointer(-1, -1, 0, 0, null, 0, 0, false);
                        } else {
                            listener.onPointer(-1, -1, 0, 0, null, 0, 0, true);
                        }
                    }
                    break;
                }
                case 0x0003: { // position
                    notePointerKind("slowpath-pos");
                    if (s.remaining() >= 4) {
                        int px = s.u16();
                        int py = s.u16();
                        onPointerPosition(px, py);
                    }
                    break;
                }
                case 0x0006: { // color pointer (24bpp)
                    notePointerKind("slowpath-color");
                    readColorPointer(s, 24);
                    break;
                }
                case 0x0007: { // cached pointer
                    notePointerKind("slowpath-cached");
                    if (s.remaining() >= 2) useCachedPointer(s.u16());
                    break;
                }
                case 0x0008: { // new pointer: xorBpp(2) + color pointer
                    notePointerKind("slowpath-new");
                    if (s.remaining() >= 2) {
                        int xorBpp = s.u16();
                        readColorPointer(s, xorBpp);
                    }
                    break;
                }
                default:
                    log("未知慢速指针类型 messageType=0x" + Integer.toHexString(messageType));
                    break;
            }
        } catch (Throwable t) {
            logW("慢速指针解析异常: " + t);
        }
    }

    // ---------- 完整帧发布 (双缓冲) ----------
    // 后台读线程只在"完整帧"边界把变化区域同步到 presentPixels; UI 线程只从 presentPixels 取图。
    // 这样 UI 不会读到服务器发到一半的帧, 服务器把一次重绘拆成多条带/多帧连续发来时,
    // 也不会把半帧刷出来造成"扫描线"式显示。
    private final Object presentLock = new Object();
    private int[] presentPixels;
    public volatile long dbgPublishedFrames = 0;
    public volatile long dbgOrdersParseNs = 0;
    public volatile long dbgOrdersParseCount = 0;
    public volatile long dbgLastOrdersParseNs = 0;

    private void noteOrdersParse(long t0) {
        long dt = System.nanoTime() - t0;
        dbgOrdersParseNs += dt;
        dbgOrdersParseCount++;
        dbgLastOrdersParseNs = dt;
    }

    private void notifyFrame() {
        // Frame Marker 门控: 服务器正在发一帧中间时先不发布, 攒到 END 再整帧发布一次。
        // 兜底 400ms: 万一 END 丢失也不会卡住画面。
        if (orders.frameMarkerSeen && orders.frameOpen
                && (System.currentTimeMillis() - orders.frameOpenAtMs) < 400) {
            return;
        }
        int[] d = new int[4];
        if (!fb.takeDirty(d)) return;
        synchronized (presentLock) {
            if (presentPixels == null || presentPixels.length != fb.pixels.length) {
                presentPixels = new int[fb.pixels.length];
                System.arraycopy(fb.pixels, 0, presentPixels, 0, fb.pixels.length);
            } else {
                int w = fb.width;
                int len = d[2] - d[0];
                for (int y = d[1]; y < d[3]; y++) {
                    int off = y * w + d[0];
                    System.arraycopy(fb.pixels, off, presentPixels, off, len);
                }
            }
        }
        dbgPublishedFrames++;
        listener.onFrameUpdated(d[0], d[1], d[2], d[3]);
    }

    /** 把已发布的完整帧的指定区域复制到 dst (行宽 = r-l), 供 UI 线程安全读取。 */
    public boolean copyPresentRegion(int l, int t, int r, int b, int[] dst) {
        synchronized (presentLock) {
            if (presentPixels == null || dst == null) return false;
            int w = fb.width;
            int rw = r - l;
            if (rw <= 0 || b <= t || dst.length < rw * (b - t)) return false;
            for (int y = t; y < b; y++) {
                System.arraycopy(presentPixels, y * w + l, dst, (y - t) * rw, rw);
            }
            return true;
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
        // INFO_MOUSE | INFO_DISABLECTRLALTDEL | INFO_UNICODE | INFO_MAXIMIZESHELL
        // | INFO_LOGONNOTIFY | INFO_ENABLEWINDOWSKEY
        int flags = 0x00000001 | 0x00000002 | 0x00000010 | 0x00000020 | 0x00000080 | 0x00000100;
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
        s.w16(0); // AlternateShell 空串的 null 结束符
        s.w16(0); // WorkingDir 空串的 null 结束符
        // extended info
        s.w16(0x0002); // ADDRESS_FAMILY_INET
        byte[] addr = Ntlm.utf16("0.0.0.0");
        s.w16(addr.length + 2); // cbClientAddress 含 null 结束符
        s.writeBytes(addr);
        s.w16(0);
        byte[] dir = Ntlm.utf16("C:\\WINNT\\System32\\mstscax.dll");
        s.w16(dir.length + 2); // cbClientDir 含 null 结束符
        s.writeBytes(dir);
        s.w16(0);
        s.zeros(172); // clientTimeZone = UTC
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
        int total = 6 + 12 + body.length; // shareCtrl(6) + shareData(12) + body
        Stream s = new Stream(total);
        s.w16(total);
        s.w16(pduType | 0x10);
        s.w16(userId);
        s.w32(caps.shareId != 0 ? caps.shareId : SHARE_ID);
        s.w8(0);            // pad1
        s.w8(1);            // streamId = STREAM_LOW
        s.w16(body.length); // uncompressedLength
        s.w8(dataPduType);
        s.w8(0);            // compressedType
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
        Stream body = new Stream(8);
        body.w16(1);      // messageType = SYNCMSGTYPE_SYNC
        body.w16(userId); // targetUser
        sendOnIoChannel(ioPdu(PDU_TYPE_DATA, 0x1F, body.trim()), RdpSec.SEC_ENCRYPT);
    }

    private void sendControl(int action) throws IOException {
        Stream body = new Stream(12);
        body.w16(action); // 4=COOPERATE, 1=REQUEST_CONTROL, 2=GRANTED_CONTROL, 3=DETACH
        body.w16(0);      // grantId
        body.w32(0);      // controlId
        sendOnIoChannel(ioPdu(PDU_TYPE_DATA, 0x14, body.trim()), RdpSec.SEC_ENCRYPT);
    }

    private void sendFontList() throws IOException {
        // TS_FONT_LIST body: numberFonts(2) + totalNumFonts(2) + listFlags(4) + entrySize(4)
        Stream body = new Stream(16);
        body.w16(0); // numberFonts
        body.w16(0); // totalNumFonts
        body.w32(0x00000003); // FONTLIST_FIRST | FONTLIST_LAST
        body.w32(0x32);       // entrySize
        sendOnIoChannel(ioPdu(PDU_TYPE_DATA, DATA_PDU_TYPE_FONT_LIST, body.trim()),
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
        dbgInputKey++;
        if (dbgInputKey <= 20) log("输入 sendKey flags=0x" + Integer.toHexString(flags) + " sc=0x" + Integer.toHexString(scancode));
        dbgLastInput = "key flags=0x" + Integer.toHexString(flags) + " sc=0x" + Integer.toHexString(scancode);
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
        dbgInputMouse++;
        if (dbgInputMouse <= 20) log("输入 sendMouse flags=0x" + Integer.toHexString(flags) + " x=" + x + " y=" + y);
        dbgLastInput = "mouse flags=0x" + Integer.toHexString(flags) + " x=" + x + " y=" + y;
        synchronized (inputEvents) {
            inputEvents.addMouseEvent(flags, x, y);
            flushInput();
        }
    }

    public void sendWheel(int flags, int delta, int x, int y) {
        if (!sessionActive) return;
        dbgInputWheel++;
        if (dbgInputWheel <= 20) log("输入 sendWheel flags=0x" + Integer.toHexString(flags) + " delta=" + delta + " x=" + x + " y=" + y);
        dbgLastInput = "wheel flags=0x" + Integer.toHexString(flags) + " delta=" + delta + " x=" + x + " y=" + y;
        synchronized (inputEvents) {
            inputEvents.addWheelEvent(flags, delta, x, y);
            flushInput();
        }
    }

    private void flushInput() {
        byte[] body = inputEvents.finish();
        if (body == null) return;
        byte[] pkt = ioPdu(PDU_TYPE_DATA, DATA_PDU_TYPE_INPUT, body);
        if (dbgFirstInputPduHex.isEmpty()) {
            StringBuilder hx = new StringBuilder();
            for (int i = 0; i < pkt.length; i++) hx.append(String.format("%02x", pkt[i] & 0xFF));
            dbgFirstInputPduHex = hx.toString();
            log("首个输入 PDU (" + pkt.length + "B): " + dbgFirstInputPduHex);
        }
        sendOnIoChannel(pkt, RdpSec.SEC_ENCRYPT);
    }

    private void sendShutdown() {
        try {
            if (!sessionActive) return;
            Stream body = new Stream(8);
            body.w32(0); // reason
            sendOnIoChannel(ioPdu(PDU_TYPE_DATA, 0x24, body.trim()), RdpSec.SEC_ENCRYPT);
        } catch (Exception ignored) {
        }
    }

    private void sendOnIoChannel(byte[] data, int secFlags) {
        sendOnChannel(ioChannelId, data, secFlags);
    }

    /**
     * 通过指定 MCS 通道发送数据。
     * 标准 RDP 安全(非 TLS/NLA)下，慢速 IO 与所有静态虚拟通道(cliprdr/rdpdr 等)的载荷
     * 都必须带 TS_SECURITY_HEADER(SEC_ENCRYPT + MAC + RC4)，否则服务端会直接丢弃，
     * 表现为通道握手无响应。TLS/NLA 下则直接明文放入 MCS。
     */
    private void sendOnChannel(int channelId, byte[] data, int secFlags) {
        try {
            boolean std = standardSecurity && sec != null && sec.encryptionMethod != 0;
            byte[] out;
            if (std) {
                synchronized (sec) {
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
                    out = s.trim();
                }
            } else {
                if ((secFlags & RdpSec.SEC_INFO_PKT) != 0) {
                    Stream s = new Stream(data.length + 8);
                    s.w16(secFlags & ~RdpSec.SEC_ENCRYPT);
                    s.w16(0);
                    s.writeBytes(data);
                    out = s.trim();
                } else {
                    out = data;
                }
            }
            if (Boolean.getBoolean("rdp.dump")) {
                StringBuilder hx = new StringBuilder();
                for (int i = 0; i < out.length; i++) hx.append(String.format("%02x", out[i] & 0xFF));
                log("发送通道 cid=" + channelId + " io PDU " + out.length + "B: " + hx);
            }
            outQueue.offer(Mcs.buildSendDataRequest(userId, channelId, out, 0, out.length));
        } catch (Exception e) {
            long n = dbgIoErrors.incrementAndGet();
            if (n <= 10 || (n % 100) == 0) logE("sendOnChannel 异常 #" + n, e);
        }
    }

    public final java.util.concurrent.atomic.AtomicLong dbgIoErrors = new java.util.concurrent.atomic.AtomicLong();
    public volatile String dbgFirstInputPduHex = "";

    private void sendMcsData(byte[] payload) throws IOException {
        // 走发送线程队列: 触摸/按键在 UI 线程调用, 直接写 socket 会抛 NetworkOnMainThreadException
        outQueue.offer(Mcs.buildSendDataRequest(userId, ioChannelId, payload, 0, payload.length));
    }

    public void sendChannelData(int channelId, byte[] data) {
        // 必须与 IO 通道一样经过标准 RDP 安全(加密+安全头)封装，否则服务端丢弃虚拟通道数据
        sendOnChannel(channelId, data, RdpSec.SEC_ENCRYPT);
    }

    /** 发送静态虚拟通道数据: 加 CHANNEL_PDU_HEADER(totalLength, flags) 并按 1600 字节分片。 */
    private void sendChannelPacket(int channelId, byte[] data) {
        if (data == null) return;
        if (channelId == cliprdrChannelId) {
            dbgCliprdrTx++;
            if (dbgCliprdrTx <= 30) {
                log("剪贴板通道发送 " + data.length + "B (cid=" + channelId + "): " + hexHead(data, 0, data.length));
            }
        } else if (channelId == rdpdrChannelId && rdpdrChannelId > 0) {
            dbgRdpdrTx++;
            if (dbgRdpdrTx <= 30) {
                log("RDPDR 通道发送 " + data.length + "B (cid=" + channelId + "): " + hexHead(data, 0, data.length));
            }
        } else if (channelId == rdpsndChannelId && rdpsndChannelId > 0) {
            dbgRdpsndTx++;
            if (dbgRdpsndTx <= 20) {
                log("RDPSND 通道发送 " + data.length + "B (cid=" + channelId + "): " + hexHead(data, 0, data.length));
            }
        }
        final int chunk = 1600;
        int total = data.length;
        int off = 0;
        while (off < total) {
            int n = Math.min(chunk, total - off);
            int flags = (off == 0 ? 0x00000001 : 0) | (off + n == total ? 0x00000002 : 0);
            // SHOW_PROTOCOL 只用于 cliprdr (与 FreeRDP 一致); rdpdr/rdpsnd 用普通静态通道头
            if (channelId == cliprdrChannelId) flags |= 0x00000010;
            Stream s = new Stream(8 + n);
            s.w32(total);
            s.w32(flags);
            s.writeBytes(data, off, n);
            sendChannelData(channelId, s.trim());
            off += n;
        }
    }

    public volatile int dbgRdpdrRx;
    public volatile int dbgRdpdrTx;
    public volatile int dbgCliprdrRx;
    public volatile int dbgCliprdrTx;
    private int dbgUnknownChanRx;

    private static String channelOptsHex(String[] names, int[] options) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(names[i]).append("=0x").append(Integer.toHexString(options[i]));
        }
        return sb.append('}').toString();
    }

    public boolean isClipboardEnabled() { return clipboardEnabled; }
    public boolean isClipLongNames() { return clipLongNames; }
    public int getRdpdrChannelId() { return rdpdrChannelId; }
    public int getRdpsndChannelId() { return rdpsndChannelId; }

    /** 当前前台会话才播放远程声音; 后台会话保持通道确认但静音, 避免多台电脑声音混在一起。 */
    public void setAudioActive(boolean active) {
        RdpSnd s = rdpSnd;
        if (s != null) s.setPlaybackEnabled(active);
    }

    public String getAudioInfo() {
        RdpSnd s = rdpSnd;
        return s != null ? s.describe() : "rdpsnd: 未启用(无 rdpsnd 通道或音频关闭)\n";
    }

    private void closeAudio() {
        RdpSnd s = rdpSnd;
        rdpSnd = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private void closeRdpDr() {
        RdpDr d = rdpDr;
        rdpDr = null;
        if (d != null) {
            try { d.close(); } catch (Throwable ignored) {}
        }
    }

    private static String hexHead(byte[] b, int off, int n) {
        StringBuilder hx = new StringBuilder();
        int m = Math.min(n, 40);
        for (int i = 0; i < m; i++) hx.append(String.format("%02x", b[off + i] & 0xFF));
        return hx.toString();
    }

    /** 接收 rdpdr 通道数据: 去掉/重组 CHANNEL_PDU_HEADER 后交给 RdpDr 解析。 */
    private void handleRdpdrChannel(Stream s) {
        int len = s.remaining();
        if (len <= 0) return;
        byte[] b = new byte[len];
        System.arraycopy(s.data, s.pos, b, 0, len);
        if (dbgRdpdrRx <= 12) {
            dbgRdpdrRx++;
            log("RDPDR 通道收到 " + len + "B: " + hexHead(b, 0, len));
        }
        // 静态虚拟通道数据一定带 8 字节 CHANNEL_PDU_HEADER(totalLength, flags)。
        // 大包(例如写入文件的 128KB IRP_WRITE)会被拆成很多 1600B 分片: 仅首片带 FIRST(0x01),
        // 中间片 flags=0, 末尾片带 LAST(0x02)。必须按状态机完整重组, 不能按 flags 猜是否有头。
        if (len < 8) {
            logW("RDPDR 通道包过短 len=" + len);
            return;
        }
        int total = Stream.u32(b, 0);
        int flags = Stream.u32(b, 4);
        int chunk = len - 8;
        if ((flags & 0x00000001) != 0) {
            rdpdrIn.reset();
            rdpdrFragActive = true;
        } else if (!rdpdrFragActive) {
            // 少数服务端可能发裸 RDPDR 包(无分片头)
            if (len >= 4) {
                int comp = Stream.u16(b, 0);
                if (comp == 0x4472 || comp == 0x5052) {
                    dispatchRdpdr(b);
                    return;
                }
            }
            logW("RDPDR 收到无 FIRST 的孤立包 len=" + len + " total=" + total
                    + " flags=0x" + Integer.toHexString(flags));
            return;
        }
        if (rdpdrIn.size() + chunk > 8 * 1024 * 1024) {
            rdpdrIn.reset();
            rdpdrFragActive = false;
            logW("RDPDR 分片重组超过 8MB, 丢弃当前包 total=" + total);
            return;
        }
        rdpdrIn.write(b, 8, chunk);
        if ((flags & 0x00000002) == 0) return; // 中间分片, 等后续包
        rdpdrFragActive = false;
        byte[] full = rdpdrIn.toByteArray();
        rdpdrIn.reset();
        dispatchRdpdr(full);
    }

    private void dispatchRdpdr(byte[] packet) {
        RdpDr d = rdpDr;
        if (d == null) {
            logW("RDPDR 未启用, 丢弃 " + (packet == null ? 0 : packet.length) + "B");
            return;
        }
        if (packet != null && packet.length > 0) {
            d.onPacket(packet);
        }
    }

    /** 接收 rdpsnd 通道数据: 去掉/重组 CHANNEL_PDU_HEADER 后交给 RdpSnd 解析播放。 */
    private void handleRdpsndChannel(Stream s) {
        try {
            int len = s.remaining();
            if (len <= 0) return;
            if (len < 8) {
                logW("RDPSND 通道包过短 len=" + len);
                return;
            }
            dbgRdpsndRx++;
            // 静态虚拟通道数据总是带 8 字节 CHANNEL_PDU_HEADER(totalLength, flags);
            // 大音频包(如 32KB Wave2)会被拆成多个包: 只有首包带 FIRST(0x01), 中间包 flags=0,
            // 末包带 LAST(0x02)。不能用 flags 是否含 FIRST/LAST 来判断是否为通道头!
            int total = Stream.u32(s.data, s.pos);
            int flags = Stream.u32(s.data, s.pos + 4);
            int chunk = len - 8;
            if ((flags & 0x00000001) != 0) {
                rdpsndIn.reset();
                rdpsndFragActive = true;
            } else if (!rdpsndFragActive) {
                // 没有收到 FIRST 的孤立包: 仍尝试按单包处理, 但打日志提示
                if (dbgRdpsndLog < 16) {
                    dbgRdpsndLog++;
                    logW("RDPSND 收到无 FIRST 的孤立包 len=" + len + " total=" + total
                            + " flags=0x" + Integer.toHexString(flags));
                }
                return;
            }
            if (dbgRdpsndLog < 12) {
                dbgRdpsndLog++;
                log("RDPSND 通道收到 " + len + "B total=" + total
                        + " flags=0x" + Integer.toHexString(flags) + " chunk=" + chunk);
            }
            rdpsndIn.write(s.data, s.pos + 8, chunk);
            if ((flags & 0x00000002) == 0) return; // 中间分片, 等后续包
            rdpsndFragActive = false;
            byte[] payload = rdpsndIn.toByteArray();
            rdpsndIn.reset();
            RdpSnd snd = rdpSnd;
            if (snd != null) {
                snd.handlePdu(payload);
            } else if (dbgRdpsndLog <= 16) {
                dbgRdpsndLog++;
                log("RDPSND 音频关闭/未初始化, 忽略 " + payload.length + "B PDU type="
                        + (payload.length > 0 ? (payload[0] & 0xFF) : -1));
            }
        } catch (Exception e) {
            logW("RDPSND 通道处理异常: " + e);
        }
    }

    // ---------- clipboard ----------
    /** 剪贴板通道是否就绪 (MONITOR_READY 之后)。 */
    public boolean isClipboardReady() {
        return clipboardEnabled && cliprdrChannelId > 0;
    }

    /** 告知远程电脑: 本机(TV)剪贴板现在有文字, 可以来取 (Windows 随即会发 DATA_REQUEST, 由 onRequestClipboardText 提供内容)。 */
    public void sendLocalClipboardList() {
        if (!isClipboardReady()) return;
        try {
            sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatList(clipLongNames));
            log("剪贴板: 已通知远程本机剪贴板有新文本 (longNames=" + clipLongNames + ")");
        } catch (Throwable ignored) {
        }
    }

    /** 调试辅助: 向 cliprdr 通道发送原始 PDU。 */
    public void sendCliprdrRaw(byte[] pdu) {
        if (cliprdrChannelId > 0 && pdu != null) {
            sendChannelPacket(cliprdrChannelId, pdu);
        }
    }

    private void handleCliprdr(Stream s) {
        try {
            int len = s.remaining();
            if (len <= 0) return;
            dbgCliprdrRx++;
            if (dbgCliprdrRx <= 30) {
                log("剪贴板通道收到 " + len + "B: " + hexHead(s.data, s.pos, len));
            }
            byte[] payload;
            if (len < 8) {
                logW("剪贴板通道包过短 len=" + len);
                return;
            }
            int total = Stream.u32(s.data, s.pos);
            int flags = Stream.u32(s.data, s.pos + 4);
            if ((flags & 0x00000001) != 0) {
                cliprdrIn.reset();
                cliprdrFragActive = true;
            } else if (!cliprdrFragActive) {
                logW("剪贴板收到无 FIRST 的孤立包 len=" + len + " total=" + total
                        + " flags=0x" + Integer.toHexString(flags));
                return;
            }
            if (cliprdrIn.size() + (len - 8) > 16 * 1024 * 1024) {
                cliprdrIn.reset();
                cliprdrFragActive = false;
                logW("剪贴板分片重组超过 16MB, 丢弃当前包 total=" + total);
                return;
            }
            cliprdrIn.write(s.data, s.pos + 8, len - 8);
            if ((flags & 0x00000002) == 0) return; // 等待后续分片
            cliprdrFragActive = false;
            payload = cliprdrIn.toByteArray();
            cliprdrIn.reset();
            handleCliprdrPdu(payload);
        } catch (Exception e) {
            logW("剪贴板通道处理异常: " + e);
        }
    }

    private void handleCliprdrPdu(byte[] payload) {
        int[] h = ClipRdr.parseHeader(payload, 0, payload.length);
        if (h == null) return;
        int msgType = h[0];
        int flags = h[1];
        int dataLen = Math.max(0, Math.min(h[2], payload.length - 8));
        int dataPos = h[3];
        switch (msgType) {
            case ClipRdr.CB_CLIP_CAPS: {
                int serverFlags = ClipRdr.parseServerClipCapsFlags(payload, dataPos, dataLen);
                if (serverFlags >= 0) {
                    clipLongNames = (serverFlags & ClipRdr.CB_USE_LONG_FORMAT_NAMES) != 0;
                    log("剪贴板: 收到服务端能力 flags=0x" + Integer.toHexString(serverFlags)
                            + " longNames=" + clipLongNames);
                }
                break;
            }
            case ClipRdr.CB_MONITOR_READY: {
                clipboardEnabled = true;
                // MS-RDPECLIP 初始化顺序: 收到 CB_MONITOR_READY 后必须回 CB_CLIP_CAPS + CB_FORMAT_LIST,
                // 否则 Windows 服务端不会完成剪贴板初始化, 之后在电脑上复制也不会通知电视。
                sendChannelPacket(cliprdrChannelId, ClipRdr.buildClipCaps(clipLongNames));
                byte[] existing = listener.onRequestClipboardText();
                if (existing != null && existing.length > 2) {
                    sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatList(clipLongNames));
                    log("剪贴板通道就绪: 已回能力与本机现有文本列表 (longNames=" + clipLongNames + ")");
                } else {
                    sendChannelPacket(cliprdrChannelId, ClipRdr.buildEmptyFormatList());
                    log("剪贴板通道就绪: 已回能力与空格式列表 (longNames=" + clipLongNames + ")");
                }
                break;
            }
            case ClipRdr.CB_FORMAT_LIST: {
                boolean hasText = ClipRdr.parseFormatListHasUnicodeText(payload, dataPos, dataLen, clipLongNames);
                if (!hasText) {
                    // 兜底: 若服务端未按协商格式发, 尝试另一种格式解析
                    hasText = ClipRdr.parseFormatListHasUnicodeText(payload, dataPos, dataLen, !clipLongNames);
                }
                sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatListResponse());
                if (hasText) {
                    sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatDataRequest(ClipRdr.CF_UNICODETEXT));
                    log("剪贴板: 远程有新文本, 已请求内容");
                }
                break;
            }
            case ClipRdr.CB_FORMAT_LIST_RESPONSE: {
                log("剪贴板: 收到服务端 FORMAT_LIST_RESPONSE flags=0x" + Integer.toHexString(flags));
                break;
            }
            case ClipRdr.CB_FORMAT_DATA_REQUEST: {
                if (dataLen >= 4) {
                    int formatId = Stream.u32(payload, dataPos);
                    if (formatId == ClipRdr.CF_UNICODETEXT) {
                        byte[] text = listener.onRequestClipboardText();
                        if (text == null || text.length <= 2) {
                            sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatDataFail());
                        } else {
                            sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatDataResponse(text));
                            log("剪贴板: 已发送本机文本给远程 (" + (text.length - 2) / 2 + " 字)");
                        }
                    } else {
                        sendChannelPacket(cliprdrChannelId, ClipRdr.buildFormatDataFail());
                    }
                }
                break;
            }
            case ClipRdr.CB_FORMAT_DATA_RESPONSE: {
                if ((flags & ClipRdr.CB_RESPONSE_OK) == 0) {
                    logW("剪贴板: 远程返回 FAIL");
                    break;
                }
                if (dataLen > 1) {
                    int chars = dataLen / 2;
                    StringBuilder sb = new StringBuilder(chars);
                    for (int i = 0; i < chars; i++) {
                        int c = Stream.u16(payload, dataPos + i * 2);
                        if (c == 0) break;
                        sb.append((char) c);
                    }
                    remoteClipboardText = sb.toString();
                    log("剪贴板: 收到远程文本 " + remoteClipboardText.length() + " 字");
                    listener.onClipboardText(remoteClipboardText);
                }
                break;
            }
            default:
                break;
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
                if (running.get() && bitmapUpdates == 0 && dbgPublishedFrames == 0) {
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
                if (channelId < 0) {
                    handleFastpath();
                } else if (channelId == cliprdrChannelId) {
                    handleCliprdr(s);
                } else if (channelId == rdpdrChannelId && rdpdrChannelId > 0) {
                    handleRdpdrChannel(s);
                } else if (channelId == rdpsndChannelId && rdpsndChannelId > 0) {
                    handleRdpsndChannel(s);
                } else if (channelId == ioChannelId) {
                    Pdu p = parseIoPdu(s);
                    if (p != null) {
                        if (p.secFlagsSet(RdpSec.SEC_LICENSE_PKT)) {
                            handleLicense(p);
                        } else {
                            handleSlowpathPdu(p);
                        }
                    }
                } else if (dbgUnknownChanRx < 8) {
                    dbgUnknownChanRx++;
                    logW("收到未知通道数据 cid=" + channelId + " len=" + h[2]
                            + " head=" + hexHead(lastSdinBody, h[1], h[2]));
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
        closeAudio();
        closeRdpDr();
    }

    public boolean isActive() { return sessionActive; }

    public void setRemoteClipboardText(String text) { remoteClipboardText = text; }
    public String getRemoteClipboardText() { return remoteClipboardText; }
    public int getCliprdrChannelId() { return cliprdrChannelId; }
}
