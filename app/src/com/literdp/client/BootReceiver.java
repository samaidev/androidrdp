package com.literdp.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;

/**
 * 开机自启（无需 root）。
 * 很多电视盒/运营商 ROM 会拦截第三方应用的 BOOT_COMPLETED，因此同时监听
 * USER_PRESENT / CONNECTIVITY_CHANGE / QUICKBOOT / MY_PACKAGE_REPLACED 作为兜底：
 * 只要开机后系统发出任一广播，就启动后台调试服务；开机 3 分钟内的首次广播同时拉起主界面。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            Context app = context.getApplicationContext();
            boolean bootAction = Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                    || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action);
            boolean fallback = Intent.ACTION_USER_PRESENT.equals(action)
                    || "android.net.conn.CONNECTIVITY_CHANGE".equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
            if (!bootAction && !fallback) return;

            DebugLog.d("BootReceiver 收到广播: " + action);
            DebugServer.apply(app);

            // 开机 3 分钟内的广播（或真正的开机广播）拉起主界面；60 秒内只拉起一次
            long up = SystemClock.elapsedRealtime();
            boolean nearBoot = up < 180000L;
            if (bootAction || nearBoot) {
                SharedPreferences sp = app.getSharedPreferences("literdp_boot", Context.MODE_PRIVATE);
                long last = sp.getLong("last_ui_launch", -1L);
                if (last < 0 || up - last > 60000L || up < last) {
                    sp.edit().putLong("last_ui_launch", up).commit();
                    Intent ui = new Intent(app, SplashActivity.class);
                    ui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(ui);
                    DebugLog.d("BootReceiver 已拉起主界面");
                }
            }
        } catch (Throwable t) {
            try {
                DebugLog.w("BootReceiver 处理失败: " + t, null);
            } catch (Throwable ignored) {
            }
        }
    }
}
