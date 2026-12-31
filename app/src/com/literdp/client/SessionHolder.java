package com.literdp.client;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.literdp.rdp.Ntlm;
import com.literdp.rdp.RdpClient;
import com.literdp.rdp.RdpListener;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理多个保持在后台的 RDP 会话 (按连接 id 存储)。
 * 最小化时只解除 UI 绑定、不断开连接; 切换回任意电脑时秒级复用原会话, 无需重新登录。
 * 同时负责剪贴板在 电视 ↔ 所有已连接电脑 之间的双向同步与跨电脑共享。
 */
final class SessionHolder {
    static final class Session implements RdpListener {
        final long connId;
        final Store.Connection con;
        RdpClient client;
        int width;
        int height;
        int quality;
        volatile int state = -1;
        volatile String stateDetail = "";
        volatile boolean active;
        volatile DesktopActivity ui;

        Session(long connId, Store.Connection con, int width, int height, int quality) {
            this.connId = connId;
            this.con = con;
            this.width = width;
            this.height = height;
            this.quality = quality;
        }

        public void onStateChanged(int s, String detail) {
            state = s;
            stateDetail = detail == null ? "" : detail;
            if (s == RdpClient.STATE_ACTIVE) active = true;
            DesktopActivity a = ui;
            if (a != null) {
                a.onSessionStateChanged(s, detail);
            } else {
                DebugServer.noteState(s, detail);
            }
        }

        public void onFrameUpdated(int l, int t, int r, int b) {
            DesktopActivity a = ui;
            if (a != null) {
                a.onSessionFrameUpdated(l, t, r, b);
            }
        }

        public void onPointer(int x, int y, int hx, int hy,
                              int[] argb, int w, int h, boolean visible) {
            DesktopActivity a = ui;
            if (a != null) {
                a.onSessionPointer(x, y, hx, hy, argb, w, h, visible);
            }
        }

        public void onClipboardText(final String text) {
            if (text == null || text.isEmpty()) return;
            // 全局共享剪贴板: 内容没变就不重复广播, 否则 A->B 后 B 回传 A 会无限来回刷剪贴板
            final boolean changed = updateSharedClipboardFromRemote(text);
            if (!changed) {
                DebugLog.d("剪贴板: 会话 id=" + connId + " 收到的文本与共享剪贴板相同，忽略回传");
                return;
            }
            // 1) 更新电视剪贴板 (即使本会话在后台也能同步)
            final Context ctx = appCtx;
            if (ctx != null) {
                MAIN.post(new Runnable() {
                    public void run() {
                        try {
                            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText("rdp", text));
                            }
                            DesktopActivity a = ui;
                            if (a != null && !a.isFinishing()) {
                                ToastHelper.show(a, "已把电脑上复制的内容同步到电视剪贴板");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
            // 2) 跨电脑同步: 通知其它所有已连接会话来取最新文本
            notifyOtherSessionsClipboard(connId);
            DebugLog.d("剪贴板: 会话 id=" + connId + " 收到远程文本(" + text.length() + "字), 已同步到电视和其它会话");
        }

        public byte[] onRequestClipboardText() {
            try {
                // 优先返回全局共享剪贴板 (跨电脑共享: A 电脑复制的文字要能直接粘到 B 电脑)
                String text = getSharedClipboardText();
                if (text == null || text.isEmpty()) {
                    text = readLocalClipboardText(appCtx);
                }
                if (text == null || text.isEmpty()) return null;
                byte[] utf16 = Ntlm.utf16(text);
                byte[] out = new byte[utf16.length + 2];
                System.arraycopy(utf16, 0, out, 0, utf16.length);
                return out;
            } catch (Throwable ignored) {
                return null;
            }
        }

        public void onSessionEnded(String reason) {
            active = false;
            remove(connId, this);
            DesktopActivity a = ui;
            if (a != null) {
                a.onSessionEndedUi(reason);
            } else {
                DebugServer.noteSessionEnded(reason);
                DebugLog.d("后台会话已结束 id=" + connId + ": " + reason);
            }
        }

        public void onError(String message, Throwable t) {
            active = false;
            remove(connId, this);
            DesktopActivity a = ui;
            if (a != null) {
                a.onSessionErrorUi(message, t);
            } else {
                DebugServer.noteError(message);
                DebugLog.e("后台会话错误 id=" + connId + ": " + message, t);
            }
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Object LOCK = new Object();
    private static final Map<Long, Session> SESSIONS = new LinkedHashMap<Long, Session>();
    private static final Object CLIP_LOCK = new Object();
    private static volatile Context appCtx;
    static volatile String lastSharedClipText;
    static volatile String cachedLocalClipText;
    /** 当前在前台显示、允许播放远程声音的会话 id; -1 表示没有前台会话(全部静音)。 */
    private static volatile long audioForegroundId = -1;

    private static void applyAudioForeground(long id) {
        audioForegroundId = id;
        List<Session> snapshot;
        synchronized (LOCK) {
            snapshot = new ArrayList<Session>(SESSIONS.values());
        }
        for (Session s : snapshot) {
            if (s.client != null) {
                try {
                    s.client.setAudioActive(s.connId == id);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private SessionHolder() {}

    static void init(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    static Session get(long connId) {
        synchronized (LOCK) {
            Session s = SESSIONS.get(connId);
            if (s != null && s.client != null) return s;
            return null;
        }
    }

    static boolean isActive(long connId) {
        synchronized (LOCK) {
            Session s = SESSIONS.get(connId);
            return s != null && s.client != null;
        }
    }

    static int count() {
        synchronized (LOCK) {
            return SESSIONS.size();
        }
    }

    static Session createAndStart(Context ctx, Store.Connection con, RdpClient.Config cfg,
                                  int quality, DesktopActivity attachUi) {
        init(ctx);
        Session s = new Session(con.id, con, cfg.width, cfg.height, quality);
        s.ui = attachUi;
        RdpClient client = new RdpClient(cfg, s);
        s.client = client;
        synchronized (LOCK) {
            Session old = SESSIONS.put(con.id, s);
            if (old != null && old.client != null) {
                try {
                    old.client.disconnect("重新连接");
                } catch (Throwable ignored) {
                }
            }
        }
        DebugServer.setCurrentClient(client);
        if (attachUi != null) applyAudioForeground(con.id);
        client.connect();
        return s;
    }

    static void attach(long connId, DesktopActivity a) {
        boolean found = false;
        synchronized (LOCK) {
            Session s = SESSIONS.get(connId);
            if (s != null) {
                s.ui = a;
                found = true;
                DebugServer.setCurrentClient(s.client);
                DebugServer.noteState(s.state, s.stateDetail);
            }
        }
        if (found) applyAudioForeground(connId);
    }

    static void detach(long connId, DesktopActivity a) {
        boolean cleared = false;
        synchronized (LOCK) {
            Session s = SESSIONS.get(connId);
            if (s != null && s.ui == a) {
                s.ui = null;
                cleared = true;
            }
        }
        if (cleared && audioForegroundId == connId) applyAudioForeground(-1);
    }

    static void remove(long connId, Session expected) {
        boolean removed = false;
        synchronized (LOCK) {
            if (SESSIONS.get(connId) == expected) {
                SESSIONS.remove(connId);
                removed = true;
            }
        }
        if (removed && audioForegroundId == connId) applyAudioForeground(-1);
    }

    static void close(long connId, String reason) {
        Session s;
        synchronized (LOCK) {
            s = SESSIONS.remove(connId);
        }
        if (audioForegroundId == connId) applyAudioForeground(-1);
        if (s != null && s.client != null) {
            s.ui = null;
            try {
                s.client.disconnect(reason == null ? "已关闭" : reason);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 获取除当前连接外、已经登录成功的其它电脑会话 (按保持顺序)，用于菜单里的快速切换按钮。 */
    static List<Session> listOtherActiveSessions(long excludeConnId) {
        List<Session> out = new ArrayList<Session>();
        synchronized (LOCK) {
            for (Session s : SESSIONS.values()) {
                if (s.connId == excludeConnId) continue;
                if (s.client != null && s.active) out.add(s);
            }
        }
        return out;
    }

    // ---------- 全局共享剪贴板 (电视 <-> 电脑A <-> 电脑B) ----------
    static String getSharedClipboardText() {
        synchronized (CLIP_LOCK) {
            return lastSharedClipText;
        }
    }

    /** 收到远程电脑的剪贴板文本；与当前共享文本相同则返回 false (避免跨电脑回传死循环)。 */
    static boolean updateSharedClipboardFromRemote(String text) {
        if (text == null || text.isEmpty()) return false;
        synchronized (CLIP_LOCK) {
            if (text.equals(lastSharedClipText)) return false;
            lastSharedClipText = text;
            return true;
        }
    }

    /** 电视本机剪贴板发生变化 (用户主动复制): 更新共享文本，变了才返回 true 通知所有电脑。 */
    static boolean updateSharedClipboardFromLocal(String text) {
        if (text == null || text.isEmpty()) return false;
        synchronized (CLIP_LOCK) {
            if (text.equals(lastSharedClipText)) return false;
            lastSharedClipText = text;
            return true;
        }
    }

    static void notifyOtherSessionsClipboard(long excludeConnId) {
        List<Session> list;
        synchronized (LOCK) {
            list = new ArrayList<Session>(SESSIONS.values());
        }
        for (Session s : list) {
            if (s.connId == excludeConnId) continue;
            if (s.client != null && s.client.isClipboardReady()) {
                s.client.sendLocalClipboardList();
            }
        }
    }

    static void notifyAllSessionsClipboard() {
        notifyOtherSessionsClipboard(-1);
    }

    static String readLocalClipboardText(final Context ctx) {
        final Context c = ctx != null ? ctx : appCtx;
        if (c == null) return cachedLocalClipText;
        // Android 4.4 (API 19) 在非主线程调用 getSystemService(CLIPBOARD_SERVICE) 会抛 Looper 异常,
        // 必须切回主线程读取; 这里用短超时 CountDownLatch 同步取回最新剪贴板文本。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            String t = readLocalClipboardOnMain(c);
            if (t != null) cachedLocalClipText = t;
            return t;
        }
        final String[] out = new String[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        MAIN.post(new Runnable() {
            public void run() {
                try {
                    String t = readLocalClipboardOnMain(c);
                    out[0] = t;
                    if (t != null) cachedLocalClipText = t;
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return out[0] != null ? out[0] : cachedLocalClipText;
    }

    private static String readLocalClipboardOnMain(Context ctx) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return null;
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() <= 0) return null;
            CharSequence text = cd.getItemAt(0).coerceToText(ctx);
            return text == null ? null : text.toString();
        } catch (Throwable t) {
            return null;
        }
    }
}
