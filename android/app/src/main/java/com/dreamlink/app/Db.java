package com.dreamlink.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Local store of shared entries (links or files). Gitee mirrors it, but this
 * DB is the source of truth for the tablet; sync state lives here per row.
 *
 * Schema v2 adds file sharing: mime / file_size / file_path columns.
 * Rows with file_size=0 are plain text/links (old behavior).
 */
public class Db extends SQLiteOpenHelper {
    private static final String NAME = "dreamlink.db";
    private static final int VER = 2;

    public static final String T = "links";
    public static final String C_ID = "_id";
    public static final String C_URL = "url";
    public static final String C_TITLE = "title";
    public static final String C_SOURCE = "source";
    public static final String C_TEXT = "text";
    public static final String C_MIME = "mime";
    public static final String C_FILE_SIZE = "file_size";
    public static final String C_FILE_PATH = "file_path";
    public static final String C_SHARED = "shared_at";
    public static final String C_SYNCED = "synced_at";
    public static final String C_STATUS = "sync_status";

    Db(Context c) {
        super(c, NAME, null, VER);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + T + " ("
                + C_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                + C_URL + " TEXT, "
                + C_TITLE + " TEXT, "
                + C_SOURCE + " TEXT, "
                + C_TEXT + " TEXT, "
                + C_MIME + " TEXT DEFAULT 'text/plain', "
                + C_FILE_SIZE + " INTEGER DEFAULT 0, "
                + C_FILE_PATH + " TEXT DEFAULT '', "
                + C_SHARED + " INTEGER, "
                + C_SYNCED + " INTEGER DEFAULT 0, "
                + C_STATUS + " INTEGER DEFAULT 0)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int o, int n) {
        if (o < 2) {
            // v1 -> v2: add file-sharing columns with safe defaults so old rows
            // keep working as plain text entries.
            db.execSQL("ALTER TABLE " + T + " ADD COLUMN " + C_MIME + " TEXT DEFAULT 'text/plain'");
            db.execSQL("ALTER TABLE " + T + " ADD COLUMN " + C_FILE_SIZE + " INTEGER DEFAULT 0");
            db.execSQL("ALTER TABLE " + T + " ADD COLUMN " + C_FILE_PATH + " TEXT DEFAULT ''");
        }
    }

    /** Insert a plain text/link row. */
    public long insert(String url, String title, String source, String text, long sharedAt) {
        ContentValues v = new ContentValues();
        v.put(C_URL, url);
        v.put(C_TITLE, title);
        v.put(C_SOURCE, source);
        v.put(C_TEXT, text);
        v.put(C_MIME, "text/plain");
        v.put(C_FILE_SIZE, 0);
        v.put(C_FILE_PATH, "");
        v.put(C_SHARED, sharedAt);
        v.put(C_SYNCED, 0);
        v.put(C_STATUS, 0); // pending
        return getWritableDatabase().insert(T, null, v);
    }

    /** Insert a file row: binary lives in the cache dir until upload. */
    public long insertFile(String fileName, String mime, long size, String source, long sharedAt) {
        ContentValues v = new ContentValues();
        // url doubles as the file name (shown in list + dedupe key).
        v.put(C_URL, fileName);
        v.put(C_TITLE, fileName);
        v.put(C_SOURCE, source);
        v.put(C_TEXT, "");
        v.put(C_MIME, mime == null ? "*/*" : mime);
        v.put(C_FILE_SIZE, size);
        v.put(C_FILE_PATH, "");   // filled after Gitee upload
        v.put(C_SHARED, sharedAt);
        v.put(C_SYNCED, 0);
        v.put(C_STATUS, 0);
        return getWritableDatabase().insert(T, null, v);
    }

    /** Dedupe guard: true if this exact URL was already saved once. */
    public boolean urlExists(String url) {
        if (url == null) return false;
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM " + T + " WHERE " + C_URL + "=? LIMIT 1",
                new String[]{url});
        try {
            return c.moveToFirst();
        } finally {
            c.close();
        }
    }

    public List<Link> all(int limit) {
        List<Link> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(T, null, null, null, null, null,
                C_SHARED + " DESC", String.valueOf(limit));
        try {
            while (c.moveToNext()) out.add(read(c));
        } finally {
            c.close();
        }
        return out;
    }

    /** Oldest pending first, so retries keep chronological order. */
    public List<Link> pending(int limit) {
        List<Link> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(T, null,
                C_STATUS + "=0 OR " + C_STATUS + "=2", null, null, null,
                C_SHARED + " ASC", String.valueOf(limit));
        try {
            while (c.moveToNext()) out.add(read(c));
        } finally {
            c.close();
        }
        return out;
    }

    public Link byId(long id) {
        Cursor c = getReadableDatabase().query(T, null, C_ID + "=?",
                new String[]{String.valueOf(id)}, null, null, null);
        try {
            if (c.moveToFirst()) return read(c);
            return null;
        } finally {
            c.close();
        }
    }

    public int pendingCount() {
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM " + T + " WHERE " + C_STATUS + "=0 OR " + C_STATUS + "=2",
                null);
        try {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } finally {
            c.close();
        }
    }

    public void markSynced(long id) {
        ContentValues v = new ContentValues();
        v.put(C_STATUS, 1);
        v.put(C_SYNCED, System.currentTimeMillis());
        getWritableDatabase().update(T, v, C_ID + "=?", new String[]{String.valueOf(id)});
    }

    /** After the binary upload succeeds: remember its Gitee path. */
    public void markFileUploaded(long id, String giteePath) {
        ContentValues v = new ContentValues();
        v.put(C_FILE_PATH, giteePath);
        getWritableDatabase().update(T, v, C_ID + "=?", new String[]{String.valueOf(id)});
    }

    public void markFailed(long id) {
        ContentValues v = new ContentValues();
        v.put(C_STATUS, 2);
        getWritableDatabase().update(T, v, C_ID + "=?", new String[]{String.valueOf(id)});
    }

    public void markAllPending() {
        ContentValues v = new ContentValues();
        v.put(C_STATUS, 0);
        getWritableDatabase().update(T, v, null, null);
    }

    public void delete(long id) {
        getWritableDatabase().delete(T, C_ID + "=?", new String[]{String.valueOf(id)});
    }

    /** Whole-table snapshot as a JSON array, newest last — what Gitee stores. */
    public JSONArray snapshotJson() {
        JSONArray a = new JSONArray();
        List<Link> list = all(100000);
        // reverse so the file reads oldest->newest
        for (int i = list.size() - 1; i >= 0; i--) {
            try {
                a.put(list.get(i).toJson());
            } catch (Exception ignored) {
            }
        }
        return a;
    }

    private Link read(Cursor c) {
        Link l = new Link();
        l.id = c.getLong(c.getColumnIndexOrThrow(C_ID));
        l.url = c.getString(c.getColumnIndexOrThrow(C_URL));
        l.title = c.getString(c.getColumnIndexOrThrow(C_TITLE));
        l.source = c.getString(c.getColumnIndexOrThrow(C_SOURCE));
        l.text = c.getString(c.getColumnIndexOrThrow(C_TEXT));
        l.mime = getStringSafe(c, C_MIME, "text/plain");
        l.fileSize = getLongSafe(c, C_FILE_SIZE, 0);
        l.filePath = getStringSafe(c, C_FILE_PATH, "");
        l.sharedAt = c.getLong(c.getColumnIndexOrThrow(C_SHARED));
        l.syncedAt = c.getLong(c.getColumnIndexOrThrow(C_SYNCED));
        l.syncStatus = c.getInt(c.getColumnIndexOrThrow(C_STATUS));
        return l;
    }

    private static String getStringSafe(Cursor c, String col, String def) {
        try {
            int i = c.getColumnIndexOrThrow(col);
            String s = c.getString(i);
            return s == null ? def : s;
        } catch (Exception e) {
            return def;
        }
    }

    private static long getLongSafe(Cursor c, String col, long def) {
        try {
            return c.getLong(c.getColumnIndexOrThrow(col));
        } catch (Exception e) {
            return def;
        }
    }

    /** Insert preserving an explicit id (for rows pulled from the repo). */
    public void insertWithId(long id, Link l) {
        ContentValues v = new ContentValues();
        v.put(C_ID, id);
        v.put(C_URL, l.url);
        v.put(C_TITLE, l.title);
        v.put(C_SOURCE, l.source);
        v.put(C_TEXT, l.text);
        v.put(C_MIME, l.mime);
        v.put(C_FILE_SIZE, l.fileSize);
        v.put(C_FILE_PATH, l.filePath);
        v.put(C_SHARED, l.sharedAt);
        v.put(C_SYNCED, l.syncedAt);
        v.put(C_STATUS, 1); // came from repo => already synced
        getWritableDatabase().insert(T, null, v);
    }

    /**
     * Reconcile local DB against the repo snapshot (repo = source of truth).
     *  - delete local rows that are already-synced but no longer in the repo
     *    (the PC dedup pass removed them);
     *  - keep local pending/failed rows not in the repo (not uploaded yet);
     *  - insert repo rows missing locally (added by another path/device).
     * @return number of local rows deleted.
     */
    public int mergeFromRemote(JSONArray remote) {
        SQLiteDatabase db = getWritableDatabase();
        java.util.HashSet<Long> remoteIds = new java.util.HashSet<>();
        for (int i = 0; i < remote.length(); i++) {
            try {
                remoteIds.add(remote.getJSONObject(i).getLong("id"));
            } catch (Exception ignored) {
            }
        }

        int deleted = 0;
        java.util.HashSet<Long> localIds = new java.util.HashSet<>();
        java.util.List<Link> locals = all(100000);
        for (Link l : locals) {
            localIds.add(l.id);
            boolean synced = l.syncStatus == 1;
            if (synced && !remoteIds.contains(l.id)) {
                db.delete(T, C_ID + "=?", new String[]{String.valueOf(l.id)});
                deleted++;
            }
        }

        for (int i = 0; i < remote.length(); i++) {
            try {
                org.json.JSONObject o = remote.getJSONObject(i);
                long id = o.getLong("id");
                if (localIds.contains(id)) continue;
                insertWithId(id, Link.fromJson(o));
            } catch (Exception ignored) {
            }
        }
        return deleted;
    }

    // convenience for the service layer
    public SQLiteDatabase writable() {
        return getWritableDatabase();
    }
}
