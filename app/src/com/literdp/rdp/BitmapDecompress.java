package com.literdp.rdp;

/**
 * RDP RLE bitmap decompression (MS-RDPEGDI flag-based RLE).
 * Java port of the algorithm as implemented in FreeRDP (Apache-2.0) / MS-RDPEGDI 3.1.9 pseudocode.
 * Pure Java.
 */
public final class BitmapDecompress {
    // compression order codes
    static final int REGULAR_BG_RUN = 0x00;
    static final int MEGA_MEGA_BG_RUN = 0xF0;
    static final int REGULAR_FG_RUN = 0x01;
    static final int MEGA_MEGA_FG_RUN = 0xF1;
    static final int LITE_SET_FG_FG_RUN = 0x0C;
    static final int MEGA_MEGA_SET_FG_RUN = 0xF6;
    static final int LITE_DITHERED_RUN = 0x0E;
    static final int MEGA_MEGA_DITHERED_RUN = 0xF8;
    static final int REGULAR_COLOR_RUN = 0x03;
    static final int MEGA_MEGA_COLOR_RUN = 0xF3;
    static final int REGULAR_FGBG_IMAGE = 0x02;
    static final int MEGA_MEGA_FGBG_IMAGE = 0xF2;
    static final int LITE_SET_FG_FGBG_IMAGE = 0x0D;
    static final int MEGA_MEGA_SET_FGBG_IMAGE = 0xF7;
    static final int REGULAR_COLOR_IMAGE = 0x04;
    static final int MEGA_MEGA_COLOR_IMAGE = 0xF4;
    static final int SPECIAL_FGBG_1 = 0xF9;
    static final int SPECIAL_FGBG_2 = 0xFA;
    static final int SPECIAL_WHITE = 0xFD;
    static final int SPECIAL_BLACK = 0xFE;

    static final int MASK_SPECIAL_FGBG1 = 0x03;
    static final int MASK_SPECIAL_FGBG2 = 0x05;
    static final int MASK_REGULAR_RUN_LENGTH = 0x1F;
    static final int MASK_LITE_RUN_LENGTH = 0x0F;

    private final int bpp;
    private final int pixelSize; // 1, 2, 3, or 4
    private final byte[] src;
    private int srcPos;
    private final int srcEnd;
    private final byte[] dst; // raw pixel buffer (packed)
    private int dstPos;
    private final int dstEnd;
    private int rowDelta;
    private int fgPel;   // pixel value (bpp-scaled)
    private final int blackPixel;
    private final int whitePixel;

    public static boolean decompress(byte[] input, int inLen, byte[] output,
                                     int width, int height, int bpp) {
        BitmapDecompress d = new BitmapDecompress(input, inLen, output, width, height, bpp);
        return d.run();
    }

    private BitmapDecompress(byte[] src, int srcLen, byte[] dst, int width, int height, int bpp) {
        this.src = src;
        this.srcEnd = srcLen;
        this.dst = dst;
        int ps;
        switch (bpp) {
            case 8: ps = 1; break;
            case 15:
            case 16: ps = 2; break;
            case 24: ps = 3; break;
            case 32: ps = 4; break;
            default: ps = (bpp + 7) / 8; break;
        }
        this.bpp = bpp;
        this.pixelSize = ps;
        this.rowDelta = width * ps;
        this.dstEnd = rowDelta * height;
        this.blackPixel = 0;
        this.whitePixel = whiteFor(bpp);
    }

    private static int whiteFor(int bpp) {
        switch (bpp) {
            case 8: return 0xFF;
            case 15: return 0x7FFF;
            case 16: return 0xFFFF;
            case 24: return 0xFFFFFF;
            default: return 0xFFFFFF;
        }
    }

    private int extractCodeId(int b) {
        if ((b & 0xC0) != 0xC0) return b >> 5;
        if ((b & 0xF0) == 0xF0) return b;
        return b >> 4;
    }

    private int extractRunLength(int code, int[] advance) {
        int runLength = 0;
        int adv = 1;
        int h = src[srcPos] & 0xFF;
        switch (code) {
            case REGULAR_FGBG_IMAGE:
                runLength = h & MASK_REGULAR_RUN_LENGTH;
                if (runLength == 0) {
                    runLength = (src[srcPos + 1] & 0xFF) + 1;
                    adv++;
                } else {
                    runLength *= 8;
                }
                break;
            case LITE_SET_FG_FGBG_IMAGE:
                runLength = h & MASK_LITE_RUN_LENGTH;
                if (runLength == 0) {
                    runLength = (src[srcPos + 1] & 0xFF) + 1;
                    adv++;
                } else {
                    runLength *= 8;
                }
                break;
            case REGULAR_BG_RUN:
            case REGULAR_FG_RUN:
            case REGULAR_COLOR_RUN:
            case REGULAR_COLOR_IMAGE:
                runLength = h & MASK_REGULAR_RUN_LENGTH;
                if (runLength == 0) {
                    runLength = (src[srcPos + 1] & 0xFF) + 32;
                    adv++;
                }
                break;
            case LITE_SET_FG_FG_RUN:
            case LITE_DITHERED_RUN:
                runLength = h & MASK_LITE_RUN_LENGTH;
                if (runLength == 0) {
                    runLength = (src[srcPos + 1] & 0xFF) + 16;
                    adv++;
                }
                break;
            case MEGA_MEGA_BG_RUN:
            case MEGA_MEGA_FG_RUN:
            case MEGA_MEGA_SET_FG_RUN:
            case MEGA_MEGA_DITHERED_RUN:
            case MEGA_MEGA_COLOR_RUN:
            case MEGA_MEGA_FGBG_IMAGE:
            case MEGA_MEGA_SET_FGBG_IMAGE:
            case MEGA_MEGA_COLOR_IMAGE:
                runLength = (src[srcPos + 1] & 0xFF) | ((src[srcPos + 2] & 0xFF) << 8);
                adv += 2;
                break;
        }
        advance[0] = adv;
        return runLength;
    }

    private boolean srcAvail(int n) { return srcPos + n <= srcEnd; }
    private boolean dstAvail(int pixels) { return dstPos + pixels * pixelSize <= dstEnd; }

    private int srcReadPixel() {
        int p = 0;
        for (int i = pixelSize - 1; i >= 0; i--) {
            p = (p << 8) | (src[srcPos + i] & 0xFF);
        }
        srcPos += pixelSize;
        return p;
    }

    private void dstWritePixel(int v) {
        for (int i = 0; i < pixelSize; i++) {
            dst[dstPos + i] = (byte) (v >>> (8 * i));
        }
        dstPos += pixelSize;
    }

    private int dstReadPixel(int pos) {
        int p = 0;
        for (int i = pixelSize - 1; i >= 0; i--) {
            p = (p << 8) | (dst[pos + i] & 0xFF);
        }
        return p;
    }

    /** Write fg/bg image with bitmask, XORing against the previous row. */
    private int writeFgBgImage(int bitmask, int cBits) {
        int mask = 0x01;
        if (!dstAvail(cBits)) return -1;
        for (int i = 0; i < cBits; i++) {
            int xorPixel = dstReadPixel(dstPos - rowDelta);
            int data;
            if ((bitmask & mask) != 0) data = xorPixel ^ fgPel;
            else data = xorPixel;
            dstWritePixel(data);
            mask <<= 1;
        }
        return 0;
    }

    private int writeFirstLineFgBgImage(int bitmask, int cBits) {
        int mask = 0x01;
        if (!dstAvail(cBits)) return -1;
        for (int i = 0; i < cBits; i++) {
            int data = ((bitmask & mask) != 0) ? fgPel : blackPixel;
            dstWritePixel(data);
            mask <<= 1;
        }
        return 0;
    }

    private boolean run() {
        boolean firstLine = true;
        boolean insertFgPel = false;
        int[] adv = new int[1];
        while (srcPos < srcEnd) {
            if (firstLine && (dstPos >= rowDelta)) {
                firstLine = false;
                insertFgPel = false;
            }
            int code = extractCodeId(src[srcPos] & 0xFF);

            if (code == REGULAR_BG_RUN || code == MEGA_MEGA_BG_RUN) {
                int runLength = extractRunLength(code, adv);
                srcPos += adv[0];
                if (firstLine) {
                    if (insertFgPel) {
                        if (!dstAvail(1)) return false;
                        dstWritePixel(fgPel);
                        runLength--;
                    }
                    if (!dstAvail(runLength)) return false;
                    for (int i = 0; i < runLength; i++) dstWritePixel(blackPixel);
                } else {
                    if (insertFgPel) {
                        int temp = dstReadPixel(dstPos - rowDelta);
                        if (!dstAvail(1)) return false;
                        dstWritePixel(temp ^ fgPel);
                        runLength--;
                    }
                    if (!dstAvail(runLength)) return false;
                    for (int i = 0; i < runLength; i++) {
                        int temp = dstReadPixel(dstPos - rowDelta);
                        dstWritePixel(temp);
                    }
                }
                insertFgPel = true;
                continue;
            }

            insertFgPel = false;
            switch (code) {
                case REGULAR_FG_RUN:
                case MEGA_MEGA_FG_RUN:
                case LITE_SET_FG_FG_RUN:
                case MEGA_MEGA_SET_FG_RUN: {
                    int runLength = extractRunLength(code, adv);
                    srcPos += adv[0];
                    if (code == LITE_SET_FG_FG_RUN || code == MEGA_MEGA_SET_FG_RUN) {
                        if (!srcAvail(pixelSize)) return false;
                        fgPel = srcReadPixel();
                    }
                    if (!dstAvail(runLength)) return false;
                    if (firstLine) {
                        for (int i = 0; i < runLength; i++) dstWritePixel(fgPel);
                    } else {
                        for (int i = 0; i < runLength; i++) {
                            int temp = dstReadPixel(dstPos - rowDelta);
                            dstWritePixel(temp ^ fgPel);
                        }
                    }
                    break;
                }
                case LITE_DITHERED_RUN:
                case MEGA_MEGA_DITHERED_RUN: {
                    int runLength = extractRunLength(code, adv);
                    srcPos += adv[0];
                    if (!srcAvail(pixelSize)) return false;
                    int pixelA = srcReadPixel();
                    if (!srcAvail(pixelSize)) return false;
                    int pixelB = srcReadPixel();
                    if (!dstAvail(runLength * 2)) return false;
                    for (int i = 0; i < runLength; i++) {
                        dstWritePixel(pixelA);
                        dstWritePixel(pixelB);
                    }
                    break;
                }
                case REGULAR_COLOR_RUN:
                case MEGA_MEGA_COLOR_RUN: {
                    int runLength = extractRunLength(code, adv);
                    srcPos += adv[0];
                    if (!srcAvail(pixelSize)) return false;
                    int pixelA = srcReadPixel();
                    if (!dstAvail(runLength)) return false;
                    for (int i = 0; i < runLength; i++) dstWritePixel(pixelA);
                    break;
                }
                case REGULAR_FGBG_IMAGE:
                case MEGA_MEGA_FGBG_IMAGE:
                case LITE_SET_FG_FGBG_IMAGE:
                case MEGA_MEGA_SET_FGBG_IMAGE: {
                    int runLength = extractRunLength(code, adv);
                    srcPos += adv[0];
                    if (!srcAvail(1)) return false;
                    if (code == LITE_SET_FG_FGBG_IMAGE || code == MEGA_MEGA_SET_FGBG_IMAGE) {
                        if (!srcAvail(pixelSize)) return false;
                        fgPel = srcReadPixel();
                    }
                    while (runLength > 8) {
                        int bitmask = src[srcPos] & 0xFF;
                        srcPos++;
                        int r = firstLine ? writeFirstLineFgBgImage(bitmask, 8)
                                : writeFgBgImage(bitmask, 8);
                        if (r < 0) return false;
                        runLength -= 8;
                    }
                    if (runLength > 0) {
                        int bitmask = src[srcPos] & 0xFF;
                        srcPos++;
                        int r = firstLine ? writeFirstLineFgBgImage(bitmask, runLength)
                                : writeFgBgImage(bitmask, runLength);
                        if (r < 0) return false;
                    }
                    break;
                }
                case REGULAR_COLOR_IMAGE:
                case MEGA_MEGA_COLOR_IMAGE: {
                    int runLength = extractRunLength(code, adv);
                    srcPos += adv[0];
                    if (!dstAvail(runLength)) return false;
                    for (int i = 0; i < runLength; i++) {
                        if (!srcAvail(pixelSize)) return false;
                        int temp = srcReadPixel();
                        dstWritePixel(temp);
                    }
                    break;
                }
                case SPECIAL_FGBG_1: {
                    srcPos++;
                    int r = firstLine ? writeFirstLineFgBgImage(MASK_SPECIAL_FGBG1, 8)
                            : writeFgBgImage(MASK_SPECIAL_FGBG1, 8);
                    if (r < 0) return false;
                    break;
                }
                case SPECIAL_FGBG_2: {
                    srcPos++;
                    int r = firstLine ? writeFirstLineFgBgImage(MASK_SPECIAL_FGBG2, 8)
                            : writeFgBgImage(MASK_SPECIAL_FGBG2, 8);
                    if (r < 0) return false;
                    break;
                }
                case SPECIAL_WHITE:
                    srcPos++;
                    if (!dstAvail(1)) return false;
                    dstWritePixel(whitePixel);
                    break;
                case SPECIAL_BLACK:
                    srcPos++;
                    if (!dstAvail(1)) return false;
                    dstWritePixel(blackPixel);
                    break;
                default:
                    return false;
            }
        }
        return true;
    }
}
