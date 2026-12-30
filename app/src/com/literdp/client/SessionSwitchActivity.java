package com.literdp.client;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * 无界面中转页: DesktopActivity 是 singleTop，直接 startActivity 会复用当前实例而不是新建。
 * 切换已登录电脑时先 finish 旧会话页，再经过本页启动目标会话页，保证新页面绑定的是目标电脑。
 */
public class SessionSwitchActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        long id = getIntent() == null ? -1 : getIntent().getLongExtra("id", -1);
        if (id > 0) {
            Intent it = new Intent(this, DesktopActivity.class);
            it.putExtra("id", id);
            startActivity(it);
        }
        finish();
        try {
            overridePendingTransition(0, 0);
        } catch (Throwable ignored) {
        }
    }
}
