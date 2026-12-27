package com.dreamlink.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Transparent, instant-finish activity. Registered for ACTION_SEND with a
 * wildcard MIME type so it appears in the EMUI native share sheet under
 * "更多" for ANY content type.
 *
 * Two cases:
 *   - EXTRA_TEXT present  -> old behavior: store as a plain link/row.
 *   - EXTRA_STREAM present -> a file was shared: read up to MAX_FILE_BYTES
 *     bytes into the app's cache dir (dreamlink_cache/<id>_<name>), insert a
 *     file row, then kick off the foreground uploader (which pushes the binary
 *     to Gitee before snapshotting links.json).
 *
 * No layout, no animation, no UI => fastest possible "launch".
 */
public class ShareReceiverActivity extends Activity {

    /** Hard cap for a single shared file (10 MB). Gitee Contents API tolerates
     *  far more (measured 15 MB), but base64 inflates payload ~33% and we want
     *  to stay well inside the ART heap on this Android-8 tablet. */
    static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    private static final String TAG = "DreamLink";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent in = getIntent();
        String text = in != null ? in.getStringExtra(Intent.EXTRA_TEXT) : null;
        String subject = in != null ? in.getStringExtra(Intent.EXTRA_SUBJECT) : null;
        Uri stream = in != null ? in.getParcelableExtra(Intent.EXTRA_STREAM) : null;
        String mime = in != null ? in.getType() : null;

        String source = resolveSource(in);
        long now = System.currentTimeMillis();

        // ---- Case 1: file share ------------------------------------------- //
        if (stream != null) {
            handleFile(stream, mime, source, now);
            return;
        }

        // ---- Case 2: plain text / link ------------------------------------- //
        if (text == null || text.trim().isEmpty()) {
            Toast.makeText(this, R.string.err_no_text, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        String url = extractUrl(text);
        Db db = new Db(this);
        boolean duplicate;
        long id = -1;
        try {
            duplicate = db.urlExists(url);
            if (!duplicate) {
                id = db.insert(url, subject, source, text, now);
            }
        } finally {
            db.close();
        }
        if (duplicate) {
            Toast.makeText(this, R.string.err_duplicate, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        wakeUploader();
        finish();
    }

    // --------------------------------------------------------------------- //
    // file handling
    // --------------------------------------------------------------------- //
    private void handleFile(Uri stream, String mime, String source, long now) {
        String name = queryDisplayName(stream);
        long size = -1;
        try {
            size = getContentResolver().openAssetFileDescriptor(stream, "r").getLength();
        } catch (Exception ignored) {
        }

        if (size > MAX_FILE_BYTES) {
            Toast.makeText(this, getString(R.string.err_too_big,
                    formatMb(size), formatMb(MAX_FILE_BYTES)), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        // Reserve a row first so we know the id; the cache file name uses it.
        Db db = new Db(this);
        long id;
        String cacheName;
        try {
            id = db.insertFile(name, mime, size, source, now);
            if (id <= 0) {
                Toast.makeText(this, R.string.err_save, Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            cacheName = "pending_" + id + "_" + sanitize(name);
        } finally {
            db.close();
        }

        // Stream the file into our cache dir. If anything fails (oversize /
        // read error / >MAX by actual bytes) the row stays pending-but-orphaned;
        // Sync.pushAll will skip it (no cache file) and retry later.
        File cache = new File(getCacheDir(), "dreamlink_cache");
        if (!cache.exists()) cache.mkdirs();
        File out = new File(cache, cacheName);
        long written = 0;
        try (InputStream is = getContentResolver().openInputStream(stream);
             OutputStream os = new FileOutputStream(out)) {
            if (is == null) throw new Exception("openInputStream null");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                written += n;
                if (written > MAX_FILE_BYTES) {
                    throw new FileTooBigException();
                }
                os.write(buf, 0, n);
            }
            os.flush();
        } catch (FileTooBigException e) {
            out.delete();
            rollbackRow(id);
            Toast.makeText(this, getString(R.string.err_too_big,
                    formatMb(written), formatMb(MAX_FILE_BYTES)), Toast.LENGTH_LONG).show();
            finish();
            return;
        } catch (Exception e) {
            Log.w(TAG, "cache file failed: " + e);
            out.delete();
            rollbackRow(id);
            Toast.makeText(this, R.string.err_save, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        Toast.makeText(this, getString(R.string.toast_file_saved, name), Toast.LENGTH_SHORT).show();
        wakeUploader();
        finish();
    }

    private void rollbackRow(long id) {
        Db db = new Db(this);
        try {
            db.delete(id);
        } finally {
            db.close();
        }
    }

    private String queryDisplayName(Uri uri) {
        // Try DISPLAY_NAME first; fall back to last path segment; finally "file".
        String[] proj = {android.provider.OpenableColumns.DISPLAY_NAME};
        try (android.database.Cursor c = getContentResolver().query(uri, proj, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(proj[0]);
                if (i >= 0) {
                    String s = c.getString(i);
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        if (last != null && last.contains(".")) return last;
        return "file";
    }

    private static String sanitize(String s) {
        // keep [A-Za-z0-9._-], collapse the rest to _ ; cap length
        String r = s.replaceAll("[^A-Za-z0-9._-]", "_");
        if (r.length() > 60) r = r.substring(r.length() - 60);
        return r.isEmpty() ? "file" : r;
    }

    private static String formatMb(long bytes) {
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static class FileTooBigException extends Exception {
    }

    // --------------------------------------------------------------------- //
    // shared helpers
    // --------------------------------------------------------------------- //
    private void wakeUploader() {
        try {
            startForegroundService(new Intent(this, UploadService.class));
        } catch (Exception ignored) {
            // If foreground start is blocked, the JobService will still retry.
            Retry.schedule(this);
        }
    }

    /** If the text contains a URL, store just the URL; otherwise store whole text. */
    private String extractUrl(String text) {
        String[] parts = text.trim().split("\\s+");
        for (String p : parts) {
            if (p.startsWith("http://") || p.startsWith("https://")) return p;
        }
        return text.trim();
    }

    /** Best-effort: which app sent this share (shown in the list). */
    private String resolveSource(Intent in) {
        try {
            Uri ref = getReferrer();
            if (ref != null && ref.getHost() != null) return ref.getHost();
        } catch (Exception ignored) {
        }
        return "";
    }
}
