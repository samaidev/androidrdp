import com.literdp.rdp.*;

import java.io.*;
import java.net.*;
import java.util.Arrays;
import java.util.Arrays;

/**
 * 模拟 Windows RDP 服务器 (标准 RDP 安全): 完整走 X.224/GCC/MCS/许可/能力协商/画面下发。
 * 用于在 JVM 上端到端验证 LiteRDP 客户端。
 */
public class MockRdpServer {
    public static final int PORT = 13389;
    private final ServerSocket server;
    public volatile boolean clientActive;
    public final StringBuilder trace = new StringBuilder();

    public MockRdpServer() throws IOException {
        server = new ServerSocket(PORT, 5, InetAddress.getByName("127.0.0.1"));
    }

    private void trace(String s) {
        synchronized (trace) {
            trace.append("[MOCK] ").append(s).append('\n');
        }
        System.out.println("[MOCK] " + s);
    }

    public Thread start() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        handle(s);
                    } catch (Throwable e) {
                        if (!server.isClosed()) trace("accept 异常: " + e);
                    }
                }
            }
        }, "mock-rdp-accept");
        t.setDaemon(true);
        t.start();
        return t;
    }

    public void close() {
        try { server.close(); } catch (IOException ignored) {}
    }

    private void handle(final Socket socket) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    socket.setTcpNoDelay(true);
                    serve(socket);
                } catch (Throwable e) {
                    trace("连接处理异常: " + e);
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    e.printStackTrace(new PrintStream(bos));
                    trace(bos.toString());
                } finally {
                    try { socket.close(); } catch (IOException ignored) {}
                }
            }
        }, "mock-rdp-conn");
        t.setDaemon(true);
        t.start();
    }

    private DataInputStream curIn;
    private OutputStream curOut;
    private RdpSec sec;
    private byte[] lastBody;

    // 服务器 RSA 密钥对 (解密客户端 Client Random)
    private final java.security.interfaces.RSAPublicKey pubKey;
    private final java.security.interfaces.RSAPrivateKey privKey;

    {
        java.security.KeyPairGenerator kpg;
        java.security.interfaces.RSAPublicKey pk = null;
        java.security.interfaces.RSAPrivateKey sk = null;
        try {
            kpg = java.security.KeyPairGenerator.getInstance("RSA");
            kpg.initialize(512);
            java.security.KeyPair kp = kpg.generateKeyPair();
            pk = (java.security.interfaces.RSAPublicKey) kp.getPublic();
            sk = (java.security.interfaces.RSAPrivateKey) kp.getPrivate();
        } catch (Exception e) {
            trace("RSA 密钥生成失败: " + e);
        }
        pubKey = pk;
        privKey = sk;
    }

    private void serve(Socket socket) throws Exception {
        curIn = new DataInputStream(socket.getInputStream());
        curOut = socket.getOutputStream();

        // ---- X.224 Connection Request / Confirm ----
        byte[] req = readTpkt();
        trace("收到 X.224 CR (" + req.length + "B)");
        Stream cc = new Stream(32);
        cc.w8(3); cc.w8(0); cc.w16be(4 + 7 + 8);
        cc.w8(6); cc.w8(0xD0); cc.w16be(0); cc.w16be(0); cc.w8(0);
        cc.w8(0x02); cc.w8(0x00); cc.w16be(8); cc.w32(0); // 标准 RDP 安全
        curOut.write(cc.trim());
        curOut.flush();
        trace("已发送 CC, 选择协议=0 (标准RDP安全)");

        // ---- MCS Connect Initial / Response ----
        byte[] ci = readTpkt();
        trace("收到 MCS Connect Initial (" + ci.length + "B)");
        curOut.write(buildMcsConnectResponse());
        curOut.flush();
        trace("已发送 MCS Connect Response");

        // ---- Erect Domain ----
        readTpkt();
        trace("收到 Erect Domain");

        // ---- Attach User ----
        readTpkt();
        Stream aucf = new Stream(16);
        aucf.w8(3); aucf.w8(0); aucf.w16be(4 + 3 + 4);
        aucf.w8(2); aucf.w8(0xF0); aucf.w8(0x80);
        aucf.w8(0x2E); aucf.w8(0x00); aucf.w16be(1004 - 1003);
        curOut.write(aucf.trim());
        curOut.flush();
        trace("已发送 Attach User Confirm (userId=1004)");

        // ---- Channel Join x3 ----
        for (int i = 0; i < 3; i++) {
            byte[] cjr = readTpkt();
            int uid = Stream.u16be(cjr, 4);
            int cid = Stream.u16be(cjr, 6);
            Stream cjcf = new Stream(16);
            cjcf.w8(3); cjcf.w8(0); cjcf.w16be(4 + 3 + 8);
            cjcf.w8(2); cjcf.w8(0xF0); cjcf.w8(0x80);
            cjcf.w8(0x3C); cjcf.w8(0x00); cjcf.w16be(uid - 1003); cjcf.w16be(cid); cjcf.w16be(cid);
            curOut.write(cjcf.trim());
            curOut.flush();
            trace("已发送 Channel Join Confirm cid=" + cid);
        }

        // ---- Client Random (SEC_EXCHANGE) ----
        int[] sd = readSdin();
        trace("客户端通道 " + sd[0] + " 数据 " + lastBody.length + "B, secFlags=0x"
                + Integer.toHexString(Stream.u16(lastBody, 0)));
        if ((Stream.u16(lastBody, 0) & RdpSec.SEC_EXCHANGE_PKT) != 0) {
            int blobLen = Stream.u32(lastBody, 4);
            byte[] blob = new byte[blobLen];
            System.arraycopy(lastBody, 8, blob, 0, Math.min(blobLen, lastBody.length - 8));
            sec = new RdpSec();
            sec.serverMode = true;
            byte[] clientRandom = decryptClientRandom(blob);
            trace("解密 Client Random 成功: " + toHex(Arrays.copyOf(clientRandom, 8)) + "...");
            sec.clientRandom = clientRandom;
            sec.serverRandom = fixedServerRandom;
            sec.encryptionMethod = RdpSec.ENCRYPTION_METHOD_128BIT;
            sec.establishKeys();
            trace("密钥协商完成 (加密已启用)");
        } else {
            trace("意外: 首包不是 SEC_EXCHANGE");
            return;
        }

        // ---- Client Info ----
        sd = readSdin();
        byte[] p = decryptIfEncrypted(lastBody);
        trace("收到 Client Info secFlags=0x" + Integer.toHexString(Stream.u16(p, 0))
                + " (" + p.length + "B)");

        // ---- 许可: 发送 ERROR_ALERT (valid client) ----
        Stream lic = new Stream(16);
        lic.w8(0x08); lic.w8(0x40); // ERROR_ALERT + flags
        lic.w16(12);
        lic.w32(4);  // STATUS_VALID_CLIENT
        lic.w32(0);
        sendEncryptedIo(RdpSec.SEC_LICENSE_PKT | RdpSec.SEC_LICENSE_ENCRYPT_SC, lic.trim());
        trace("已发送许可 ERROR_ALERT");

        // ---- Demand Active ----
        sendDemandActive();
        trace("已发送 Demand Active");

        // ---- 读客户端响应: Confirm Active / Sync / Control / Control / FontList ----
        for (int i = 0; i < 5; i++) {
            sd = readSdin();
            byte[] q = decryptIfEncrypted(lastBody);
            int type = Stream.u16(q, 2) & 0x0F;
            trace("客户端响应 PDU type=0x" + Integer.toHexString(type) + " (" + q.length + "B)"
                    + (type == 0x3 ? " = Confirm Active" : type == 0x13 ? " = Sync"
                    : type == 0x14 ? " = Control" : type == 0x27 ? " = FontList" : ""));
        }

        // ---- Font Map (会话激活) ----
        Stream fm = new Stream(16);
        fm.w16(0); fm.w16(0); fm.w32(0x00000003); fm.w32(0);
        sendEncryptedIo(RdpSec.SEC_ENCRYPT_SC, ioPdu(0x28, fm.trim()));
        trace("已发送 Font Map (会话应激活)");
        clientActive = true;

        // ---- 位图更新 x5 ----
        for (int frame = 0; frame < 5 && clientActive; frame++) {
            Thread.sleep(400);
            sendBitmapUpdate(frame);
        }
        Thread.sleep(2000);
        trace("模拟会话结束 (clientActive=" + clientActive + ")");
    }

    private byte[] decryptIfEncrypted(byte[] raw) {
        int flags = Stream.u16(raw, 0);
        if (sec != null && sec.encryptionMethod != 0 && (flags & RdpSec.SEC_ENCRYPT) != 0) {
            byte[] data = new byte[raw.length - 12];
            System.arraycopy(raw, 12, data, 0, data.length);
            sec.decrypt(data, 0, data.length);
            return data;
        }
        return raw;
    }

    private void sendDemandActive() throws Exception {
        Stream caps = new Stream(2048);
        capHeader(caps, 0x0001, 20); // General
        caps.w16(1); caps.w16(3); caps.w16(0x0200); caps.w16(0); caps.w16(0);
        caps.w16(0); caps.w16(1); caps.w16(0); caps.w16(0); caps.w8(1); caps.w8(1);
        capHeader(caps, 0x0002, 28); // Bitmap
        caps.w16(32); caps.w16(1); caps.w16(1); caps.w16(1);
        caps.w16(1280); caps.w16(720); caps.w16(0); caps.w16(1);
        caps.w16(1); caps.w8(0); caps.w8(0); caps.w16(1); caps.w16(0);
        capHeader(caps, 0x0003, 78); // Order
        caps.zeros(16); caps.w32(0); caps.w16(1); caps.w16(20); caps.w16(0);
        caps.w16(1); caps.w16(0); caps.w16(0x0001);
        caps.zeros(20); caps.w16(0); caps.w16(0); caps.w32(0); caps.w32(230400);
        caps.w16(0); caps.w16(0); caps.w16(0); caps.w16(0);
        capHeader(caps, 0x0004, 44); // BitmapCache
        caps.zeros(24);
        caps.w16(200); caps.w16(800); caps.w16(600); caps.w16(2048); caps.w16(1000); caps.w16(4096);
        capHeader(caps, 0x0008, 10); // Pointer
        caps.w16(1); caps.w16(20); caps.w16(20);
        capHeader(caps, 0x0009, 88); // Input
        caps.w16(0x0040); caps.w16(0); caps.w32(0x0409); caps.w32(4); caps.w32(0); caps.w32(12);
        caps.zeros(64);
        capHeader(caps, 0x000A, 4); // Brush
        caps.w32(1);
        capHeader(caps, 0x000B, 56); // Glyph
        caps.w16(1); caps.w16(0);
        for (int i = 0; i < 10; i++) { caps.w16(4); caps.w16(512); }
        caps.w32(0); caps.w16(1); caps.w16(0); caps.w32(0);
        capHeader(caps, 0x0014, 8); // VirtualChannel
        caps.w32(1); caps.w32(16256);
        byte[] capBytes = caps.trim();

        Stream body = new Stream(capBytes.length + 64);
        body.w32(0x04EF03AC);
        String src = "MOCKSRV";
        body.w16(src.length() * 2 + 2);
        body.writeUtf16Nul(src);
        body.w16(9);
        body.w16(capBytes.length);
        body.writeBytes(capBytes);
        body.w32(0x04EF03AC);
        sendEncryptedIo(0, ioPdu(0x1, body.trim())); // Demand Active 不加密
    }

    private static String toHex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void capHeader(Stream s, int type, int len) {
        s.w16(type);
        s.w16(len + 4);
    }

    private int frame = 0;

    private void sendBitmapUpdate(int f) throws Exception {
        int w = 64, h = 48;
        Stream data = new Stream(18 + w * h * 4);
        data.w16(1); // numRectangles
        data.w16(100); data.w16(100);
        data.w16(100 + w - 1); data.w16(100 + h - 1);
        data.w16(w); data.w16(h);
        data.w16(32); data.w16(0); // 32bpp 未压缩
        data.w16(w * h * 4);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int r = (x * 4 + f * 30) & 0xFF;
                int g = (y * 4) & 0xFF;
                data.w8(0x80); data.w8(g); data.w8(r); data.w8(0);
            }
        }
        Stream upd = new Stream(data.pos + 4);
        upd.w16(0x0001); // UPDATETYPE_BITMAP
        upd.writeBytes(data.data, 0, data.pos);
        sendEncryptedIo(RdpSec.SEC_ENCRYPT_SC, ioPdu(0x7, upd.trim()));
        trace("已发送位图更新 #" + f);
        frame++;
    }

    private byte[] ioPdu(int pduType, byte[] body) {
        int total = 6 + 11 + body.length;
        Stream s = new Stream(total);
        s.w16(total);
        s.w16(pduType | 0x10);
        s.w16(1003);
        s.w32(0x04EF03AC);
        s.w8(0);
        s.w16(body.length);
        s.w8(pduType == 0x7 ? 0x02 : pduType); // 更新类 PDU 的 pduType2=TS_UPDATE(2)
        s.w16(0);
        s.writeBytes(body);
        return s.trim();
    }

    private void sendEncryptedIo(int secFlags, byte[] pdu) throws Exception {
        Stream s = new Stream(pdu.length + 16);
        boolean enc = sec != null && sec.encryptionMethod != 0 && (secFlags & RdpSec.SEC_ENCRYPT_SC) != 0;
        if (enc) {
            secFlags |= RdpSec.SEC_ENCRYPT;
            s.w16(secFlags); s.w16(0);
            byte[] mac = sec.macSignature(sec.signKey(), pdu, 0, pdu.length);
            s.writeBytes(mac);
            byte[] data = pdu.clone();
            sec.encrypt(data, 0, data.length);
            s.writeBytes(data);
        } else {
            s.w16(secFlags); s.w16(0);
            s.writeBytes(pdu);
        }
        sendSdin(1003, s.trim());
    }

    private void sendSdin(int channelId, byte[] data) throws Exception {
        Stream s = new Stream(data.length + 32);
        int perLenLen = (data.length < 128) ? 1 : 2;
        int total = data.length + perLenLen + 13;
        s.w8(3); s.w8(0); s.w16be(total);
        s.w8(2); s.w8(0xF0); s.w8(0x80);
        s.w8(0x68);
        s.w16be(1004 - 1003);
        s.w16be(channelId);
        s.w8(0x70);
        if (data.length < 128) s.w8(data.length);
        else { s.w8(0x80 | ((data.length >> 8) & 0x7F)); s.w8(data.length & 0xFF); }
        s.writeBytes(data);
        curOut.write(s.trim());
        curOut.flush();
    }

    // ---------- GCC ----------

    private final byte[] fixedServerRandom = new byte[32];

    {
        new java.security.SecureRandom().nextBytes(fixedServerRandom);
    }

    private byte[] buildMcsConnectResponse() throws Exception {
        byte[] gcc = buildServerGcc();
        // GCC Conference Create Response
        Stream userData = new Stream(gcc.length + 16);
        userData.w8(0); userData.w8(0); userData.w8(1);
        userData.writeBytes("McDn".getBytes("ISO-8859-1"));
        userData.w16(gcc.length);
        userData.writeBytes(gcc);
        byte[] udBytes = userData.trim();

        // MCS CR: [7F 66] result(enumerated) calledConnectId(int) domainParams(Seq) userData(OCTET STRING)
        int[] vals = {1000, 100, 100, 1, 0, 1, 0xFFFF, 2};
        Stream dpSeq = new Stream(48);
        for (int v : vals) berWriteInt(dpSeq, v);
        byte[] dpBytes = dpSeq.trim();

        Stream inner = new Stream(udBytes.length + dpBytes.length + 32);
        inner.w8(0x0A); inner.w8(1); inner.w8(0);           // result=0
        inner.w8(0x02); inner.w8(1); inner.w8(1);           // calledConnectId=1
        Ber.writeHeader(inner, Ber.TAG_SEQUENCE, dpBytes.length);
        inner.writeBytes(dpBytes);
        Ber.writeHeader(inner, Ber.TAG_OCTET_STRING, udBytes.length);
        inner.writeBytes(udBytes);
        byte[] innerBytes = inner.trim();

        Stream s = new Stream(innerBytes.length + 32);
        int li = 2 + berLenSize(innerBytes.length) + innerBytes.length;
        s.w8(3); s.w8(0); s.w16be(4 + 3 + li);   // TPKT + X224 DT + MCS CR
        s.w8(2); s.w8(0xF0); s.w8(0x80);         // X224 DT
        s.w8(0x7F); s.w8(0x66);
        Ber.writeLength(s, innerBytes.length);
        s.writeBytes(innerBytes);
        return s.trim();
    }

    private byte[] buildServerGcc() throws Exception {
        Stream s = new Stream(256);
        s.w16(0x0C01); s.w16(16); // SC_CORE
        s.w32(0x00080004); s.w32(0x00000003); s.w32(0);
        byte[] cert = buildServerCert();
        s.w16(0x0C02); s.w16(12 + 32 + 4 + cert.length); // SC_SECURITY
        s.w32(RdpSec.ENCRYPTION_METHOD_128BIT); s.w32(2);
        s.writeBytes(fixedServerRandom);
        s.w32(cert.length);
        s.writeBytes(cert);
        s.w16(0x0C03); s.w16(20); // SC_NET
        s.w16(1003); s.w16(1);
        byte[] nm = new byte[8];
        System.arraycopy("cliprdr".getBytes("ISO-8859-1"), 0, nm, 0, 7);
        s.writeBytes(nm);
        s.w32(0xC0000000);
        return s.trim();
    }

    private byte[] buildServerCert() {
        Stream s = new Stream(128);
        s.w32(2); s.w32(1); s.w32(1);
        int keyLen = 64; // 512-bit
        byte[] modulus = pubKey.getModulus().toByteArray(); // BE
        byte[] modLE = new byte[keyLen];
        int copy = Math.min(modulus.length, keyLen);
        int start = (modulus.length > 1 && modulus[0] == 0) ? 1 : 0;
        // 取 modulus 的低 keyLen 字节, 转小端
        for (int i = 0; i < copy; i++) {
            modLE[i] = modulus[modulus.length - 1 - i];
        }
        int exp = pubKey.getPublicExponent().intValue();
        s.w16(0x000B); s.w16(16 + keyLen);
        s.w32be(0x52534131); // RSA1
        s.w32(keyLen); s.w32(512); s.w32(keyLen - 1);
        s.w8(exp & 0xFF); s.w8((exp >> 8) & 0xFF); s.w8((exp >> 16) & 0xFF); s.w8((exp >> 24) & 0xFF);
        s.writeBytes(modLE);
        s.w16(0x0008); s.w16(8);
        s.zeros(8);
        return s.trim();
    }

    /** 用私钥解密客户端 RSA blob, 返回 32 字节 clientRandom。 */
    private byte[] decryptClientRandom(byte[] blob) {
        java.math.BigInteger v = new java.math.BigInteger(1, reverse(blob));
        java.math.BigInteger m = v.modPow(privKey.getPrivateExponent(), pubKey.getModulus());
        byte[] be = m.toByteArray();
        int start = (be.length > 1 && be[0] == 0) ? 1 : 0;
        int blen = be.length - start;
        byte[] out = new byte[32];
        for (int i = 0; i < blen && i < out.length; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    private static byte[] reverse(byte[] d) {
        byte[] out = new byte[d.length];
        for (int i = 0; i < d.length; i++) out[i] = d[d.length - 1 - i];
        return out;
    }

    private static int berLenSize(int len) {
        if (len < 0x80) return 1;
        if (len < 0x100) return 2;
        return 3;
    }

    private static void berWriteInt(Stream s, int v) {
        if (v < 0x80) { Ber.writeHeader(s, 0x02, 1); s.w8(v); }
        else if (v < 0x100) { Ber.writeHeader(s, 0x02, 2); s.w16be(v); }
        else { Ber.writeHeader(s, 0x02, 3); s.w24(v); }
    }

    // ---------- 读 ----------

    private byte[] readTpkt() throws Exception {
        byte[] h = new byte[4];
        curIn.readFully(h);
        if ((h[0] & 0xFF) != 3) throw new IllegalStateException("TPKT 版本错误: " + h[0]);
        int len = Stream.u16be(h, 2) - 4;
        byte[] body = new byte[len];
        curIn.readFully(body);
        return body;
    }

    private int[] readSdin() throws Exception {
        byte[] body = readTpkt();
        int p = 3;
        if ((body[3] & 0xFF) != 0x64) throw new IllegalStateException("非 SDRQ: 0x"
                + Integer.toHexString(body[0] & 0xFF));
        int uid = Stream.u16be(body, p + 1);
        int cid = Stream.u16be(body, p + 3);
        int q = p + 6;
        int len = body[q] & 0xFF;
        int dp = q + 1;
        if ((len & 0x80) != 0) {
            len = ((len & 0x7F) << 8) | (body[q + 1] & 0xFF);
            dp = q + 2;
        }
        lastBody = new byte[len];
        System.arraycopy(body, dp, lastBody, 0, len);
        return new int[]{uid, cid, len};
    }
}
