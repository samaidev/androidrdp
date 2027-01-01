package com.literdp.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机自启后台调试服务（无需 root）。
 * 系统开机广播拉起进程后，Application.onCreate() 会调用 DebugServer.apply(this)；
 * 这里再显式确保一次，方便电视盒重启后无需手动打开 App 即可继续局域网自更新/自调试。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null) return;
            String action = intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                    && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
                return;
            }
            DebugServer.apply(context.getApplicationContext());
            DebugLog.d("开机完成，后台调试服务已自动启动");
        } catch (Throwable ignored) {
        }
    }
}
