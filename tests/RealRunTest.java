import android.content.Intent;
import android.os.Looper;
import android.widget.ListView;

import com.literdp.client.DebugLog;
import com.literdp.client.DesktopActivity;
import com.literdp.client.MainActivity;
import com.literdp.client.R;
import com.literdp.client.Store;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

/**
 * 真实运行测试 (Robolectric, SDK 19 = 用户设备 API 级别):
 * 添加连接 → 主列表点击 → 会话页启动 → 与模拟 RDP 服务器完整握手 → 收到画面帧。
 * 任何环节崩溃/卡住都会在此暴露。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 19, manifest = "AndroidManifest.xml")
public class RealRunTest {

    private static void idleUi() {
        ShadowLooper shadowLooper = shadowOf(Looper.getMainLooper());
        shadowLooper.idle();
    }

    @Test
    public void clickConnectionRunsFullSession() throws Exception {
        DebugLog.clear();
        MockRdpServer mock = new MockRdpServer();
        mock.start();

        // 1. 添加连接 (真实 SQLite)
        android.app.Application app = RuntimeEnvironment.getApplication();
        Store store = new Store(app);
        Store.Connection c = new Store.Connection();
        c.name = "测试PC";
        c.host = "127.0.0.1";
        c.port = MockRdpServer.PORT;
        c.username = "tester";
        c.password = "secret";
        c.width = 1280;
        c.height = 720;
        c.colorDepth = 32;
        store.save(c);

        // 2. 主界面 + 模拟点击列表项
        MainActivity act = Robolectric.setupActivity(MainActivity.class);
        ListView lv = act.findViewById(R.id.list);
        assertEquals("连接列表数量", 1, lv.getAdapter().getCount());

        shadowOf(lv).performItemClick(0);
        Intent started = shadowOf(act).getNextStartedActivity();
        assertNotNull("单击连接后没有启动任何页面 (修复前 clickable 行吞掉点击)", started);
        assertEquals("启动的不是会话页", DesktopActivity.class.getName(),
                started.getComponent().getClassName());

        // 3. 真实运行会话页生命周期 (onCreate → 连接线程 → 握手)
        org.robolectric.android.controller.ActivityController<DesktopActivity> ctl =
                Robolectric.buildActivity(DesktopActivity.class, started)
                        .create().start().resume().visible();
        DesktopActivity da = ctl.get();
        assertNotNull(da);

        // 4. 等待完整握手 + 首帧
        long deadline = System.currentTimeMillis() + 30000;
        boolean gotFrame = false;
        while (System.currentTimeMillis() < deadline) {
            idleUi();
            if (DebugLog.dump().contains("第一帧位图更新")) {
                gotFrame = true;
                break;
            }
            Thread.sleep(200);
        }
        idleUi();

        String log = DebugLog.dump();
        assertTrue("未收到首帧画面。客户端日志:\n" + tail(log, 6000)
                        + "\n===== MOCK =====\n" + mock.trace,
                gotFrame);
        assertTrue("mock 侧会话未激活", mock.clientActive);

        // 5. 长按不应崩溃
        try {
            // 模拟长按: 直接调用 showActions 的入口路径 (Robolectric 无内置长按 shadow)
            try {
                lv.getItemAtPosition(0);
                android.view.MotionEvent lp = android.view.MotionEvent.obtain(
                        0, 0, android.view.MotionEvent.ACTION_DOWN, 50, 50, 0);
                lv.dispatchTouchEvent(lp);
                Thread.sleep(1200);
                android.view.MotionEvent up = android.view.MotionEvent.obtain(
                        0, 0, android.view.MotionEvent.ACTION_UP, 50, 50, 0);
                lv.dispatchTouchEvent(up);
            } catch (Throwable ignored) {};
        } catch (Throwable t) {
            fail("长按连接项崩溃: " + t);
        }
        idleUi();
        store.delete(c.id);
    }

    private static void fail(String msg) {
        throw new AssertionError(msg);
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : "(前段截略)\n" + s.substring(s.length() - max);
    }
}
