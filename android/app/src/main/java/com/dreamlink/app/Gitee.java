package com.dreamlink.app;

import android.net.Uri;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.Charset;
import java.net.URL;

/**
 * Minimal Gitee Contents API client — zero third-party deps, framework only
 * (HttpURLConnection + org.json + android.util.Base64).
 *
 * Flow proven on this device (MemWatch):
 *   GET  /repos/{o}/{r}/contents/{path}?access_token=&ref=  -> 200 has "sha", 404 = file absent
 *   PUT  /repos/{o}/{r}/contents/{path}  body {access_token, branch, content(base64,UTF-8), message[, sha]}
 */
public class Gitee {
    static final String API = "https://gitee.com/api/v5";
    static final String UA = "DreamLink/1.0 (Android)";
    static final Charset UTF8 = Charset.forName("UTF-8");

    /** Result of one raw HTTP exchange. */
    public static class Res {
        public int code;          // HTTP status; 0 = network exception
        public String body;       // response text (may be empty)
        public String error;      // exception message when code == 0

        boolean is2xx() { return code >= 200 && code < 300; }
        boolean isAuthFail() { return code == 401 || code == 403; }
        boolean isNotFound() { return code == 404; }
    }

    static String encodedPath(String path) {
        String[] segs = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (String s : segs) {
            if (s.length() == 0) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(Uri.encode(s));
        }
        return sb.toString();
    }

    static String contentsUrl(Cfg g) {
        return API + "/repos/" + Uri.encode(g.owner) + "/" + Uri.encode(g.repo)
                + "/contents/" + encodedPath(g.file);
    }

    /** sha of the file right now, or null if it does not exist yet. Throws AuthException on bad token. */
    static String shaOrNull(Cfg g) throws AuthException, java.io.IOException {
        String url = contentsUrl(g)
                + "?access_token=" + Uri.encode(g.token)
                + "&ref=" + Uri.encode(g.branchOrMaster());
        Res r = http("GET", url, null);
        if (r.isNotFound()) return null;
        if (r.isAuthFail()) throw new AuthException("Gitee " + r.code + "：令牌无效或无仓库权限");
        if (!r.is2xx()) throw new java.io.IOException("读取失败 HTTP " + r.code);
        String body = r.body == null ? "" : r.body.trim();
        // Gitee returns HTTP 200 + an empty JSON ARRAY (e.g. "[]") for a path
        // that does not exist yet (a not-yet-created file, or a directory).
        // Treat any array response as "file absent" => null sha => PUT will create it.
        if (body.startsWith("[")) return null;
        try {
            JSONObject o = new JSONObject(body);
            return o.optString("sha", null);
        } catch (org.json.JSONException e) {
            throw new java.io.IOException("响应解析失败: " + body.substring(0, Math.min(120, body.length())));
        }
    }

    /** Write the file (whole snapshot). Gitee splits create/update: absent
     *  file => POST (201), existing file => PUT with its sha (200). */
    static void putContent(Cfg g, String json, String commitMessage) throws AuthException, java.io.IOException {
        String sha = shaOrNull(g);
        try {
            JSONObject body = new JSONObject();
            body.put("access_token", g.token);
            body.put("branch", g.branchOrMaster());
            body.put("content", Base64.encodeToString(json.getBytes(UTF8), Base64.NO_WRAP));
            body.put("message", commitMessage);
            String method;
            if (sha != null) {
                body.put("sha", sha);      // update existing file
                method = "PUT";
            } else {
                method = "POST";           // create: Gitee rejects PUT without sha
            }
            Res r = http(method, contentsUrl(g), body.toString());
            if (r.isAuthFail()) throw new AuthException("Gitee " + r.code + "：令牌无效或无写入权限");
            // 404 on POST can mean "parent dir missing"; Gitee auto-creates it, so
            // treat any non-2xx as a real error here.
            if (!r.is2xx()) {
                String snip = r.body == null ? "" : r.body.substring(0, Math.min(200, r.body.length()));
                throw new java.io.IOException("上传失败 HTTP " + r.code + " " + snip);
            }
        } catch (org.json.JSONException e) {
            throw new java.io.IOException("构造请求失败");
        }
    }

    /**
     * Upload one binary file (raw bytes, base64-encoded in the body) to a fixed
     * repo path, e.g. "dreamlink/files/42_photo.jpg". Same create/update rule
     * as putContent: absent => POST, existing => PUT with sha.
     *
     * @return the final Gitee path (equals `path`) on success.
     */
    static String putBinary(Cfg g, String path, byte[] data, String commitMessage)
            throws AuthException, java.io.IOException {
        // sha of this binary path right now, or null if absent yet.
        String sha = null;
        {
            String url = API + "/repos/" + Uri.encode(g.owner) + "/" + Uri.encode(g.repo)
                    + "/contents/" + encodedPath(path)
                    + "?access_token=" + Uri.encode(g.token)
                    + "&ref=" + Uri.encode(g.branchOrMaster());
            Res r = http("GET", url, null);
            if (!r.isNotFound() && !isArray(r)) {
                if (r.isAuthFail()) throw new AuthException("Gitee " + r.code + "：令牌无效或无仓库权限");
                if (!r.is2xx()) throw new java.io.IOException("读取文件状态失败 HTTP " + r.code);
                try {
                    JSONObject o = new JSONObject(r.body == null ? "" : r.body.trim());
                    sha = o.optString("sha", null);
                } catch (org.json.JSONException ignored) {
                }
            }
        }

        try {
            JSONObject body = new JSONObject();
            body.put("access_token", g.token);
            body.put("branch", g.branchOrMaster());
            body.put("content", Base64.encodeToString(data, Base64.NO_WRAP));
            body.put("message", commitMessage);
            String method;
            if (sha != null) {
                body.put("sha", sha);      // overwrite existing
                method = "PUT";
            } else {
                method = "POST";           // create new
            }
            String url = API + "/repos/" + Uri.encode(g.owner) + "/" + Uri.encode(g.repo)
                    + "/contents/" + encodedPath(path);
            Res r = http(method, url, body.toString());
            if (r.isAuthFail()) throw new AuthException("Gitee " + r.code + "：令牌无效或无写入权限");
            if (!r.is2xx()) {
                String snip = r.body == null ? "" : r.body.substring(0, Math.min(200, r.body.length()));
                throw new java.io.IOException("二进制上传失败 HTTP " + r.code + " " + snip);
            }
        } catch (org.json.JSONException e) {
            throw new java.io.IOException("构造二进制请求失败");
        }
        return path;
    }

    private static boolean isArray(Res r) {
        String b = r.body == null ? "" : r.body.trim();
        return b.startsWith("[");
    }

    static class AuthException extends Exception {
        AuthException(String m) { super(m); }
    }

    /** Pull the current snapshot array from the repo file. Absent file -> empty.
     *  Used by the list screen so the tablet treats the repo as the source of
     *  truth (PC-side dedup is reflected here on open). */
    static JSONArray fetchSnapshot(Cfg g) throws AuthException, java.io.IOException {
        String url = contentsUrl(g)
                + "?access_token=" + Uri.encode(g.token)
                + "&ref=" + Uri.encode(g.branchOrMaster());
        Res r = http("GET", url, null);
        if (r.isNotFound()) return new JSONArray();
        if (r.isAuthFail()) throw new AuthException("Gitee " + r.code + "：令牌无效或无仓库权限");
        if (!r.is2xx()) throw new java.io.IOException("读取失败 HTTP " + r.code);
        String body = r.body == null ? "" : r.body.trim();
        // "absent file" comes back as an array (the file listing), not an object
        if (body.startsWith("[")) return new JSONArray();
        try {
            JSONObject o = new JSONObject(body);
            String enc = o.optString("encoding", "");
            String content = o.optString("content", "");
            if (content.isEmpty() || !"base64".equals(enc)) return new JSONArray();
            String json = new String(Base64.decode(content.replaceAll("\\s", ""),
                    Base64.DEFAULT), UTF8);
            json = json.trim();
            if (json.isEmpty()) return new JSONArray();
            return new JSONArray(json);
        } catch (org.json.JSONException e) {
            throw new java.io.IOException("快照解析失败");
        }
    }

    /** Small HTTP helper. bodyJson != null -> PUT/POST with JSON payload. */
    static Res http(String method, String url, String bodyJson) {
        Res out = new Res();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "application/json");
            if (bodyJson != null) {
                c.setRequestMethod(method);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] data = bodyJson.getBytes(UTF8);
                c.setFixedLengthStreamingMode(data.length);
                OutputStream os = c.getOutputStream();
                os.write(data);
                os.flush();
                os.close();
            } else {
                c.setRequestMethod(method);
            }
            out.code = c.getResponseCode();
            InputStream is = out.code >= 400 ? c.getErrorStream() : c.getInputStream();
            out.body = readAll(is);
        } catch (Exception e) {
            out.code = 0;
            out.error = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (c != null) c.disconnect();
        }
        return out;
    }

    static String readAll(InputStream is) throws java.io.IOException {
        if (is == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        is.close();
        return new String(bo.toByteArray(), UTF8);
    }
}
