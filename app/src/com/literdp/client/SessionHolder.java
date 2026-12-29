package com.literdp.client;

/**
 * 记录“最小化”到后台、仍保持连接的会话页 (同一时间只保留一个)。
 * 列表页据此显示“已连接”，并可一键回到会话或切换到别的电脑。
 */
final class SessionHolder {
    private static DesktopActivity active;

    private SessionHolder() {}

    static void set(DesktopActivity a) {
        active = a;
    }

    static void clear(DesktopActivity a) {
        if (active == a) active = null;
    }

    /** 返回仍然活着(未关闭)的后台会话，没有则 null。 */
    static DesktopActivity get() {
        DesktopActivity a = active;
        if (a == null) return null;
        if (a.isFinishing() || (android.os.Build.VERSION.SDK_INT >= 17 && a.isDestroyed())) {
            active = null;
            return null;
        }
        return a;
    }

    static boolean isActive(long connId) {
        DesktopActivity a = get();
        return a != null && a.connId == connId;
    }
}