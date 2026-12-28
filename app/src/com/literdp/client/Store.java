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

        public String label() {
            return name + " (" + host + ":" + port + ")";
        }
    }

    private static final String DB_NAME = "literdp.db";
    private static final int DB_VERSION = 1;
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
        Cursor c = db.query(TABLE, null, null, null, null, null, "lastUsed DESC");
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
            db.update(TABLE, v, "_id=?", new String[]{String.valueOf(con.id)});
        } else {
            con.id = db.insert(TABLE, null, v);
        }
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
                    "noMenuAnim INTEGER, noThemes INTEGER, fontSmoothing INTEGER, lastUsed INTEGER)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        }
    }
}
