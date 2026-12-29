package com.literdp.rdp;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * TCP transport with optional TLS upgrade (plain socket -> SSLSocket on the same
 * connection, as RDP requires).
 */
public final class Transport {
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    public volatile boolean tls;

    /** After startTls, returns the SSLSocket (for certificate access). */
    public SSLSocket getSslSocket() {
        return (socket instanceof SSLSocket) ? (SSLSocket) socket : null;
    }

    public void connect(String host, int port, int timeoutMs) throws IOException {
        socket = new Socket();
        // 大接收缓冲: 远程桌面帧数据突发到达, 减少内核/上下文切换
        try { socket.setReceiveBufferSize(512 * 1024); } catch (Exception ignored) {}
        try { socket.setSendBufferSize(64 * 1024); } catch (Exception ignored) {}
        socket.connect(new InetSocketAddress(host, port), timeoutMs);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(0); // blocking reads, watchdog handled via close()
        in = new java.io.BufferedInputStream(socket.getInputStream(), 64 * 1024);
        out = socket.getOutputStream();
    }

    public boolean isTls() { return tls; }

    /** 读超时(毫秒), 0=无限阻塞。握手期设短超时避免"永久卡住"。 */
    public void setReadTimeout(int ms) {
        try {
            socket.setSoTimeout(ms);
        } catch (Exception ignored) {
        }
    }

    /** Wrap the already-connected socket with TLS. */
    public void startTls(boolean trustAll) throws IOException {
        SSLContext ctx;
        try {
            TrustManager tm;
            if (trustAll) {
                tm = new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                };
            } else {
                tm = systemTrustManager();
            }
            ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{tm}, new SecureRandom());
        } catch (Exception e) {
            throw new IOException("TLS init failed: " + e.getMessage(), e);
        }
        SSLSocket ssl = (SSLSocket) ctx.getSocketFactory().createSocket(socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
        // Android 4 devices may lack TLSv1.2 enabled by default; enable it explicitly, keep v1 for old servers
        try {
            ssl.setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1", "TLSv1.1", "SSLv3"});
        } catch (Exception ignored) {}
        ssl.startHandshake();
        socket = ssl;
        in = new java.io.BufferedInputStream(ssl.getInputStream(), 64 * 1024);
        out = ssl.getOutputStream();
        tls = true;
    }

    private static TrustManager systemTrustManager() {
        try {
            javax.net.ssl.TrustManagerFactory f = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
            f.init((java.security.KeyStore) null);
            TrustManager[] tms = f.getTrustManagers();
            if (tms.length > 0) return tms[0];
        } catch (Exception ignored) {}
        return new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
    }

    public synchronized void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
        out.flush();
    }

    public void write(byte[] b) throws IOException { write(b, 0, b.length); }

    /** Blocking read of exactly len bytes. */
    public void readFully(byte[] buf, int off, int len) throws IOException {
        int r = 0;
        while (r < len) {
            int n = in.read(buf, off + r, len - r);
            if (n < 0) throw new IOException("connection closed");
            r += n;
        }
    }

    public byte[] readFully(int len) throws IOException {
        byte[] buf = new byte[len];
        readFully(buf, 0, len);
        return buf;
    }

    public void close() {
        tls = false;
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
    }
}
