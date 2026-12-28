package com.literdp.client;

import android.app.Application;

/** Application 入口: 安装崩溃日志处理器 + 打开协议栈日志。 */
public class LiteRdpApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        DebugLog.attachCrashHandler(this);
        DebugLog.d("应用启动 API=" + android.os.Build.VERSION.SDK_INT
                + " 设备=" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
        // 协议栈日志桥接到 DebugLog
        com.literdp.rdp.RdpClient.logSink = new com.literdp.rdp.RdpClient.LogSink() {
            public void log(String level, String msg) {
                if ("E".equals(level)) {
                    DebugLog.e(msg, null);
                } else if ("W".equals(level)) {
                    DebugLog.w(msg, null);
                } else {
                    DebugLog.d(msg);
                }
            }
        };
    }
}
