package com.literdp.client;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 只读 APK 提供器：给系统安装器提供 content:// URI。
 *
 * 为什么需要：
 *  - Android 7+ 禁止 file:// URI 跨应用传递 (FileUriExposedException)
 *  - 部分电视 (如 TCL) 没有可用外置存储，更新包只能落在应用私有目录；
 *    系统安装器用 file:// 读不到私有目录里的 APK，会直接报"解析包错误"
 * 用 ContentProvider + FLAG_GRANT_READ_URI_PERMISSION 可让安装器通过
 * 临时授权读取私有目录里的更新包，无需 root，也不需要外置存储。
 */
public final class ApkProvider extends ContentProvider {
    public static final String AUTHORITY = "com.literdp.client.updates";
    public static final String MIME_APK = "application/vnd.android.package-archive";

    public static Uri uriFor(File apk) {
        return Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(apk.getName()));
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (uri == null) throw new FileNotFoundException("uri=null");
        String name = uri.getLastPathSegment();
        if (name == null || name.isEmpty()) throw new FileNotFoundException("empty name");
        name = Uri.decode(name);
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf("..") >= 0) {
            throw new FileNotFoundException("bad name: " + name);
        }
        File privateDir = new File(getContext().getFilesDir(), "update");
        File f = new File(privateDir, name);
        if (f.isFile()) return f;
        File extDir = getContext().getExternalFilesDir("update");
        if (extDir != null) {
            File g = new File(extDir, name);
            if (g.isFile()) return g;
        }
        throw new FileNotFoundException(name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        try {
            resolve(uri);
            return MIME_APK;
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.startsWith("r")) {
            throw new SecurityException("ApkProvider is read-only");
        }
        File f = resolve(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f;
        try {
            f = resolve(uri);
        } catch (Throwable t) {
            return null;
        }
        if (projection == null || projection.length == 0) {
            projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        }
        String[] cols = new String[projection.length];
        Object[] vals = new Object[projection.length];
        for (int i = 0; i < projection.length; i++) {
            String col = projection[i];
            cols[i] = col;
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                vals[i] = f.getName();
            } else if (OpenableColumns.SIZE.equals(col)) {
                vals[i] = f.length();
            } else {
                vals[i] = null;
            }
        }
        MatrixCursor c = new MatrixCursor(cols, 1);
        c.addRow(vals);
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
