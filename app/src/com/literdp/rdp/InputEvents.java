package com.literdp.rdp;

/**
 * Client input event builders (slowpath TS_INPUT PDUs).
 * Pure Java.
 */
public final class InputEvents {
    public static final int INPUT_EVENT_SYNC = 0;
    public static final int INPUT_EVENT_MOUSE = 1;
    public static final int INPUT_EVENT_SCANCODE = 4;
    public static final int INPUT_EVENT_UNICODE = 5;
    public static final int INPUT_EVENT_MOUSEX = 6;

    // keyboard flags
    public static final int KBD_RELEASE = 0x0100;
    public static final int KBD_EXTENDED = 0x0200;
    public static final int KBD_EXTENDED1 = 0x0400;

    // pointer flags
    public static final int PTR_MOVE = 0x0800;
    public static final int PTR_DOWN = 0x8000;
    public static final int PTR_BUTTON1 = 0x01;
    public static final int PTR_BUTTON2 = 0x02;
    public static final int PTR_BUTTON3 = 0x04;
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
        int wheelFlags = flags | PTR_WHEEL;
        if (delta < 0) wheelFlags |= PTR_WHEEL_NEGATIVE;
        int encoded = delta & 0xFF;
        if (delta < 0) encoded = 256 + delta;
        events.ensure(16);
        events.w32(0);
        events.w16(INPUT_EVENT_MOUSEX);
        events.w16(wheelFlags | ((encoded & 0xFF) << 8));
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
