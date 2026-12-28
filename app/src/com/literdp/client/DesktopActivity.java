package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.literdp.rdp.RdpClient;
import com.literdp.rdp.RdpListener;

/**
 * 远程会话界面: 全屏画布 + 悬浮工具条 + TV 遥控支持。
 */
public class DesktopActivity extends Activity implements RdpListener {
    private Store store;
    private Store.Connection con;
    private RdpClient client;
    private DesktopView desktopView;
    private LinearLayout toolbar;
    private HorizontalScrollView toolbarScroll;
    private final Handler ui = new Handler();
    private boolean toolbarVisible = true;
    private AlertDialog progressDialog;
    private boolean ctrlLatch, altLatch, shiftLatch, winLatch;
    private Button btnCtrl, btnAlt, btnShift, btnWin;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DebugLog.d("进入会话页 id=" + getIntent().getLongExtra("id", -1));
        setContentView(R.layout.activity_desktop);
        store = new Store(this);
        long id = getIntent().getLongExtra("id", -1);
        con = null;
        for (Store.Connection c : store.list()) {
            if (c.id == id) {
                con = c;
                break;
            }
        }
        if (con == null) {
            finish();
            return;
        }
        desktopView = (DesktopView) findViewById(R.id.desktop);
        toolbar = (LinearLayout) findViewById(R.id.toolbar);
        toolbarScroll = (HorizontalScrollView) findViewById(R.id.toolbarScroll);

        desktopView.setScaleMode(Prefs.getScaleMode(this));
        desktopView.setTouchMode(Prefs.getTouchMode(this));
        if (Prefs.isTv(this)) {
            desktopView.setTouchMode(DesktopView.TOUCH_POINTER);
        }

        setupToolbar();
        showProgress(getString(R.string.connecting));

        RdpClient.Config cfg = new RdpClient.Config();
        cfg.host = con.host;
        cfg.port = con.port;
        cfg.username = con.username;
        cfg.password = con.password;
        cfg.domain = con.domain;
        cfg.width = con.width;
        cfg.height = con.height;
        cfg.colorDepth = con.colorDepth;
        cfg.securityMode = con.securityMode;
        cfg.trustAll = Prefs.getTrustAll(this);
        cfg.disableWallpaper = con.disableWallpaper;
        cfg.disableFullWindowDrag = con.disableFullWindowDrag;
        cfg.disableMenuAnimations = con.disableMenuAnimations;
        cfg.disableTheming = con.disableTheming;
        cfg.enableFontSmoothing = con.enableFontSmoothing;
        cfg.clientName = "LiteRDP-Android";

        client = new RdpClient(cfg, this);
        desktopView.setClient(client);
        desktopView.setFrameSize(con.width, con.height);
        DebugLog.d("发起连接 " + con.host + ":" + con.port + " 用户=" + con.username
                + " 安全模式=" + con.securityMode + " " + con.width + "x" + con.height
                + " " + con.colorDepth + "bpp");
        client.connect();
    }

    private void setupToolbar() {
        addToolButton("⌨", new View.OnClickListener() {
            public void onClick(View v) {
                desktopView.showKeyboard();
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
        btnWin = addLatchButton("Win", new View.OnClickListener() {
            public void onClick(View v) {
                winLatch = !winLatch;
                syncLatches();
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
        addToolButton(Prefs.getTouchMode(this) == DesktopView.TOUCH_POINTER ? "🖱" : "☝",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        int mode = Prefs.getTouchMode(DesktopActivity.this) == DesktopView.TOUCH_DIRECT
                                ? DesktopView.TOUCH_POINTER : DesktopView.TOUCH_DIRECT;
                        Prefs.setTouchMode(DesktopActivity.this, mode);
                        desktopView.setTouchMode(mode);
                        ToastHelper.show(DesktopActivity.this, mode == DesktopView.TOUCH_POINTER
                                ? R.string.touch_pointer_mode : R.string.touch_direct_mode);
                        ((Button) v).setText(mode == DesktopView.TOUCH_POINTER ? "🖱" : "☝");
                    }
                });
        addToolButton("🔍", new View.OnClickListener() {
            public void onClick(View v) {
                int mode = (desktopView.getScaleMode() + 1) % 3;
                desktopView.setScaleMode(mode);
                Prefs.setScaleMode(DesktopActivity.this, mode);
                ToastHelper.show(DesktopActivity.this,
                        mode == 0 ? R.string.scale_fit : (mode == 1 ? R.string.scale_fill : R.string.scale_100));
            }
        });
        addToolButton("📋", new View.OnClickListener() {
            public void onClick(View v) {
                pasteFromLocal();
            }
        });
        addToolButton("✕", new View.OnClickListener() {
            public void onClick(View v) {
                new AlertDialog.Builder(DesktopActivity.this)
                        .setMessage(R.string.confirm_disconnect)
                        .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                if (client != null) client.disconnect("已断开");
                                finish();
                            }
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            }
        });
        syncLatches();
    }

    private Button addToolButton(String label, View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.buttonBarButtonStyle);
        b.setText(label);
        b.setMinWidth((int) (46 * getResources().getDisplayMetrics().density));
        b.setOnClickListener(l);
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

    private void syncLatches() {
        desktopView.setLatches(ctrlLatch, altLatch, shiftLatch, winLatch);
        highlight(btnCtrl, ctrlLatch);
        highlight(btnAlt, altLatch);
        highlight(btnShift, shiftLatch);
        highlight(btnWin, winLatch);
    }

    private void highlight(Button b, boolean on) {
        if (b == null) return;
        b.setTextColor(on ? 0xFF80C0FF : 0xFFDDDDDD);
        b.setBackgroundColor(on ? 0xFF3060A0 : 0x00000000);
    }

    private void toggleToolbar() {
        toolbarVisible = !toolbarVisible;
        toolbarScroll.setVisibility(toolbarVisible ? View.VISIBLE : View.GONE);
    }

    private void pasteFromLocal() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData cd = cm.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence text = cd.getItemAt(0).coerceToText(this);
                if (text != null && client != null) {
                    byte[] utf16 = com.literdp.rdp.Ntlm.utf16(text.toString());
                    byte[] payload = new byte[utf16.length + 2];
                    System.arraycopy(utf16, 0, payload, 0, utf16.length);
                    if (client.getCliprdrChannelId() > 0) {
                        client.sendChannelData(client.getCliprdrChannelId(),
                                com.literdp.rdp.ClipRdr.buildFormatDataResponse(payload));
                        ToastHelper.show(this, R.string.clipboard_sent);
                    }
                }
            }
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

    // ---------- RdpListener (reader thread) ----------
    public void onStateChanged(final int state, final String detail) {
        ui.post(new Runnable() {
            public void run() {
                if (progressDialog != null && state != RdpClient.STATE_ACTIVE) {
                    progressDialog.setMessage(stateMessage(state) + (detail.isEmpty() ? "" : "\n" + detail));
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

    public void onFrameUpdated(final int l, final int t, final int r, final int b) {
        ui.post(new Runnable() {
            public void run() {
                desktopView.updateRegion(client.fb.pixels, l, t, r, b);
            }
        });
    }

    public void onPointer(final int x, final int y, final int hx, final int hy,
                          final int[] argb, final int w, final int h, final boolean visible) {
        ui.post(new Runnable() {
            public void run() {
                desktopView.setCursor(argb, w, h, x, y, visible);
            }
        });
    }

    public void onClipboardText(final String text) {
        ui.post(new Runnable() {
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("rdp", text));
                    ToastHelper.show(DesktopActivity.this, R.string.clipboard_received);
                } catch (Exception ignored) {
                }
            }
        });
    }

    public byte[] onRequestClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData cd = cm.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence text = cd.getItemAt(0).coerceToText(this);
                if (text != null) {
                    byte[] utf16 = com.literdp.rdp.Ntlm.utf16(text.toString());
                    byte[] out = new byte[utf16.length + 2];
                    System.arraycopy(utf16, 0, out, 0, utf16.length);
                    return out;
                }
            }
        } catch (Exception ignored) {
        }
        return new byte[0];
    }

    public void onSessionEnded(final String reason) {
        DebugLog.d("会话结束: " + reason);
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing()) return;
                dismissProgress();
                ToastHelper.show(DesktopActivity.this, reason);
                if (!isFinishing()) finish();
            }
        });
    }

    public void onError(final String message, final Throwable t) {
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
        if (keyCode == KeyEvent.KEYCODE_BACK && toolbarVisible && Prefs.isTv(this)) {
            toggleToolbar();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (client != null) client.disconnect("已退出");
    }
}
