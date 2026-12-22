package kr.hmnya.gauge;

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
 * 기록 탭 "로그 공유"용: 캐시 폴더에 만든 zip 하나를 다른 앱(카톡·드라이브 등)이 읽게 넘겨줌.
 * 안드로이드 7+는 file:// 경로를 다른 앱에 못 넘겨서 content:// 로 감쌈. 읽기 전용, 캐시의 logs_*.zip 만.
 */
public final class LogProvider extends ContentProvider {
    public static final String AUTH = "kr.hmnya.gauge.logs";

    public static Uri uriFor(File f) { return Uri.parse("content://" + AUTH + "/" + f.getName()); }

    private File fileFor(Uri uri) throws FileNotFoundException {
        String nm = uri.getLastPathSegment();
        if (nm == null || !nm.matches("logs_[0-9_]+\\.zip")) throw new FileNotFoundException(String.valueOf(nm));
        File f = new File(getContext().getCacheDir(), nm);
        if (!f.isFile()) throw new FileNotFoundException(nm);
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f;
        try { f = fileFor(uri); } catch (FileNotFoundException e) { return null; }
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{f.getName(), f.length()});
        return c;
    }

    @Override public String getType(Uri uri) { return "application/zip"; }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
