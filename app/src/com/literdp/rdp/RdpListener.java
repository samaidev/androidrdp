package com.literdp.rdp;

/**
 * Callbacks from the RDP client to the UI/session controller.
 * All methods are invoked on the reader thread or worker threads;
 * implementations must dispatch to the UI thread themselves.
 */
public interface RdpListener {
    /** Connection state changed. state strings: 连接中/协商/认证/图形/活动/已断开 */
    void onStateChanged(int state, String detail);

    /** A region of the framebuffer changed; repaint it. */
    void onFrameUpdated(int left, int top, int right, int bottom);

    /** Remote pointer moved/changed. */
    void onPointer(int x, int y, int hotX, int hotY, int[] argb, int w, int h, boolean visible);

    /** Remote clipboard text received. */
    void onClipboardText(String text);

    /** Server requested local clipboard text (CF_UNICODETEXT). Return UTF-16LE bytes. */
    byte[] onRequestClipboardText();

    /** Session ended normally. */
    void onSessionEnded(String reason);

    /** Fatal error. */
    void onError(String message, Throwable t);
}
