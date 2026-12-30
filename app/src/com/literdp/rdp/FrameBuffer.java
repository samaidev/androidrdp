package com.literdp.rdp;

/**
 * Desktop framebuffer: 32bpp ARGB int array with dirty-rectangle tracking.
 * Pure Java (UI layer converts to Bitmap).
 */
public final class FrameBuffer {
    public final int width;
    public final int height;
    public final int[] pixels;
    public int dirtyLeft, dirtyTop, dirtyRight, dirtyBottom;
    public boolean dirty;
    public int[] palette; // for 8bpp blits

    public FrameBuffer(int width, int height) {
        this.width = width;
        this.height = height;
        this.pixels = new int[width * height];
        java.util.Arrays.fill(pixels, 0xFF000000);
        markAll();
    }

    public void markAll() {
        dirtyLeft = 0;
        dirtyTop = 0;
        dirtyRight = width;
        dirtyBottom = height;
        dirty = true;
    }

    public void mark(int l, int t, int r, int b) {
        if (l < 0) l = 0;
        if (t < 0) t = 0;
        if (r > width) r = width;
        if (b > height) b = height;
        if (l >= r || t >= b) return;
        if (!dirty) {
            dirtyLeft = l;
            dirtyTop = t;
            dirtyRight = r;
            dirtyBottom = b;
            dirty = true;
        } else {
            if (l < dirtyLeft) dirtyLeft = l;
            if (t < dirtyTop) dirtyTop = t;
            if (r > dirtyRight) dirtyRight = r;
            if (b > dirtyBottom) dirtyBottom = b;
        }
    }

    /** Merge dirty region into out[4] and clear. */
    public boolean takeDirty(int[] out) {
        if (!dirty) return false;
        out[0] = dirtyLeft;
        out[1] = dirtyTop;
        out[2] = dirtyRight;
        out[3] = dirtyBottom;
        dirty = false;
        return true;
    }

    public void fillRect(int left, int top, int width, int height, int color) {
        int r = Math.min(left + width, this.width);
        int b = Math.min(top + height, this.height);
        int x0 = Math.max(left, 0);
        for (int y = Math.max(top, 0); y < b; y++) {
            if (x0 < r) java.util.Arrays.fill(pixels, y * this.width + x0, y * this.width + r, color);
        }
        mark(left, top, left + width, top + height);
    }

    /** Convert a packed pixel from wire format to ARGB. */
    public static int convert(byte[] d, int i, int bpp) {
        int r, g, b;
        switch (bpp) {
            case 15: {
                int v = (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
                r = ((v >> 10) & 0x1F) * 255 / 31;
                g = ((v >> 5) & 0x1F) * 255 / 31;
                b = (v & 0x1F) * 255 / 31;
                break;
            }
            case 16: {
                int v = (d[i] & 0xFF) | ((d[i + 1] & 0xFF) << 8);
                r = ((v >> 11) & 0x1F) * 255 / 31;
                g = ((v >> 5) & 0x3F) * 255 / 63;
                b = (v & 0x1F) * 255 / 31;
                break;
            }
            case 24:
            case 32: {
                b = d[i] & 0xFF;
                g = d[i + 1] & 0xFF;
                r = d[i + 2] & 0xFF;
                break;
            }
            case 8:
            default: {
                int idx = d[i] & 0xFF;
                r = g = b = idx;
            }
        }
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** Blit raw packed bitmap data at (left,top). data width may exceed rect width. */
    public void blit(int left, int top, int width, int height, byte[] data, int bpp, int dataWidth) {
        blitSlice(left, top, width, height, data, 0, bpp, dataWidth);
    }

    private static int[] LUT16;
    private static int[] LUT15;

    private static synchronized void initLuts() {
        if (LUT16 != null) return;
        int[] l16 = new int[65536];
        for (int v = 0; v < 65536; v++) {
            int r = ((v >> 11) & 0x1F) * 255 / 31;
            int g = ((v >> 5) & 0x3F) * 255 / 63;
            int b = (v & 0x1F) * 255 / 31;
            l16[v] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        int[] l15 = new int[32768];
        for (int v = 0; v < 32768; v++) {
            int r = ((v >> 10) & 0x1F) * 255 / 31;
            int g = ((v >> 5) & 0x1F) * 255 / 31;
            int b = (v & 0x1F) * 255 / 31;
            l15[v] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        LUT15 = l15;
        LUT16 = l16;
    }

    /** Blit raw packed bitmap data that starts at dataOff inside data[]. */
    public void blitSlice(int left, int top, int width, int height, byte[] data, int dataOff, int bpp, int dataWidth) {
        if (data == null || width <= 0 || height <= 0) return;
        int x0 = Math.max(left, 0), rowEnd = Math.min(left + width, this.width);
        int y0 = Math.max(top, 0), bot = Math.min(top + height, this.height);
        if (x0 >= rowEnd || y0 >= bot) return;
        int ps = (bpp + 7) / 8;
        int stride = dataWidth * ps;
        int[] px = this.pixels;
        int fbW = this.width;
        int dataLen = data.length;
        if (bpp == 32) {
            for (int y = y0; y < bot; y++) {
                int rowStart = y * fbW;
                int i = dataOff + (y - top) * stride + (x0 - left) * 4;
                if (i + (rowEnd - x0) * 4 > dataLen) break;
                int x = x0;
                int p = rowStart + x0;
                for (; x < rowEnd; x++, i += 4, p++) {
                    px[p] = 0xFF000000
                            | (data[i] & 0xFF)
                            | ((data[i + 1] & 0xFF) << 8)
                            | ((data[i + 2] & 0xFF) << 16);
                }
            }
        } else if (bpp == 24) {
            for (int y = y0; y < bot; y++) {
                int rowStart = y * fbW;
                int i = dataOff + (y - top) * stride + (x0 - left) * 3;
                if (i + (rowEnd - x0) * 3 > dataLen) break;
                int p = rowStart + x0;
                for (int x = x0; x < rowEnd; x++, i += 3, p++) {
                    px[p] = 0xFF000000
                            | (data[i] & 0xFF)
                            | ((data[i + 1] & 0xFF) << 8)
                            | ((data[i + 2] & 0xFF) << 16);
                }
            }
        } else if (bpp == 16) {
            initLuts();
            int[] lut = LUT16;
            for (int y = y0; y < bot; y++) {
                int rowStart = y * fbW;
                int i = dataOff + (y - top) * stride + (x0 - left) * 2;
                if (i + (rowEnd - x0) * 2 > dataLen) break;
                int p = rowStart + x0;
                for (int x = x0; x < rowEnd; x++, i += 2, p++) {
                    px[p] = lut[(data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8)];
                }
            }
        } else if (bpp == 15) {
            initLuts();
            int[] lut = LUT15;
            for (int y = y0; y < bot; y++) {
                int rowStart = y * fbW;
                int i = dataOff + (y - top) * stride + (x0 - left) * 2;
                if (i + (rowEnd - x0) * 2 > dataLen) break;
                int p = rowStart + x0;
                for (int x = x0; x < rowEnd; x++, i += 2, p++) {
                    px[p] = lut[((data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8)) & 0x7FFF];
                }
            }
        } else {
            // 8bpp / 其它: 走调色板或通用转换
            int[] pal = this.palette;
            for (int y = y0; y < bot; y++) {
                int rowStart = y * fbW;
                int sy = y - top;
                for (int x = x0; x < rowEnd; x++) {
                    int i = dataOff + sy * stride + (x - left) * ps;
                    if (i + ps > dataLen) break;
                    int color;
                    if (bpp == 8 && pal != null) {
                        int idx = data[i] & 0xFF;
                        color = (idx < pal.length) ? pal[idx]
                                : 0xFF000000 | (idx << 16) | (idx << 8) | idx;
                    } else {
                        color = convert(data, i, bpp);
                    }
                    px[rowStart + x] = color;
                }
            }
        }
        mark(left, top, left + width, top + height);
    }

    // ---------- raster ops ----------
    public void dstBlt(int l, int t, int w, int h, int rop) {
        int x0 = Math.max(l, 0), r = Math.min(l + w, width);
        int y0 = Math.max(t, 0), b = Math.min(t + h, height);
        for (int y = y0; y < b; y++) {
            for (int x = x0; x < r; x++) {
                int p = y * width + x;
                pixels[p] = rop3(pixels[p], 0, rop) | 0xFF000000;
            }
        }
        mark(l, t, l + w, t + h);
    }

    public void scrBlt(int sx, int sy, int l, int t, int w, int h, int rop) {
        int[] tmp = new int[Math.max(1, w * h)];
        for (int y = 0; y < h; y++) {
            int ry = sy + y;
            if (ry < 0 || ry >= height) continue;
            for (int x = 0; x < w; x++) {
                int rx = sx + x;
                if (rx < 0 || rx >= width) continue;
                tmp[y * w + x] = pixels[ry * width + rx];
            }
        }
        int x0 = Math.max(l, 0), r = Math.min(l + w, width);
        int y0 = Math.max(t, 0), b = Math.min(t + h, height);
        for (int y = y0; y < b; y++) {
            for (int x = x0; x < r; x++) {
                int p = y * width + x;
                int v = tmp[(y - t) * w + (x - l)];
                pixels[p] = rop3(pixels[p], v, rop) | 0xFF000000;
            }
        }
        mark(Math.min(l, sx), Math.min(t, sy), Math.max(l + w, sx + w), Math.max(t + h, sy + h));
    }

    public void patBlt(int l, int t, int w, int h, int rop, int fgColor, int bgColor,
                       byte[] brushData, int brushBpp, int brushX, int brushY) {
        int x0 = Math.max(l, 0), r = Math.min(l + w, width);
        int y0 = Math.max(t, 0), b = Math.min(t + h, height);
        for (int y = y0; y < b; y++) {
            for (int x = x0; x < r; x++) {
                int p = y * width + x;
                int pattern;
                if (brushData == null) {
                    pattern = fgColor;
                } else if (brushBpp == 1) {
                    int bx = (x + brushX) & 7;
                    int by = (y + brushY) & 7;
                    int bit = brushData[by & 0x7] & (0x80 >> bx);
                    pattern = (bit != 0) ? fgColor : bgColor;
                } else {
                    int bx = (x + brushX) & 7;
                    int by = (y + brushY) & 7;
                    int idx = (by * 8 + bx) * 4;
                    if (idx + 4 <= brushData.length) {
                        int bb = brushData[idx] & 0xFF, gg = brushData[idx + 1] & 0xFF;
                        int rr = brushData[idx + 2] & 0xFF;
                        pattern = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
                    } else {
                        pattern = fgColor;
                    }
                }
                pixels[p] = rop3(pixels[p], pattern, rop) | 0xFF000000;
            }
        }
        mark(l, t, l + w, t + h);
    }

    public void memBlt(int sx, int sy, int l, int t, int w, int h, int rop, int[] cachePixels,
                       int cacheWidth) {
        if (cachePixels == null || cacheWidth <= 0) return;
        int x0 = Math.max(l, 0), r = Math.min(l + w, width);
        int y0 = Math.max(t, 0), b = Math.min(t + h, height);
        int r8 = rop & 0xFF;
        boolean copy = (r8 == 0xCC || r8 == 0x44) && x0 < r && y0 < b; // SRCCOPY: 整行拷贝
        if (copy) {
            int cacheH = cachePixels.length / cacheWidth;
            int cx = sx + (x0 - l);
            int dx = x0;
            if (cx < 0) {
                dx -= cx;
                cx = 0;
            }
            int cnt = r - dx;
            if (cx + cnt > cacheWidth) cnt = cacheWidth - cx;
            if (cnt > 0) {
                for (int y = y0; y < b; y++) {
                    int cy = sy + (y - t);
                    if (cy < 0 || cy >= cacheH) continue;
                    int srcOff = cy * cacheWidth + cx;
                    if (srcOff + cnt > cachePixels.length) continue;
                    System.arraycopy(cachePixels, srcOff, pixels, y * width + dx, cnt);
                }
            }
        } else {
            for (int y = y0; y < b; y++) {
                for (int x = x0; x < r; x++) {
                    int cx = sx + (x - l), cy = sy + (y - t);
                    if (cx < 0 || cy < 0 || cx >= cacheWidth) continue;
                    int ci = cy * cacheWidth + cx;
                    if (ci >= cachePixels.length) continue;
                    int p = y * width + x;
                    pixels[p] = rop3(pixels[p], cachePixels[ci], rop) | 0xFF000000;
                }
            }
        }
        mark(l, t, l + w, t + h);
    }

    /** Simplified ROP3 for the ops Windows actually sends. */
    public static int rop3(int dst, int src, int rop) {
        switch (rop & 0xFF) {
            case 0x00: return 0x000000;   // BLACKNESS
            case 0x05: return ~(dst | src) & 0xFFFFFF;   // DSon
            case 0x0A: return ~(dst | (dst | src)) & 0xFFFFFF;
            case 0x11: return ~dst & 0xFFFFFF;           // DSTINVERT
            case 0x22: return dst & 0xFFFFFF;            // noop (copy dst)
            case 0x33: return 0xFFFFFF;                  // WHITENESS
            case 0x44: return src & 0xFFFFFF;            // SRCCOPY
            case 0x55: return ~(dst ^ src) & 0xFFFFFF;   // DSxn (XNOR)
            case 0x5A: return src ^ 0xFFFFFF & dst & 0xFFFFFF; // PDxn
            case 0x66: return (src ^ dst) & 0xFFFFFF;    // SRCXORDEST
            case 0x77: return ~(src & dst) & 0xFFFFFF;   // DSan
            case 0x88: return (src & dst) & 0xFFFFFF;    // SRCAND
            case 0x99: return ~(src ^ dst) & 0xFFFFFF;
            case 0xAA: return dst & 0xFFFFFF;
            case 0xBB: return ~(src | dst) & 0xFFFFFF | 0; // DSno (approx)
            case 0xCC: return src & 0xFFFFFF;
            case 0xDD: return ~(src & dst) & 0xFFFFFF;
            case 0xEE: return (src | dst) & 0xFFFFFF;    // SRCORDEST
            case 0xF0: return src & 0xFFFFFF;            // PATCOPY
            case 0xFA: return (src | dst) & 0xFFFFFF;
            case 0xFB: return (~(src & dst)) & 0xFFFFFF; // PATINVERT-ish
            case 0xFC: return (dst | src) & 0xFFFFFF;
            default: return src & 0xFFFFFF;
        }
    }
}
