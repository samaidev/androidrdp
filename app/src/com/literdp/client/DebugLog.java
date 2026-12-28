package com.literdp.client;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedList;

/**
 * 应用内调试日志:
 * - 内存环形缓冲 (最近 500 条), 可在设置页查看
 * - 未捕获异常写入 files/literdp-crash.log (崩溃后可从设置页查看)
 */
public final class DebugLog {
    private static final int MAX_LINES = 500;
    private static final LinkedList<String> buffer = new LinkedList<String>();
    private static final Object lock = new Object();
    private static final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss.SSS");

    private DebugLog() {}

    public static void d(String msg) { add("I", msg, null); }
    public static void d(String msg, Throwable t) { add("I", msg, t); }
    public static void w(String msg, Throwable t) { add("W", msg, t); }
    public static void e(String msg, Throwable t) { add("E", msg, t); }

    private static void add(String level, String msg, Throwable t) {
        String line = fmt.format(new Date()) + " " + level + "/" + msg;
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            String s = sw.toString();
            if (s.length() > 1600) s = s.substring(0, 1600) + "\n...(截断)";
            line += "\n" + s;
        }
        synchronized (lock) {
            buffer.addLast(line);
            while (buffer.size() > MAX_LINES) buffer.removeFirst();
        }
        Log.println("E".equals(level) ? Log.ERROR : ("W".equals(level) ? Log.WARN : Log.INFO),
                "LiteRDP", msg + (t != null ? ": " + t : ""));
    }

    public static String dump() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            for (String line : buffer) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            if (sb.length() > 30000) {
                return "(前段截略)\n" + sb.substring(sb.length() - 30000);
            }
            return sb.toString();
        }
    }

    public static void clear() {
        synchronized (lock) {
            buffer.clear();
        }
    }

    /** 附加到默认未捕获异常处理器: 落盘后仍交回系统处理。 */
    public static void attachCrashHandler(final Context ctx) {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable ex) {
                add("E", "未捕获异常 (线程 " + thread.getName() + ")", ex);
                try {
                    StringBuilder sb = new StringBuilder();
                    sb.append("=== LiteRDP 崩溃报告 ===\n");
                    sb.append("时间: ").append(new Date()).append('\n');
                    sb.append("设备: ").append(android.os.Build.MANUFACTURER).append(' ')
                            .append(android.os.Build.MODEL)
                            .append(" API ").append(android.os.Build.VERSION.SDK_INT).append('\n');
                    sb.append("线程: ").append(thread.getName()).append("\n\n");
                    sb.append(dump());
                    FileOutputStream fos = ctx.openFileOutput("literdp-crash.log", Context.MODE_PRIVATE);
                    fos.write(sb.toString().getBytes("UTF-8"));
                    fos.close();
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    prev.uncaughtException(thread, ex);
                }
            }
        });
    }

    /** 读崩溃日志文件内容, 没有则返回 null。 */
    public static String readCrashFile(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), "literdp-crash.log");
            if (!f.exists()) return null;
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            fis.close();
            return bos.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }
}
