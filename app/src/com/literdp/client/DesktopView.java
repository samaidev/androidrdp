package com.literdp.client;

import android.content.Context;
import android.content.Intent;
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
    private boolean keyboardRequested;
    /** 画面按 256x256 分块缓存: 只有脏块才重新 setPixels, HW 纹理也只重传被改动的块。 */
    private static final int TILE = 256;
    private Bitmap[] tiles;
    private int cols, rows;
    private int fbWidth, fbHeight;
    private boolean showRemoteCursor = true;
    // 渲染统计 (每 100 次绘制输出一次)
    private long statDrawCount, statDrawNs, statIntervalNs, statIntervalCount, statLastDrawStartNs;
    /** 分块 setPixels 的临时缓冲 (复用, 避免每块分配)。 */
    private int[] tileScratch;
    // 鼠标移动发送节流 (悬停移动太密集时合并, 只在停滞时补发最后一次位置)
    private long lastMoveSendNs;
    private int pendingMoveX = -1, pendingMoveY = -1;
    private boolean moveFlushScheduled;
    private final Runnable moveFlush = new Runnable() {
        public void run() {
            moveFlushScheduled = false;
            if (pendingMoveX >= 0 && client != null) {
                int x = pendingMoveX, y = pendingMoveY;
                pendingMoveX = -1;
                lastMoveSendNs = System.nanoTime();
                client.sendMouse(RdpClientHelper.PTR_MOVE, x, y);
            }
        }
    };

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
    private final PointF cursorPos = new PointF(100, 100); // remote coords (pointer position = hotspot point)
    private boolean cursorVisible;
    private int cursorHotX, cursorHotY;
    private boolean cursorDefault = true; // true: 没有收到自定义光标图像, 用内置箭头绘制
    private android.graphics.Path defaultCursorPath;
    private int lastPointerDrawX = -1, lastPointerDrawY = -1;

    private GestureDetector gestures;
    private ScaleGestureDetector scaleGestures;
    private boolean pinchActive;
    private boolean draggingViewport;
    private final PointF lastPanTouch = new PointF();

    // two-finger scroll tracking
    private float scrollLastY;

    // direct-mode long-press-drag = left drag
    private boolean leftDown;
    private boolean rightButtonDown;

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
        requestFocus();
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
        if (tiles == null || fbWidth != w || fbHeight != h) {
            fbWidth = w;
            fbHeight = h;
            cols = (w + TILE - 1) / TILE;
            rows = (h + TILE - 1) / TILE;
            tiles = new Bitmap[cols * rows];
            for (int cy = 0; cy < rows; cy++) {
                for (int cx = 0; cx < cols; cx++) {
                    int tw = Math.min(TILE, w - cx * TILE);
                    int th = Math.min(TILE, h - cy * TILE);
                    tiles[cy * cols + cx] = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565);
                }
            }
            invalidate();
        }
        computeMatrix();
    }

    public boolean hasFrame() {
        return tiles != null;
    }

    /** 是否绘制远程 Windows 光标 (false 时只显示电视系统自带指针, 避免两个指针重叠)。 */
    public void setShowRemoteCursor(boolean v) {
        if (showRemoteCursor != v) {
            showRemoteCursor = v;
            invalidate();
        }
    }

    public boolean isShowRemoteCursor() {
        return showRemoteCursor;
    }

    public void updateRegion(int[] pixels, int l, int t, int r, int b) {
        if (tiles == null) return;
        l = Math.max(0, l);
        t = Math.max(0, t);
        r = Math.min(fbWidth, r);
        b = Math.min(fbHeight, b);
        if (l >= r || t >= b) return;
        int stride = fbWidth;
        int cy0 = t / TILE, cy1 = (b - 1) / TILE;
        int cx0 = l / TILE, cx1 = (r - 1) / TILE;
        for (int cy = cy0; cy <= cy1; cy++) {
            int ty = cy * TILE;
            for (int cx = cx0; cx <= cx1; cx++) {
                int tx = cx * TILE;
                Bitmap tb = tiles[cy * cols + cx];
                if (tb == null) continue;
                int x0 = Math.max(l, tx);
                int x1 = Math.min(r, tx + tb.getWidth());
                int y0 = Math.max(t, ty);
                int y1 = Math.min(b, ty + tb.getHeight());
                if (x0 >= x1 || y0 >= y1) continue;
                tb.setPixels(pixels, y0 * stride + x0, stride, x0 - tx, y0 - ty, x1 - x0, y1 - y0);
            }
        }
        // 只重绘脏区域对应的视图范围 (无纹理重传的块不重绘也无所谓, 但脏区重绘更省)
        float[] pts = {l, t, r, b};
        drawMatrix.mapPoints(pts);
        invalidate((int) Math.floor(Math.min(pts[0], pts[2])) - 1,
                (int) Math.floor(Math.min(pts[1], pts[3])) - 1,
                (int) Math.ceil(Math.max(pts[0], pts[2])) + 1,
                (int) Math.ceil(Math.max(pts[1], pts[3])) + 1);
    }

    /**
     * 用区域快照 (行宽 = regionW, 起点对应远程坐标 l,t) 更新分块位图。
     * 快照来自完整帧, UI 线程读它不会和后台解码线程抢帧缓冲, 也不会画出半帧。
     */
    public void updateRegionRegion(int[] pixels, int regionW, int l, int t, int r, int b) {
        if (tiles == null || pixels == null || regionW <= 0) return;
        l = Math.max(0, l);
        t = Math.max(0, t);
        r = Math.min(fbWidth, r);
        b = Math.min(fbHeight, b);
        if (l >= r || t >= b) return;
        int cy0 = t / TILE, cy1 = (b - 1) / TILE;
        int cx0 = l / TILE, cx1 = (r - 1) / TILE;
        for (int cy = cy0; cy <= cy1; cy++) {
            int ty = cy * TILE;
            for (int cx = cx0; cx <= cx1; cx++) {
                int tx = cx * TILE;
                Bitmap tb = tiles[cy * cols + cx];
                if (tb == null) continue;
                int x0 = Math.max(l, tx);
                int x1 = Math.min(r, tx + tb.getWidth());
                int y0 = Math.max(t, ty);
                int y1 = Math.min(b, ty + tb.getHeight());
                if (x0 >= x1 || y0 >= y1) continue;
                int rw = x1 - x0;
                int th = y1 - y0;
                if (tileScratch == null || tileScratch.length < rw * th) {
                    tileScratch = new int[rw * th];
                }
                for (int y = y0; y < y1; y++) {
                    System.arraycopy(pixels, (y - t) * regionW + (x0 - l),
                            tileScratch, (y - y0) * rw, rw);
                }
                tb.setPixels(tileScratch, 0, rw, x0 - tx, y0 - ty, rw, th);
            }
        }
        float[] pts = {l, t, r, b};
        drawMatrix.mapPoints(pts);
        invalidate((int) Math.floor(Math.min(pts[0], pts[2])) - 1,
                (int) Math.floor(Math.min(pts[1], pts[3])) - 1,
                (int) Math.ceil(Math.max(pts[0], pts[2])) + 1,
                (int) Math.ceil(Math.max(pts[1], pts[3])) + 1);
    }

    /**
     * 远程光标更新 (来自 RdpClient 的 fastpath/slowpath 指针 PDU):
     * - argb != null && w>0 && h>0: 新的自定义光标图像, hotX/hotY 为热点;
     * - hotX == 0 && hotY == 0 && w == 0 && h == 0 && x < 0: 恢复系统默认箭头;
     * - x >= 0 && y >= 0: 更新远程光标位置 (热点所在远程坐标);
     * - visible=false: 隐藏光标。
     */
    public void setCursor(int[] argb, int w, int h, int x, int y, int hotX, int hotY, boolean visible) {
        if (!visible) {
            if (cursorVisible && showRemoteCursor) invalidate();
            cursorVisible = false;
            return;
        }
        if (argb != null && w > 0 && h > 0) {
            try {
                cursorBitmap = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
                cursorW = w;
                cursorH = h;
                cursorHotX = Math.max(0, Math.min(w - 1, hotX));
                cursorHotY = Math.max(0, Math.min(h - 1, hotY));
                cursorDefault = false;
            } catch (Throwable t) {
                DebugLog.e("创建光标位图失败 " + w + "x" + h, t);
            }
        } else if (w == 0 && h == 0 && hotX == 0 && hotY == 0 && x < 0) {
            // 服务器切换回系统默认箭头
            cursorBitmap = null;
            cursorDefault = true;
            cursorHotX = 0;
            cursorHotY = 0;
        }
        if (x >= 0 && y >= 0) {
            cursorPos.set(x, y);
        }
        cursorVisible = true;
        // 远程光标被隐藏(只用电视自带指针)时无需重绘, 省掉每次光标移动的全屏重绘
        if (showRemoteCursor) invalidate();
    }

    public float[] getCursorState() {
        return new float[]{cursorPos.x, cursorPos.y, cursorVisible ? 1 : 0,
                cursorBitmap != null ? cursorBitmap.getWidth() : 0,
                cursorBitmap != null ? cursorBitmap.getHeight() : 0, cursorHotX, cursorHotY,
                cursorDefault ? 1 : 0};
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
        if (tiles == null || getWidth() == 0 || getHeight() == 0) return;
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
        if (tiles == null) return;
        long t0 = System.nanoTime();
        canvas.drawColor(0xFF101010);
        canvas.save();
        canvas.concat(drawMatrix);
        for (int cy = 0; cy < rows; cy++) {
            for (int cx = 0; cx < cols; cx++) {
                Bitmap tb = tiles[cy * cols + cx];
                if (tb != null) canvas.drawBitmap(tb, cx * TILE, cy * TILE, null);
            }
        }
        canvas.restore();
        long t1 = System.nanoTime();
        statDrawCount++;
        statDrawNs += (t1 - t0);
        if (statLastDrawStartNs != 0) {
            statIntervalNs += (t0 - statLastDrawStartNs);
            statIntervalCount++;
        }
        statLastDrawStartNs = t0;
        if (statDrawCount >= 100) {
            DebugLog.d("渲染统计: 每100次绘制 平均绘制耗时=" + (statDrawNs / 100 / 1000000) + "ms"
                    + " 平均帧间隔=" + (statIntervalCount > 0 ? (statIntervalNs / statIntervalCount / 1000000) : -1) + "ms"
                    + " 硬件加速=" + isHardwareAccelerated()
                    + " 视图=" + getWidth() + "x" + getHeight()
                    + " 分块=" + cols + "x" + rows);
            statDrawCount = 0;
            statDrawNs = 0;
            statIntervalNs = 0;
            statIntervalCount = 0;
        }
        if (cursorVisible && showRemoteCursor) {
            float[] pt = {cursorPos.x, cursorPos.y};
            drawMatrix.mapPoints(pt);
            float s = drawMatrix.mapRadius(1f);
            if (s <= 0.01f) s = 1f;
            if (cursorBitmap != null && !cursorDefault) {
                canvas.save();
                canvas.translate(pt[0], pt[1]);
                canvas.scale(s, s);
                canvas.translate(-cursorHotX, -cursorHotY);
                canvas.drawBitmap(cursorBitmap, 0, 0, cursorPaint);
                canvas.restore();
            } else {
                drawDefaultCursor(canvas, pt[0], pt[1], s);
            }
        }
    }

    /** 内置白色箭头光标 (服务器尚未下发光标图像, 或切换为系统默认箭头时使用)。 */
    private void drawDefaultCursor(Canvas canvas, float px, float py, float s) {
        if (defaultCursorPath == null) {
            android.graphics.Path p = new android.graphics.Path();
            p.moveTo(0f, 0f);
            p.lineTo(0f, 17f);
            p.lineTo(4.6f, 13.2f);
            p.lineTo(7.4f, 19.2f);
            p.lineTo(10.1f, 18f);
            p.lineTo(7.3f, 12.1f);
            p.lineTo(12.8f, 12.1f);
            p.close();
            defaultCursorPath = p;
        }
        canvas.save();
        canvas.translate(px, py);
        canvas.scale(s, s);
        cursorPaint.setStyle(Paint.Style.FILL);
        cursorPaint.setColor(0xFFFFFFFF);
        canvas.drawPath(defaultCursorPath, cursorPaint);
        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeWidth(1.4f);
        cursorPaint.setColor(0xFF000000);
        canvas.drawPath(defaultCursorPath, cursorPaint);
        cursorPaint.setStyle(Paint.Style.FILL);
        canvas.restore();
    }

    /** 当前帧缓冲快照 (供调试 /screen 使用, 不含缩放)。 */
    public Bitmap snapshotFrame() {
        return (tiles != null && tiles.length > 0) ? tiles[0] : null;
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
        if (client == null) return;
        int ix = (int) x, iy = (int) y;
        long now = System.nanoTime();
        if (now - lastMoveSendNs >= 12 * 1000000L) {
            lastMoveSendNs = now;
            pendingMoveX = -1;
            client.sendMouse(RdpClientHelper.PTR_MOVE, ix, iy);
        } else {
            // 10ms 内的高频悬停移动先攒着, 只补发最后位置, 避免移动包把点击包挤在队列里
            pendingMoveX = ix;
            pendingMoveY = iy;
            if (!moveFlushScheduled) {
                moveFlushScheduled = true;
                postDelayed(moveFlush, 12);
            }
        }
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

    // ---------- touch / mouse handling ----------
    private static final java.lang.reflect.Method MOTION_GET_BUTTON;
    static {
        java.lang.reflect.Method m = null;
        try {
            m = MotionEvent.class.getMethod("getButton");
        } catch (Throwable ignored) {
        }
        MOTION_GET_BUTTON = m;
    }

    /** MotionEvent.getButton() (API 14+), 用反射兜底避免个别旧 android.jar 缺该方法。 */
    private static int motionButton(MotionEvent ev) {
        if (MOTION_GET_BUTTON == null) return 0;
        try {
            Object r = MOTION_GET_BUTTON.invoke(ev);
            return r instanceof Integer ? ((Integer) r).intValue() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isMouseEvent(MotionEvent ev) {
        return (ev.getSource() & android.view.InputDevice.SOURCE_MOUSE) == android.view.InputDevice.SOURCE_MOUSE;
    }

    /**
     * 物理鼠标 / 飞鼠: 必须使用事件自身的屏幕坐标换算远程坐标,
     * 不能用指针模式下的虚拟光标 cursorPos (它初始固定在 100,100, 且鼠标悬停不会更新它),
     * 否则点哪儿都只会点到 (100,100), 表现为"鼠标点击无效"。
     */
    private boolean handleMouseEvent(MotionEvent ev, int action) {
        float[] p = toRemote(ev.getX(), ev.getY());
        lastRemote.set(p[0], p[1]);
        cursorPos.set(p[0], p[1]);
        cursorVisible = true;
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                // getButton() 才是"本次按下的那个键"; 部分 4.4 盒子 getButtonState() 在按下瞬间为 0 或不准
                int bs = motionButton(ev);
                if (bs == 0) bs = ev.getButtonState();
                if ((bs & MotionEvent.BUTTON_PRIMARY) != 0 || bs == 0) {
                    leftDown = true;
                    mouseMove(p[0], p[1]);
                    mouseButton(RdpClientHelper.PTR_BUTTON1_DOWN, p[0], p[1]);
                    DebugLog.d("鼠标左键按下 x=" + (int) p[0] + " y=" + (int) p[1]);
                } else if ((bs & MotionEvent.BUTTON_SECONDARY) != 0) {
                    rightButtonDown = true;
                    mouseMove(p[0], p[1]);
                    mouseButton(RdpClientHelper.PTR_BUTTON2_DOWN, p[0], p[1]);
                    DebugLog.d("鼠标右键按下 x=" + (int) p[0] + " y=" + (int) p[1]);
                } else if ((bs & MotionEvent.BUTTON_TERTIARY) != 0) {
                    mouseMove(p[0], p[1]);
                    mouseButton(RdpClientHelper.PTR_BUTTON3_DOWN, p[0], p[1]);
                } else {
                    mouseMove(p[0], p[1]);
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                int flags = RdpClientHelper.PTR_MOVE;
                if (leftDown) flags |= RdpClientHelper.PTR_BUTTON1;
                else if (rightButtonDown) flags |= RdpClientHelper.PTR_BUTTON2;
                if (client != null) client.sendMouse(flags, (int) p[0], (int) p[1]);
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (leftDown) {
                    mouseButton(RdpClientHelper.PTR_BUTTON1_UP, p[0], p[1]);
                    leftDown = false;
                    DebugLog.d("鼠标左键抬起 x=" + (int) p[0] + " y=" + (int) p[1]);
                } else if (rightButtonDown) {
                    mouseButton(RdpClientHelper.PTR_BUTTON2_UP, p[0], p[1]);
                    rightButtonDown = false;
                }
                break;
            }
        }
        if (showRemoteCursor) invalidate();
        return true;
    }

    /** 鼠标悬停移动 / 滚轮 (Android 把鼠标移动作为 HOVER_MOVE 的 generic motion 事件派发)。 */
    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        try {
            if (isMouseEvent(ev)) {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_ENTER) {
                    float[] p = toRemote(ev.getX(), ev.getY());
                    lastRemote.set(p[0], p[1]);
                    cursorPos.set(p[0], p[1]);
                    cursorVisible = true;
                    mouseMove(p[0], p[1]);
                    if (showRemoteCursor) invalidate();
                    return true;
                }
                if (action == MotionEvent.ACTION_SCROLL) {
                    float v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    if (v == 0) v = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
                    if (v != 0) {
                        float[] p = toRemote(ev.getX(), ev.getY());
                        cursorPos.set(p[0], p[1]);
                        int delta = Math.round(v * 120f);
                        if (delta == 0) delta = v > 0 ? 120 : -120;
                        wheel(delta, p[0], p[1]);
                    }
                    return true;
                }
            }
        } catch (Throwable t) {
            DebugLog.e("鼠标移动/滚轮处理失败", t);
        }
        return super.onGenericMotionEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        try {
        int action = ev.getActionMasked();
        if (isMouseEvent(ev)) {
            return handleMouseEvent(ev, action);
        }
        // 消费物理鼠标的右键, 避免 Android 默认处理 (如退出)
        if (action == MotionEvent.ACTION_DOWN
                && (ev.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0) {
            float[] p = toRemote(ev.getX(), ev.getY());
            lastRemote.set(p[0], p[1]);
            rightButtonDown = true;
            mouseMove(p[0], p[1]);
            mouseButton(RdpClientHelper.PTR_BUTTON2_DOWN, p[0], p[1]);
            return true;
        }
        if (action == MotionEvent.ACTION_UP && rightButtonDown) {
            rightButtonDown = false;
            float[] p = toRemote(ev.getX(), ev.getY());
            lastRemote.set(p[0], p[1]);
            mouseMove(p[0], p[1]);
            mouseButton(RdpClientHelper.PTR_BUTTON2_UP, p[0], p[1]);
            return true;
        }
        // 非右键: 交给手势检测器处理 (缩放/平移/点击)
        if (action == MotionEvent.ACTION_DOWN) {
            touchDownX = ev.getX();
            touchDownY = ev.getY();
            touchDownTime = SystemClock.uptimeMillis();
            touchMoved = false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (Math.abs(ev.getX() - touchDownX) > 8 || Math.abs(ev.getY() - touchDownY) > 8) {
                touchMoved = true;
            }
        }
        scaleGestures.onTouchEvent(ev);
        gestures.onTouchEvent(ev);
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
                touchMoved = true; // 多指不当点击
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
                // 可靠点击: 单指、未移动、短时间、无缩放, ACTION_UP 时直接发左键
                if (action == MotionEvent.ACTION_UP && !touchMoved && ev.getPointerCount() == 1
                        && !scaleGestures.isInProgress()) {
                    long dt = SystemClock.uptimeMillis() - touchDownTime;
                    if (dt < 800) {
                        float[] p;
                        if (touchMode == TOUCH_POINTER && !Prefs.isTv(getContext())) {
                            p = new float[]{cursorPos.x, cursorPos.y};
                        } else {
                            // TV 上即使处于指针模式, 也按实际点击位置下发, 避免固定点到 (100,100)
                            p = toRemote(ev.getX(), ev.getY());
                            cursorPos.set(p[0], p[1]);
                            cursorVisible = true;
                        }
                        lastRemote.set(p[0], p[1]);
                        mouseMove(p[0], p[1]);
                        mouseButton(RdpClientHelper.PTR_BUTTON1_DOWN, p[0], p[1]);
                        mouseButton(RdpClientHelper.PTR_BUTTON1_UP, p[0], p[1]);
                        DebugLog.d("触摸点击已发送 x=" + (int)p[0] + " y=" + (int)p[1]);
                    }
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
    private float touchDownX, touchDownY;
    private long touchDownTime;
    private boolean touchMoved;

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
                if (touchMode == TOUCH_POINTER && !Prefs.isTv(getContext())) {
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
            // 双击由两次快速单击组成, 此处不额外处理
            return true;
        }

        public boolean onDoubleTapEvent(MotionEvent e) {
            return true;
        }

        public boolean onSingleTapConfirmed(MotionEvent e) {
            // 点击改为在 onTouchEvent 中直接处理, 避免手势检测器延迟/不可靠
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
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // 有的盒子上鼠标右键会被系统翻译成"返回键": 识别出来转发为远程右键(弹出右键菜单)
            if (event != null && (event.getSource() & android.view.InputDevice.SOURCE_MOUSE) != 0) {
                if (event.getRepeatCount() == 0) {
                    sendRightClickAt(cursorPos.x, cursorPos.y);
                }
                return true;
            }
            return true; // 消费, 避免 Android 退出
        }
        if (handleKey(keyCode, event, false)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true;
        if (handleKey(keyCode, event, true)) return true;
        return super.onKeyUp(keyCode, event);
    }

    /** 在指定远程坐标点一次右键 (按下+抬起)。 */
    public void sendRightClickAt(float x, float y) {
        if (client == null) return;
        int ix = (int) x, iy = (int) y;
        client.sendMouse(RdpClientHelper.PTR_MOVE, ix, iy);
        client.sendMouse(RdpClientHelper.PTR_BUTTON2_DOWN, ix, iy);
        client.sendMouse(RdpClientHelper.PTR_BUTTON2_UP, ix, iy);
        DebugLog.d("发送右键(菜单) x=" + ix + " y=" + iy);
    }

    /** 按一下 Win 键 (打开/关闭开始菜单)。 */
    public void sendWinTap() {
        if (client == null) return;
        client.sendKey(Keymaps.KBD_EXTENDED, 0x5B);
        client.sendKey(Keymaps.KBD_RELEASE | Keymaps.KBD_EXTENDED, 0x5B);
        DebugLog.d("发送 Win 键");
    }

    /** 判断按键是否来自真正的电脑键盘 (USB 键盘/无线键盘接收器), 而不是电视遥控器的方向键。 */
    private static boolean isAlphaKeyboard(KeyEvent event) {
        try {
            android.view.InputDevice d = event != null ? event.getDevice() : null;
            return d != null && d.getKeyboardType() == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC;
        } catch (Throwable t) {
            return false;
        }
    }

    /** TV 遥控: D-pad 移动鼠标, OK 点击, MENU 右键; 真键盘: 方向键/回车直接发键盘按键给远程。 */
    private boolean handleKey(int keyCode, KeyEvent event, boolean up) {
        if (client == null) return false;
        boolean alphaKb = isAlphaKeyboard(event);
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                if (alphaKb) break; // 真键盘的方向键: 走下面的 scancode 映射, 发真正的方向键给 Windows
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
                if (alphaKb) {
                    // 很多电视盒子把 USB 键盘的回车键也映射成 DPAD_CENTER: 按真回车发
                    boolean hadLatch = !up && sendLatchPresses(true);
                    client.sendKey(up ? Keymaps.KBD_RELEASE : 0, 0x1C);
                    if (hadLatch && up) sendLatchPresses(false);
                    if (up && hasLatches()) clearLatches();
                    return true;
                }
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
        // 不能用 TYPE_NULL: 很多 Android TV 输入法看到 inputType=TYPE_NULL 会直接拒绝弹出。
        outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        outAttrs.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
                | android.view.inputmethod.EditorInfo.IME_ACTION_NONE;
        outAttrs.initialSelStart = 0;
        outAttrs.initialSelEnd = 0;
        outAttrs.packageName = getContext().getPackageName();
        keyboardRequested = true;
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
        final android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        int imeCount = -1;
        if (imm != null) {
            try {
                java.util.List<android.view.inputmethod.InputMethodInfo> list = imm.getEnabledInputMethodList();
                imeCount = list == null ? 0 : list.size();
            } catch (Throwable ignored) {
            }
        }
        DebugLog.d("软键盘: 请求弹出 imeCount=" + imeCount + " windowToken=" + (getWindowToken() != null)
                + " focus=" + isFocused());
        // 先让桌面画布重新拿到焦点, 否则焦点还在工具条按钮上, IME 不会附着到画布
        requestFocus();
        if (imm == null) return;
        if (imeCount == 0) {
            // 系统没有启用任何输入法: 打开安卓输入法设置页, 方便开启虚拟键盘
            keyboardRequested = false;
            try {
                Intent it = new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS);
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(it);
                DebugLog.w("软键盘: 系统没有启用的输入法, 已打开输入法设置", null);
            } catch (Throwable t) {
                DebugLog.w("软键盘: 打开输入法设置失败 " + t, null);
            }
            return;
        }
        keyboardRequested = true;
        // 重新绑定输入连接, 并在焦点切换完成后再 show, 兼容 Android 4.4 老盒子的 InputMethodManager
        try { imm.restartInput(this); } catch (Throwable ignored) {
        }
        post(new Runnable() {
            public void run() {
                requestFocus();
                boolean ok = false;
                try {
                    ok = imm.showSoftInput(DesktopView.this,
                            android.view.inputmethod.InputMethodManager.SHOW_FORCED);
                } catch (Throwable t) {
                    DebugLog.w("软键盘: showSoftInput 异常 " + t, null);
                }
                DebugLog.d("软键盘: showSoftInput(SHOW_FORCED)=" + ok + " focus=" + isFocused());
                if (!ok) {
                    // 部分盒子第一次会返回 false, 稍后再试一次隐式弹出
                    postDelayed(new Runnable() {
                        public void run() {
                            try {
                                boolean ok2 = imm.showSoftInput(DesktopView.this,
                                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                                DebugLog.d("软键盘: 重试 showSoftInput(SHOW_IMPLICIT)=" + ok2);
                                if (!ok2) keyboardRequested = false;
                            } catch (Throwable ignored) {
                            }
                        }
                    }, 150);
                }
            }
        });
    }

    /** 菜单“键盘”按钮: 键盘没弹出就弹出, 已弹出则收起。 */
    public void toggleKeyboard() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        Boolean actual = readImeShown(imm);
        boolean shown = actual != null ? actual : keyboardRequested;
        DebugLog.d("软键盘: 点击切换 shown=" + shown + (actual != null ? " (系统状态)" : " (本地状态)"));
        if (shown) hideKeyboard();
        else showKeyboard();
    }

    public boolean isKeyboardVisible() {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        Boolean actual = readImeShown(imm);
        return actual != null ? actual : keyboardRequested;
    }

    /** 反射读取 InputMethodManager.mIsInputViewShown (Android 4.4 可用), 失败返回 null。 */
    private static Boolean readImeShown(android.view.inputmethod.InputMethodManager imm) {
        if (imm == null) return Boolean.FALSE;
        try {
            java.lang.reflect.Field f = android.view.inputmethod.InputMethodManager.class
                    .getDeclaredField("mIsInputViewShown");
            f.setAccessible(true);
            return f.getBoolean(imm);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void hideKeyboard() {
        keyboardRequested = false;
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
            DebugLog.d("软键盘: 已收起");
        }
    }
}
