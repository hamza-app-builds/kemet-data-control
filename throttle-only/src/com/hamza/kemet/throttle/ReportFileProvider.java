package com.hamza.kemet.throttle;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * Minimal read-only provider for the generated weekly-report PNG in app cache.
 * It deliberately exposes one fixed filename and rejects every other path.
 */
public final class ReportFileProvider extends ContentProvider {
    public static final String AUTHORITY = "com.hamza.kemet.throttle.reportfile";
    public static final String REPORT_FILE_NAME = "weekly-report.png";

    public static Uri reportUri() {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(REPORT_FILE_NAME)
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode) || uri == null
                || !AUTHORITY.equals(uri.getAuthority())
                || !("/" + REPORT_FILE_NAME).equals(uri.getPath())
                || getContext() == null) {
            throw new FileNotFoundException("Report file is not available");
        }
        File file = new File(getContext().getCacheDir(), REPORT_FILE_NAME);
        if (!file.isFile()) throw new FileNotFoundException("Report file has not been generated");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return uri != null && ("/" + REPORT_FILE_NAME).equals(uri.getPath()) ? "image/png" : null;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection,
                                String[] selectionArgs) { return 0; }
}