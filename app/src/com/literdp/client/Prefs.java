package com.literdp.client;

import android.content.Context;
import android.content.SharedPreferences;

/** App-level settings. */
public final class Prefs {
    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("prefs", Context.MODE_PRIVATE);
    }

    public static int getScaleMode(Context c) { return sp(c).getInt("scaleMode", 0); } // 0 fit, 1 fill, 2 100%
    public static void setScaleMode(Context c, int v) { sp(c).edit().putInt("scaleMode", v).apply(); }

    public static int getTouchMode(Context c) { return sp(c).getInt("touchMode", 0); } // 0 direct, 1 pointer
    public static void setTouchMode(Context c, int v) { sp(c).edit().putInt("touchMode", v).apply(); }

    public static boolean getTrustAll(Context c) { return sp(c).getBoolean("trustAll", true); }
    public static void setTrustAll(Context c, boolean v) { sp(c).edit().putBoolean("trustAll", v).apply(); }

    public static boolean getKeepScreenOn(Context c) { return sp(c).getBoolean("keepOn", true); }
    public static void setKeepScreenOn(Context c, boolean v) { sp(c).edit().putBoolean("keepOn", v).apply(); }

    public static boolean getDebugServerOn(Context c) { return sp(c).getBoolean("debugServerOn", true); }
    public static void setDebugServerOn(Context c, boolean v) { sp(c).edit().putBoolean("debugServerOn", v).apply(); }

    public static int getDebugServerPort(Context c) {
        int p = sp(c).getInt("debugServerPort", DebugServer.DEFAULT_PORT);
        return (p >= 1024 && p <= 65535) ? p : DebugServer.DEFAULT_PORT;
    }
    public static void setDebugServerPort(Context c, int v) { sp(c).edit().putInt("debugServerPort", v).apply(); }

    public static boolean isTv(Context c) {
        android.app.UiModeManager um = (android.app.UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
        return um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION;
    }

    /**
     * 是否在画面上绘制远程 Windows 光标。
     * 电视盒子(Android 4.4)的系统指针由 SurfaceFlinger 自带图层绘制, 应用无法隐藏;
     * 默认 false: 不画远程光标, 只保留电视自带指针, 位置与点击完全一致(不会出现两个指针重叠)。
     */
    public static boolean getShowRemoteCursor(Context c) { return sp(c).getBoolean("showRemoteCursor", false); }
    public static void setShowRemoteCursor(Context c, boolean v) { sp(c).edit().putBoolean("showRemoteCursor", v).apply(); }

    /** 悬浮菜单按钮的位置 (px, 相对屏幕左上角); -1 表示尚未设置(默认右下角)。 */
    public static int getHandleX(Context c) { return sp(c).getInt("handleX", -1); }
    public static int getHandleY(Context c) { return sp(c).getInt("handleY", -1); }
    public static void setHandlePos(Context c, int x, int y) {
        sp(c).edit().putInt("handleX", x).putInt("handleY", y).apply();
    }

    // ---------- 画质档位: 0=流畅 960x540, 1=标准 1280x720, 2=高清 1920x1080 ----------
    public static int getQuality(Context c) {
        int q = sp(c).getInt("quality", 1);
        return (q >= 0 && q <= 2) ? q : 1;
    }
    public static void setQuality(Context c, int q) { sp(c).edit().putInt("quality", q).apply(); }

    public static String qualityName(int q) {
        return q == 0 ? "流畅" : (q == 2 ? "高清" : "标准");
    }

    /** 返回该画质档位对应的远程桌面分辨率 {宽, 高} (16:9)。 */
    public static int[] qualitySize(int q) {
        if (q == 0) return new int[]{960, 540};
        if (q == 2) return new int[]{1920, 1080};
        return new int[]{1280, 720};
    }

    // ---------- 自动更新 ----------
    /** 默认从 GitHub 仓库 update.json 检查更新 (tag 发布时由 CI 自动生成)。 */
    public static final String DEFAULT_UPDATE_URL =
            "https://raw.githubusercontent.com/samaidev/androidrdp/main/update.json";
    static final String[] OLD_DEFAULT_UPDATE_URLS = {
            "http://192.168.3.16:8090/update.json",
            "http://192.168.3.16:8091/update.json"
    };

    public static String getUpdateUrl(Context c) {
        String u = sp(c).getString("updateUrl", DEFAULT_UPDATE_URL);
        if (u == null) return "";
        u = u.trim();
        // 旧版本写入的局域网默认地址自动迁移到 GitHub 仓库
        if (u.isEmpty()) return DEFAULT_UPDATE_URL;
        for (String old : OLD_DEFAULT_UPDATE_URLS) {
            if (old.equals(u)) return DEFAULT_UPDATE_URL;
        }
        return u;
    }
    public static void setUpdateUrl(Context c, String v) { sp(c).edit().putString("updateUrl", v == null ? "" : v.trim()).apply(); }

    /** 是否把电视 U 盘共享到远程 Windows (RDP 磁盘重定向)。 */
    public static boolean getUsbRedirect(Context c) { return sp(c).getBoolean("usbRedirect", true); }
    public static void setUsbRedirect(Context c, boolean v) { sp(c).edit().putBoolean("usbRedirect", v).apply(); }

    public static boolean getAutoUpdate(Context c) { return sp(c).getBoolean("autoUpdate", true); }
    public static void setAutoUpdate(Context c, boolean v) { sp(c).edit().putBoolean("autoUpdate", v).apply(); }

    /** 电脑列表排序方式: 0 最近使用, 1 按名称, 2 按地址, 3 手动排序。 */
    public static int getConnectionSortMode(Context c) {
        int m = sp(c).getInt("connectionSortMode", Store.SORT_RECENT);
        return (m >= 0 && m <= Store.SORT_MANUAL) ? m : Store.SORT_RECENT;
    }
    public static void setConnectionSortMode(Context c, int v) { sp(c).edit().putInt("connectionSortMode", v).apply(); }

    /** 已自动弹窗提示过的版本号, 同一版本只提示一次。 */
    public static int getLastUpdatePrompt(Context c) { return sp(c).getInt("lastUpdatePrompt", 0); }
    public static void setLastUpdatePrompt(Context c, int v) { sp(c).edit().putInt("lastUpdatePrompt", v).apply(); }
}
