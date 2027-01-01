package com.literdp.client;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Base64;

import java.security.SecureRandom;
import java.security.spec.KeySpec;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** Connection profile storage (SQLite) with AES-encrypted passwords. */
public final class Store {
    public static final class Connection {
        public long id = -1;
        public String name = "";
        public String host = "";
        public int port = 3389;
        public String username = "";
        public String password = "";
        public String domain = "";
        public int width = 1280;
        public int height = 720;
        public int colorDepth = 32;
        public int securityMode = 0; // 0 auto, 1 NLA, 2 TLS, 3 RDP
        public boolean disableWallpaper = true;
        public boolean disableFullWindowDrag = true;
        public boolean disableMenuAnimations = true;
        public boolean disableTheming = true;
        public boolean enableFontSmoothing = false;
        public long lastUsed;
        /** 手动排序顺序值, 越小越靠前。 */
        public int sortOrder;

        public String label() {
            return name + " (" + host + ":" + port + ")";
        }
    }

    private static final String DB_NAME = "literdp.db";
    private static final int DB_VERSION = 2;
    private static final String TABLE = "connections";

    private final SQLiteDatabase db;
    private SecretKey aesKey;

    public Store(Context ctx) {
        Helper h = new Helper(ctx);
        db = h.getWritableDatabase();
        aesKey = deriveKey(ctx);
    }

    private static SecretKey deriveKey(Context ctx) {
        try {
            android.content.SharedPreferences sp = ctx.getSharedPreferences("sec", Context.MODE_PRIVATE);
            String salt = sp.getString("salt", null);
            if (salt == null) {
                byte[] s = new byte[16];
                new SecureRandom().nextBytes(s);
                salt = Base64.encodeToString(s, Base64.NO_WRAP);
                sp.edit().putString("salt", salt).apply();
            }
            String seed = "literdp-local-key|" + salt + "|" + android.provider.Settings.Secure.getString(
                    ctx.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            KeySpec spec = new PBEKeySpec(seed.toCharArray(), salt.getBytes(), 12000, 128);
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1");
            return new SecretKeySpec(f.generateSecret(spec).getEncoded(), "AES");
        } catch (Exception e) {
            // fallback key
            return new SecretKeySpec(("literdp-fallback-key-1234567890ab").getBytes(), "AES");
        }
    }

    private String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            // API >= 19 用 GCM; 老系统用 CBC (GCMParameterSpec 在 API<19 不存在)
            if (android.os.Build.VERSION.SDK_INT >= 19) {
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    byte[] iv = new byte[12];
                    new SecureRandom().nextBytes(iv);
                    c.init(Cipher.ENCRYPT_MODE, aesKey, new javax.crypto.spec.GCMParameterSpec(128, iv));
                    byte[] enc = c.doFinal(plain.getBytes("UTF-8"));
                    byte[] out = new byte[iv.length + enc.length];
                    System.arraycopy(iv, 0, out, 0, iv.length);
                    System.arraycopy(enc, 0, out, iv.length, enc.length);
                    return "gcm:" + Base64.encodeToString(out, Base64.NO_WRAP);
                } catch (Throwable gcmFail) {
                    // GCM 不可用时回退 CBC
                }
            }
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            byte[] iv = new byte[16];
            new SecureRandom().nextBytes(iv);
            c.init(Cipher.ENCRYPT_MODE, aesKey, new javax.crypto.spec.IvParameterSpec(iv));
            byte[] enc = c.doFinal(plain.getBytes("UTF-8"));
            byte[] out = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(enc, 0, out, iv.length, enc.length);
            return "cbc:" + Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Throwable t) {
            DebugLog.e("密码加密失败", t);
            return "";
        }
    }

    private String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            String algo;
            String body = stored;
            if (stored.startsWith("gcm:")) {
                algo = "AES/GCM/NoPadding";
                body = stored.substring(4);
            } else if (stored.startsWith("cbc:")) {
                algo = "AES/CBC/PKCS5Padding";
                body = stored.substring(4);
            } else {
                // 旧版本 (v1.0.0) 无前缀数据: 默认按 GCM (API>=19) 尝试, 失败再按 CBC
                algo = android.os.Build.VERSION.SDK_INT >= 19
                        ? "AES/GCM/NoPadding" : "AES/CBC/PKCS5Padding";
            }
            byte[] all = Base64.decode(body, Base64.NO_WRAP);
            int ivLen = "AES/CBC/PKCS5Padding".equals(algo) ? 16 : 12;
            byte[] iv = new byte[ivLen];
            byte[] enc = new byte[all.length - ivLen];
            System.arraycopy(all, 0, iv, 0, ivLen);
            System.arraycopy(all, ivLen, enc, 0, enc.length);
            Cipher c = Cipher.getInstance(algo);
            if ("AES/GCM/NoPadding".equals(algo)) {
                c.init(Cipher.DECRYPT_MODE, aesKey, new javax.crypto.spec.GCMParameterSpec(128, iv));
            } else {
                c.init(Cipher.DECRYPT_MODE, aesKey, new javax.crypto.spec.IvParameterSpec(iv));
            }
            return new String(c.doFinal(enc), "UTF-8");
        } catch (Throwable t) {
            DebugLog.e("密码解密失败 (可能为空密码或旧数据)", t);
            return "";
        }
    }

    public java.util.List<Connection> list() {
        java.util.List<Connection> out = new java.util.ArrayList<Connection>();
        Cursor c = db.query(TABLE, null, null, null, null, null, "_id ASC");
        try {
            while (c.moveToNext()) {
                Connection con = new Connection();
                con.id = c.getLong(0);
                con.name = c.getString(1);
                con.host = c.getString(2);
                con.port = c.getInt(3);
                con.username = c.getString(4);
                con.password = decrypt(c.getString(5));
                con.domain = c.getString(6);
                con.width = c.getInt(7);
                con.height = c.getInt(8);
                con.colorDepth = c.getInt(9);
                con.securityMode = c.getInt(10);
                con.disableWallpaper = c.getInt(11) != 0;
                con.disableFullWindowDrag = c.getInt(12) != 0;
                con.disableMenuAnimations = c.getInt(13) != 0;
                con.disableTheming = c.getInt(14) != 0;
                con.enableFontSmoothing = c.getInt(15) != 0;
                con.lastUsed = c.getLong(16);
                con.sortOrder = c.getInt(17);
                out.add(con);
            }
        } finally {
            c.close();
        }
        return out;
    }

    public void save(Connection con) {
        ContentValues v = new ContentValues();
        v.put("name", con.name);
        v.put("host", con.host);
        v.put("port", con.port);
        v.put("username", con.username);
        v.put("password", encrypt(con.password));
        v.put("domain", con.domain);
        v.put("width", con.width);
        v.put("height", con.height);
        v.put("colorDepth", con.colorDepth);
        v.put("securityMode", con.securityMode);
        v.put("noWallpaper", con.disableWallpaper ? 1 : 0);
        v.put("noWinDrag", con.disableFullWindowDrag ? 1 : 0);
        v.put("noMenuAnim", con.disableMenuAnimations ? 1 : 0);
        v.put("noThemes", con.disableTheming ? 1 : 0);
        v.put("fontSmoothing", con.enableFontSmoothing ? 1 : 0);
        v.put("lastUsed", con.lastUsed);
        if (con.id >= 0) {
            v.put("sortOrder", con.sortOrder);
            db.update(TABLE, v, "_id=?", new String[]{String.valueOf(con.id)});
        } else {
            con.sortOrder = nextSortOrder();
            v.put("sortOrder", con.sortOrder);
            con.id = db.insert(TABLE, null, v);
        }
    }

    private int nextSortOrder() {
        Cursor c = db.rawQuery("SELECT COALESCE(MAX(sortOrder), -1) + 1 FROM " + TABLE, null);
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally {
            c.close();
        }
    }

    /** 把当前显示顺序写入手动排序值 (手动排序模式切换时调用)。 */
    public void saveManualOrder(java.util.List<Connection> ordered) {
        if (ordered == null) return;
        for (int i = 0; i < ordered.size(); i++) {
            Connection con = ordered.get(i);
            con.sortOrder = i;
            ContentValues v = new ContentValues();
            v.put("sortOrder", i);
            db.update(TABLE, v, "_id=?", new String[]{String.valueOf(con.id)});
        }
    }

    // ---------- 列表排序 ----------
    public static final int SORT_RECENT = 0;
    public static final int SORT_NAME = 1;
    public static final int SORT_HOST = 2;
    public static final int SORT_MANUAL = 3;

    public static final String[] SORT_NAMES = new String[]{"最近使用", "按名称", "按地址", "手动排序"};

    public static String sortName(int mode) {
        return SORT_NAMES[(mode >= 0 && mode < SORT_NAMES.length) ? mode : 0];
    }

    public static void sort(java.util.List<Connection> list, final int mode) {
        if (list == null || list.size() < 2) return;
        java.util.Collections.sort(list, new java.util.Comparator<Connection>() {
            public int compare(Connection a, Connection b) {
                if (a == null && b == null) return 0;
                if (a == null) return 1;
                if (b == null) return -1;
                int r;
                if (mode == SORT_NAME) {
                    r = key(a.name, a.host).compareToIgnoreCase(key(b.name, b.host));
                    if (r != 0) return r;
                } else if (mode == SORT_HOST) {
                    r = key(a.host, a.name).compareToIgnoreCase(key(b.host, b.name));
                    if (r != 0) return r;
                } else if (mode == SORT_MANUAL) {
                    r = a.sortOrder < b.sortOrder ? -1 : (a.sortOrder > b.sortOrder ? 1 : 0);
                    if (r != 0) return r;
                } else {
                    r = a.lastUsed < b.lastUsed ? 1 : (a.lastUsed > b.lastUsed ? -1 : 0);
                    if (r != 0) return r;
                }
                r = key(a.name, a.host).compareToIgnoreCase(key(b.name, b.host));
                if (r != 0) return r;
                return a.id < b.id ? -1 : (a.id > b.id ? 1 : 0);
            }
        });
    }

    private static String key(String s, String fallback) {
        if (s != null && !s.trim().isEmpty()) return s.trim();
        if (fallback != null) return fallback.trim();
        return "";
    }

    public void touch(Connection con) {
        ContentValues v = new ContentValues();
        v.put("lastUsed", System.currentTimeMillis());
        db.update(TABLE, v, "_id=?", new String[]{String.valueOf(con.id)});
    }

    public void delete(long id) {
        db.delete(TABLE, "_id=?", new String[]{String.valueOf(id)});
    }

    private static final class Helper extends SQLiteOpenHelper {
        Helper(Context ctx) { super(ctx, DB_NAME, null, DB_VERSION); }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " (_id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "name TEXT, host TEXT, port INTEGER, username TEXT, password TEXT," +
                    "domain TEXT, width INTEGER, height INTEGER, colorDepth INTEGER," +
                    "securityMode INTEGER, noWallpaper INTEGER, noWinDrag INTEGER," +
                    "noMenuAnim INTEGER, noThemes INTEGER, fontSmoothing INTEGER, lastUsed INTEGER," +
                    "sortOrder INTEGER DEFAULT 0)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion < 2) {
                try {
                    db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN sortOrder INTEGER DEFAULT 0");
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
