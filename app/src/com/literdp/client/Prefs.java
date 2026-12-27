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

    public static boolean isTv(Context c) {
        android.app.UiModeManager um = (android.app.UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
        return um != null && um.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION;
    }
}
