package com.dreamlink.app;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.List;

/**
 * Orchestrates "push pending entries to Gitee".
 *
 * New flow (v2): for each pending FILE row, read its cached binary and upload
 * it to Gitee under dreamlink/files/<id>_<name>; then snapshot the whole
 * links table (which now includes file_path) and PUT links.json in one shot.
 * Whole-file PUT is idempotent and avoids per-item races, so a partial failure
 * just leaves rows pending for the next run.
 */
public class Sync {

    /** Sentinel errors that must NOT be retried on a timer (user action needed). */
    public static final String PERMANENT_DISABLED = "SYNC_DISABLED";
    public static final String PERMANENT_NO_CONFIG = "NOT_CONFIGURED";

    /** Sub-directory inside the repo (under the same dir as links.json) that
     *  holds uploaded binaries. Kept relative to cfg.file's parent. */
    private static final String FILES_SUBDIR = "files";

    /** @return null on success / no-op, otherwise an error string. */
    public static String pushAll(Context ctx) {
        Cfg g = Cfg.load(ctx);
        if (!g.enabled) return PERMANENT_DISABLED;
        if (!g.ready()) return PERMANENT_NO_CONFIG;

        Db db = new Db(ctx);
        try {
            List<Link> pending = db.pending(5000);
            if (pending.isEmpty()) return null;

            // ---- 1. push each pending file's binary first ------------------ //
            for (Link l : pending) {
                if (l.fileSize <= 0) continue;           // plain link row
                if (l.filePath != null && !l.filePath.isEmpty()) continue; // already uploaded
                try {
                    String giteePath = uploadOneFile(ctx, g, l);
                    db.markFileUploaded(l.id, giteePath);
                } catch (Gitee.AuthException e) {
                    return PERMANENT_NO_CONFIG + ":" + e.getMessage();
                } catch (Exception e) {
                    // one file failed: mark it failed but keep going for the rest
                    db.markFailed(l.id);
                }
            }

            // ---- 2. snapshot the whole table -> PUT links.json -------------- //
            List<Link> stillPending = db.pending(5000);
            if (stillPending.isEmpty()) return null;

            String json = db.snapshotJson().toString();
            Gitee.putContent(g, json, "DreamLink sync (" + stillPending.size() + " entries)");

            for (Link l : stillPending) db.markSynced(l.id);
            return null;
        } catch (Gitee.AuthException e) {
            return PERMANENT_NO_CONFIG + ":" + e.getMessage();
        } catch (Exception e) {
            List<Link> pending = db.pending(5000);
            for (Link l : pending) db.markFailed(l.id);
            String m = e.getMessage();
            return m == null ? e.getClass().getSimpleName() : m;
        } finally {
            db.close();
        }
    }

    /** Read the cached bytes for a pending file row and upload to Gitee. */
    private static String uploadOneFile(Context ctx, Cfg g, Link l) throws Exception {
        File cacheDir = new File(ctx.getCacheDir(), "dreamlink_cache");
        // cache file name pattern: pending_<id>_<sanitized>; we don't know the
        // sanitized name here, so scan for the prefix.
        String prefix = "pending_" + l.id + "_";
        File match = null;
        File[] all = cacheDir.listFiles();
        if (all != null) {
            for (File f : all) {
                if (f.getName().startsWith(prefix)) { match = f; break; }
            }
        }
        if (match == null) {
            throw new IllegalStateException("no cache file for id=" + l.id);
        }
        if (match.length() > ShareReceiverActivity.MAX_FILE_BYTES) {
            throw new IllegalStateException("cache file too large");
        }

        byte[] data = readAll(match);
        String fileName = (l.url == null || l.url.isEmpty()) ? ("file_" + l.id) : l.url;
        // Repo layout: <parent-of-links.json>/files/<id>_<safeName>
        String parent = parentDir(g.file);
        String rel = parent.isEmpty() ? "" : parent + "/";
        String giteePath = rel + FILES_SUBDIR + "/" + l.id + "_" + ShareReceiverActivity.sanitize(fileName);

        Gitee.putBinary(g, giteePath, data, "DreamLink upload file: " + fileName);

        // Success: drop the local cache copy (repo now holds the binary).
        match.delete();
        return giteePath;
    }

    private static String parentDir(String path) {
        int i = path == null ? -1 : path.lastIndexOf('/');
        if (i <= 0) return "";
        return path.substring(0, i);
    }

    private static byte[] readAll(File f) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length(), Integer.MAX_VALUE));
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        }
        return bo.toByteArray();
    }

    public static boolean hasPending(Context ctx) {
        Db db = new Db(ctx);
        try {
            return db.pendingCount() > 0;
        } finally {
            db.close();
        }
    }

    /** True = worth retrying later (network / transient HTTP). False = user must act. */
    public static boolean isTransient(String err) {
        if (err == null) return false;
        return !err.startsWith(PERMANENT_DISABLED) && !err.startsWith(PERMANENT_NO_CONFIG);
    }
}
