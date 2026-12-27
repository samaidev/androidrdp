package com.literdp.rdp;

/**
 * Client-side caches: volatile bitmap caches (MemBlt sources) and brush cache.
 * Pure Java.
 */
public final class Cache {
    public static final int NUM_BITMAP_STORES = 4;
    public static final int STORE_SIZE = 600;

    public final CacheEntry[][] bitmapStores;
    public final Brush[] brushes = new Brush[64];

    public static final class CacheEntry {
        public int width = -1;
        public int height;
        public int[] pixels;
    }

    public static final class Brush {
        public int bpp = 1;
        public byte[] data; // 8x8, row-major for 1bpp (8 bytes)
    }

    public Cache() {
        bitmapStores = new CacheEntry[NUM_BITMAP_STORES][];
        for (int i = 0; i < NUM_BITMAP_STORES; i++) {
            bitmapStores[i] = new CacheEntry[STORE_SIZE];
        }
    }

    public void putBitmap(int cacheId, int index, int width, int height, int[] pixels) {
        cacheId &= 0x03;
        if (index < 0 || index >= STORE_SIZE) return;
        CacheEntry e = new CacheEntry();
        e.width = width;
        e.height = height;
        e.pixels = pixels;
        bitmapStores[cacheId][index] = e;
    }

    public CacheEntry getBitmap(int cacheId, int index) {
        cacheId &= 0x03;
        if (index < 0 || index >= STORE_SIZE) return null;
        return bitmapStores[cacheId][index];
    }

    public void putBrush(int index, int bpp, byte[] data) {
        if (index < 0 || index >= brushes.length) return;
        Brush b = new Brush();
        b.bpp = bpp;
        b.data = data;
        brushes[index] = b;
    }

    public Brush getBrush(int index) {
        if (index < 0 || index >= brushes.length) return null;
        return brushes[index];
    }
}
