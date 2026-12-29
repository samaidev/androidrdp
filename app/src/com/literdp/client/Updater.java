package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 局域网自动更新:
 *   1. 从本机更新服务读取 update.json (默认 http://192.168.3.16:8090/update.json)
 *   2. 若 versionCode 比当前 App 新, 弹窗提示"立即更新"
 *   3. 下载 APK 到应用外部目录并校验, 然后调起系统安装器, 由用户在电视上手动点"安装"
 * 服务端目录结构: update.json + LiteRDP.apk (见 scripts/update_server.ps1)
 */
public final class Updater {
    public static final String APK_NAME = "LiteRDP-update.apk";
    private static final Object LOCK = new Object();
    private static long lastAutoCheckAt = 0;
    private static volatile boolean checking = false;
    private static volatile boolean downloading = false;
    private static volatile String lastStatus = "未检查";
    private static volatile int promptedCode = 0;

    public static class Info {
        public int versionCode;
        public String versionName = "";
        public String apkUrl = "";
        public long size = -1;
        public String sha256 = "";
        public String notes = "";
    }

    public interface CheckCallback {
        void onResult(boolean ok, Info info, String message);
    }

    private interface ProgressCallback {
        void onProgress(int percent);
    }

    private Updater() {}

    public static int currentVersionCode(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static String currentVersionName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    public static String getLastStatus() {
        return lastStatus;
    }

    /** 启动时自动检查: 发现新版本弹窗询问。同一版本只自动提示一次, 避免每次回主界面都弹。 */
    public static void autoCheck(final Activity act) {
        if (act == null) return;
        if (!Prefs.getAutoUpdate(act)) return;
        String url = Prefs.getUpdateUrl(act);
        if (url == null || url.trim().isEmpty()) return;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (checking || downloading) return;
            if (now - lastAutoCheckAt < 60000) return;
            lastAutoCheckAt = now;
        }
        final Context app = act.getApplicationContext();
        checkAsync(app, new CheckCallback() {
            public void onResult(final boolean ok, final Info info, final String message) {
                if (!ok || info == null) return;
                if (info.versionCode <= currentVersionCode(app)) return;
                if (info.versionCode <= promptedCode) return;
                promptedCode = info.versionCode;
                act.runOnUiThread(new Runnable() {
                    public void run() {
                        try {
                            if (!act.isFinishing()) showUpdateDialog(act, info);
                        } catch (Throwable t) {
                            DebugLog.e("显示更新弹窗失败", t);
                        }
                    }
                });
            }
        });
    }

    /** 手动检查更新 (设置页按钮)。 */
    public static void manualCheck(final Activity act, final Runnable onUiRefresh) {
        if (act == null) return;
        synchronized (LOCK) {
            if (checking) {
                ToastHelper.show(act, "正在检查更新…");
                return;
            }
        }
        final Context app = act.getApplicationContext();
        checkAsync(app, new CheckCallback() {
            public void onResult(final boolean ok, final Info info, final String message) {
                act.runOnUiThread(new Runnable() {
                    public void run() {
                        if (ok && info != null && info.versionCode > currentVersionCode(app)) {
                            showUpdateDialog(act, info);
                        } else if (ok) {
                            ToastHelper.show(act, message);
                        } else {
                            new AlertDialog.Builder(act)
                                    .setTitle("检查更新失败")
                                    .setMessage(message)
                                    .setPositiveButton(android.R.string.ok, null)
                                    .show();
                        }
                        if (onUiRefresh != null) onUiRefresh.run();
                    }
                });
            }
        });
    }

    /** 后台检查更新服务。 */
    public static void checkAsync(final Context ctx, final CheckCallback cb) {
        final Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (checking) {
                if (cb != null) cb.onResult(false, null, "正在检查更新");
                return;
            }
            checking = true;
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                Info info = null;
                String msg;
                try {
                    info = fetchInfo(app);
                    int cur = currentVersionCode(app);
                    if (info.versionCode > cur) {
                        msg = "发现新版本 " + info.versionName + " (" + info.versionCode + ")，当前 "
                                + currentVersionName(app) + " (" + cur + ")";
                    } else {
                        msg = "已是最新版本 " + currentVersionName(app) + " (" + cur + ")";
                    }
                    ok = true;
                    lastStatus = msg;
                    DebugLog.d("检查更新: " + msg);
                } catch (Throwable e) {
                    msg = "无法连接更新服务: " + e.getMessage() + "\n" + Prefs.getUpdateUrl(app);
                    lastStatus = "检查失败: " + e.getMessage();
                    DebugLog.e("检查更新失败", e);
                } finally {
                    synchronized (LOCK) {
                        checking = false;
                    }
                }
                if (cb != null) cb.onResult(ok, info, msg);
            }
        }, "literdp-update-check");
        t.setDaemon(true);
        t.start();
    }

    /** 同步检查并返回文本结果 (供调试服务 /update 使用)。 */
    public static String checkSyncText(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            String url = Prefs.getUpdateUrl(ctx);
            sb.append("updateUrl: ").append(url).append('\n');
            Info info = fetchInfo(ctx);
            int cur = currentVersionCode(ctx);
            sb.append("current: ").append(currentVersionName(ctx)).append(" (").append(cur).append(")\n");
            sb.append("server: ").append(info.versionName).append(" (").append(info.versionCode).append(")\n");
            sb.append("apkUrl: ").append(info.apkUrl).append('\n');
            sb.append("size: ").append(info.size).append('\n');
            sb.append("sha256: ").append(info.sha256).append('\n');
            sb.append("notes: ").append(info.notes).append('\n');
            sb.append("hasUpdate: ").append(info.versionCode > cur).append('\n');
            sb.append("lastStatus: ").append(lastStatus).append('\n');
            return sb.toString();
        } catch (Throwable e) {
            return "ERROR: " + e + "\nupdateUrl: " + Prefs.getUpdateUrl(ctx)
                    + "\nlastStatus: " + lastStatus + "\n";
        }
    }

    private static Info fetchInfo(Context ctx) throws Exception {
        String urlStr = Prefs.getUpdateUrl(ctx);
        if (urlStr == null || urlStr.trim().isEmpty()) throw new Exception("未配置更新地址");
        URL u = new URL(urlStr.trim());
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        conn.setUseCaches(false);
        conn.setRequestProperty("Cache-Control", "no-cache");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        InputStream in = conn.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 65536) throw new Exception("update.json 过大");
            }
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            conn.disconnect();
        }
        String body = new String(bos.toByteArray(), "UTF-8").trim();
        JSONObject j = new JSONObject(body);
        Info info = new Info();
        info.versionCode = j.getInt("versionCode");
        info.versionName = j.optString("versionName", String.valueOf(info.versionCode));
        String apk = j.optString("url", j.optString("apk", "LiteRDP.apk"));
        info.apkUrl = new URL(u, apk).toString();
        info.size = j.optLong("size", -1);
        info.sha256 = j.optString("sha256", "");
        info.notes = j.optString("notes", "");
        return info;
    }

    private static void showUpdateDialog(final Activity act, final Info info) {
        String msg = "发现新版本 " + info.versionName + " (版本号 " + info.versionCode + ")\n当前版本 "
                + currentVersionName(act) + " (" + currentVersionCode(act) + ")";
        if (info.notes != null && !info.notes.isEmpty()) msg += "\n\n" + info.notes;
        msg += "\n\n是否立即下载并安装？";
        new AlertDialog.Builder(act)
                .setTitle("发现新版本")
                .setMessage(msg)
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        downloadAndInstall(act, act, info);
                    }
                })
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 下载 APK 并调起系统安装器 (电视上由用户点"安装"确认)。 */
    public static void downloadAndInstall(final Context ctx, final Activity uiAct, final Info info) {
        final Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (downloading) {
                if (uiAct != null) ToastHelper.show(uiAct, "正在下载更新, 请稍候…");
                return;
            }
            downloading = true;
        }
        final ProgressDialog pd;
        if (uiAct != null) {
            pd = new ProgressDialog(uiAct);
            pd.setTitle("正在下载更新");
            pd.setMessage("版本 " + info.versionName);
            pd.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
            pd.setMax(100);
            pd.setCancelable(false);
            try { pd.show(); } catch (Throwable ignored) {}
        } else {
            pd = null;
        }

        Thread t = new Thread(new Runnable() {
            public void run() {
                String err = null;
                File apkFile = null;
                try {
                    DebugLog.d("开始下载更新: " + info.apkUrl);
                    apkFile = downloadFile(app, info, new ProgressCallback() {
                        public void onProgress(final int percent) {
                            if (pd != null && uiAct != null) {
                                uiAct.runOnUiThread(new Runnable() {
                                    public void run() {
                                        try { pd.setProgress(percent); } catch (Throwable ignored) {}
                                    }
                                });
                            }
                        }
                    });
                    DebugLog.d("更新包下载完成: " + apkFile.getAbsolutePath() + " (" + apkFile.length() + " 字节)");
                } catch (Throwable e) {
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                    DebugLog.e("下载更新失败", e);
                } finally {
                    synchronized (LOCK) {
                        downloading = false;
                    }
                }
                final String ferr = err;
                final File ffile = apkFile;
                if (uiAct != null) {
                    uiAct.runOnUiThread(new Runnable() {
                        public void run() {
                            try { if (pd != null && pd.isShowing()) pd.dismiss(); } catch (Throwable ignored) {}
                            if (ffile != null) {
                                installApk(uiAct, ffile);
                            } else {
                                new AlertDialog.Builder(uiAct)
                                        .setTitle("更新失败")
                                        .setMessage("下载更新包失败: " + ferr)
                                        .setPositiveButton(android.R.string.ok, null)
                                        .show();
                            }
                        }
                    });
                } else if (ffile != null) {
                    installApk(app, ffile);
                }
            }
        }, "literdp-update-download");
        t.setDaemon(true);
        t.start();
    }

    private static File downloadFile(Context app, Info info, ProgressCallback cb) throws Exception {
        URL u = new URL(info.apkUrl);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(20000);
        conn.setUseCaches(false);
        conn.setRequestProperty("Cache-Control", "no-cache");
        int code = conn.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        long total = info.size > 0 ? info.size : conn.getContentLength();
        File dir = app.getExternalFilesDir("update");
        if (dir == null) dir = new File(app.getFilesDir(), "update");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法创建更新目录 " + dir);
        File tmp = new File(dir, APK_NAME + ".tmp");
        File out = new File(dir, APK_NAME);
        if (tmp.exists()) tmp.delete();
        InputStream in = conn.getInputStream();
        FileOutputStream fos = new FileOutputStream(tmp);
        MessageDigest md = null;
        if (info.sha256 != null && !info.sha256.isEmpty()) {
            try { md = MessageDigest.getInstance("SHA-256"); } catch (Throwable ignored) {}
        }
        long done = 0;
        int lastPct = -1;
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                if (md != null) md.update(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pct = (int) Math.min(100, done * 100 / total);
                    if (pct != lastPct) {
                        lastPct = pct;
                        if (cb != null) cb.onProgress(pct);
                    }
                }
            }
            fos.flush();
        } finally {
            try { fos.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
            conn.disconnect();
        }
        if (total > 0 && done != total) {
            tmp.delete();
            throw new Exception("下载不完整: " + done + "/" + total + " 字节");
        }
        if (md != null) {
            byte[] d = md.digest();
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < d.length; i++) hex.append(String.format("%02x", d[i] & 0xFF));
            if (!hex.toString().equalsIgnoreCase(info.sha256)) {
                tmp.delete();
                throw new Exception("APK 校验失败 (SHA-256 不匹配)");
            }
        }
        // 简单校验是否为 zip(APK)
        RandomAccessFile raf = new RandomAccessFile(tmp, "r");
        byte[] magic = new byte[2];
        boolean zip = raf.read(magic) == 2 && magic[0] == 'P' && magic[1] == 'K';
        raf.close();
        if (!zip) {
            tmp.delete();
            throw new Exception("下载的文件不是有效 APK");
        }
        if (out.exists()) out.delete();
        if (!tmp.renameTo(out)) throw new Exception("无法保存更新包");
        return out;
    }

    /** 调起系统安装器界面, 用户在电视上确认安装。 */
    public static void installApk(Context ctx, File apk) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ctx.startActivity(i);
            lastStatus = "已启动安装器: " + apk.getName();
            DebugLog.d("已调起系统安装器: " + apk.getAbsolutePath());
        } catch (Throwable t) {
            lastStatus = "调起安装器失败: " + t;
            DebugLog.e("调起系统安装器失败", t);
            try {
                ToastHelper.show(ctx, "无法调起安装器: " + t);
            } catch (Throwable ignored) {
            }
        }
    }
}
