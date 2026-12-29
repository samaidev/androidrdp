package com.literdp.client;

/**
 * Android KeyEvent / ASCII to RDP (Set 1) scancode mapping.
 */
public final class Keymaps {
    // MS-RDPBCGR keyboardFlags bits (TS_KEYBOARD_EVENT)
    public static final int KBD_RELEASE = 0x8000;   // KBDFLAGS_RELEASE
    public static final int KBD_EXTENDED = 0x0100;  // KBDFLAGS_EXTENDED
    public static final int KBD_EXTENDED1 = 0x0200; // KBDFLAGS_EXTENDED1 (PAUSE)

    /** Returns scancode with extended bit, or -1 if unknown. */
    public static int scancodeForKeyCode(int keyCode) {
        switch (keyCode) {
            case android.view.KeyEvent.KEYCODE_ESCAPE: return 0x01;
            case android.view.KeyEvent.KEYCODE_1: return 0x02;
            case android.view.KeyEvent.KEYCODE_2: return 0x03;
            case android.view.KeyEvent.KEYCODE_3: return 0x04;
            case android.view.KeyEvent.KEYCODE_4: return 0x05;
            case android.view.KeyEvent.KEYCODE_5: return 0x06;
            case android.view.KeyEvent.KEYCODE_6: return 0x07;
            case android.view.KeyEvent.KEYCODE_7: return 0x08;
            case android.view.KeyEvent.KEYCODE_8: return 0x09;
            case android.view.KeyEvent.KEYCODE_9: return 0x0A;
            case android.view.KeyEvent.KEYCODE_0: return 0x0B;
            case android.view.KeyEvent.KEYCODE_MINUS: return 0x0C;
            case android.view.KeyEvent.KEYCODE_EQUALS: return 0x0D;
            case android.view.KeyEvent.KEYCODE_DEL: return 0x0E; // backspace
            case android.view.KeyEvent.KEYCODE_FORWARD_DEL: return 0x53;
            case android.view.KeyEvent.KEYCODE_TAB: return 0x0F;
            case android.view.KeyEvent.KEYCODE_Q: return 0x10;
            case android.view.KeyEvent.KEYCODE_W: return 0x11;
            case android.view.KeyEvent.KEYCODE_E: return 0x12;
            case android.view.KeyEvent.KEYCODE_R: return 0x13;
            case android.view.KeyEvent.KEYCODE_T: return 0x14;
            case android.view.KeyEvent.KEYCODE_Y: return 0x15;
            case android.view.KeyEvent.KEYCODE_U: return 0x16;
            case android.view.KeyEvent.KEYCODE_I: return 0x17;
            case android.view.KeyEvent.KEYCODE_O: return 0x18;
            case android.view.KeyEvent.KEYCODE_P: return 0x19;
            case android.view.KeyEvent.KEYCODE_LEFT_BRACKET: return 0x1A;
            case android.view.KeyEvent.KEYCODE_RIGHT_BRACKET: return 0x1B;
            case android.view.KeyEvent.KEYCODE_ENTER: return 0x1C;
            case android.view.KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x1C | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_CTRL_LEFT: return 0x1D;
            case android.view.KeyEvent.KEYCODE_CTRL_RIGHT: return 0x1D | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_A: return 0x1E;
            case android.view.KeyEvent.KEYCODE_S: return 0x1F;
            case android.view.KeyEvent.KEYCODE_D: return 0x20;
            case android.view.KeyEvent.KEYCODE_F: return 0x21;
            case android.view.KeyEvent.KEYCODE_G: return 0x22;
            case android.view.KeyEvent.KEYCODE_H: return 0x23;
            case android.view.KeyEvent.KEYCODE_J: return 0x24;
            case android.view.KeyEvent.KEYCODE_K: return 0x25;
            case android.view.KeyEvent.KEYCODE_L: return 0x26;
            case android.view.KeyEvent.KEYCODE_SEMICOLON: return 0x27;
            case android.view.KeyEvent.KEYCODE_APOSTROPHE: return 0x28;
            case android.view.KeyEvent.KEYCODE_GRAVE: return 0x29;
            case android.view.KeyEvent.KEYCODE_SHIFT_LEFT: return 0x2A;
            case android.view.KeyEvent.KEYCODE_BACKSLASH: return 0x2B;
            case android.view.KeyEvent.KEYCODE_Z: return 0x2C;
            case android.view.KeyEvent.KEYCODE_X: return 0x2D;
            case android.view.KeyEvent.KEYCODE_C: return 0x2E;
            case android.view.KeyEvent.KEYCODE_V: return 0x2F;
            case android.view.KeyEvent.KEYCODE_B: return 0x30;
            case android.view.KeyEvent.KEYCODE_N: return 0x31;
            case android.view.KeyEvent.KEYCODE_M: return 0x32;
            case android.view.KeyEvent.KEYCODE_COMMA: return 0x33;
            case android.view.KeyEvent.KEYCODE_PERIOD: return 0x34;
            case android.view.KeyEvent.KEYCODE_SLASH: return 0x35;
            case android.view.KeyEvent.KEYCODE_SHIFT_RIGHT: return 0x36;
            case android.view.KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 0x37;
            case android.view.KeyEvent.KEYCODE_ALT_LEFT: return 0x38;
            case android.view.KeyEvent.KEYCODE_SPACE: return 0x39;
            case android.view.KeyEvent.KEYCODE_CAPS_LOCK: return 0x3A;
            case android.view.KeyEvent.KEYCODE_F1: return 0x3B;
            case android.view.KeyEvent.KEYCODE_F2: return 0x3C;
            case android.view.KeyEvent.KEYCODE_F3: return 0x3D;
            case android.view.KeyEvent.KEYCODE_F4: return 0x3E;
            case android.view.KeyEvent.KEYCODE_F5: return 0x3F;
            case android.view.KeyEvent.KEYCODE_F6: return 0x40;
            case android.view.KeyEvent.KEYCODE_F7: return 0x41;
            case android.view.KeyEvent.KEYCODE_F8: return 0x42;
            case android.view.KeyEvent.KEYCODE_F9: return 0x43;
            case android.view.KeyEvent.KEYCODE_F10: return 0x44;
            case android.view.KeyEvent.KEYCODE_NUM_LOCK: return 0x45;
            case android.view.KeyEvent.KEYCODE_SCROLL_LOCK: return 0x46;
            case android.view.KeyEvent.KEYCODE_HOME: return 0x47 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_MOVE_HOME: return 0x47 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_7: return 0x47;
            case android.view.KeyEvent.KEYCODE_DPAD_UP: return 0x48 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_8: return 0x48;
            case android.view.KeyEvent.KEYCODE_PAGE_UP: return 0x49 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_9: return 0x49;
            case android.view.KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 0x4A;
            case android.view.KeyEvent.KEYCODE_NUMPAD_4: return 0x4B;
            case android.view.KeyEvent.KEYCODE_DPAD_LEFT: return 0x4B | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_5: return 0x4C;
            case android.view.KeyEvent.KEYCODE_DPAD_RIGHT: return 0x4D | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_6: return 0x4D;
            case android.view.KeyEvent.KEYCODE_NUMPAD_ADD: return 0x4E;
            case android.view.KeyEvent.KEYCODE_NUMPAD_1: return 0x4F;
            case android.view.KeyEvent.KEYCODE_DPAD_DOWN: return 0x50 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_MOVE_END: return 0x4F | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_2: return 0x50;
            case android.view.KeyEvent.KEYCODE_PAGE_DOWN: return 0x51 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_3: return 0x51;
            case android.view.KeyEvent.KEYCODE_NUMPAD_0: return 0x52;
            case android.view.KeyEvent.KEYCODE_INSERT: return 0x52 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_NUMPAD_DOT: return 0x53;
            case android.view.KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 0x35 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_F11: return 0x57;
            case android.view.KeyEvent.KEYCODE_F12: return 0x58;
            case android.view.KeyEvent.KEYCODE_SYSRQ: return 0x37 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_BREAK: return 0x46 | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_META_LEFT:
            case android.view.KeyEvent.KEYCODE_FUNCTION: return 0x5B | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_META_RIGHT: return 0x5C | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_MENU: return 0x5D | KBD_EXTENDED;
            case android.view.KeyEvent.KEYCODE_AT: return 0x1E; // '@' via shift+2 on US
            default: return -1;
        }
    }

    /**
     * Map an ASCII/Unicode char to [scancode(with ext flag), shiftNeeded].
     * Returns null if not mappable.
     */
    public static int[] scancodeForChar(char ch) {
        if (ch >= 'a' && ch <= 'z') return new int[]{0x1E + (ch - 'a'), 0};
        if (ch >= 'A' && ch <= 'Z') return new int[]{0x1E + (ch - 'A'), 1};
        if (ch >= '0' && ch <= '9') {
            switch (ch) {
                case '0': return new int[]{0x0B, 0};
                default: return new int[]{0x02 + (ch - '1'), 0};
            }
        }
        switch (ch) {
            case ' ': return new int[]{0x39, 0};
            case '!': return new int[]{0x02, 1};
            case '@': return new int[]{0x03, 1};
            case '#': return new int[]{0x04, 1};
            case '$': return new int[]{0x05, 1};
            case '%': return new int[]{0x06, 1};
            case '^': return new int[]{0x07, 1};
            case '&': return new int[]{0x08, 1};
            case '*': return new int[]{0x09, 1};
            case '(': return new int[]{0x0A, 1};
            case ')': return new int[]{0x0B, 1};
            case '-': return new int[]{0x0C, 0};
            case '_': return new int[]{0x0C, 1};
            case '=': return new int[]{0x0D, 0};
            case '+': return new int[]{0x0D, 1};
            case '\n': return new int[]{0x1C, 0};
            case '\t': return new int[]{0x0F, 0};
            case '[': return new int[]{0x1A, 0};
            case '{': return new int[]{0x1A, 1};
            case ']': return new int[]{0x1B, 0};
            case '}': return new int[]{0x1B, 1};
            case ';': return new int[]{0x27, 0};
            case ':': return new int[]{0x27, 1};
            case '\'': return new int[]{0x28, 0};
            case '"': return new int[]{0x28, 1};
            case '`': return new int[]{0x29, 0};
            case '~': return new int[]{0x29, 1};
            case '\\': return new int[]{0x2B, 0};
            case '|': return new int[]{0x2B, 1};
            case ',': return new int[]{0x33, 0};
            case '<': return new int[]{0x33, 1};
            case '.': return new int[]{0x34, 0};
            case '>': return new int[]{0x34, 1};
            case '/': return new int[]{0x35, 0};
            case '?': return new int[]{0x35, 1};
            default: return null; // non-ASCII (中文等): caller may use unicode events
        }
    }
}
