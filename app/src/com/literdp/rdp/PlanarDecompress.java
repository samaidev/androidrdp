package com.literdp.rdp;

/**
 * RDP 6.0 Bitmap Compression (planar) decoder for 32bpp bitmaps.
 * Port of motty (t8y2/motty) internal/rdpcore/protocol/rle/planar.go.
 * Output is packed BGRX (bytes B,G,R,X) in top-down scanline order.
 */
public final class PlanarDecompress {
    private PlanarDecompress() {}

    public static boolean decompress(byte[] src, int srcLen, byte[] dst, int width, int height) {
        if (src == null || srcLen < 1 || dst == null || width <= 0 || height <= 0) return false;
        int planeSize = width * height;
        if (dst.length < planeSize * 4) return false;
        int hdr = src[0] & 0xFF;
        int cll = hdr & 0x07;
        boolean cs = (hdr & 0x08) != 0;
        boolean rle = (hdr & 0x10) != 0;
        boolean noAlpha = (hdr & 0x20) != 0;
        if (cs) return false; // chroma subsampling (YCoCg) not supported here
        int off = 1;
        if (rle) {
            if (!noAlpha) {
                int c = skipPlaneRLE(src, off, srcLen, width, height);
                if (c < 0) return false;
                off += c;
            }
            // Red -> channel 2, Green -> channel 1, Blue -> channel 0
            int n0 = decodePlaneRLEStrided(dst, width, height, src, off, srcLen, 4, 2);
            if (n0 < 0) return false;
            off += n0;
            int n1 = decodePlaneRLEStrided(dst, width, height, src, off, srcLen, 4, 1);
            if (n1 < 0) return false;
            off += n1;
            int n2 = decodePlaneRLEStrided(dst, width, height, src, off, srcLen, 4, 0);
            if (n2 < 0) return false;
            off += n2;
        } else {
            if (!noAlpha) {
                if (off + planeSize > srcLen) return false;
                off += planeSize;
            }
            if (off + 3 * planeSize > srcLen) return false;
            for (int i = 0; i < planeSize; i++) {
                dst[i * 4 + 2] = src[off + i];            // Red
                dst[i * 4 + 1] = src[off + planeSize + i];  // Green
                dst[i * 4 + 0] = src[off + 2 * planeSize + i]; // Blue
                dst[i * 4 + 3] = (byte) 0xFF;
            }
        }
        int dataLen = planeSize * 4;
        for (int i = 3; i < dataLen; i += 4) dst[i] = (byte) 0xFF;
        // RDP bitmap data is bottom-up; flip to top-down in place (no full clone).
        int rowBytes = width * 4;
        byte[] tmpRow = new byte[rowBytes];
        int half = height / 2;
        for (int y = 0; y < half; y++) {
            int a = y * rowBytes;
            int b = (height - 1 - y) * rowBytes;
            System.arraycopy(dst, a, tmpRow, 0, rowBytes);
            System.arraycopy(dst, b, dst, a, rowBytes);
            System.arraycopy(tmpRow, 0, dst, b, rowBytes);
        }
        if (cll > 0) {
            for (int i = 0; i < dataLen; i += 4) {
                dst[i] = (byte) ((dst[i] & 0xFF) << cll);
                dst[i + 1] = (byte) ((dst[i + 1] & 0xFF) << cll);
                dst[i + 2] = (byte) ((dst[i + 2] & 0xFF) << cll);
            }
        }
        return true;
    }

    private static int skipPlaneRLE(byte[] src, int srcOff, int srcLen, int width, int height) {
        int srcPos = srcOff;
        for (int y = 0; y < height; y++) {
            int x = 0;
            while (x < width) {
                if (srcPos >= srcLen) return -1;
                int ctrl = src[srcPos] & 0xFF;
                srcPos++;
                int nRun = ctrl & 0x0F;
                int cRaw = (ctrl >> 4) & 0x0F;
                if (nRun == 1) { nRun = cRaw + 16; cRaw = 0; }
                else if (nRun == 2) { nRun = cRaw + 32; cRaw = 0; }
                int total = nRun + cRaw;
                if (x + total > width) return -1;
                if (srcPos + cRaw > srcLen) return -1;
                srcPos += cRaw;
                x += total;
            }
        }
        return srcPos - srcOff;
    }

    private static int decodePlaneRLEStrided(byte[] dst, int width, int height, byte[] src, int srcOff, int srcLen, int stride, int channelOffset) {
        int srcPos = srcOff;
        int dstPos = channelOffset;
        int rowStride = width * stride;
        // first scanline
        if (height > 0) {
            byte pixel = 0;
            int x = 0;
            while (x < width) {
                if (srcPos >= srcLen) return -1;
                int ctrl = src[srcPos] & 0xFF;
                srcPos++;
                int nRun = ctrl & 0x0F;
                int cRaw = (ctrl >> 4) & 0x0F;
                if (nRun == 1) { nRun = cRaw + 16; cRaw = 0; }
                else if (nRun == 2) { nRun = cRaw + 32; cRaw = 0; }
                int total = nRun + cRaw;
                if (total == 0) continue;
                if (x + total > width) return -1;
                if (srcPos + cRaw > srcLen) return -1;
                for (int i = 0; i < cRaw; i++) {
                    pixel = src[srcPos++];
                    dst[dstPos] = pixel;
                    dstPos += stride;
                }
                for (int i = 0; i < nRun; i++) {
                    dst[dstPos] = pixel;
                    dstPos += stride;
                }
                x += total;
            }
        }
        // subsequent scanlines
        for (int y = 1; y < height; y++) {
            byte delta = 0;
            int x = 0;
            while (x < width) {
                if (srcPos >= srcLen) return -1;
                int ctrl = src[srcPos] & 0xFF;
                srcPos++;
                int nRun = ctrl & 0x0F;
                int cRaw = (ctrl >> 4) & 0x0F;
                if (nRun == 1) { nRun = cRaw + 16; cRaw = 0; }
                else if (nRun == 2) { nRun = cRaw + 32; cRaw = 0; }
                int total = nRun + cRaw;
                if (total == 0) continue;
                if (x + total > width) return -1;
                if (srcPos + cRaw > srcLen) return -1;
                for (int i = 0; i < cRaw; i++) {
                    int dv = src[srcPos] & 0xFF;
                    srcPos++;
                    int d = dv >> 1;
                    if ((dv & 1) != 0) d = (~d) & 0xFF;
                    int prev = dst[dstPos - rowStride] & 0xFF;
                    int val = (prev + d) & 0xFF;
                    delta = (byte) d;
                    dst[dstPos] = (byte) val;
                    dstPos += stride;
                }
                for (int i = 0; i < nRun; i++) {
                    int prev = dst[dstPos - rowStride] & 0xFF;
                    int val = (prev + (delta & 0xFF)) & 0xFF;
                    dst[dstPos] = (byte) val;
                    dstPos += stride;
                }
                x += total;
            }
        }
        return srcPos - srcOff;
    }
}
