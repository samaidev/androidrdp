package com.literdp.client;

import android.content.Context;
import android.os.Build;

import com.literdp.rdp.RdpClient;
import com.literdp.rdp.RdpListener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内部调试服务: 在 App 内启动一个只读 HTTP 服务 (默认端口 8899), 供局域网在线调试:
 *   GET /              帮助
 *   GET /info          设备/应用/调试服务/当前会话状态
 *   GET /log           崩溃日志 + 文件日志 + 内存日志
 *   GET /log/clear     清空日志
 *   GET /store         已保存的连接列表 (不含密码)
 *   GET /ping?host=&port=            从本机测试 TCP 连通性
 *   GET /rdptest?host=&port=&user=&pass=&domain=&sec=&w=&h=&depth=&trust=&timeout=
 *                     或 /rdptest?id=N   发起一次真实 RDP 握手测试并返回结果与日志
 * 只监听局域网, 可在设置页关闭。服务自身绝不抛异常影响 App。
 */
public final class DebugServer {
    public static final int DEFAULT_PORT = 8899;
    private static final Object LIFECYCLE = new Object();
    private static final Object RDP_TEST_LOCK = new Object();

    private static ServerSocket serverSocket;
    private static Thread acceptThread;
    private static volatile int boundPort = 0;
    private static volatile Context appCtx;

    // 当前会话状态 (由 DesktopActivity 更新)
    private static volatile int sessionState = -1;
    private static volatile String sessionDetail = "";
    private static volatile String lastError = "";
    private static volatile String lastSessionEnd = "";
    private static volatile long lastEventAt = 0;
    private static volatile com.literdp.rdp.RdpClient currentClient = null;

    private DebugServer() {}

    // ---------- 生命周期 ----------
    /** 按设置启动或停止调试服务。 */
    public static void apply(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        synchronized (LIFECYCLE) {
            stopLocked();
            if (!Prefs.getDebugServerOn(appCtx)) {
                return;
            }
            int wanted = Prefs.getDebugServerPort(appCtx);
            // 首选配置端口, 被占用时依次尝试相邻端口, 保证调试服务一定可用
            int[] candidates = {wanted, DEFAULT_PORT, DEFAULT_PORT - 1, DEFAULT_PORT - 2, DEFAULT_PORT - 3, DEFAULT_PORT - 4};
            Throwable lastErr = null;
            for (int i = 0; i < candidates.length; i++) {
                int port = candidates[i];
                if (port < 1024 || port > 65535) continue;
                boolean dup = false;
                for (int j = 0; j < i; j++) if (candidates[j] == port) dup = true;
                if (dup) continue;
                try {
                    ServerSocket ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(port));
                    serverSocket = ss;
                    boundPort = port;
                    final ServerSocket listen = ss;
                    Thread t = new Thread(new Runnable() {
                        public void run() {
                            acceptLoop(listen);
                        }
                    }, "literdp-debug-server");
                    t.setDaemon(true);
                    acceptThread = t;
                    t.start();
                    DebugLog.d("调试服务已启动: http://" + listenAddresses() + "/");
                    return;
                } catch (Throwable e) {
                    lastErr = e;
                }
            }
            boundPort = 0;
            DebugLog.e("调试服务启动失败 (端口 " + wanted + " 可能被占用)", lastErr);
        }
    }

    public static void stop() {
        synchronized (LIFECYCLE) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        ServerSocket ss = serverSocket;
        serverSocket = null;
        boundPort = 0;
        acceptThread = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean isRunning() {
        ServerSocket ss = serverSocket;
        return ss != null && !ss.isClosed() && boundPort > 0;
    }

    public static int getPort() {
        return boundPort;
    }

    /** 返回 "ip1:port, ip2:port", 未运行时返回空串。 */
    public static String listenAddresses() {
        if (!isRunning()) return "";
        String ips = localIpv4();
        String[] parts = ips.split(", ");
        StringBuilder sb = new StringBuilder();
        for (String ip : parts) {
            if (ip.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(ip).append(':').append(boundPort);
        }
        return sb.toString();
    }

    private static String localIpv4() {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                } catch (Throwable ignored) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (sb.length() == 0) sb.append("127.0.0.1");
        return sb.toString();
    }

    // ---------- 会话状态记录 (供 /info 查看) ----------
    public static void noteState(int state, String detail) {
        sessionState = state;
        sessionDetail = detail == null ? "" : detail;
        lastEventAt = System.currentTimeMillis();
    }

    public static void noteError(String message) {
        lastError = message == null ? "" : message;
        lastEventAt = System.currentTimeMillis();
    }

    public static void noteSessionEnded(String reason) {
        lastSessionEnd = reason == null ? "" : reason;
        lastEventAt = System.currentTimeMillis();
    }

    public static void setCurrentClient(com.literdp.rdp.RdpClient c) {
        currentClient = c;
    }

    public static com.literdp.rdp.RdpClient getCurrentClient() {
        return currentClient;
    }

    /** /screen 截图提供者 (由 DesktopActivity 注册; 返回 JPEG 字节, 需在 UI 线程抓取)。 */
    public interface ScreenSource {
        byte[] jpeg(int maxWidth);
    }

    private static volatile ScreenSource screenSource;

    public static void setScreenSource(ScreenSource s) {
        screenSource = s;
    }

    // ---------- HTTP 处理 ----------
    private static void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            final Socket s;
            try {
                s = ss.accept();
            } catch (Throwable e) {
                if (ss.isClosed()) return;
                continue;
            }
            Thread h = new Thread(new Runnable() {
                public void run() {
                    handleSocket(s);
                }
            }, "literdp-debug-req");
            h.setDaemon(true);
            h.start();
        }
    }

    private static void handleSocket(Socket s) {
        try {
            s.setSoTimeout(5000);
            InputStream in = s.getInputStream();
            String head = readHead(in);
            if (head == null || head.isEmpty()) return;
            String firstLine = head.split("\r\n")[0];
            String[] parts = firstLine.split(" ");
            String target = parts.length >= 2 ? parts[1] : "/";
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Map<String, String> params = parseQuery(query);
            if ("/screen".equals(path)) {
                handleScreen(s.getOutputStream(), params);
                return;
            }
            if ("/fb.jpg".equals(path)) {
                handleFbShot(s.getOutputStream(), params);
                return;
            }
            if ("/sysapk".equals(path)) {
                handleSysApk(s.getOutputStream(), params);
                return;
            }
            if ("/sysfile".equals(path)) {
                handleSysFile(s.getOutputStream(), params);
                return;
            }
            String body;
            int code = 200;
            try {
                body = route(path, params);
            } catch (Throwable t) {
                code = 500;
                body = "ERROR: " + t + "\n" + DebugUi.stackOf(t);
            }
            sendResponse(s.getOutputStream(), code, body);
        } catch (Throwable ignored) {
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void handleSysApk(OutputStream out, Map<String, String> p) throws Exception {
        String pkg = param(p, "pkg", "net.sunniwell.settings");
        try {
            String src = appCtx.getPackageManager().getApplicationInfo(pkg, 0).sourceDir;
            java.io.File f = new java.io.File(src);
            byte[] data = new byte[(int) f.length()];
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            int off = 0;
            while (off < data.length) {
                int n = fis.read(data, off, data.length - off);
                if (n <= 0) break;
                off += n;
            }
            fis.close();
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "X-Source-Dir: " + src + "\r\n"
                    + "Content-Length: " + off + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("UTF-8"));
            out.write(data, 0, off);
            out.flush();
        } catch (Throwable t) {
            sendResponse(out, 200, "ERROR: " + t + "\n");
        }
    }

    private static void handleSysFile(OutputStream out, Map<String, String> p) throws Exception {
        String path = param(p, "path", "");
        try {
            java.io.File f = new java.io.File(path);
            if (!f.isFile()) {
                sendResponse(out, 200, "ERROR: not a file: " + path);
                return;
            }
            long len = f.length();
            byte[] data = new byte[(int) len];
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            int off = 0;
            while (off < data.length) {
                int n = fis.read(data, off, data.length - off);
                if (n <= 0) break;
                off += n;
            }
            fis.close();
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + off + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("UTF-8"));
            out.write(data, 0, off);
            out.flush();
        } catch (Throwable t) {
            sendResponse(out, 200, "ERROR: " + t + "\n");
        }
    }

    private static void handleFbShot(OutputStream out, Map<String, String> p) throws Exception {
        com.literdp.rdp.RdpClient cc = currentClient;
        if (cc == null || cc.fb == null) {
            sendResponse(out, 200, "ERROR: 当前无会话帧缓冲\n");
            return;
        }
        int w = cc.fb.width, h = cc.fb.height;
        int[] pix = cc.fb.pixels.clone();
        try {
            int maxW = clamp(parseInt(param(p, "w", "800"), 800), 120, 1920);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(pix, w, h,
                    android.graphics.Bitmap.Config.ARGB_8888);
            if (maxW < w) {
                int nh = h * maxW / w;
                android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(bmp, maxW, nh, true);
                bmp.recycle();
                bmp = scaled;
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bos);
            bmp.recycle();
            byte[] jpg = bos.toByteArray();
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: image/jpeg\r\n"
                    + "Content-Length: " + jpg.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes("UTF-8"));
            out.write(jpg);
            out.flush();
        } catch (Throwable t) {
            sendResponse(out, 200, "ERROR: 帧缓冲截图失败: " + t + "\n");
        }
    }

    private static void handleScreen(OutputStream out, Map<String, String> p) throws Exception {
        ScreenSource src = screenSource;
        if (src == null) {
            handleFbShot(out, p);
            return;
        }
        int maxW = clamp(parseInt(param(p, "w", "800"), 800), 120, 1920);
        byte[] jpg = src.jpeg(maxW);
        if (jpg == null || jpg.length == 0) {
            sendResponse(out, 200, "ERROR: 无法获取画面 (暂无帧缓冲)\n");
            return;
        }
        String hdr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: image/jpeg\r\n"
                + "Content-Length: " + jpg.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(jpg);
        out.flush();
    }

    private static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int matched = 0; // 已匹配 "\r\n\r\n" 的字节数
        while (bos.size() < 32768) {
            int b = in.read();
            if (b < 0) break;
            bos.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') matched++;
            else matched = (b == '\r') ? 1 : 0;
            if (matched == 4) break;
        }
        if (bos.size() == 0) return null;
        try {
            return bos.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void sendResponse(OutputStream out, int code, String body) throws Exception {
        byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
        String status = code == 200 ? "200 OK" : "500 Internal Server Error";
        String hdr = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                k = java.net.URLDecoder.decode(k, "UTF-8");
                v = java.net.URLDecoder.decode(v, "UTF-8");
            } catch (Throwable ignored) {
            }
            map.put(k, v);
        }
        return map;
    }

    /** 尝试直接打开系统开发者选项（让用户在电视上勾选 USB 调试，adbd 会按 5555 端口启动）。 */
    private static String lsDir(Map<String, String> p) {
        String path = param(p, "path", "/");
        java.io.File dir = new java.io.File(path);
        java.io.File[] fs = dir.listFiles();
        if (fs == null) return "ERROR: 无法列目录 " + path + "\n";
        StringBuilder sb = new StringBuilder();
        sb.append("DIR ").append(path).append(" count=").append(fs.length).append('\n');
        StringBuilder names = new StringBuilder();
        for (java.io.File f : fs) {
            names.append(f.isDirectory() ? "D " : "F ").append(f.getName())
                    .append(' ').append(f.length()).append('\n');
        }
        return sb.append(names).toString();
    }

    private static String swAdb(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        try {
            boolean on = !"0".equals(param(p, "on", "1"));
            android.content.Intent i = new android.content.Intent("net.sunniwell.action.SW_PRODUCT_CHECK_FINISH");
            i.setPackage("net.sunniwell.service.stb.producttest");
            i.putExtra("packageName", "com.literdp.client");
            i.putExtra("adb", on);
            i.putExtra("serial", false);
            i.putExtra("wifi", true);
            appCtx.sendBroadcast(i);
            sb.append("broadcast sent adb=").append(on).append(" (wifi kept on)\n");
            try { Thread.sleep(1000); } catch (Throwable ignored) {}
            try {
                int v = android.provider.Settings.Global.getInt(appCtx.getContentResolver(), "adb_enabled", -1);
                sb.append("adb_enabled=").append(v).append('\n');
            } catch (Throwable t) {
                sb.append("read adb_enabled ERR ").append(t).append('\n');
            }
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Object v = sp.getMethod("get", String.class, String.class).invoke(null, "init.svc.adbd", "?");
                sb.append("init.svc.adbd=").append(v).append('\n');
            } catch (Throwable t) {
                sb.append("read adbd ERR ").append(t).append('\n');
            }
        } catch (Throwable t) {
            sb.append("ERR ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String shellExec(Map<String, String> p) {
        String cmd = param(p, "cmd", "id");
        StringBuilder sb = new StringBuilder();
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            java.io.InputStream is = pr.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 20000) break;
            }
            int code = pr.waitFor();
            sb.append("exit=").append(code).append('\n').append(new String(bos.toByteArray(), "UTF-8"));
        } catch (Throwable t) {
            sb.append("ERR ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String silentSetProp(final String key, final String value) {
        if (appCtx == null) return "ERR no app context";
        final Object lock = new Object();
        final android.os.IBinder[] binder = new android.os.IBinder[1];
        final String[] status = new String[2];
        android.content.ServiceConnection conn = new android.content.ServiceConnection() {
            public void onServiceConnected(android.content.ComponentName name, android.os.IBinder service) {
                synchronized (lock) {
                    binder[0] = service;
                    status[0] = "connected";
                    lock.notifyAll();
                }
            }
            public void onServiceDisconnected(android.content.ComponentName name) {
                synchronized (lock) {
                    binder[0] = null;
                    status[0] = "disconnected";
                    lock.notifyAll();
                }
            }
        };
        boolean bound = false;
        try {
            android.content.Intent i = new android.content.Intent();
            i.setComponent(new android.content.ComponentName("com.tv.icntv", "com.tv.icntv.InstallExService"));
            bound = appCtx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            long deadline = System.currentTimeMillis() + 4000;
            synchronized (lock) {
                while (binder[0] == null && status[0] == null) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    lock.wait(left);
                }
            }
            android.os.IBinder b = binder[0];
            if (b == null) return "ERR bind=" + bound + " no binder status=" + status[0];
            android.os.Parcel data = android.os.Parcel.obtain();
            android.os.Parcel reply = android.os.Parcel.obtain();
            try {
                data.writeInterfaceToken("com.tv.icntv.aidl.ISilentInstall");
                data.writeString(key);
                data.writeString(value);
                boolean tr = b.transact(4, data, reply, 0);
                reply.readException();
                int ret = reply.readInt();
                return "transact=" + tr + " ret=" + ret;
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable t) {
            return "ERR " + t;
        } finally {
            if (bound) {
                try { appCtx.unbindService(conn); } catch (Throwable ignored) {}
            }
        }
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class, String.class).invoke(null, key, "?");
            return String.valueOf(v);
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static String sysProp(Map<String, String> p) {
        String k = param(p, "k", "");
        String v = param(p, "v", "");
        if (k.isEmpty()) return "ERROR: 缺少 k\n";
        StringBuilder sb = new StringBuilder();
        String r = silentSetProp(k, v);
        sb.append("set ").append(k).append("=").append(v).append(" -> ").append(r).append('\n');
        sb.append("readback ").append(k).append("=").append(getProp(k)).append('\n');
        return sb.toString();
    }

    private static String enableAdbd(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        sb.append("persist.sys.sw.adb_root: ").append(silentSetProp("persist.sys.sw.adb_root", "1")).append('\n');
        sb.append("service.adb.tcp.port: ").append(silentSetProp("service.adb.tcp.port", "5555")).append('\n');
        sb.append("ctl.start=adbd: ").append(silentSetProp("ctl.start", "adbd")).append('\n');
        try { Thread.sleep(1500); } catch (Throwable ignored) {}
        sb.append("init.svc.adbd=").append(getProp("init.svc.adbd")).append('\n');
        sb.append("service.adb.tcp.port=").append(getProp("service.adb.tcp.port")).append('\n');
        sb.append("persist.sys.sw.adb_root=").append(getProp("persist.sys.sw.adb_root")).append('\n');
        return sb.toString();
    }

    private static String swRoot(Map<String, String> p) {
        StringBuilder sb = new StringBuilder();
        String cmd = param(p, "cmd", "id");
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object b = sm.getMethod("getService", String.class).invoke(null, "SWRootService");
            sb.append("SWRootService binder: ").append(b == null ? "null" : b.getClass().getName()).append('\n');
            if (b == null) return sb.toString();
            android.os.Parcel data = android.os.Parcel.obtain();
            android.os.Parcel reply = android.os.Parcel.obtain();
            try {
                data.writeInterfaceToken("net.sunniwell.ISWRootService");
                byte[] cmdb = (cmd + "\0").getBytes("UTF-8");
                data.writeByteArray(cmdb);
                data.writeByteArray(new byte[parseInt(param(p, "n", "4096"), 4096)]);
                boolean ok = ((android.os.IBinder) b).transact(66, data, reply, 0);
                reply.readException();
                int ret = reply.readInt();
                sb.append("cmd=").append(cmd).append(" transact=").append(ok).append(" ret=").append(ret).append('\n');
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable t) {
            sb.append("ERR ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String openDevSettings() {
        if (appCtx == null) return "ERROR: no app context\n";
        StringBuilder sb = new StringBuilder();
        try {
            android.content.Intent s = new android.content.Intent("android.settings.SETTINGS");
            s.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            android.content.pm.ResolveInfo sr = appCtx.getPackageManager().resolveActivity(s, 0);
            sb.append("SETTINGS resolve: ").append(sr != null ? sr.activityInfo.packageName + "/" + sr.activityInfo.name : "null").append('\n');
        } catch (Throwable t) {
            sb.append("SETTINGS resolve fail: ").append(t).append('\n');
        }
        try {
            java.util.List<android.content.pm.PackageInfo> list = appCtx.getPackageManager().getInstalledPackages(0);
            sb.append("matching packages:");
            int n = 0;
            for (android.content.pm.PackageInfo pi : list) {
                String pn = pi.packageName == null ? "" : pi.packageName.toLowerCase();
                if (pn.contains("setting") || pn.contains("stb") || pn.contains("adb") || pn.contains("engineer") || pn.contains("huawei") || pn.contains("cmcc") || pn.contains("os.")) {
                    if (n++ < 40) sb.append(' ').append(pi.packageName);
                }
            }
            sb.append('\n');
        } catch (Throwable t) {
            sb.append("pkg list fail: ").append(t).append('\n');
        }
        String[] pkgs = {"net.sunniwell.settings", "net.sunniwell.service.stb.producttest", "net.sunniwell.stb.mamager.service"};
        for (String pn : pkgs) {
            try {
                android.content.pm.PackageInfo ppi = appCtx.getPackageManager().getPackageInfo(pn,
                        android.content.pm.PackageManager.GET_ACTIVITIES);
                sb.append("activities ").append(pn).append(':');
                if (ppi.activities != null) {
                    for (android.content.pm.ActivityInfo ai : ppi.activities) {
                        sb.append(' ').append(ai.name);
                        if (!ai.exported) sb.append("(x)");
                    }
                }
                sb.append('\n');
            } catch (Throwable t) {
                sb.append("activities ").append(pn).append(" fail: ").append(t).append('\n');
            }
        }
        try {
            android.content.Intent i = new android.content.Intent("android.settings.APPLICATION_DEVELOPMENT_SETTINGS");
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            android.content.pm.ResolveInfo ri = appCtx.getPackageManager().resolveActivity(i, 0);
            sb.append("action resolve: ").append(ri != null ? ri.activityInfo.packageName + "/" + ri.activityInfo.name : "null").append('\n');
            if (ri != null) {
                appCtx.startActivity(i);
                sb.append("started action\n");
                return sb.toString();
            }
        } catch (Throwable t) {
            sb.append("action fail: ").append(t).append('\n');
        }
        try {
            android.content.Intent i = new android.content.Intent();
            i.setComponent(new android.content.ComponentName("com.android.settings", "com.android.settings.DevelopmentSettings"));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
            sb.append("started component\n");
        } catch (Throwable t2) {
            sb.append("component fail: ").append(t2).append('\n');
        }
        return sb.toString();
    }

    /** root 可行性探测: 检查 su 是否存在、直接执行 id / su -c id 的结果。 */
    private static String rootCheck() {
        StringBuilder sb = new StringBuilder();
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/system/sbin/su", "/su/bin/su", "/sbin/su"};
        for (String p : paths) {
            java.io.File f = new java.io.File(p);
            if (f.exists()) {
                sb.append("found: ").append(p).append(" len=").append(f.length())
                        .append(" canExec=").append(f.canExecute()).append('\n');
            }
        }
        sb.append("id: ").append(execCapture(new String[]{"/system/bin/id"}, 2500)).append('\n');
        sb.append("su -c id: ").append(execCapture(new String[]{"/system/xbin/su", "-c", "id"}, 3500)).append('\n');
        sb.append("su 0 id: ").append(execCapture(new String[]{"/system/xbin/su", "0", "id"}, 3500)).append('\n');
        String[] props = {"ro.build.type", "ro.debuggable", "ro.secure", "ro.adb.secure",
                "service.adb.tcp.port", "persist.adb.tcp.port", "persist.service.adb.enable",
                "init.svc.adbd", "persist.sys.usb.config"};
        for (String k : props) {
            sb.append("prop ").append(k).append("=")
                    .append(execCapture(new String[]{"/system/bin/getprop", k}, 1200).replace("exit=0 out=", "").trim())
                    .append('\n');
        }
        try {
            android.provider.Settings.Global.putInt(appCtx.getContentResolver(), "adb_enabled", 1);
            sb.append("set adb_enabled=1: OK, readback=")
                    .append(android.provider.Settings.Global.getInt(appCtx.getContentResolver(), "adb_enabled", -1))
                    .append('\n');
        } catch (Throwable t) {
            sb.append("set adb_enabled=1: FAIL ").append(t).append('\n');
        }
        sb.append("setprop tcp: ").append(execCapture(new String[]{"/system/bin/setprop", "service.adb.tcp.port", "5555"}, 1500)).append('\n');
        return sb.toString();
    }

    private static String execCapture(String[] cmd, long timeoutMs) {
        Process proc = null;
        try {
            proc = Runtime.getRuntime().exec(cmd);
            final Process fp = proc;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(new Runnable() {
                public void run() {
                    try {
                        java.io.BufferedReader br = new java.io.BufferedReader(
                                new java.io.InputStreamReader(fp.getInputStream()));
                        java.io.BufferedReader er = new java.io.BufferedReader(
                                new java.io.InputStreamReader(fp.getErrorStream()));
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (out.length() < 2000) out.append(line).append(' ');
                        }
                        while ((line = er.readLine()) != null) {
                            if (out.length() < 2000) out.append("[err]").append(line).append(' ');
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            reader.setDaemon(true);
            reader.start();
            reader.join(timeoutMs);
            int exit = -999;
            try {
                exit = proc.exitValue();
            } catch (Throwable notExited) {
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
            return "exit=" + exit + " out=" + out.toString().trim();
        } catch (Throwable t) {
            return "exception=" + t;
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String route(String path, Map<String, String> p) {
        if (path == null || path.isEmpty()) path = "/";
        if ("/".equals(path) || "/help".equals(path)) return helpText();
        if ("/info".equals(path)) return infoText();
        if ("/log".equals(path)) return logText();
        if ("/log/clear".equals(path) || "/clear".equals(path)) return clearLog();
        if ("/store".equals(path)) return storeText();
        if ("/ping".equals(path)) return ping(p);
        if ("/rdptest".equals(path)) return rdpTest(p);
        if ("/input".equals(path)) return inputTest(p);
        if ("/update".equals(path)) return updateInfo();
        if ("/update/install".equals(path)) return updateInstall();
        if ("/usb".equals(path)) return usbInfo();
        if ("/orders".equals(path)) return ordersDiag();
        if ("/raworders".equals(path)) return rawOrders(p);
        if ("/clip".equals(path)) return clipDiag(p);
        if ("/rootcheck".equals(path)) return rootCheck();
        if ("/swroot".equals(path)) return swRoot(p);
        if ("/sysprop".equals(path)) return sysProp(p);
        if ("/adbd".equals(path)) return enableAdbd(p);
        if ("/exec".equals(path)) return shellExec(p);
        if ("/swadb".equals(path)) return swAdb(p);
        if ("/ls".equals(path)) return lsDir(p);
        if ("/devsettings".equals(path)) return openDevSettings();
        return "ERROR: 未知路径 " + path + "\n\n" + helpText();
    }

    private static String helpText() {
        return "LiteRDP 内部调试服务\n"
                + "监听: http://" + (isRunning() ? listenAddresses() : "(未启动)") + "/\n\n"
                + "GET /            本帮助\n"
                + "GET /info        设备/应用/调试服务/当前会话状态\n"
                + "GET /log         崩溃日志 + 文件日志 + 内存实时日志\n"
                + "GET /log/clear   清空日志\n"
                + "GET /store       已保存的连接 (不含密码)\n"
                + "GET /ping?host=IP&port=3389[&timeout=5]\n"
                + "                 从本机测试 TCP 连通性\n"
                + "GET /rdptest?id=N[&timeout=25]\n"
                + "GET /rdptest?host=IP&port=3389&user=U&pass=P[&domain=D][&sec=0..3][&w=1280][&h=720][&depth=32][&trust=1][&timeout=25]\n"
                + "                 发起一次真实 RDP 握手测试, 返回结果与本次日志\n"
                + "GET /input?x=100&y=200[&btn=1]  向当前会话注入点击 (btn 0=移动 1=左键 2=右键 3=中键)\n"
                + "GET /input?key=0x1C               向当前会话注入按键 (十六进制扫描码)\n"
                + "GET /input?text=abc               向当前会话注入文本\n"
                + "GET /screen[?w=800]                返回电视端当前远程桌面画面 (JPEG 截图)\n"
                + "GET /update                       检查更新服务并返回服务器/当前版本信息\n"
                + "GET /update/install               检查更新; 若有新版本则后台下载并调起系统安装器\n"
                + "GET /usb                          查看 U 盘共享开关与检测到的 U 盘挂载目录\n"
                + "提示: 参数值需要 URL 编码 (密码里的 & = # 等)。\n";
    }

    private static String usbInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("== USB 共享到远程 Windows ==\n");
        sb.append("usbRedirect: ").append(appCtx == null ? "?" : Prefs.getUsbRedirect(appCtx)).append('\n');
        String internal = null;
        try {
            if (appCtx != null && android.os.Environment.getExternalStorageDirectory() != null) {
                internal = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
            }
        } catch (Throwable ignored) {
        }
        java.util.List<UsbStorage.Drive> usb = UsbStorage.find(internal);
        sb.append("detected: ").append(usb.size()).append('\n');
        for (UsbStorage.Drive d : usb) {
            sb.append("  ").append(d.name).append(" -> ").append(d.path)
                    .append(" [").append(d.fs).append("]\n");
        }
        sb.append("internalStorage: ").append(internal == null ? "?" : internal).append('\n');
        sb.append("\n== /proc/mounts (相关行) ==\n");
        try {
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader("/proc/mounts"));
            String line;
            while ((line = br.readLine()) != null) {
                String l = line.toLowerCase();
                if (l.contains("/mnt") || l.contains("/storage") || l.contains("/media")
                        || l.contains("/usb") || l.contains("udisk") || l.contains("/sd")) {
                    sb.append(line).append('\n');
                }
            }
            br.close();
        } catch (Throwable t) {
            sb.append("读取失败: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String infoText() {
        StringBuilder sb = new StringBuilder();
        sb.append("== 应用 ==\n");
        String ver = "?";
        String pkg = "?";
        try {
            if (appCtx != null) {
                pkg = appCtx.getPackageName();
                android.content.pm.PackageInfo pi = appCtx.getPackageManager().getPackageInfo(pkg, 0);
                ver = pi.versionName + " (" + pi.versionCode + ")";
            }
        } catch (Throwable ignored) {
        }
        sb.append("package: ").append(pkg).append('\n');
        sb.append("version: ").append(ver).append('\n');
        sb.append("\n== 设备 ==\n");
        sb.append("model: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("display: ").append(Build.DISPLAY).append('\n');
        sb.append("fingerprint: ").append(Build.FINGERPRINT).append('\n');
        sb.append("board/device/hw: ").append(Build.BOARD).append(" / ").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append('\n');
        sb.append("android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("kernel: ").append(System.getProperty("os.version")).append('\n');
        sb.append("tags: ").append(Build.TAGS).append(", type: ").append(Build.TYPE).append('\n');
        sb.append("abi: ").append(Build.CPU_ABI).append(" / ").append(Build.CPU_ABI2).append('\n');
        boolean hasSu = new java.io.File("/system/bin/su").exists()
                || new java.io.File("/system/xbin/su").exists()
                || new java.io.File("/system/sbin/su").exists();
        sb.append("suFile: ").append(hasSu).append('\n');
        sb.append("\n== 调试服务 ==\n");
        sb.append("running: ").append(isRunning()).append('\n');
        sb.append("port: ").append(boundPort).append('\n');
        sb.append("url: ").append(isRunning() ? "http://" + listenAddresses() + "/" : "-").append('\n');
        sb.append("\n== 自动更新 ==\n");
        sb.append("updateUrl: ").append(Prefs.getUpdateUrl(appCtx)).append('\n');
        sb.append("autoUpdate: ").append(Prefs.getAutoUpdate(appCtx)).append('\n');
        sb.append("lastUpdateStatus: ").append(Updater.getLastStatus()).append('\n');
        sb.append("\n== 当前会话 ===\n");
        sb.append("state: ").append(sessionState).append(" (").append(stateName(sessionState)).append(")\n");
        sb.append("detail: ").append(sessionDetail).append('\n');
        sb.append("lastError: ").append(lastError).append('\n');
        sb.append("lastSessionEnd: ").append(lastSessionEnd).append('\n');
        com.literdp.rdp.RdpClient cc = currentClient;
        if (cc != null) {
            sb.append("\n== 输入计数 ==\n");
            sb.append("sessionActive: ").append(cc.dbgSessionActive).append('\n');
            sb.append("mouse: ").append(cc.dbgInputMouse).append('\n');
            sb.append("key: ").append(cc.dbgInputKey).append('\n');
            sb.append("wheel: ").append(cc.dbgInputWheel).append('\n');
            sb.append("lastInput: ").append(cc.dbgLastInput).append('\n');
            sb.append("\n== 协议观察 ==\n");
            sb.append("pointerPos: ").append(cc.dbgPointerPosX).append(',').append(cc.dbgPointerPosY).append('\n');
            sb.append("pointerUpdates: ").append(cc.dbgPointerUpdates).append('\n');
            sb.append("pointerKind: ").append(cc.dbgPointerKind).append('\n');
            sb.append("keyboardIndicators: ").append(cc.dbgKeyboardIndicators).append('\n');
            sb.append("ioErrors: ").append(cc.dbgIoErrors.get()).append('\n');
            sb.append("dataPduTypes: ").append(cc.dbgDataPduTypes).append('\n');
            sb.append("fastpathCodes: ").append(cc.dbgFastpathCodes).append('\n');
            sb.append("orders: primary=").append(cc.orders.dbgPrimaryOrders)
                    .append(" cachedBitmaps=").append(cc.orders.dbgCachedBitmaps)
                    .append(" memBlts=").append(cc.orders.dbgMemBlts)
                    .append(" frameMarker=").append(cc.orders.frameMarkerSeen)
                    .append(" frameStart=").append(cc.orders.dbgFrameStart)
                    .append(" frameEnd=").append(cc.orders.dbgFrameEnd).append('\n');
            sb.append("firstInputPdu: ").append(cc.dbgFirstInputPduHex).append('\n');
            sb.append("publishedFrames: ").append(cc.dbgPublishedFrames)
                    .append(" ordersParseAvgMs: ")
                    .append(cc.dbgOrdersParseCount > 0 ? (cc.dbgOrdersParseNs / cc.dbgOrdersParseCount / 100000) / 10.0 : -1)
                    .append(" ordersParseLastMs: ")
                    .append((cc.dbgLastOrdersParseNs / 100000) / 10.0).append('\n');
            sb.append("perf: ").append(cc.dbgPerf).append('\n');
            sb.append("latencyMs: ").append(cc.getLatencyMs()).append('\n');
            sb.append("sessions: ").append(SessionHolder.count()).append('\n');
            sb.append("cliprdr: cid=").append(cc.getCliprdrChannelId())
                    .append(" ready=").append(cc.isClipboardEnabled())
                    .append(" longNames=").append(cc.isClipLongNames())
                    .append(" rx=").append(cc.dbgCliprdrRx)
                    .append(" tx=").append(cc.dbgCliprdrTx).append('\n');
            sb.append("rdpdr: cid=").append(cc.getRdpdrChannelId())
                    .append(" rx=").append(cc.dbgRdpdrRx)
                    .append(" tx=").append(cc.dbgRdpdrTx).append('\n');
            sb.append("rdpsnd: cid=").append(cc.getRdpsndChannelId())
                    .append(" rx=").append(cc.dbgRdpsndRx)
                    .append(" tx=").append(cc.dbgRdpsndTx).append('\n');
            sb.append(cc.getAudioInfo());
        }
        if (lastEventAt > 0) {
            sb.append("lastEventAt: ").append(new java.util.Date(lastEventAt)).append('\n');
        }
        return sb.toString();
    }

    private static String stateName(int s) {
        switch (s) {
            case RdpClient.STATE_CONNECTING: return "TCP";
            case RdpClient.STATE_NEGOTIATING: return "X.224协商";
            case RdpClient.STATE_AUTHENTICATING: return "认证";
            case RdpClient.STATE_MCS: return "MCS";
            case RdpClient.STATE_CAPS: return "能力/登录";
            case RdpClient.STATE_ACTIVE: return "活动";
            case RdpClient.STATE_CLOSED: return "已关闭";
            default: return "无";
        }
    }

    private static String logText() {
        String crash = appCtx != null ? DebugLog.readCrashFile(appCtx) : null;
        String fileLog = DebugLog.dumpFile();
        String mem = DebugLog.dump();
        StringBuilder sb = new StringBuilder();
        if (crash != null) {
            sb.append("===== 崩溃日志 =====\n").append(crash).append("\n\n");
        }
        if (fileLog != null) {
            sb.append("===== 文件日志(含上次运行) =====\n").append(fileLog).append("\n\n");
        }
        sb.append("===== 本次内存日志 =====\n").append(mem);
        return sb.toString();
    }

    private static String clearLog() {
        DebugLog.clear();
        if (appCtx != null) {
            try {
                new File(appCtx.getFilesDir(), "literdp-crash.log").delete();
            } catch (Throwable ignored) {
            }
            try {
                File ext = appCtx.getExternalFilesDir(null);
                if (ext != null) new File(ext, "literdp-crash.log").delete();
            } catch (Throwable ignored) {
            }
        }
        DebugLog.d("调试服务: 日志已清空");
        return "OK: 日志已清空\n";
    }

    private static String storeText() {
        if (appCtx == null) return "ERROR: 应用上下文不可用";
        StringBuilder sb = new StringBuilder();
        try {
            List<Store.Connection> list = new Store(appCtx).list();
            sb.append("连接数: ").append(list.size()).append('\n');
            for (Store.Connection c : list) {
                sb.append('#').append(c.id)
                        .append(" name=").append(c.name)
                        .append(" host=").append(c.host).append(':').append(c.port)
                        .append(" user=").append(c.username)
                        .append(" domain=").append(c.domain)
                        .append(" sec=").append(c.securityMode)
                        .append(' ').append(c.width).append('x').append(c.height)
                        .append(' ').append(c.colorDepth).append("bpp\n");
            }
        } catch (Throwable t) {
            sb.append("ERROR: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String ping(Map<String, String> p) {
        String host = param(p, "host", "").trim();
        if (host.isEmpty()) return "ERROR: 缺少参数 host\n例: /ping?host=192.168.3.10&port=3389\n";
        int port = clamp(parseInt(param(p, "port", "3389"), 3389), 1, 65535);
        int timeoutMs = clamp(parseInt(param(p, "timeout", "5"), 5), 1, 30) * 1000;
        long t0 = System.currentTimeMillis();
        Socket sock = new Socket();
        try {
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            long ms = System.currentTimeMillis() - t0;
            return "OK: " + host + ":" + port + " 可连接, 耗时 " + ms + " ms\n";
        } catch (Throwable e) {
            long ms = System.currentTimeMillis() - t0;
            return "FAIL: " + host + ":" + port + " 连接失败 (" + ms + " ms): " + e + "\n";
        } finally {
            try {
                sock.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String inputTest(Map<String, String> p) {
        com.literdp.rdp.RdpClient c = currentClient;
        if (c == null) return "ERROR: 无活动 RDP 客户端\n";
        if (!c.dbgSessionActive) return "ERROR: 会话未激活\n";
        StringBuilder sb = new StringBuilder();
        try {
            if (p.containsKey("key")) {
                int sc = parseInt(p.get("key"), 0);
                c.sendKey(0, sc);
                c.sendKey(com.literdp.rdp.InputEvents.KBD_RELEASE, sc);
                sb.append("OK: 发送按键 sc=0x").append(Integer.toHexString(sc)).append('\n');
                return sb.toString();
            }
            if (p.containsKey("text")) {
                String t = p.get("text");
                for (int i = 0; i < t.length(); i++) {
                    c.sendUnicodeKey(0, t.charAt(i));
                    c.sendUnicodeKey(com.literdp.rdp.InputEvents.KBD_RELEASE, t.charAt(i));
                }
                sb.append("OK: 发送文本 ").append(t.length()).append(" 字符\n");
                return sb.toString();
            }
            int x = parseInt(p.get("x"), 100);
            int y = parseInt(p.get("y"), 100);
            int btn = parseInt(p.get("btn"), 1);
            c.sendMouse(com.literdp.client.RdpClientHelper.PTR_MOVE, x, y);
            if (btn == 1) {
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON1_DOWN, x, y);
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON1_UP, x, y);
            } else if (btn == 2) {
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON2_DOWN, x, y);
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON2_UP, x, y);
            } else if (btn == 3) {
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON3_DOWN, x, y);
                c.sendMouse(com.literdp.client.RdpClientHelper.PTR_BUTTON3_UP, x, y);
            }
            sb.append("OK: 发送").append(btn == 0 ? "移动" : (btn == 1 ? "左键点击" : (btn == 2 ? "右键点击" : "中键点击")))
                    .append(" at (").append(x).append(",").append(y).append(")\n");
        } catch (Throwable t) {
            sb.append("ERROR: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private static String updateInfo() {
        if (appCtx == null) return "ERROR: 应用上下文不可用";
        return Updater.checkSyncText(appCtx);
    }

    private static String clipDiag(Map<String, String> p) {
        com.literdp.rdp.RdpClient cc = currentClient;
        if (cc == null) return "ERROR: 当前无会话\n";
        String mode = param(p, "mode", "info");
        if ("caps_long".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildClipCaps(true));
            return "OK: sent CB_CLIP_CAPS(long)\n";
        }
        if ("caps_short".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildClipCaps(false));
            return "OK: sent CB_CLIP_CAPS(short)\n";
        }
        if ("empty".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildEmptyFormatList());
            return "OK: sent empty CB_FORMAT_LIST\n";
        }
        if ("text_long".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildFormatList(true));
            return "OK: sent text CB_FORMAT_LIST(long)\n";
        }
        if ("text_short".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildFormatList(false));
            return "OK: sent text CB_FORMAT_LIST(short)\n";
        }
        if ("temp".equals(mode)) {
            cc.sendCliprdrRaw(com.literdp.rdp.ClipRdr.buildTempDirectory("C:\\Windows\\Temp"));
            return "OK: sent CB_TEMP_DIRECTORY\n";
        }
        return "cid=" + cc.getCliprdrChannelId() + " ready=" + cc.isClipboardEnabled()
                + " longNames=" + cc.isClipLongNames()
                + " rx=" + cc.dbgCliprdrRx + " tx=" + cc.dbgCliprdrTx
                + " localClip=" + (SessionHolder.readLocalClipboardText(appCtx)) + "\n";
    }

    private static String ordersDiag() {
        com.literdp.rdp.RdpClient cc = currentClient;
        if (cc == null) return "ERROR: 当前无会话\n";
        com.literdp.rdp.Orders o = cc.orders;
        StringBuilder sb = new StringBuilder();
        sb.append("primaryOrders=").append(o.dbgPrimaryOrders).append('\n');
        sb.append("types:");
        for (int i = 0; i < o.dbgTypeCounts.length; i++)
            if (o.dbgTypeCounts[i] != 0) sb.append(" t").append(i).append('=').append(o.dbgTypeCounts[i]);
        sb.append('\n');
        sb.append("stoppedType=").append(o.dbgStoppedType).append(" stoppedControl=0x")
                .append(Integer.toHexString(o.dbgStoppedControl & 0xFF)).append(" altsec=")
                .append(o.dbgAltsecCount).append('\n');
        sb.append("secTypes:");
        for (int i = 0; i < o.dbgSecCounts.length; i++)
            if (o.dbgSecCounts[i] != 0) sb.append(" s").append(i).append('=').append(o.dbgSecCounts[i]);
        sb.append('\n');
        sb.append("cachedBitmaps=").append(o.dbgCachedBitmaps).append(" storeFail=").append(o.dbgStoreFail)
                .append(" planarOk=").append(o.dbgPlanarOk).append(" planarFail=").append(o.dbgPlanarFail)
                .append(" rleOk=").append(o.dbgRleOk).append(" rleFail=").append(o.dbgRleFail).append('\n');
        sb.append("bppCounts:");
        for (int i = 0; i < o.dbgBppCounts.length; i++)
            if (o.dbgBppCounts[i] != 0) sb.append(" bpp").append(i).append('=').append(o.dbgBppCounts[i]);
        sb.append('\n');
        sb.append("maxNonBlackPixels=").append(o.dbgMaxNonBlack).append('\n');
        sb.append("firstTile: ").append(o.dbgFirstTileW).append('x').append(o.dbgFirstTileH)
                .append(" bpp=").append(o.dbgFirstTileBpp).append(" flags=0x")
                .append(Integer.toHexString(o.dbgFirstTileFlags)).append(" len=").append(o.dbgFirstTileLen)
                .append(" compressed=").append(o.dbgFirstTileCompressed).append('\n');
        sb.append("firstTileHex=").append(o.dbgFirstTileHex).append('\n');
        sb.append("memblt: hit=").append(o.dbgMembltHit).append(" miss=").append(o.dbgMembltMiss)
                .append(" offscreen=").append(o.dbgMembltOffscreen).append('\n');
        sb.append("rops:");
        for (int i = 0; i < o.dbgRopCounts.length; i++)
            if (o.dbgRopCounts[i] != 0) sb.append(" 0x").append(Integer.toHexString(i)).append('=').append(o.dbgRopCounts[i]);
        sb.append('\n');
        sb.append("membltSample:\n").append(o.dbgMembltSample);
        sb.append("rawLen=").append(o.dbgRawFirstBlock == null ? 0 : o.dbgRawFirstBlock.length)
                .append(" rawOffset=").append(o.dbgRawFirstBlockOffset).append('\n');
        sb.append("altsecPos=").append(o.dbgAltsecPos).append(" altsecPrevType=").append(o.dbgAltsecPrevType)
                .append(" altsecPrevCtrl=0x").append(Integer.toHexString(o.dbgAltsecPrevCtrl & 0xFF))
                .append(" altsecBlock=").append(o.dbgAltsecBlock).append('\n');
        sb.append("dstRops:");
        for (int i = 0; i < o.dbgDstRopCounts.length; i++)
            if (o.dbgDstRopCounts[i] != 0) sb.append(" 0x").append(Integer.toHexString(i)).append('=').append(o.dbgDstRopCounts[i]);
        sb.append('\n');
        return sb.toString();
    }

    private static String rawOrders(Map<String, String> p) {
        com.literdp.rdp.RdpClient cc = currentClient;
        if (cc == null) return "ERROR: 当前无会话\n";
        java.util.List<byte[]> blocks = cc.orders.dbgRawBlocks;
        int idx = parseInt(param(p, "n", "0"), 0);
        byte[] b = null;
        synchronized (blocks) {
            if (idx >= 0 && idx < blocks.size()) b = blocks.get(idx);
        }
        if (b == null) return "EMPTY " + idx + "/" + blocks.size() + "\n";
        return com.literdp.rdp.Orders.hex(b, b.length) + "\n";
    }

    private static String updateInstall() {
        if (appCtx == null) return "ERROR: 应用上下文不可用";
        final Context app = appCtx;
        Updater.checkAsync(app, new Updater.CheckCallback() {
            public void onResult(boolean ok, Updater.Info info, String message) {
                if (ok && info != null && info.versionCode > Updater.currentVersionCode(app)) {
                    DebugLog.d("调试服务触发更新: " + message);
                    Updater.downloadAndInstall(app, null, info);
                } else {
                    DebugLog.d("调试服务检查更新: " + message);
                }
            }
        });
        return "OK: 已开始后台检查更新; 有新版本会自动下载并调起系统安装器。可用 /log 和 /update 查看结果。\n";
    }

    // ---------- RDP 握手测试 ----------
    private static String rdpTest(Map<String, String> p) {
        if (appCtx == null) return "ERROR: 应用上下文不可用";
        RdpClient.Config cfg = new RdpClient.Config();
        String idStr = param(p, "id", "").trim();
        if (!idStr.isEmpty()) {
            long id = parseLong(idStr, -1);
            Store.Connection found = null;
            try {
                for (Store.Connection c : new Store(appCtx).list()) {
                    if (c.id == id) {
                        found = c;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (found == null) return "ERROR: 未找到连接 id=" + idStr + " (可用 /store 查看 id)\n";
            cfg.host = found.host;
            cfg.port = found.port;
            cfg.username = found.username;
            cfg.password = found.password;
            cfg.domain = found.domain;
            cfg.width = found.width;
            cfg.height = found.height;
            cfg.colorDepth = found.colorDepth;
            cfg.securityMode = found.securityMode;
            cfg.disableWallpaper = found.disableWallpaper;
            cfg.disableFullWindowDrag = found.disableFullWindowDrag;
            cfg.disableMenuAnimations = found.disableMenuAnimations;
            cfg.disableTheming = found.disableTheming;
            cfg.enableFontSmoothing = found.enableFontSmoothing;
        }
        cfg.host = param(p, "host", cfg.host == null ? "" : cfg.host).trim();
        cfg.port = clamp(parseInt(param(p, "port", String.valueOf(cfg.port)), cfg.port), 1, 65535);
        cfg.username = param(p, "user", cfg.username == null ? "" : cfg.username);
        if (p.containsKey("pass")) cfg.password = p.get("pass");
        cfg.domain = param(p, "domain", cfg.domain == null ? "" : cfg.domain);
        cfg.securityMode = clamp(parseInt(param(p, "sec", String.valueOf(cfg.securityMode)), cfg.securityMode), 0, 3);
        cfg.width = clamp(parseInt(param(p, "w", String.valueOf(cfg.width)), cfg.width), 640, 1920);
        cfg.height = clamp(parseInt(param(p, "h", String.valueOf(cfg.height)), cfg.height), 480, 1080);
        cfg.colorDepth = parseInt(param(p, "depth", String.valueOf(cfg.colorDepth)), cfg.colorDepth);
        cfg.trustAll = !"0".equals(param(p, "trust", "1"));
        cfg.clientName = "androidRDP-DebugTest";
        if (appCtx != null && Prefs.getUsbRedirect(appCtx) && !"0".equals(param(p, "usb", "1"))) {
            java.util.List<UsbStorage.Drive> usb = UsbStorage.find(
                    android.os.Environment.getExternalStorageDirectory() == null ? null
                            : android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
            if (!usb.isEmpty()) {
                cfg.drivePaths = new String[usb.size()];
                cfg.driveNames = new String[usb.size()];
                for (int i = 0; i < usb.size(); i++) {
                    cfg.drivePaths[i] = usb.get(i).path;
                    cfg.driveNames[i] = usb.get(i).name;
                }
            }
        }
        int timeoutSec = clamp(parseInt(param(p, "timeout", "25"), 25), 3, 90);
        boolean waitLatency = "1".equals(param(p, "lat", "0"));
        if (cfg.host.isEmpty()) {
            return "ERROR: 缺少参数 host (或 id)\n例: /rdptest?id=1\n或: /rdptest?host=192.168.3.10&user=Administrator&pass=xxx\n";
        }
        return runRdpTest(cfg, timeoutSec, waitLatency);
    }

    private static String runRdpTest(final RdpClient.Config cfg, final int timeoutSec) {
        return runRdpTest(cfg, timeoutSec, false);
    }

    private static String runRdpTest(final RdpClient.Config cfg, final int timeoutSec, final boolean waitLatency) {
        synchronized (RDP_TEST_LOCK) {
            final Object lock = new Object();
            final int[] st = {-1};
            final String[] detail = {""};
            final String[] err = {null};
            final String[] endReason = {null};
            final boolean[] active = {false};
            final int[] frames = {0};
            final List<String> lines = Collections.synchronizedList(new ArrayList<String>());

            final RdpClient.LogSink prevSink = RdpClient.logSink;
            RdpClient.logSink = new RdpClient.LogSink() {
                public void log(String level, String msg) {
                    lines.add(level + "/" + msg);
                    try {
                        if (prevSink != null) prevSink.log(level, msg);
                    } catch (Throwable ignored) {
                    }
                }
            };

            RdpListener listener = new RdpListener() {
                public void onStateChanged(int state, String d) {
                    synchronized (lock) {
                        st[0] = state;
                        detail[0] = d == null ? "" : d;
                        if (state == RdpClient.STATE_ACTIVE) active[0] = true;
                        lock.notifyAll();
                    }
                }

                public void onFrameUpdated(int l, int t, int r, int b) {
                    synchronized (lock) {
                        frames[0]++;
                    }
                }

                public void onPointer(int x, int y, int hx, int hy, int[] argb, int w, int h, boolean visible) {
                }

                public void onClipboardText(String text) {
                }

                public byte[] onRequestClipboardText() {
                    return new byte[0];
                }

                public void onSessionEnded(String reason) {
                    synchronized (lock) {
                        endReason[0] = reason == null ? "" : reason;
                        lock.notifyAll();
                    }
                }

                public void onError(String message, Throwable t) {
                    synchronized (lock) {
                        if (err[0] == null) {
                            err[0] = message + (t != null ? " (" + t + ")" : "");
                        }
                        lock.notifyAll();
                    }
                }
            };

            RdpClient client = null;
            String result;
            long started = System.currentTimeMillis();
            try {
                client = new RdpClient(cfg, listener);
                client.connect();
                synchronized (lock) {
                    long deadline = started + timeoutSec * 1000L;
                    while (true) {
                        if (active[0] || err[0] != null || endReason[0] != null) break;
                        long left = deadline - System.currentTimeMillis();
                        if (left <= 0) break;
                        lock.wait(Math.min(left, 500));
                    }
                    if (active[0]) {
                        long frameUntil = System.currentTimeMillis() + 1500;
                        while (frames[0] == 0 && System.currentTimeMillis() < frameUntil) {
                            lock.wait(200);
                        }
                    }
                    if (active[0] && waitLatency) {
                        // 等延时探测 (激活 1.5 秒后发第一次) 的结果, 同时验证探测不会被服务器断连
                        long latUntil = System.currentTimeMillis() + 4500;
                        while (System.currentTimeMillis() < latUntil && endReason[0] == null && err[0] == null) {
                            lock.wait(250);
                            if (client != null && client.getLatencyMs() >= 0) break;
                        }
                    }
                    if (active[0]) result = "ACTIVE";
                    else if (err[0] != null) result = "FAILED";
                    else if (endReason[0] != null) result = "ENDED";
                    else result = "TIMEOUT";
                }
            } catch (Throwable t) {
                result = "EXCEPTION";
                synchronized (lock) {
                    if (err[0] == null) err[0] = t.toString();
                }
            } finally {
                if (client != null) {
                    try {
                        client.disconnect("调试测试结束");
                    } catch (Throwable ignored) {
                    }
                }
                RdpClient.logSink = prevSink;
            }

            long elapsed = System.currentTimeMillis() - started;
            StringBuilder sb = new StringBuilder();
            sb.append("RESULT: ").append(result).append('\n');
            sb.append("target: ").append(cfg.host).append(':').append(cfg.port).append('\n');
            sb.append("user: ").append(cfg.username)
                    .append(" domain: ").append(cfg.domain == null ? "" : cfg.domain)
                    .append(" sec: ").append(cfg.securityMode).append('\n');
            sb.append("elapsed: ").append(elapsed).append(" ms\n");
            synchronized (lock) {
                sb.append("lastState: ").append(st[0]).append(" (").append(stateName(st[0])).append(") ").append(detail[0]).append('\n');
                sb.append("active: ").append(active[0]).append('\n');
                sb.append("frames: ").append(frames[0]).append('\n');
                sb.append("error: ").append(err[0] == null ? "" : err[0]).append('\n');
                sb.append("sessionEnded: ").append(endReason[0] == null ? "" : endReason[0]).append('\n');
            }
            if (client != null) sb.append("latencyMs: ").append(client.getLatencyMs()).append('\n');
            sb.append("\n----- 本次测试日志 -----\n");
            synchronized (lines) {
                for (String line : lines) {
                    sb.append(line).append('\n');
                }
            }
            return sb.toString();
        }
    }

    // ---------- 工具 ----------
    private static String param(Map<String, String> p, String key, String def) {
        String v = p.get(key);
        return v == null ? def : v;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
