package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.literdp.rdp.RdpClient;

/**
 * 远程会话界面: 全屏画布 + 悬浮工具条 + TV 遥控支持。
 * 会话连接由 SessionHolder 托管, 最小化时只解绑 UI 不断开连接, 支持多台电脑同时保持连接快速切换。
 */
public class DesktopActivity extends Activity {
    private Store store;
    private Store.Connection con;
    /** 当前会话对应的连接条目 id (列表页用来判断哪个连接在后台保持中)。 */
    long connId = -1;
    /** 最近创建且尚未销毁的会话页, 防止旧页 onDestroy 把新页注册给调试服务的截图源清掉。 */
    private static DesktopActivity current;
    private RdpClient client;
    private DesktopView desktopView;
    private LinearLayout toolbar;
    private HorizontalScrollView toolbarScroll;
    private final Handler ui = new Handler();
    private boolean toolbarVisible; // 工具条面板是否展开 (默认收起, 点悬浮按钮才展开)
    private Button toolbarHandle;
    private boolean handleDragged;
    private float handleDownRawX, handleDownRawY;
    private int handleDownLeft, handleDownTop;
    private AlertDialog progressDialog;
    private boolean ctrlLatch, altLatch, shiftLatch, winLatch;
    private Button btnCtrl, btnAlt, btnShift, btnWin, btnCursor, btnQuality;
    /** 菜单末尾动态列出的其它已登录电脑切换按钮 */
    private final java.util.ArrayList<Button> sessionSwitchButtons = new java.util.ArrayList<Button>();
    private String sessionSwitchSig = "";
    private TextView latencyText;
    private String lastLatencyStr;
    // 剪贴板双向同步: 电视 ↔ 远程电脑
    private ClipboardManager clipboardMgr;
    private volatile String lastRemoteClipText;
    private final ClipboardManager.OnPrimaryClipChangedListener clipListener =
            new ClipboardManager.OnPrimaryClipChangedListener() {
                public void onPrimaryClipChanged() {
                    onLocalClipboardChanged();
                }
            };
    private boolean reconnecting;
    /** 合并帧刷新: 同一时刻最多排一个 UI 刷新任务, 始终显示最新帧, 不会积压延迟。 */
    private boolean framePosted;
    private int dirtyL, dirtyT, dirtyR, dirtyB;
    private final Object dirtyLock = new Object();
    // 显示统计: 从收到帧到 UI 线程执行的排队等待 / 写入分块位图耗时 / 被合并掉的旧帧数
    private long statFrameNs, statWaitNs, statApplyNs, statFrames, statMerged;
    private long frameFirstAt, frameDueAt;
    /** 从"完整帧"快照复制出来的脏区域像素 (避免 UI 直接读后台线程正在写的帧缓冲)。 */
    private int[] presentScratch;

    private final Runnable frameRunnable = new Runnable() {
        public void run() {
            int l, t, r, b;
            long t0 = System.nanoTime();
            synchronized (dirtyLock) {
                if (!framePosted) return;
                long now = SystemClock.uptimeMillis();
                if (now < frameDueAt) {
                    ui.postDelayed(this, Math.max(1, frameDueAt - now));
                    return;
                }
                framePosted = false;
                l = dirtyL;
                t = dirtyT;
                r = dirtyR;
                b = dirtyB;
                dirtyL = Integer.MAX_VALUE;
                dirtyT = Integer.MAX_VALUE;
                dirtyR = -1;
                dirtyB = -1;
            }
            statWaitNs += (t0 - statFrameNs);
            try {
                if (progressDialog != null) dismissProgress();
                if (client != null && desktopView != null && r > l && b > t) {
                    int rw = r - l, rh = b - t;
                    if (presentScratch == null || presentScratch.length < rw * rh) {
                        presentScratch = new int[rw * rh];
                    }
                    if (client.copyPresentRegion(l, t, r, b, presentScratch)) {
                        desktopView.updateRegionRegion(presentScratch, rw, l, t, r, b);
                    } else {
                        desktopView.updateRegion(client.fb.pixels, l, t, r, b);
                    }
                }
            } catch (Throwable t2) {
                DebugLog.e("画面更新失败 rect=" + l + "," + t + "," + r + "," + b, t2);
            }
            statApplyNs += (System.nanoTime() - t0);
            statFrames++;
            if (statFrames >= 100) {
                DebugLog.d("显示统计: 每100帧 平均排队等待=" + (statWaitNs / 100 / 1000000)
                        + "ms 平均写位图=" + (statApplyNs / 100 / 1000000)
                        + "ms 这段时间合并掉旧帧=" + statMerged);
                statWaitNs = 0;
                statApplyNs = 0;
                statFrames = 0;
                statMerged = 0;
            }
        }
    };
    private ScrollView logOverlayBox;
    private TextView logOverlayText;
    private boolean logVisible;

    /** 每 800ms 刷新: 进度框显示日志末尾; 悬浮日志层实时滚动。 */
    private final Runnable logTicker = new Runnable() {
        public void run() {
            try {
                if (isFinishing()) return;
                if (progressDialog != null) {
                    progressDialog.setMessage(getString(R.string.connecting)
                            + "\n\n----- 实时日志 -----\n" + tail(DebugLog.dump(), 900));
                }
                if (logVisible && logOverlayText != null) {
                    logOverlayText.setText(tail(DebugLog.dump(), 6000));
                }
                // 延时指示灯在菜单面板里, 只有面板展开时才刷新(测速也只在展开时进行)
                if (toolbarVisible) {
                    updateLatencyIndicator();
                    refreshSessionSwitchButtons();
                }
            } catch (Throwable ignored) {
            }
            ui.postDelayed(this, 800);
        }
    };

    /** 左上角网络延时指示灯: 绿=顺畅(<80ms) 黄=一般(<200ms) 红=卡(>=200ms) 灰=测速中。 */
    private void updateLatencyIndicator() {
        if (latencyText == null) return;
        int ms = client != null ? client.getLatencyMs() : -1;
        String s;
        int color;
        if (ms < 0) {
            s = "○ 测速中";
            color = 0xFFAAAAAA;
        } else if (ms < 80) {
            s = "● 顺畅 " + ms + "ms";
            color = 0xFF44DD66;
        } else if (ms < 200) {
            s = "● 一般 " + ms + "ms";
            color = 0xFFFFCC00;
        } else {
            s = "● 卡 " + ms + "ms";
            color = 0xFFFF4433;
        }
        // 文字没变就不碰控件; 控件宽度固定, 文字变化也不会让整个菜单重新排版
        if (s.equals(lastLatencyStr)) return;
        lastLatencyStr = s;
        latencyText.setText(s);
        latencyText.setTextColor(color);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            initSession();
        } catch (Throwable t) {
            DebugLog.e("会话页初始化异常", t);
            if (!DebugUi.showFatal(this, "会话页初始化失败", t)) {
                finish();
            }
        }
    }

    private void initSession() {
        DebugLog.d("进入会话页 id=" + getIntent().getLongExtra("id", -1));
        try {
            // 软键盘弹出时覆盖/平移画面, 不压缩远程桌面布局; 默认收起, 由菜单"键盘"按钮主动唤起
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        } catch (Throwable ignored) {
        }
        setContentView(R.layout.activity_desktop);
        DebugLog.d("布局加载完成");
        store = new Store(this);
        long id = getIntent().getLongExtra("id", -1);
        current = this;
        connId = id;
        con = null;
        for (Store.Connection c : store.list()) {
            if (c.id == id) {
                con = c;
                break;
            }
        }
        if (con == null) {
            DebugLog.w("未找到连接 id=" + id, null);
            finish();
            return;
        }
        desktopView = (DesktopView) findViewById(R.id.desktop);
        toolbar = (LinearLayout) findViewById(R.id.toolbar);
        toolbarScroll = (HorizontalScrollView) findViewById(R.id.toolbarScroll);
        latencyText = null; // 延时指示灯在 setupToolbar 里创建, 放在展开面板的最左边, 收起时不可见

        desktopView.setScaleMode(Prefs.getScaleMode(this));
        desktopView.setTouchMode(Prefs.getTouchMode(this));
        desktopView.setShowRemoteCursor(Prefs.getShowRemoteCursor(this));
        if (Prefs.isTv(this)) {
            desktopView.setTouchMode(DesktopView.TOUCH_POINTER);
        }

        DebugLog.d("工具条创建");
        setupToolbar();
        setupHandle();

        DebugServer.setScreenSource(new DebugServer.ScreenSource() {
            public byte[] jpeg(int maxWidth) {
                return captureScreenJpeg(maxWidth);
            }
        });
        SessionHolder.init(this);
        SessionHolder.Session existing = SessionHolder.get(connId);
        if (existing != null && existing.client != null) {
            // 复用后台保持中的会话, 秒级切回, 无需重新登录连接
            DebugLog.d("复用后台会话 id=" + connId + " (" + existing.width + "x" + existing.height + ")");
            client = existing.client;
            desktopView.setFrameSize(existing.width, existing.height);
            desktopView.setClient(client);
            SessionHolder.attach(connId, this);
            if (toolbarVisible) client.setLatencyProbeEnabled(true);
            if (existing.active) {
                onSessionFrameUpdated(0, 0, existing.width, existing.height);
            } else {
                showProgress(stateMessage(existing.state)
                        + (existing.stateDetail == null || existing.stateDetail.isEmpty() ? "" : "\n" + existing.stateDetail));
            }
        } else {
            showProgress(getString(R.string.connecting));
            startConnection();
        }
        ui.removeCallbacks(logTicker);
        ui.post(logTicker);
        // 监听电视剪贴板变化: 电视上复制了文字自动同步到所有已连接电脑
        try {
            clipboardMgr = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboardMgr != null) clipboardMgr.addPrimaryClipChangedListener(clipListener);
        } catch (Throwable t) {
            DebugLog.e("剪贴板监听注册失败", t);
        }
    }

    /** 按当前画质档位建立 RDP 连接 (切换画质时也复用)。 */
    private void startConnection() {
        int q = Prefs.getQuality(this);
        int[] dim = Prefs.qualitySize(q);
        final int rw = dim[0], rh = dim[1];
        desktopView.setFrameSize(rw, rh);

        RdpClient.Config cfg = new RdpClient.Config();
        cfg.host = con.host;
        cfg.port = con.port;
        cfg.username = con.username;
        cfg.password = con.password;
        cfg.domain = con.domain;
        cfg.width = rw;
        cfg.height = rh;
        cfg.colorDepth = con.colorDepth;
        cfg.securityMode = con.securityMode;
        cfg.trustAll = Prefs.getTrustAll(this);
        cfg.disableWallpaper = con.disableWallpaper;
        cfg.disableFullWindowDrag = con.disableFullWindowDrag;
        cfg.disableMenuAnimations = con.disableMenuAnimations;
        cfg.disableTheming = con.disableTheming;
        cfg.enableFontSmoothing = con.enableFontSmoothing;
        cfg.clientName = "androidRDP";
        if (Prefs.getUsbRedirect(this)) {
            java.util.List<UsbStorage.Drive> usb = UsbStorage.find(
                    android.os.Environment.getExternalStorageDirectory() == null ? null
                            : android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
            if (!usb.isEmpty()) {
                cfg.drivePaths = new String[usb.size()];
                cfg.driveNames = new String[usb.size()];
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < usb.size(); i++) {
                    cfg.drivePaths[i] = usb.get(i).path;
                    cfg.driveNames[i] = usb.get(i).name;
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(usb.get(i).name).append('=').append(usb.get(i).path);
                }
                DebugLog.d("USB 共享到远程: " + sb);
            } else {
                DebugLog.d("USB 共享: 未检测到 U 盘");
            }
        }

        SessionHolder.Session s = SessionHolder.createAndStart(this, con, cfg, q, this);
        client = s.client;
        desktopView.setClient(client);
        if (toolbarVisible) client.setLatencyProbeEnabled(true);
        DebugLog.d("发起连接 " + con.host + ":" + con.port + " 用户=" + con.username
                + " 安全模式=" + con.securityMode + " " + rw + "x" + rh
                + " " + con.colorDepth + "bpp 画质=" + Prefs.qualityName(q));
        DebugLog.d("连接线程已启动");
    }

    /** 切换画质档位: 保存后断开旧连接, 用新分辨率自动重连。 */
    private void cycleQuality() {
        final int q = (Prefs.getQuality(this) + 1) % 3;
        Prefs.setQuality(this, q);
        ToastHelper.show(this, "画质: " + Prefs.qualityName(q) + "，正在重新连接…");
        reconnecting = true;
        client = null;
        SessionHolder.close(connId, "切换画质");
        dismissProgressSilent();
        showProgress("正在按 [" + Prefs.qualityName(q) + "] 画质重新连接…");
        if (btnQuality != null) btnQuality.setText("画质:" + Prefs.qualityName(q));
        ui.postDelayed(new Runnable() {
            public void run() {
                if (isFinishing()) return;
                try {
                    startConnection();
                } catch (Throwable t) {
                    DebugLog.e("切换画质重连失败", t);
                }
            }
        }, 300);
    }

    private void dismissProgressSilent() {
        try {
            dismissProgress();
        } catch (Throwable ignored) {
        }
    }

    /** 显示/隐藏会话内实时日志悬浮层。 */
    private void toggleLogOverlay() {
        try {
            android.view.ViewGroup content = (android.view.ViewGroup)
                    findViewById(android.R.id.content);
            if (logOverlayBox == null) {
                logOverlayText = new TextView(this);
                logOverlayText.setTextColor(0xFF9FE09F);
                logOverlayText.setTextSize(9);
                logOverlayText.setTypeface(android.graphics.Typeface.MONOSPACE);
                logOverlayBox = new ScrollView(this);
                logOverlayBox.setBackgroundColor(0xD8000000);
                logOverlayBox.addView(logOverlayText);
                logOverlayBox.setPadding(8, 8, 8, 8);
            }
            logVisible = !logVisible;
            if (logVisible) {
                if (logOverlayBox.getParent() == null) {
                    android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            (int) (240 * getResources().getDisplayMetrics().density));
                    content.addView(logOverlayBox, lp);
                }
                logOverlayBox.setVisibility(View.VISIBLE);
                logOverlayText.setText(tail(DebugLog.dump(), 6000));
            } else {
                logOverlayBox.setVisibility(View.GONE);
            }
        } catch (Throwable t) {
            DebugLog.e("日志层切换失败", t);
        }
    }

    private void setupToolbar() {
        // 面板最左边: 网络延时指示灯 (绿=顺畅<80ms 黄=一般<200ms 红=卡>=200ms 灰=测速中)
        // 只在面板展开时才显示、才测速, 收起时不占用任何资源。
        float dn = getResources().getDisplayMetrics().density;
        latencyText = new TextView(this);
        latencyText.setText("○ 测速中");
        latencyText.setTextColor(0xFFAAAAAA);
        latencyText.setTextSize(13);
        latencyText.setSingleLine(true);
        latencyText.setGravity(android.view.Gravity.CENTER_VERTICAL);
        lastLatencyStr = "○ 测速中";
        // 固定宽度(不随文字长短变化), 避免每次刷新延时数字都让菜单重新排版
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                (int) (108 * dn), LinearLayout.LayoutParams.WRAP_CONTENT);
        llp.leftMargin = (int) (10 * dn);
        llp.rightMargin = (int) (8 * dn);
        toolbar.addView(latencyText, llp);

        addToolButton("键盘", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.toggleKeyboard();
            }
        });
        btnCtrl = addLatchButton("Ctrl", new View.OnClickListener() {
            public void onClick(View v) {
                ctrlLatch = !ctrlLatch;
                syncLatches();
            }
        });
        btnAlt = addLatchButton("Alt", new View.OnClickListener() {
            public void onClick(View v) {
                altLatch = !altLatch;
                syncLatches();
            }
        });
        btnShift = addLatchButton("Shift", new View.OnClickListener() {
            public void onClick(View v) {
                shiftLatch = !shiftLatch;
                syncLatches();
            }
        });
        btnWin = addToolButton("Win", new View.OnClickListener() {
            public void onClick(View v) {
                // 直接按一下 Win 键 (打开/关闭开始菜单), 不再需要先点亮再按别的键
                if (desktopView != null) desktopView.sendWinTap();
            }
        });
        addToolButton("CAD", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.sendCtrlAltDel();
            }
        });
        addToolButton("Tab", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.sendKeyWithLatches(0x0F);
            }
        });
        addToolButton("Esc", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.sendKeyWithLatches(0x01);
            }
        });
        addToolButton("Del", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.sendKeyWithLatches(0x53);
            }
        });
        addToolButton("Win+D", new View.OnClickListener() {
            public void onClick(View v) {
                if (client != null) {
                    client.sendKey(0 | Keymaps.KBD_EXTENDED, 0x5B);
                    client.sendKey(0, 0x20);
                    client.sendKey(Keymaps.KBD_RELEASE, 0x20);
                    client.sendKey(Keymaps.KBD_RELEASE | Keymaps.KBD_EXTENDED, 0x5B);
                }
            }
        });
        addToolButton(Prefs.getTouchMode(this) == DesktopView.TOUCH_POINTER ? "鼠标" : "触摸",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        int mode = Prefs.getTouchMode(DesktopActivity.this) == DesktopView.TOUCH_DIRECT
                                ? DesktopView.TOUCH_POINTER : DesktopView.TOUCH_DIRECT;
                        Prefs.setTouchMode(DesktopActivity.this, mode);
                        desktopView.setTouchMode(mode);
                        ToastHelper.show(DesktopActivity.this, mode == DesktopView.TOUCH_POINTER
                                ? R.string.touch_pointer_mode : R.string.touch_direct_mode);
                        ((Button) v).setText(mode == DesktopView.TOUCH_POINTER ? "鼠标" : "触摸");
                    }
                });
        addToolButton("缩放", new View.OnClickListener() {
            public void onClick(View v) {
                int mode = (desktopView.getScaleMode() + 1) % 3;
                desktopView.setScaleMode(mode);
                Prefs.setScaleMode(DesktopActivity.this, mode);
                ToastHelper.show(DesktopActivity.this,
                        mode == 0 ? R.string.scale_fit : (mode == 1 ? R.string.scale_fill : R.string.scale_100));
            }
        });
        addToolButton("日志", new View.OnClickListener() {
            public void onClick(View v) {
                toggleLogOverlay();
            }
        });
        btnCursor = addToolButton("光标", new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = !Prefs.getShowRemoteCursor(DesktopActivity.this);
                Prefs.setShowRemoteCursor(DesktopActivity.this, on);
                if (desktopView != null) desktopView.setShowRemoteCursor(on);
                highlight(btnCursor, on);
                ToastHelper.show(DesktopActivity.this,
                        on ? "已显示远程光标" : "已隐藏远程光标(只用电视指针)");
            }
        });
        highlight(btnCursor, Prefs.getShowRemoteCursor(this));
        btnQuality = addToolButton("画质:" + Prefs.qualityName(Prefs.getQuality(this)), new View.OnClickListener() {
            public void onClick(View v) {
                cycleQuality();
            }
        });
        addToolButton("粘贴", new View.OnClickListener() {
            public void onClick(View v) {
                pasteFromLocal();
            }
        });
        // 最小化 / 关闭 排在菜单最后面
        addToolButton("最小化", new View.OnClickListener() {
            public void onClick(View v) {
                minimizeSession();
            }
        });
        addToolButton("关闭", new View.OnClickListener() {
            public void onClick(View v) {
                closeSession();
            }
        });
        syncLatches();
        if (desktopView != null) desktopView.requestFocus();
    }

    private Button addToolButton(String label, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.buttonBarButtonStyle);
        float dn = getResources().getDisplayMetrics().density;
        b.setText(label);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(13);
        b.setSingleLine(true);
        b.setMinWidth((int) (42 * dn));
        b.setMinimumWidth((int) (42 * dn));
        b.setPadding((int) (8 * dn), 0, (int) (8 * dn), 0);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                l.onClick(v);
                // 点过工具条后收起面板并把焦点还给画布, 否则 D-pad/遥控器方向键和 OK 会一直被工具条抢走
                collapseToolbar();
                if (desktopView != null) desktopView.requestFocus();
            }
        });
        b.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                toggleToolbar();
                return true;
            }
        });
        toolbar.addView(b);
        return b;
    }

    private Button addLatchButton(String label, View.OnClickListener l) {
        return addToolButton(label, l);
    }

    /**
     * 刷新菜单末尾的"其它已登录电脑"按钮: 每个其它已登录会话一个按钮, 点击直接切换过去。
     * 当前连接本身不列出; 没有其它已登录电脑时不添加任何按钮。
     */
    private void refreshSessionSwitchButtons() {
        if (toolbar == null) return;
        java.util.List<SessionHolder.Session> others = SessionHolder.listOtherActiveSessions(connId);
        // 菜单里的其它已登录电脑按钮也按电脑列表的排序方式排列
        final java.util.Map<Long, Integer> sortIndex = new java.util.HashMap<Long, Integer>();
        try {
            java.util.List<Store.Connection> ordered = store.list();
            Store.sort(ordered, Prefs.getConnectionSortMode(this));
            for (int i = 0; i < ordered.size(); i++) sortIndex.put(ordered.get(i).id, i);
        } catch (Throwable ignored) {
        }
        java.util.Collections.sort(others, new java.util.Comparator<SessionHolder.Session>() {
            public int compare(SessionHolder.Session a, SessionHolder.Session b) {
                Integer ia = sortIndex.get(a.connId);
                Integer ib = sortIndex.get(b.connId);
                int va = ia == null ? Integer.MAX_VALUE : ia;
                int vb = ib == null ? Integer.MAX_VALUE : ib;
                return va < vb ? -1 : (va > vb ? 1 : 0);
            }
        });
        StringBuilder sig = new StringBuilder();
        for (SessionHolder.Session s : others) {
            String name = (s.con != null && s.con.name != null) ? s.con.name : "";
            sig.append(s.connId).append(':').append(name).append(';');
        }
        String newSig = sig.toString();
        if (newSig.equals(sessionSwitchSig)) return;
        sessionSwitchSig = newSig;
        for (Button b : sessionSwitchButtons) {
            toolbar.removeView(b);
        }
        sessionSwitchButtons.clear();
        for (final SessionHolder.Session s : others) {
            String name = (s.con != null && s.con.name != null && !s.con.name.trim().isEmpty())
                    ? s.con.name.trim() : ("电脑" + s.connId);
            Button b = addToolButton("切到 " + name, new View.OnClickListener() {
                public void onClick(View v) {
                    switchToSession(s.connId);
                }
            });
            sessionSwitchButtons.add(b);
        }
    }

    /** 直接切换到另一台已经登录的电脑: 当前会话留在后台不断开, 打开目标电脑的会话页。 */
    private void switchToSession(long targetId) {
        if (targetId == connId) return;
        DebugLog.d("菜单切换已登录电脑: " + connId + " -> " + targetId);
        collapseToolbar();
        SessionHolder.detach(connId, this);
        client = null;
        // DesktopActivity 是 singleTop, 先经过一个无界面中转页把自己 finish 掉, 确保新会话页是全新实例
        Intent it = new Intent(this, SessionSwitchActivity.class);
        it.putExtra("id", targetId);
        startActivity(it);
        finish();
    }

    private void syncLatches() {
        desktopView.setLatches(ctrlLatch, altLatch, shiftLatch, winLatch);
        highlight(btnCtrl, ctrlLatch);
        highlight(btnAlt, altLatch);
        highlight(btnShift, shiftLatch);
        highlight(btnWin, winLatch);
    }

    private void highlight(Button b, boolean on) {
        if (b == null) return;
        // 所有菜单按钮统一白色字体; 点亮状态(如 Ctrl/光标)只用底色区分
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(on ? 0xFF3060A0 : 0x00000000);
    }

    /** 展开/收起工具条面板 */
    private void toggleToolbar() {
        if (toolbarVisible) collapseToolbar(); else expandToolbar();
    }

    private void expandToolbar() {
        if (toolbarScroll == null) return;
        // 面板出现在按钮所在的那一侧 (按钮偏下 → 贴底, 偏上 → 贴顶), 展开时隐藏悬浮按钮
        int screenH = getResources().getDisplayMetrics().heightPixels;
        boolean atBottom = toolbarHandle == null || toolbarHandle.getTop() + toolbarHandle.getHeight() / 2 >= screenH / 2;
        android.widget.FrameLayout.LayoutParams lp = (android.widget.FrameLayout.LayoutParams) toolbarScroll.getLayoutParams();
        lp.gravity = atBottom ? android.view.Gravity.BOTTOM : android.view.Gravity.TOP;
        lp.bottomMargin = 0;
        lp.topMargin = 0;
        toolbarScroll.setLayoutParams(lp);
        toolbarScroll.setVisibility(View.VISIBLE);
        if (toolbarHandle != null) toolbarHandle.setVisibility(View.INVISIBLE);
        toolbarVisible = true;
        // 展开才测速: 立刻开始探测, 收起就停
        if (client != null) client.setLatencyProbeEnabled(true);
        refreshSessionSwitchButtons();
        updateLatencyIndicator();
    }

    private void collapseToolbar() {
        if (toolbarScroll != null) toolbarScroll.setVisibility(View.GONE);
        if (toolbarHandle != null) toolbarHandle.setVisibility(View.VISIBLE);
        toolbarVisible = false;
        if (client != null) client.setLatencyProbeEnabled(false);
    }

    /** 悬浮菜单按钮: 可拖动到任意位置, 轻点一下展开/收起工具条。 */
    private void setupHandle() {
        toolbarHandle = (Button) findViewById(R.id.toolbarHandle);
        if (toolbarHandle == null) return;
        final android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        final int screenW = dm.widthPixels, screenH = dm.heightPixels;
        final int size = (int) (52 * dm.density);
        int hx = Prefs.getHandleX(this), hy = Prefs.getHandleY(this);
        if (hx < 0 || hy < 0) {
            // 默认位置: 顶部正中间
            hx = (screenW - size) / 2;
            hy = (int) (8 * dm.density);
        }
        applyHandlePos(clamp(hx, 0, Math.max(0, screenW - size)), clamp(hy, 0, Math.max(0, screenH - size)));
        toolbarHandle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleToolbar();
            }
        });
        toolbarHandle.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        handleDragged = false;
                        handleDownRawX = ev.getRawX();
                        handleDownRawY = ev.getRawY();
                        handleDownLeft = v.getLeft();
                        handleDownTop = v.getTop();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - handleDownRawX;
                        float dy = ev.getRawY() - handleDownRawY;
                        if (!handleDragged && (Math.abs(dx) > 14 * dm.density || Math.abs(dy) > 14 * dm.density)) {
                            handleDragged = true;
                        }
                        if (handleDragged) {
                            applyHandlePos(
                                    clamp(handleDownLeft + (int) dx, 0, Math.max(0, screenW - v.getWidth())),
                                    clamp(handleDownTop + (int) dy, 0, Math.max(0, screenH - v.getHeight())));
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (handleDragged) {
                            Prefs.setHandlePos(DesktopActivity.this, v.getLeft(), v.getTop());
                        } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            v.performClick();
                        }
                        return true;
                }
                return false;
            }
        });
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private void applyHandlePos(int left, int top) {
        if (toolbarHandle == null) return;
        android.view.ViewGroup.LayoutParams lpv = toolbarHandle.getLayoutParams();
        if (!(lpv instanceof android.widget.FrameLayout.LayoutParams)) return;
        android.widget.FrameLayout.LayoutParams lp = (android.widget.FrameLayout.LayoutParams) lpv;
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        lp.leftMargin = left;
        lp.topMargin = top;
        toolbarHandle.setLayoutParams(lp);
    }

    /** 面板展开时, 点面板以外的任何地方 (画面区) 就自动收起面板, 并照常把事件交给画面。 */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (toolbarVisible && ev.getActionMasked() == MotionEvent.ACTION_DOWN && toolbarScroll != null) {
            int[] loc = new int[2];
            toolbarScroll.getLocationOnScreen(loc);
            float x = ev.getRawX(), y = ev.getRawY();
            boolean inPanel = x >= loc[0] && x < loc[0] + toolbarScroll.getWidth()
                    && y >= loc[1] && y < loc[1] + toolbarScroll.getHeight();
            if (!inPanel) collapseToolbar();
        }
        return super.dispatchTouchEvent(ev);
    }

    // ---------- 最小化 / 关闭 ----------
    /** 最小化: 仅解绑界面, 保持后台连接不断, 回到电脑列表页; 支持同时保持多台电脑连接。 */
    private void minimizeSession() {
        collapseToolbar();
        SessionHolder.detach(connId, this);
        client = null;
        try {
            Intent it = new Intent(this, MainActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(it);
        } catch (Throwable t) {
            DebugLog.e("最小化失败", t);
        }
        finish();
    }

    /** 关闭: 彻底断开当前这台电脑的连接并回到列表页 (不影响其它后台会话)。 */
    private void closeSession() {
        client = null;
        SessionHolder.close(connId, "已关闭");
        dismissProgressSilent();
        finish();
    }

    private String readLocalClipboardText() {
        return SessionHolder.readLocalClipboardText(this);
    }

    /** 电视剪贴板内容变了 (用户在电视上复制了文字): 自动通知所有已连接电脑更新剪贴板。 */
    private void onLocalClipboardChanged() {
        try {
            String text = readLocalClipboardText();
            if (text == null || text.isEmpty()) return;
            syncTelevisionClipboardToSessions(text, "电视端复制了文字");
        } catch (Throwable t) {
            DebugLog.e("剪贴板同步失败", t);
        }
    }

    /** 把电视剪贴板的新文本写入全局共享剪贴板并推给所有电脑 (没变化就不广播，避免回环)。 */
    private void syncTelevisionClipboardToSessions(String text, String source) {
        if (text == null || text.isEmpty()) return;
        // 是刚从电脑同步过来的内容 (已写入共享剪贴板), 不要回传, 避免两边来回弹
        if (!SessionHolder.updateSharedClipboardFromLocal(text)) return;
        SessionHolder.notifyAllSessionsClipboard();
        DebugLog.d("剪贴板: " + source + "(" + text.length() + "字), 已同步给所有已连接电脑");
    }

    /** 菜单“粘贴”按钮: 把共享/电视剪贴板里的文字推给电脑, 电脑上直接 Ctrl+V 即可。 */
    private void pasteFromLocal() {
        try {
            String text = SessionHolder.getSharedClipboardText();
            if (text == null || text.isEmpty()) text = readLocalClipboardText();
            if (text == null || text.isEmpty()) {
                ToastHelper.show(this, "电视剪贴板里没有文字");
                return;
            }
            SessionHolder.updateSharedClipboardFromLocal(text);
            if (client == null || !client.isClipboardReady()) {
                ToastHelper.show(this, "剪贴板通道还没就绪, 请稍等再试");
                return;
            }
            client.sendLocalClipboardList();
            ToastHelper.show(this, "已送到电脑剪贴板，在电脑上按 Ctrl+V 粘贴");
        } catch (Exception e) {
            ToastHelper.show(this, R.string.clipboard_unavailable);
        }
    }

    private void showProgress(String msg) {
        if (isFinishing()) return;
        progressDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.app_name)
                .setMessage(msg)
                .setCancelable(false)
                .show();
    }

    private void dismissProgress() {
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Throwable ignored) {
            }
            progressDialog = null;
        }
    }

    // ---------- 会话回调 (由 SessionHolder 转发) ----------
    void onSessionStateChanged(final int state, final String detail) {
        DebugServer.noteState(state, detail);
        ui.post(new Runnable() {
            public void run() {
                try {
                    if (state == RdpClient.STATE_ACTIVE) {
                        reconnecting = false;
                        dismissProgress();
                    } else if (progressDialog != null) {
                        progressDialog.setMessage(stateMessage(state)
                                + (detail == null || detail.isEmpty() ? "" : "\n" + detail));
                    }
                } catch (Throwable t) {
                    DebugLog.e("状态回调失败", t);
                }
            }
        });
    }

    private String stateMessage(int state) {
        switch (state) {
            case RdpClient.STATE_CONNECTING: return getString(R.string.state_connecting);
            case RdpClient.STATE_NEGOTIATING: return getString(R.string.state_negotiating);
            case RdpClient.STATE_AUTHENTICATING: return getString(R.string.state_auth);
            case RdpClient.STATE_MCS: return getString(R.string.state_mcs);
            case RdpClient.STATE_CAPS: return getString(R.string.state_caps);
            case RdpClient.STATE_ACTIVE: return getString(R.string.state_active);
            default: return "";
        }
    }

    void onSessionFrameUpdated(final int l, final int t, final int r, final int b) {
        // 每个回调都是服务器的一个"完整帧"(RdpClient 已按 Frame Marker 攒好并做了快照)。
        // 但服务器做一次重绘(窗口缩放/滚动)时会把画面拆成多个完整帧连续发来, 每到一帧就画
        // 仍会看到扫描线式刷新。这里按"安静期 + 最大延迟"合并: 同一波连续帧攒到 16ms 没有
        // 新帧, 或最多等 50ms(持续动画时约 20fps, 保证不卡), 再一次性把最新画面画出来。
        final long QUIET_MS = 16, MAX_MS = 50;
        long now = SystemClock.uptimeMillis();
        boolean repost = false;
        long due = 0;
        synchronized (dirtyLock) {
            if (l < dirtyL) dirtyL = l;
            if (t < dirtyT) dirtyT = t;
            if (r > dirtyR) dirtyR = r;
            if (b > dirtyB) dirtyB = b;
            if (!framePosted) {
                framePosted = true;
                statFrameNs = System.nanoTime();
                frameFirstAt = now;
                frameDueAt = now + QUIET_MS;
                repost = true;
                due = frameDueAt;
            } else {
                statMerged++;
                long newDue = Math.min(now + QUIET_MS, frameFirstAt + MAX_MS);
                if (newDue > frameDueAt + 1) {
                    frameDueAt = newDue;
                    repost = true;
                    due = newDue;
                }
            }
        }
        if (repost) {
            ui.removeCallbacks(frameRunnable);
            ui.postDelayed(frameRunnable, Math.max(0, due - now));
        }
    }

    void onSessionPointer(final int x, final int y, final int hx, final int hy,
                          final int[] argb, final int w, final int h, final boolean visible) {
        ui.post(new Runnable() {
            public void run() {
                try {
                    if (desktopView != null) {
                        desktopView.setCursor(argb, w, h, x, y, hx, hy, visible);
                    }
                } catch (Throwable t2) {
                    DebugLog.e("光标更新失败", t2);
                }
            }
        });
    }

    void onSessionEndedUi(final String reason) {
        DebugServer.noteSessionEnded(reason);
        DebugLog.d("会话结束: " + reason);
        if (reconnecting) {
            // 是切换画质主动断开的旧连接, 不退出页面
            return;
        }
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing()) return;
                dismissProgress();
                ToastHelper.show(DesktopActivity.this, reason);
                if (!isFinishing()) finish();
            }
        });
    }

    void onSessionErrorUi(final String message, final Throwable t) {
        DebugServer.noteError(message);
        DebugLog.e("会话错误: " + message, t);
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing()) return;
                dismissProgress();
                String detail = message + "\n\n----- 调试日志 (末尾) -----\n" + tail(DebugLog.dump(), 2500);
                new AlertDialog.Builder(DesktopActivity.this)
                        .setTitle(R.string.connection_error)
                        .setMessage(detail)
                        .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                finish();
                            }
                        })
                        .setCancelable(false)
                        .show();
            }
        });
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : "(前段截略)\n" + s.substring(s.length() - max);
    }

    // ---------- window/key ----------
    @Override
    protected void onResume() {
        super.onResume();
        if (Prefs.getKeepScreenOn(this)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        // 从后台/其它应用回来时，若电视剪贴板被复制了新内容，同步进全局共享剪贴板并推给所有电脑
        try {
            String local = readLocalClipboardText();
            if (local != null && !local.isEmpty()) {
                syncTelevisionClipboardToSessions(local, "电视端剪贴板有新内容");
            }
        } catch (Throwable t) {
            DebugLog.e("onResume 同步剪贴板失败", t);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        }
    }

    private void hideSystemUi() {
        try {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Exception ignored) {
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (desktopView != null && desktopView.isKeyboardVisible()) {
                desktopView.hideKeyboard();
                return true;
            }
            if (event != null && (event.getSource() & android.view.InputDevice.SOURCE_MOUSE) != 0) {
                // 鼠标右键被系统映射成了返回键
                if (desktopView != null && event.getRepeatCount() == 0) {
                    float[] c = desktopView.getCursorState();
                    desktopView.sendRightClickAt(c[0], c[1]);
                }
                return true;
            }
            // 电视盒子鼠标右键常被系统映射为 BACK, 不退出会话, 只切换工具条
            toggleToolbar();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        // 禁止 BACK 退出会话; 仅切换工具条
        toggleToolbar();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(logTicker);
        SessionHolder.detach(connId, this);
        try {
            if (clipboardMgr != null) clipboardMgr.removePrimaryClipChangedListener(clipListener);
        } catch (Throwable ignored) {
        }
        if (current == this) {
            current = null;
            DebugServer.setScreenSource(null);
        }
    }

    /** 调试 /screen: 把电视上当前渲染的画面 (含光标) 截成 JPEG。任意线程调用, 内部切到 UI 线程。 */
    private byte[] captureScreenJpeg(final int maxWidth) {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final byte[][] result = new byte[1][];
        ui.post(new Runnable() {
            public void run() {
                try {
                    if (desktopView != null && desktopView.hasFrame()
                            && desktopView.getWidth() > 0 && desktopView.getHeight() > 0) {
                        int vw = desktopView.getWidth();
                        int vh = desktopView.getHeight();
                        android.graphics.Bitmap full = android.graphics.Bitmap.createBitmap(
                                vw, vh, android.graphics.Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas c = new android.graphics.Canvas(full);
                        desktopView.draw(c);
                        android.graphics.Bitmap outBmp = full;
                        if (vw > maxWidth) {
                            int nh = Math.max(1, vh * maxWidth / vw);
                            outBmp = android.graphics.Bitmap.createScaledBitmap(full, maxWidth, nh, true);
                        }
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        outBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 75, bos);
                        result[0] = bos.toByteArray();
                    }
                } catch (Throwable t) {
                    DebugLog.e("调试截图失败", t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return result[0];
    }
}
