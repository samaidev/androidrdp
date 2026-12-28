package com.literdp.client;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * 致命错误兜底界面: 任何初始化异常都不再闪退,
 * 而是把完整堆栈 + 日志显示在屏幕上, 供用户复制反馈。
 */
public final class DebugUi {
    private DebugUi() {}

    /** 用错误报告界面替换 activity 内容, 返回 true=已接管。 */
    public static boolean showFatal(final Activity activity, String title, Throwable t) {
        try {
            String stack = stackOf(t);
            DebugLog.e(title, t);
            String body = "【" + title + "】\n" + stack
                    + "\n\n===== 运行日志 =====\n" + DebugLog.dump();

            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setBackgroundColor(Color.BLACK);
            box.setPadding(px(activity, 12), px(activity, 12), px(activity, 12), px(activity, 12));

            TextView tv = new TextView(activity);
            tv.setText(body);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(11);
            tv.setTypeface(android.graphics.Typeface.MONOSPACE);

            ScrollView sv = new ScrollView(activity);
            sv.addView(tv);
            box.addView(sv, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

            LinearLayout buttons = new LinearLayout(activity);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            buttons.setGravity(Gravity.CENTER);
            Button copy = new Button(activity);
            copy.setText("复制以上内容");
            copy.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        ClipboardManager cm = (ClipboardManager)
                                activity.getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(ClipData.newPlainText("literdp-debug",
                                DebugLog.dump() + "\n" + DebugLog.readCrashFile(activity)));
                        ToastHelper.show(activity, "已复制");
                    } catch (Throwable ignored) {
                    }
                }
            });
            Button close = new Button(activity);
            close.setText("关闭应用");
            close.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    activity.finish();
                }
            });
            buttons.addView(copy);
            buttons.addView(close);
            box.addView(buttons);

            activity.setContentView(box);
            return true;
        } catch (Throwable inner) {
            DebugLog.e("错误报告界面本身失败", inner);
            return false;
        }
    }

    public static String stackOf(Throwable t) {
        if (t == null) return "(无异常对象)";
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static int px(Context c, int dp) {
        return (int) (dp * c.getResources().getDisplayMetrics().density);
    }
}
