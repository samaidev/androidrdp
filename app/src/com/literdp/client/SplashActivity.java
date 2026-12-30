package com.literdp.client;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.Window;

/** 启动页: 显示 samai.cc logo 和地址约 3 秒, 然后进入主界面。 */
public class SplashActivity extends Activity {
    private static final long SPLASH_MS = 3000;
    private final Handler handler = new Handler();
    private final Runnable next = new Runnable() {
        public void run() {
            if (isFinishing()) return;
            startActivity(new Intent(SplashActivity.this, MainActivity.class));
            finish();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            requestWindowFeature(Window.FEATURE_NO_TITLE);
            setContentView(R.layout.activity_splash);
            handler.postDelayed(next, SPLASH_MS);
        } catch (Throwable t) {
            next.run();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(next);
        super.onDestroy();
    }
}
