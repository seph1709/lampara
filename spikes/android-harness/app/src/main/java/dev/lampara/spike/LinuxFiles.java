package dev.lampara.spike;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Hands a Linux file to another app (lampara-open): content://<app id>.files/<path>,
 * read-only, granted per open. Only files inside the app's own storage (the distributions) or
 * the phone's shared storage are served, checked on the canonical path, so a link cannot lead
 * elsewhere. Not exported: other apps reach it only through the grant on the open intent.
 */
public final class LinuxFiles extends ContentProvider {
    static final String AUTHORITY = BuildConfig.APPLICATION_ID + ".files"; // each app its own

    static Uri uriFor(File f) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).path(f.getAbsolutePath()).build();
    }

    static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (type != null) return type;
        switch (ext) {
            case "md": case "txt": case "log": case "sh": case "py": case "js": case "ts": case "c":
            case "h": case "rs": case "go": case "java": case "json": case "yaml": case "yml": case "toml":
                return "text/plain";
            default:
                return "application/octet-stream";
        }
    }

    private File allowed(Uri uri) throws FileNotFoundException {
        String path = uri.getPath();
        if (path == null) throw new FileNotFoundException("no path");
        try {
            File f = new File(path).getCanonicalFile();
            String own = getContext().getFilesDir().getCanonicalPath() + "/";
            String p = f.getPath();
            if ((p.startsWith(own) || p.startsWith("/storage/")) && f.isFile()) return f;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        throw new FileNotFoundException("not a file Lampara shares: " + path);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only");
        return ParcelFileDescriptor.open(allowed(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String path = uri.getPath();
        return mimeOf(path == null ? "" : path);
    }

    /** Name and size, which apps show and use (OpenableColumns). */
    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        File f;
        try {
            f = allowed(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        MatrixCursor c = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[] {f.getName(), f.length()});
        return c;
    }

    @Override public boolean onCreate() { return true; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
