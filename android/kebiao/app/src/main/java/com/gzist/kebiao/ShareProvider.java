package com.gzist.kebiao;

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
 * 分享课表图片 / 日历文件 — 以 content:// 形式提供缓存目录中的文件（免存储权限）
 * exported=false + grantUriPermissions: 仅分享时临时授权给接收方
 */
public class ShareProvider extends ContentProvider {

    private static final String[] ALLOWED = {"kb.jpg", "kb.ics", "kb.kbbak", "kb.csv", "kb.xlsx"};

    private File fileOf(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) return null;
        boolean ok = false;
        for (String a : ALLOWED) {
            if (a.equals(name)) {
                ok = true;
                break;
            }
        }
        if (!ok) return null;
        return new File(new File(getContext().getCacheDir(), "share"), name);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        File f = fileOf(uri);
        if (f == null) throw new FileNotFoundException(String.valueOf(uri));
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        File f = fileOf(uri);
        if (f != null && f.getName().endsWith(".ics")) return "text/calendar";
        if (f != null && f.getName().endsWith(".kbbak")) return "application/octet-stream";
        if (f != null && f.getName().endsWith(".csv")) return "text/csv";
        if (f != null && f.getName().endsWith(".xlsx"))
            return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File f = fileOf(uri);
        String name = f == null ? "课表.jpg" : f.getName();
        long size = f == null ? 0 : f.length();
        MatrixCursor c = new MatrixCursor(
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{name, size});
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
