package com.literdp.client;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.inputmethod.InputConnection;

import com.literdp.rdp.RdpClient;

/**
 * 远程桌面画布: 帧缓冲渲染 + 缩放平移 + 触摸鼠标映射 + 软键盘输入。
 */
public final class DesktopView extends View {
    public static final int SCALE_FIT = 0;
    public static final int SCALE_FILL = 1;
    public static final int SCALE_100 = 2;

    public static final int TOUCH_DIRECT = 0;
    public static final int TOUCH_POINTER = 1;

    private RdpClient client;
    private Bitmap bitmap;
    private int fbWidth, fbHeight;

    private int scaleMode = SCALE_FIT;
    private int touchMode = TOUCH_DIRECT;

    private final Matrix drawMatrix = new Matrix();
    private final Matrix inverseMatrix = new Matrix();
    private float zoom = 1f;
    private final PointF pan = new PointF(0, 0);
    private final Paint cursorPaint = new Paint();
    private int[] cursorPixels;
    private Bitmap cursorBitmap;
    private int cursorW, cursorH;
    private final PointF cursorPos = new PointF(100, 100); // remote coords (pointer mode)
    private boolean cursorVisible;

    private GestureDetector gestures;
    private ScaleGestureDetector scaleGestures;
    private boolean pinchActive;
    private boolean draggingViewport;
    private final PointF lastPanTouch = new PointF();

    // two-finger scroll tracking
    private float scrollLastY;

    // direct-mode long-press-drag = left drag
    private boolean leftDown;

    public DesktopView(Context context) {
        super(context);
        init();
    }

    /** XML 布局实例化必须使用此构造器 (否则 InflateException 闪退)。 */
    public DesktopView(Context context, android.util.AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        cursorPaint.setAntiAlias(true);
        gestures = new GestureDetector(getContext(), new GestureListener());
        gestures.setOnDoubleTapListener(new DoubleTapListener());
        scaleGestures = new ScaleGestureDetector(getContext(), new ScaleListener());
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    public void setClient(RdpClient c) {
        client = c;
    }

    public void setFrameSize(int w, int h) {
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) {
            DebugLog.w("异常会话分辨率 " + w + "x" + h + ", 回退 1280x720", null);
            w = 1280;
            h = 720;
        }
        fbWidth = w;
        fbHeight = h;
        if (bitmap == null || bitmap.getWidth() != w || bitmap.getHeight() != h) {
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            invalidate();
        }
        computeMatrix();
    }

    public void updateRegion(int[] pixels, int l, int t, int r, int b) {
        if (bitmap == null) return;
        l = Math.max(0, l);
        t = Math.max(0, t);
        r = Math.min(fbWidth, r);
        b = Math.min(fbHeight, b);
        if (l >= r || t >= b) return;
        int stride = fbWidth;
        int offset = t * stride + l;
        bitmap.setPixels(pixels, offset, stride, l, t, r - l, b - t);
        invalidate();
    }

    public void setCursor(int[] argb, int w, int h, int x, int y, boolean visible) {
        if (argb != null && w > 0 && h > 0) {
            cursorPixels = argb;
            cursorW = w;
            cursorH = h;
            cursorBitmap = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
        }
        cursorVisible = visible;
        if (x >= 0) {
            cursorPos.set(x, y);
        }
        invalidate();
    }

    public void setScaleMode(int mode) {
        scaleMode = mode;
        computeMatrix();
        invalidate();
    }

    public int getScaleMode() {
        return scaleMode;
    }

    public void setTouchMode(int mode) {
        touchMode = mode;
    }

    public int getTouchMode() {
        return touchMode;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        computeMatrix();
    }

    private void computeMatrix() {
        if (bitmap == null || getWidth() == 0 || getHeight() == 0) return;
        float vw = getWidth(), vh = getHeight();
        float sx = 1, sy = 1;
        if (scaleMode == SCALE_FIT) {
            sx = sy = Math.min(vw / fbWidth, vh / fbHeight);
        } else if (scaleMode == SCALE_FILL) {
            sx = sy = Math.max(vw / fbWidth, vh / fbHeight);
        } else {
            sx = sy = zoom;
        }
        float dx = (vw - fbWidth * sx) / 2 + pan.x;
        float dy = (vh - fbHeight * sy) / 2 + pan.y;
        drawMatrix.reset();
        drawMatrix.postScale(sx, sy);
        drawMatrix.postTranslate(dx, dy);
        drawMatrix.invert(inverseMatrix);
    }

    public void setZoom(float z) {
        zoom = Math.max(0.25f, Math.min(4f, z));
        if (scaleMode == SCALE_100) computeMatrix();
        invalidate();
    }

    public float getZoom() {
        return zoom;
    }

    public void zoomTo(float z, float focusX, float focusY) {
        // keep the remote point under the focus stable while zooming (SCALE_100)
        float[] before = {focusX, focusY};
        inverseMatrix.mapPoints(before);
        zoom = Math.max(0.25f, Math.min(4f, z));
        computeMatrix();
        float[] after = new float[2];
        drawMatrix.mapPoints(after, before);
        pan.x += focusX - after[0];
        pan.y += focusY - after[1];
        computeMatrix();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (bitmap == null) return;
        canvas.drawColor(0xFF101010);
        canvas.drawBitmap(bitmap, drawMatrix, null);
        if (cursorVisible && cursorBitmap != null && touchMode == TOUCH_POINTER) {
            float[] pt = {cursorPos.x, cursorPos.y};
            drawMatrix.mapPoints(pt);
            canvas.drawBitmap(cursorBitmap, pt[0], pt[1], cursorPaint);
        }
    }

    /** Convert a view point to remote desktop coordinates. */
    public float[] toRemote(float x, float y) {
        float[] p = {x, y};
        inverseMatrix.mapPoints(p);
        p[0] = Math.max(0, Math.min(fbWidth - 1, p[0]));
        p[1] = Math.max(0, Math.min(fbHeight - 1, p[1]));
        return p;
    }

    // ---------- input to remote ----------
    private void mouseMove(float x, float y) {
        if (client != null) client.sendMouse(RdpClientHelper.PTR_MOVE, (int) x, (int) y);
    }

    private void mouseButton(int flags, float x, float y) {
        if (client != null) client.sendMouse(flags, (int) x, (int) y);
    }

    private void click(float x, float y, int downFlags, int upFlags, int count) {
        mouseMove(x, y);
        if (count == 1) {
            mouseButton(downFlags, x, y);
            mouseButton(upFlags, x, y);
        } else {
            // double/triple click: repeat quickly
            mouseButton(downFlags, x, y);
            mouseButton(upFlags, x, y);
            mouseButton(downFlags, x, y);
            mouseButton(upFlags, x, y);
        }
    }

    private void wheel(int delta, float x, float y) {
        if (client != null) client.sendWheel(0, delta, (int) x, (int) y);
    }

    // ---------- touch handling ----------
    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        try {
            scaleGestures.onTouchEvent(ev);
            gestures.onTouchEvent(ev);
        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_POINTER_DOWN:
                if (ev.getPointerCount() == 2) {
                    pinchActive = scaleGestures.isInProgress();
                    scrollLastY = (ev.getY(0) + ev.getY(1)) / 2;
                    if (leftDown) {
                        mouseButton(RdpClientHelper.PTR_BUTTON1_UP, lastRemote.x, lastRemote.y);
                        leftDown = false;
                    }
                }
                break;
            case MotionEvent.ACTION_MOVE: {
                if (ev.getPointerCount() == 2) {
                    float midY = (ev.getY(0) + ev.getY(1)) / 2;
                    float dy = midY - scrollLastY;
                    scrollLastY = midY;
                    if (Math.abs(dy) > 2 && !scaleGestures.isInProgress()) {
                        float[] p = toRemote(ev.getX(0), ev.getY(0));
                        wheel(dy > 0 ? -120 : 120, p[0], p[1]);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (leftDown) {
                    mouseButton(RdpClientHelper.PTR_BUTTON1_UP, lastRemote.x, lastRemote.y);
                    leftDown = false;
                }
                draggingViewport = false;
                break;
        }
        } catch (Throwable t) {
            DebugLog.e("触摸处理失败", t);
        }
        return true;
    }

    private final PointF lastRemote = new PointF();

    private final class GestureListener implements GestureDetector.OnGestureListener {
        public boolean onDown(MotionEvent e) {
            lastPanTouch.set(e.getX(), e.getY());
            return true;
        }

        public void onShowPress(MotionEvent e) {
        }

        public boolean onSingleTapUp(MotionEvent e) {
            return true;
        }

        public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
            if (e1 == null || e2 == null) return true;
            if (e2.getPointerCount() > 1 || scaleGestures.isInProgress()) return true;
            if (scaleMode == SCALE_100 && touchMode == TOUCH_DIRECT) {
                // 1:1 缩放下拖动 = 平移视口
                pan.x += e2.getX() - lastPanTouch.x;
                pan.y += e2.getY() - lastPanTouch.y;
                lastPanTouch.set(e2.getX(), e2.getY());
                computeMatrix();
                invalidate();
                return true;
            }
            float[] p = toRemote(e2.getX(), e2.getY());
            lastRemote.set(p[0], p[1]);
            if (touchMode == TOUCH_POINTER) {
                // 触摸板模式: 相对移动虚拟光标
                float nx = cursorPos.x + dx / drawMatrix.mapRadius(1);
                float ny = cursorPos.y + dy / drawMatrix.mapRadius(1);
                nx = Math.max(0, Math.min(fbWidth - 1, nx));
                ny = Math.max(0, Math.min(fbHeight - 1, ny));
                cursorPos.set(nx, ny);
                mouseMove(nx, ny);
                invalidate();
            } else {
                mouseMove(p[0], p[1]);
            }
            return true;
        }

        public void onLongPress(MotionEvent e) {
            try {
                if (e.getPointerCount() > 1 || scaleGestures.isInProgress()) return;
                float[] p = toRemote(e.getX(), e.getY());
                lastRemote.set(p[0], p[1]);
                if (touchMode == TOUCH_POINTER) {
                    p = new float[]{cursorPos.x, cursorPos.y};
                }
                // 长按 = 右键
                mouseMove(p[0], p[1]);
                mouseButton(RdpClientHelper.PTR_BUTTON2_DOWN, p[0], p[1]);
                mouseButton(RdpClientHelper.PTR_BUTTON2_UP, p[0], p[1]);
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            } catch (Throwable t) {
                DebugLog.e("长按右键失败", t);
            }
        }

        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
            return true;
        }
    }

    private final class DoubleTapListener implements GestureDetector.OnDoubleTapListener {
        public boolean onDoubleTap(MotionEvent e) {
            if (scaleGestures.isInProgress()) return true;
            float[] p;
            if (touchMode == TOUCH_POINTER) {
                p = new float[]{cursorPos.x, cursorPos.y};
            } else {
                p = toRemote(e.getX(), e.getY());
            }
            lastRemote.set(p[0], p[1]);
            // 双击 = 左键双击 (两连击)
            mouseMove(p[0], p[1]);
            for (int i = 0; i < 2; i++) {
                mouseButton(RdpClientHelper.PTR_BUTTON1_DOWN, p[0], p[1]);
                mouseButton(RdpClientHelper.PTR_BUTTON1_UP, p[0], p[1]);
            }
            return true;
        }

        public boolean onDoubleTapEvent(MotionEvent e) {
            return true;
        }

        public boolean onSingleTapConfirmed(MotionEvent e) {
            try {
                if (scaleGestures.isInProgress()) return true;
                float[] p;
                if (touchMode == TOUCH_POINTER) {
                    p = new float[]{cursorPos.x, cursorPos.y};
                } else {
                    p = toRemote(e.getX(), e.getY());
                }
                lastRemote.set(p[0], p[1]);
                mouseMove(p[0], p[1]);
                mouseButton(RdpClientHelper.PTR_BUTTON1_DOWN, p[0], p[1]);
                mouseButton(RdpClientHelper.PTR_BUTTON1_UP, p[0], p[1]);
            } catch (Throwable t) {
                DebugLog.e("单击失败", t);
            }
            return true;
        }
    }

    private final class ScaleListener implements ScaleGestureDetector.OnScaleGestureListener {
        public boolean onScaleBegin(ScaleGestureDetector d) {
            pinchActive = true;
            return scaleMode == SCALE_100 || scaleMode == SCALE_FIT;
        }

        public boolean onScale(ScaleGestureDetector d) {
            if (scaleMode == SCALE_100) {
                zoomTo(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
            }
            return true;
        }

        public void onScaleEnd(ScaleGestureDetector d) {
            pinchActive = false;
        }
    }

    // ---------- keyboard ----------
    private boolean latchCtrl, latchAlt, latchShift, latchWin;

    public void setLatches(boolean ctrl, boolean alt, boolean shift, boolean win) {
        latchCtrl = ctrl;
        latchAlt = alt;
        latchShift = shift;
        latchWin = win;
    }

    public boolean hasLatches() {
        return latchCtrl || latchAlt || latchShift || latchWin;
    }

    public void clearLatches() {
        latchCtrl = latchAlt = latchShift = latchWin = false;
    }

    private int latchFlags(int base) {
        int f = base;
        if (latchShift) f |= 0x2A00; // shift held marker not needed; RDP handles scancode directly
        return f;
    }

    private boolean sendLatchPresses(boolean press) {
        boolean any = false;
        if (client == null) return false;
        if (latchShift) {
            client.sendKey(press ? 0 : Keymaps.KBD_RELEASE, 0x2A);
            any = true;
        }
        if (latchCtrl) {
            client.sendKey(press ? 0 : Keymaps.KBD_RELEASE, 0x1D);
            any = true;
        }
        if (latchAlt) {
            client.sendKey(press ? 0 : Keymaps.KBD_RELEASE, 0x38);
            any = true;
        }
        if (latchWin) {
            client.sendKey(press ? 0 | Keymaps.KBD_EXTENDED : Keymaps.KBD_RELEASE | Keymaps.KBD_EXTENDED, 0x5B);
            any = true;
        }
        return any;
    }

    /** Send a key with the latched modifiers (press then release all). */
    public void sendKeyWithLatches(int scancode) {
        if (client == null || scancode < 0) return;
        boolean hadLatch = sendLatchPresses(true);
        int ext = (scancode & Keymaps.KBD_EXTENDED);
        client.sendKey(ext, scancode & 0xFF);
        client.sendKey(ext | Keymaps.KBD_RELEASE, scancode & 0xFF);
        if (hadLatch) sendLatchPresses(false);
        clearLatches();
    }

    /** Ctrl+Alt+Del */
    public void sendCtrlAltDel() {
        if (client == null) return;
        client.sendKey(0, 0x1D);
        client.sendKey(0, 0x38);
        client.sendKey(0, 0x53);
        client.sendKey(Keymaps.KBD_RELEASE, 0x53);
        client.sendKey(Keymaps.KBD_RELEASE, 0x38);
        client.sendKey(Keymaps.KBD_RELEASE, 0x1D);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (handleKey(keyCode, event, false)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (handleKey(keyCode, event, true)) return true;
        return super.onKeyUp(keyCode, event);
    }

    /** TV 遥控: D-pad 移动鼠标, OK 点击, MENU 右键。 */
    private boolean handleKey(int keyCode, KeyEvent event, boolean up) {
        if (client == null) return false;
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                if (up) return true;
                float step = 16;
                if (event != null && event.getRepeatCount() > 4) step = 48;
                float dx = 0, dy = 0;
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) dy = -step;
                if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) dy = step;
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) dx = -step;
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) dx = step;
                cursorVisible = true;
                cursorPos.set(
                        Math.max(0, Math.min(fbWidth - 1, cursorPos.x + dx)),
                        Math.max(0, Math.min(fbHeight - 1, cursorPos.y + dy)));
                mouseMove(cursorPos.x, cursorPos.y);
                invalidate();
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_CENTER: {
                int flags = up ? RdpClientHelper.PTR_BUTTON1_UP : RdpClientHelper.PTR_BUTTON1_DOWN;
                mouseMove(cursorPos.x, cursorPos.y);
                mouseButton(flags, cursorPos.x, cursorPos.y);
                return true;
            }
            case KeyEvent.KEYCODE_MENU: {
                int flags = up ? RdpClientHelper.PTR_BUTTON2_UP : RdpClientHelper.PTR_BUTTON2_DOWN;
                mouseMove(cursorPos.x, cursorPos.y);
                mouseButton(flags, cursorPos.x, cursorPos.y);
                return true;
            }
        }
        int sc = Keymaps.scancodeForKeyCode(keyCode);
        if (sc >= 0) {
            int ext = sc & Keymaps.KBD_EXTENDED;
            int base = sc & 0xFF;
            boolean hadLatch = false;
            if (!up && sendLatchPresses(true)) hadLatch = true;
            client.sendKey(up ? (ext | Keymaps.KBD_RELEASE) : ext, base);
            if (hadLatch) {
                if (up) sendLatchPresses(false);
            }
            if (up && hasLatches()) clearLatches();
            return true;
        }
        return false;
    }

    /** IME 文本输入 (onCreateInputConnection 委托)。 */
    public InputConnection onCreateInputConnection(android.view.inputmethod.EditorInfo outAttrs) {
        outAttrs.inputType = android.text.InputType.TYPE_NULL;
        outAttrs.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
                | android.view.inputmethod.EditorInfo.IME_ACTION_NONE;
        return new BaseInputConnectionShim(this);
    }

    private final class BaseInputConnectionShim extends android.view.inputmethod.BaseInputConnection {
        BaseInputConnectionShim(View target) {
            super(target, false);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            if (client == null || text == null) return true;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                int[] m = Keymaps.scancodeForChar(ch);
                if (m != null) {
                    boolean hadLatch = sendLatchPresses(true);
                    if (m[1] != 0) client.sendKey(0, 0x2A);
                    client.sendKey(0, m[0]);
                    client.sendKey(Keymaps.KBD_RELEASE, m[0]);
                    if (m[1] != 0) client.sendKey(Keymaps.KBD_RELEASE, 0x2A);
                    if (hadLatch) sendLatchPresses(false);
                } else {
                    // 非 ASCII (如中文): 发送 UNICODE 事件 (服务器需支持)
                    client.sendUnicodeKey(0, ch);
                    client.sendUnicodeKey(Keymaps.KBD_RELEASE, ch);
                }
            }
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            for (int i = 0; i < Math.max(1, beforeLength); i++) {
                client.sendKey(0, 0x0E);
                client.sendKey(Keymaps.KBD_RELEASE, 0x0E);
            }
            return true;
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            int sc = Keymaps.scancodeForKeyCode(event.getKeyCode());
            boolean up = event.getAction() == KeyEvent.ACTION_UP;
            if (sc >= 0) {
                int ext = sc & Keymaps.KBD_EXTENDED;
                client.sendKey(up ? (ext | Keymaps.KBD_RELEASE) : ext, sc & 0xFF);
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_UNKNOWN && event.getAction() == KeyEvent.ACTION_MULTIPLE) {
                String chars = event.getCharacters();
                if (chars != null) commitText(chars, 1);
                return true;
            }
            return super.sendKeyEvent(event);
        }
    }

    /** Show the soft keyboard. */
    public void showKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        }
    }

    public void hideKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        }
    }
}
