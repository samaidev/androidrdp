package com.literdp.rdp;

/**
 * Client input event builders (slowpath TS_INPUT PDUs).
 * Pure Java.
 */
public final class InputEvents {
    // MS-RDPBCGR 2.2.8.1.1.3.1.1 Slow-Path Input Event messageType
    public static final int INPUT_EVENT_SYNC = 0x0000;
    public static final int INPUT_EVENT_SCANCODE = 0x0004;
    public static final int INPUT_EVENT_UNICODE = 0x0005;
    public static final int INPUT_EVENT_MOUSE = 0x8001;
    public static final int INPUT_EVENT_MOUSEX = 0x8002;

    // keyboard flags (MS-RDPBCGR KBDFLAGS_*)
    public static final int KBD_RELEASE = 0x8000;
    public static final int KBD_EXTENDED = 0x0100;
    public static final int KBD_EXTENDED1 = 0x0200;

    // pointer flags
    public static final int PTR_MOVE = 0x0800;
    public static final int PTR_DOWN = 0x8000;
    public static final int PTR_BUTTON1 = 0x1000;
    public static final int PTR_BUTTON2 = 0x2000;
    public static final int PTR_BUTTON3 = 0x4000;
    public static final int PTR_WHEEL = 0x0200;
    public static final int PTR_HWHEEL = 0x0400;
    public static final int PTR_WHEEL_NEGATIVE = 0x0100;

    // synchronize toggle flags
    public static final int SYNC_SCROLL_LOCK = 0x01;
    public static final int SYNC_NUM_LOCK = 0x02;
    public static final int SYNC_CAPS_LOCK = 0x04;
    public static final int SYNC_KANA_LOCK = 0x08;

    private final Stream events = new Stream(2048);
    private int count;

    public void addKeyboardEvent(int flags, int scancode) {
        events.ensure(16);
        events.w32(0);            // eventTime
        events.w16(INPUT_EVENT_SCANCODE);
        events.w16(flags);
        events.w16(scancode & 0xFF);
        events.w16(0);
        count++;
    }

    public void addUnicodeEvent(int flags, int unicode) {
        events.ensure(16);
        events.w32(0);
        events.w16(INPUT_EVENT_UNICODE);
        events.w16(flags);
        events.w16(unicode & 0xFFFF);
        events.w16(0);
        count++;
    }

    public void addMouseEvent(int flags, int x, int y) {
        events.ensure(16);
        events.w32(0);
        events.w16(INPUT_EVENT_MOUSE);
        events.w16(flags);
        events.w16(x & 0xFFFF);
        events.w16(y & 0xFFFF);
        count++;
    }

    public void addWheelEvent(int flags, int delta, int x, int y) {
        // 滚轮是普通指针事件 (messageType = INPUT_EVENT_MOUSE 0x8001) + PTRFLAGS_WHEEL 标志位。
        // 之前误用了 INPUT_EVENT_MOUSEX (0x8002, 需要额外的 POINTERX 字段), 服务器解析失败会直接
        // 回 Error Info PDU (0x10d0) 并断开连接 —— 这就是“一滚轮就崩溃/断开”的根因。
        int rotation = Math.abs(delta);
        if (rotation > 0xFF) rotation = 0xFF;
        int wheelFlags = flags | PTR_WHEEL;
        if (delta < 0) wheelFlags |= PTR_WHEEL_NEGATIVE;
        wheelFlags |= (rotation & 0xFF);
        events.ensure(16);
        events.w32(0);
        events.w16(INPUT_EVENT_MOUSE);
        events.w16(wheelFlags);
        events.w16(x & 0xFFFF);
        events.w16(y & 0xFFFF);
        count++;
    }

    public void addSynchronizeEvent(int toggleFlags) {
        events.ensure(16);
        events.w32(0);
        events.w16(INPUT_EVENT_SYNC);
        events.w16(0);
        events.w32(toggleFlags);
        count++;
    }

    /** Wrap accumulated events into a Client Input PDU body (without share headers). */
    public byte[] finish() {
        if (count == 0) return null;
        Stream s = new Stream(events.pos + 4);
        s.w16(count);
        s.w16(0); // pad
        s.writeBytes(events.data, 0, events.pos);
        byte[] out = s.trim();
        events.pos = 0;
        events.length = 0;
        count = 0;
        return out;
    }

    public boolean isEmpty() { return count == 0; }
}
