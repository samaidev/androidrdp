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
 * - 每条日志同步追加到 files/literdp-app.log (崩溃也不丢)
 * - 未捕获异常写入 files/literdp-crash.log + 外部存储副本
 */
public final class DebugLog {
    private static final int MAX_LINES = 500;
    private static final LinkedList<String> buffer = new LinkedList<String>();
    private static final Object lock = new Object();
    private static final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss.SSS");

    private static File logFile;
    private static File crashFile;
    private static File crashFileExt;

    private DebugLog() {}

    /** 在 Application.onCreate 里调用, 初始化日志文件位置。 */
    public static void init(Context ctx) {
        try {
            logFile = new File(ctx.getFilesDir(), "literdp-app.log");
            crashFile = new File(ctx.getFilesDir(), "literdp-crash.log");
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) crashFileExt = new File(ext, "literdp-crash.log");
        } catch (Throwable ignored) {
        }
    }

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
            if (s.length() > 2400) s = s.substring(0, 2400) + "\n...(截断)";
            line += "\n" + s;
        }
        synchronized (lock) {
            buffer.addLast(line);
            while (buffer.size() > MAX_LINES) buffer.removeFirst();
        }
        try {
            Log.println("E".equals(level) ? Log.ERROR : ("W".equals(level) ? Log.WARN : Log.INFO),
                    "LiteRDP", msg + (t != null ? ": " + t : ""));
        } catch (Throwable ignored) {
        }
        appendFile(line);
    }

    private static void appendFile(String line) {
        if (logFile == null) return;
        FileOutputStream fos = null;
        try {
            if (logFile.length() > 200 * 1024) {
                // 超过 200KB: 只保留后半段
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logFile, "rw");
                long cut = Math.max(0, logFile.length() - 80 * 1024);
                byte[] tail = new byte[(int) (logFile.length() - cut)];
                raf.seek(cut);
                raf.readFully(tail);
                raf.setLength(0);
                raf.write(tail);
                raf.close();
            }
            fos = new FileOutputStream(logFile, true);
            fos.write((line + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
        }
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

    public static String dumpFile() {
        if (logFile == null || !logFile.exists()) return null;
        try {
            java.io.FileInputStream fis = new java.io.FileInputStream(logFile);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            fis.close();
            String s = bos.toString("UTF-8");
            return s.length() > 40000 ? "(前段截略)\n" + s.substring(s.length() - 40000) : s;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clear() {
        synchronized (lock) {
            buffer.clear();
        }
        try {
            if (logFile != null) logFile.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 附加到默认未捕获异常处理器: 落盘后仍交回系统处理。 */
    public static void attachCrashHandler(final Context ctx) {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread thread, Throwable ex) {
                try {
                    String head = "=== LiteRDP 崩溃报告 ===\n"
                            + "时间: " + new Date() + "\n"
                            + "设备: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                            + " API " + android.os.Build.VERSION.SDK_INT + "\n"
                            + "线程: " + thread.getName() + "\n\n";
                    String report = head + dump();
                    writeText(crashFile, report);
                    writeText(crashFileExt, report);
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    prev.uncaughtException(thread, ex);
                }
            }
        });
    }

    private static void writeText(File f, String s) {
        if (f == null) return;
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write(s.getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) {}
        }
    }

    /** 读崩溃日志文件内容, 没有则返回 null。 */
    public static String readCrashFile(Context ctx) {
        File[] candidates = {crashFile, crashFileExt,
                new File(ctx.getFilesDir(), "literdp-crash.log")};
        for (File f : candidates) {
            if (f != null && f.exists() && f.length() > 0) {
                try {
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
        return null;
    }
}
