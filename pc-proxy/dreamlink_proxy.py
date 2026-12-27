#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
DreamLink PC Proxy  —  pulls shared links from a Gitee repo, serves a local
REST API, and hosts a small web console (Chinese UI) with an autostart switch.
Standard library only (no pip installs).

Data flow:
    tablet share  ->  Gitee repo file  ->  THIS proxy (periodic pull)  ->  web + REST API

Files it writes next to itself (in --data-dir, default ./state):
    state.json     full merged snapshot keyed by link id
    incoming.log   append-only JSONL, one line per newly seen link (audit trail)

Endpoints:
    GET  /                      web console (HTML)
    GET  /api/links[?limit=&since=&desc=]
    GET  /api/links/<id>
    GET  /api/status
    GET  /api/autostart         current logon-autostart state
    POST /api/autostart         {"on": true|false}  register/remove the task
    POST /api/sync              pull now
    GET  /health
"""

import argparse
import base64
import json
import os
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

GITEE_API = "https://gitee.com/api/v5"
UA = "DreamLink-PC-Proxy/1.0"
HERE = os.path.dirname(os.path.abspath(__file__))
TASK_NAME = "DreamLink Proxy"


# --------------------------------------------------------------------------- #
# config
# --------------------------------------------------------------------------- #
def load_config(path):
    # utf-8-sig: tolerate a BOM if the file was saved by PowerShell/Notepad
    with open(path, "r", encoding="utf-8-sig") as f:
        cfg = json.load(f)
    need = ("owner", "repo", "file", "token")
    missing = [k for k in need if not cfg.get(k)]
    if missing:
        raise SystemExit("config.json missing keys: " + ", ".join(missing))
    cfg.setdefault("branch", "master")
    cfg.setdefault("poll_seconds", 120)
    cfg.setdefault("api_host", "127.0.0.1")
    cfg.setdefault("api_port", 8756)
    cfg.setdefault("api_token", "")  # empty = localhost-only, no auth header
    cfg.setdefault("dedup_key", "url")  # review key: url | text
    return cfg


# --------------------------------------------------------------------------- #
# autostart via the per-user Startup folder + a silent .vbs launcher.
# Plain file write into the user's own Start Menu -> no Task Scheduler service,
# no admin, works even under restricted tokens. Off = delete the file.
# --------------------------------------------------------------------------- #
def _pythonw_path():
    exe = sys.executable
    cand = os.path.join(os.path.dirname(exe), "pythonw.exe")
    return cand if os.path.exists(cand) else exe


def _startup_dir():
    appdata = os.environ.get("APPDATA") or os.path.expanduser("~")
    return os.path.join(appdata, "Microsoft", "Windows",
                        "Start Menu", "Programs", "Startup")


def _startup_file():
    return os.path.join(_startup_dir(), "DreamLink Proxy.vbs")


def autostart_status():
    return os.path.exists(_startup_file())


def autostart_set(on):
    path = _startup_file()
    if on:
        os.makedirs(_startup_dir(), exist_ok=True)
        pyw = _pythonw_path()
        script = os.path.join(HERE, "dreamlink_proxy.py")
        # run pythonw (windowless) with the proxy; 0 = hidden, False = don't wait
        vbs = (
            'Set sh = CreateObject("WScript.Shell")\r\n'
            'sh.Run """%s"" ""%s""", 0, False\r\n' % (pyw, script)
        )
        with open(path, "w", encoding="gbk") as f:
            f.write(vbs)
        return True, "已写入开机启动项：%s" % path
    else:
        if os.path.exists(path):
            os.remove(path)
        return True, "已移除开机启动项"


# --------------------------------------------------------------------------- #
# persistent store (thread-safe)
# --------------------------------------------------------------------------- #
class Store:
    def __init__(self, data_dir):
        self.data_dir = data_dir
        os.makedirs(data_dir, exist_ok=True)
        self.state_path = os.path.join(data_dir, "state.json")
        self.log_path = os.path.join(data_dir, "incoming.log")
        self.lock = threading.RLock()
        self.links = {}          # id(int) -> link dict
        self.last_sync = 0       # epoch seconds of last successful pull
        self.last_error = ""
        self._load()

    def _load(self):
        if os.path.exists(self.state_path):
            try:
                with open(self.state_path, "r", encoding="utf-8") as f:
                    obj = json.load(f)
                self.links = {int(k): v for k, v in obj.get("links", {}).items()}
                self.last_sync = obj.get("last_sync", 0)
            except Exception as e:
                print("[store] state.json unreadable, starting fresh:", e)

    def _save(self):
        obj = {"links": {str(k): v for k, v in self.links.items()},
               "last_sync": self.last_sync}
        tmp = self.state_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(obj, f, ensure_ascii=False)
        os.replace(tmp, self.state_path)

    def merge(self, items):
        """Merge a freshly pulled list of link dicts. New ids go to incoming.log."""
        new = []
        with self.lock:
            for it in items:
                try:
                    lid = int(it["id"])
                except (KeyError, ValueError, TypeError):
                    continue
                if lid not in self.links:
                    new.append(it)
                    self.links[lid] = it
                    self._append_log(it)
            self.last_sync = int(time.time())
            self.last_error = ""
            self._save()
        return new

    def _append_log(self, it):
        with open(self.log_path, "a", encoding="utf-8") as f:
            f.write(json.dumps(it, ensure_ascii=False) + "\n")

    def list(self, limit=None, since=0, desc=True):
        with self.lock:
            rows = [v for k, v in self.links.items() if k > since]
        rows.sort(key=lambda x: x.get("shared_at", 0), reverse=desc)
        if limit:
            rows = rows[:limit]
        return rows

    def get(self, lid):
        with self.lock:
            return self.links.get(lid)

    def count(self):
        with self.lock:
            return len(self.links)

    def status(self):
        with self.lock:
            return {
                "total": len(self.links),
                "last_sync": self.last_sync,
                "last_error": self.last_error,
                "poll_seconds": getattr(self, "poll_seconds", 120),
                "api_host": getattr(self, "api_host", "127.0.0.1"),
                "api_port": getattr(self, "api_port", 8756),
                "dedup_key": getattr(self, "dedup_key", "url"),
            }

    def set_error(self, msg):
        with self.lock:
            self.last_error = msg


# --------------------------------------------------------------------------- #
# gitee pull
# --------------------------------------------------------------------------- #
def http_get_json(url, timeout=30):
    req = urllib.request.Request(url, headers={"User-Agent": UA,
                                               "Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
    return json.loads(raw.decode("utf-8"))


def pull_links(cfg):
    """Fetch the synced file from Gitee and return its decoded JSON array.

    Empty / not-found file -> []. Anything else raises on failure.
    """
    path = urllib.parse.quote(cfg["file"])
    url = (f"{GITEE_API}/repos/{cfg['owner']}/{cfg['repo']}/contents/{path}"
           f"?access_token={urllib.parse.quote(cfg['token'])}"
           f"&ref={urllib.parse.quote(cfg['branch'])}")
    obj = http_get_json(url)

    # directory listings (and "absent file") come back as a list
    if isinstance(obj, list):
        obj = next((o for o in obj if o.get("type") == "file"), {})
    if not obj or obj.get("encoding") != "base64" or "content" not in obj:
        return []

    content = "".join(obj["content"].split())  # strip newlines in the b64
    text = base64.b64decode(content).decode("utf-8")
    data = json.loads(text) if text.strip() else []
    return data if isinstance(data, list) else []


def pull_binary(cfg, repo_path):
    """Fetch one binary file from the repo (e.g. dreamlink/files/42_x.jpg)
    and return its raw bytes. Raises on any error."""
    path = urllib.parse.quote(repo_path)
    url = (f"{GITEE_API}/repos/{cfg['owner']}/{cfg['repo']}/contents/{path}"
           f"?access_token={urllib.parse.quote(cfg['token'])}"
           f"&ref={urllib.parse.quote(cfg['branch'])}")
    obj = http_get_json(url, timeout=120)
    if isinstance(obj, list):
        obj = next((o for o in obj if o.get("type") == "file"), {})
    if not obj or obj.get("encoding") != "base64" or "content" not in obj:
        raise RuntimeError("file not found on gitee: " + repo_path)
    content = "".join(obj["content"].split())
    return base64.b64decode(content)


def push_content(cfg, items, message="DreamLink PC dedup"):
    """Write the whole snapshot back to Gitee (PUT with current sha, or POST
    to create when absent — same rule the tablet app learned the hard way)."""
    path = urllib.parse.quote(cfg["file"])
    base = f"{GITEE_API}/repos/{cfg['owner']}/{cfg['repo']}/contents/{path}"
    sha = None
    try:
        obj = http_get_json(base + f"?access_token={urllib.parse.quote(cfg['token'])}"
                                   f"&ref={urllib.parse.quote(cfg['branch'])}")
        if isinstance(obj, dict) and obj.get("sha"):
            sha = obj["sha"]
    except Exception:
        pass
    payload = {
        "access_token": cfg["token"],
        "branch": cfg["branch"],
        "content": base64.b64encode(
            json.dumps(items, ensure_ascii=False).encode("utf-8")).decode(),
        "message": message,
    }
    if sha:
        payload["sha"] = sha
        method = "PUT"
    else:
        method = "POST"
    req = urllib.request.Request(base, data=json.dumps(payload).encode("utf-8"),
                                 method=method,
                                 headers={"User-Agent": UA,
                                          "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return resp.status


def dedup_items(items, key="url"):
    """Return (kept, removed_count). Per key value keep the earliest shared_at
    (tie -> smaller id); drop later duplicates. Items without the key stay."""
    order = sorted(items, key=lambda x: (x.get("shared_at", 0), x.get("id", 0)))
    seen, kept = set(), []
    for it in order:
        k = str(it.get(key, "")).strip()
        if not k:
            kept.append(it)
            continue
        if k in seen:
            continue
        seen.add(k)
        kept.append(it)
    return kept, len(items) - len(kept)


def dedup_pass(cfg, store, key=None):
    """Full review: pull repo, dedupe by key (default cfg['dedup_key']), write
    back if any removed, and drop the same ids from the local mirror."""
    key = key or cfg.get("dedup_key", "url")
    if key not in ("url", "text"):
        key = "url"
    items = pull_links(cfg)
    if not items:
        return 0, key
    kept, removed = dedup_items(items, key)
    if removed > 0:
        push_content(cfg, kept, "DreamLink dedup by %s (-%d)" % (key, removed))
        with store.lock:
            kept_ids = {int(x["id"]) for x in kept if "id" in x}
            for lid in list(store.links):
                if lid not in kept_ids:
                    del store.links[lid]
            store._save()
        print(f"[dedup] removed {removed} duplicate(s) by '{key}'")
    return removed, key


# --------------------------------------------------------------------------- #
# background poller
# --------------------------------------------------------------------------- #
def poll_loop(cfg, store, stop_event):
    interval = cfg["poll_seconds"]
    store.poll_seconds = interval
    first = True
    while not stop_event.is_set():
        try:
            if first:
                # boot-time review: dedupe the repo once before normal pulling
                try:
                    dedup_pass(cfg, store)
                except Exception as e:
                    print("[dedup] boot review failed:", e)
                first = False
            items = pull_links(cfg)
            new = store.merge(items)
            if new:
                print(f"[sync] +{len(new)} new link(s), total={store.count()}")
        except urllib.error.HTTPError as e:
            body = ""
            try:
                body = e.read().decode("utf-8", "replace")[:200]
            except Exception:
                pass
            if e.code == 404:
                store.last_error = ""
                print("[sync] file not present yet (waiting for first share)")
            else:
                store.set_error(f"HTTP {e.code} {body}")
                print("[sync] error:", store.last_error)
        except Exception as e:
            store.set_error(str(e))
            print("[sync] error:", e)
        stop_event.wait(interval)


# --------------------------------------------------------------------------- #
# web console (plain HTML + vanilla JS, Chinese UI)
# --------------------------------------------------------------------------- #
INDEX_HTML = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>DreamLink 控制台</title>
<style>
  body { font-family: "Microsoft YaHei", sans-serif; background:#f3f5f9; margin:0; }
  .wrap { max-width: 860px; margin: 0 auto; padding: 16px; }
  h1 { font-size: 20px; margin: 8px 0 16px 0; }
  .card { background:#fff; border-radius:10px; padding:14px 16px; margin-bottom:14px;
          box-shadow:0 1px 3px rgba(0,0,0,.08); }
  .bar { display:flex; flex-wrap:wrap; align-items:center; }
  .bar > * { margin-right:14px; }
  .stat { color:#555; font-size:14px; }
  .err { color:#c0392b; font-size:13px; margin-top:6px; }
  button { border:none; border-radius:6px; padding:8px 14px; font-size:14px;
           cursor:pointer; background:#1a6df0; color:#fff; }
  button:disabled { opacity:.5; cursor:default; }
  button.gray { background:#8a94a6; }
  .sw { display:inline-block; width:44px; height:24px; border-radius:12px;
        background:#c6ccd8; position:relative; cursor:pointer; vertical-align:middle;
        transition:background .2s; }
  .sw.on { background:#1a6df0; }
  .sw i { position:absolute; top:2px; left:2px; width:20px; height:20px; border-radius:50%;
          background:#fff; transition:left .2s; }
  .sw.on i { left:22px; }
  table { width:100%; border-collapse:collapse; font-size:14px; }
  th, td { text-align:left; padding:8px 6px; border-bottom:1px solid #eef1f5;
           vertical-align:top; }
  th { color:#7a8494; font-weight:normal; font-size:13px; }
  a.url { color:#1a6df0; word-break:break-all; text-decoration:none; }
  a.url:hover { text-decoration:underline; }
  .src { color:#8a94a6; font-size:12px; }
  .time { color:#555; font-size:12px; white-space:nowrap; }
  .empty { color:#8a94a6; padding:18px 0; text-align:center; }
</style>
</head>
<body>
<div class="wrap">
  <h1>🔗 DreamLink 控制台</h1>

  <div class="card">
    <div class="bar">
      <span class="stat" id="stat">加载中…</span>
      <button id="btnSync" onclick="doSync()">立即同步</button>
      <button id="btnDedup" onclick="doDedup()">去重审查</button>
      <span class="stat">开机自启
        <span class="sw" id="swAuto" onclick="toggleAuto()" title="点击开/关"><i></i></span>
      </span>
      <button class="gray" onclick="loadAll()">刷新</button>
    </div>
    <div class="err" id="err"></div>
  </div>

  <div class="card">
    <table>
      <thead><tr><th>链接</th><th>来源</th><th>分享</th><th>上传</th><th></th></tr></thead>
      <tbody id="rows"></tbody>
    </table>
    <div class="empty" id="empty" style="display:none">
      还没有链接。在平板任意 App 里分享文本/链接 → 更多 → DreamLink 即可。
    </div>
  </div>
</div>

<script>
var SRC_NAMES = {
  "com.deepseek.chat": "DeepSeek",
  "com.tencent.mm": "微信",
  "com.quark.browser": "夸克",
  "com.android.browser": "浏览器",
  "com.huawei.browser": "华为浏览器"
};

function fmtSrc(s) { return SRC_NAMES[s] || s || "—"; }
function fmtSize(b) {
  if (!b) return "0 B";
  if (b < 1024) return b + " B";
  if (b < 1024 * 1024) return (b / 1024).toFixed(0) + " KB";
  return (b / (1024 * 1024)).toFixed(1) + " MB";
}
function fmtTime(ms) {
  if (!ms) return "—";
  var d = new Date(ms);
  function p(n) { return (n < 10 ? "0" : "") + n; }
  return (d.getMonth()+1) + "-" + p(d.getDate()) + " " + p(d.getHours()) + ":" + p(d.getMinutes());
}

function esc(t) {
  return String(t == null ? "" : t).replace(/[&<>"']/g, function (c) {
    return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c];
  });
}

function loadAll() { loadStatus(); loadLinks(); }

function loadStatus() {
  fetch("/api/status").then(function (r) { return r.json(); }).then(function (s) {
    var t = s.last_sync ? new Date(s.last_sync * 1000) : null;
    function p(n) { return (n < 10 ? "0" : "") + n; }
    var last = t ? p(t.getHours()) + ":" + p(t.getMinutes()) + ":" + p(t.getSeconds()) : "从未";
    document.getElementById("stat").textContent =
      "共 " + s.total + " 条 ｜ 上次同步 " + last + " ｜ 每 " + s.poll_seconds + "s 自动拉取";
    document.getElementById("err").textContent = s.last_error ? ("同步出错：" + s.last_error) : "";
  });
  fetch("/api/autostart").then(function (r) { return r.json(); }).then(function (a) {
    var sw = document.getElementById("swAuto");
    sw.className = "sw" + (a.on ? " on" : "");
  });
}

function loadLinks() {
  fetch("/api/links?limit=500").then(function (r) { return r.json(); }).then(function (d) {
    var rows = document.getElementById("rows");
    rows.innerHTML = "";
    var list = d.links || [];
    document.getElementById("empty").style.display = list.length ? "none" : "block";
    list.forEach(function (l) {
      var tr = document.createElement("tr");

      // col 1: title on top (when meaningful), URL below as a link
      var td = document.createElement("td");
      var hasTitle = l.title && l.title !== l.url && l.title.trim();
      var isFile = (l.file_size && l.file_size > 0);
      if (hasTitle) {
        var tdiv = document.createElement("div");
        tdiv.style.cssText = "color:#222;font-size:13px;margin-bottom:3px;word-break:break-all;";
        tdiv.textContent = l.title;
        td.appendChild(tdiv);
      }
      if (isFile) {
        var fdiv = document.createElement("div");
        fdiv.style.cssText = "color:#1a6df0;font-size:12px;margin-top:2px;";
        fdiv.textContent = "📎 文件 " + fmtSize(l.file_size) + (l.mime ? " · " + l.mime : "");
        td.appendChild(fdiv);
      } else {
        var a = document.createElement("a");
        a.className = "url";
        a.href = l.url;
        a.target = "_blank";
        a.rel = "noopener";
        a.textContent = l.url;
        td.appendChild(a);
      }
      tr.appendChild(td);

      // col 2: source app
      var ts = document.createElement("td");
      ts.className = "src";
      ts.textContent = fmtSrc(l.source);
      tr.appendChild(ts);

      // col 3: shared time
      var tsh = document.createElement("td");
      tsh.className = "time";
      tsh.textContent = fmtTime(l.shared_at);
      tr.appendChild(tsh);

      // col 4: uploaded (synced) time
      var tsy = document.createElement("td");
      tsy.className = "time";
      tsy.textContent = l.synced_at ? fmtTime(l.synced_at) : "未同步";
      tr.appendChild(tsy);

      // col 5: action buttons (copy; + download for files)
      var tcopy = document.createElement("td");
      tcopy.style.cssText = "white-space:nowrap;";
      var btn = document.createElement("button");
      btn.className = "gray";
      btn.style.cssText = "padding:4px 10px;font-size:12px;margin-right:4px;";
      btn.textContent = "复制";
      btn.dataset.url = l.url;
      btn.addEventListener("click", function () { copyText(this); });
      tcopy.appendChild(btn);

      if (isFile) {
        var dlnk = document.createElement("a");
        dlnk.href = "/api/files/" + l.id;
        dlnk.style.cssText = "display:inline-block;padding:4px 10px;font-size:12px;"
                           + "background:#1a6df0;color:#fff;border-radius:6px;"
                           + "text-decoration:none;";
        dlnk.textContent = "下载";
        tcopy.appendChild(dlnk);
      }
      tr.appendChild(tcopy);

      rows.appendChild(tr);
    });
  });
}

function copyText(btn) {
  var text = btn.dataset.url || "";
  function done(ok) {
    var old = btn.textContent;
    btn.textContent = ok ? "已复制" : "失败";
    btn.disabled = true;
    setTimeout(function () { btn.textContent = old; btn.disabled = false; }, 1200);
  }
  // http://127.0.0.1 is a secure context so clipboard API works; fall back to
  // execCommand for older engines that lack it.
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(function () { done(true); },
                                            function () { legacyCopy(text, done); });
  } else {
    legacyCopy(text, done);
  }
}

function legacyCopy(text, done) {
  var ta = document.createElement("textarea");
  ta.value = text;
  ta.style.cssText = "position:fixed;left:-9999px;top:0;";
  document.body.appendChild(ta);
  ta.select();
  var ok = false;
  try { ok = document.execCommand("copy"); } catch (e) { ok = false; }
  document.body.removeChild(ta);
  done(ok);
}

function doSync() {
  var b = document.getElementById("btnSync");
  b.disabled = true; b.textContent = "同步中…";
  fetch("/api/sync", { method: "POST" })
    .then(function (r) { return r.json(); })
    .then(function (d) { if (d.error) document.getElementById("err").textContent = d.error; })
    .catch(function () {})
    .finally(function () { b.disabled = false; b.textContent = "立即同步"; loadAll(); });
}

function doDedup() {
  var b = document.getElementById("btnDedup");
  b.disabled = true; b.textContent = "审查中…";
  fetch("/api/dedup", { method: "POST" })
    .then(function (r) { return r.json(); })
    .then(function (d) {
      if (d.error) { document.getElementById("err").textContent = d.error; return; }
      document.getElementById("err").textContent = d.removed
        ? ("审查完成：按「" + (d.key === "text" ? "原文" : "链接") + "」删除 " + d.removed + " 条重复")
        : "审查完成：没有重复";
    })
    .catch(function () {})
    .finally(function () { b.disabled = false; b.textContent = "去重审查"; loadAll(); });
}

function toggleAuto() {
  var sw = document.getElementById("swAuto");
  var on = !sw.classList.contains("on");
  sw.classList.toggle("on", on);  // optimistic
  fetch("/api/autostart", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ on: on })
  }).then(function (r) { return r.json(); })
    .then(function (d) {
      if (!d.ok) {
        sw.classList.toggle("on", !on);
        document.getElementById("err").textContent = "自启设置失败：" + (d.msg || "未知错误");
      }
    })
    .catch(function () { sw.classList.toggle("on", !on); });
}

loadAll();
setInterval(loadAll, 30000);
</script>
</body>
</html>
"""


# --------------------------------------------------------------------------- #
# REST API + console
# --------------------------------------------------------------------------- #
class Handler(BaseHTTPRequestHandler):
    store = None
    cfg = None

    def log_message(self, fmt, *args):
        # pythonw.exe (the autostart .vbs path) has NO console: sys.stderr is
        # None. Writing to it would raise and kill every request, so guard it.
        if sys.stderr is not None:
            try:
                sys.stderr.write("[api] " + (fmt % args) + "\n")
            except Exception:
                pass

    # ---- helpers ---------------------------------------------------------- #
    def _authorized(self):
        token = self.cfg.get("api_token", "")
        if not token:
            return self.client_address[0] in ("127.0.0.1", "::1")
        return self.headers.get("X-API-Key", "") == token

    def _send(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _send_html(self):
        body = INDEX_HTML.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    # ---- file download ---------------------------------------------------- #
    def _send_file(self, lid):
        row = self.store.get(lid)
        if not row:
            return self._send(404, {"error": "not found"})
        gpath = row.get("file_path") or ""
        if not gpath:
            return self._send(400, {"error": "not a file entry",
                                    "hint": "this row has no file_path"})
        try:
            data = pull_binary(self.cfg, gpath)
        except Exception as e:
            return self._send(502, {"error": "fetch from gitee failed: " + str(e)})
        name = row.get("title") or row.get("url") or ("file_" + str(lid))
        mime = row.get("mime") or "application/octet-stream"
        # RFC 5987 filename* for non-ASCII; browsers honor it on modern stacks.
        try:
            name_latin = name.encode("latin-1", "replace").decode("latin-1")
        except Exception:
            name_latin = "file_" + str(lid)
        disp = "attachment; filename=\"%s\"; filename*=UTF-8''%s" % (
            name_latin, urllib.parse.quote(name))
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Content-Disposition", disp)
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _query(self):
        q = urllib.parse.urlparse(self.path).query
        return urllib.parse.parse_qs(q)

    def _path(self):
        return urllib.parse.urlparse(self.path).path

    def _read_json_body(self):
        try:
            n = int(self.headers.get("Content-Length", "0") or 0)
        except ValueError:
            n = 0
        raw = self.rfile.read(n) if n > 0 else b"{}"
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return {}

    # ---- endpoints -------------------------------------------------------- #
    def do_GET(self):
        if not self._authorized():
            return self._send(401, {"error": "unauthorized"})

        p = self._path()
        if p in ("/", "/index.html"):
            return self._send_html()
        if p == "/health":
            return self._send(200, {"ok": True})
        if p == "/api/status":
            return self._send(200, self.store.status())
        if p == "/api/autostart":
            return self._send(200, {"on": autostart_status(), "task": TASK_NAME})
        if p == "/api/links":
            q = self._query()
            limit = int(q.get("limit", ["200"])[0])
            since = int(q.get("since", ["0"])[0])
            desc = q.get("desc", ["1"])[0] != "0"
            return self._send(200, {"links": self.store.list(limit, since, desc)})
        if p.startswith("/api/links/"):
            try:
                lid = int(p.rsplit("/", 1)[1])
            except ValueError:
                return self._send(400, {"error": "bad id"})
            row = self.store.get(lid)
            return self._send(200, row) if row else self._send(404, {"error": "not found"})
        if p.startswith("/api/files/"):
            try:
                lid = int(p.rsplit("/", 1)[1])
            except ValueError:
                return self._send(400, {"error": "bad id"})
            return self._send_file(lid)
        return self._send(404, {"error": "no such endpoint",
                                "hint": "GET /api/links  /api/links/<id>  /api/files/<id>  /api/status  /api/autostart  /health"})

    def do_POST(self):
        if not self._authorized():
            return self._send(401, {"error": "unauthorized"})

        p = self._path()
        if p == "/api/sync":
            try:
                items = pull_links(self.cfg)
                new = self.store.merge(items)
                return self._send(200, {"new": len(new), "total": self.store.count()})
            except Exception as e:
                self.store.set_error(str(e))
                return self._send(502, {"error": str(e)})
        if p == "/api/autostart":
            on = bool(self._read_json_body().get("on", False))
            try:
                ok, msg = autostart_set(on)
            except Exception as e:
                ok, msg = False, str(e)
            return self._send(200 if ok else 500,
                              {"ok": ok, "on": autostart_status(), "msg": msg})
        if p == "/api/dedup":
            key = self._read_json_body().get("key")  # optional override
            try:
                removed, used_key = dedup_pass(self.cfg, self.store, key)
                return self._send(200, {"removed": removed,
                                        "total": self.store.count(),
                                        "key": used_key})
            except Exception as e:
                self.store.set_error(str(e))
                return self._send(502, {"error": str(e)})
        return self._send(404, {"error": "no such endpoint",
                                "hint": "POST /api/sync  POST /api/dedup  POST /api/autostart"})


# --------------------------------------------------------------------------- #
# main
# --------------------------------------------------------------------------- #
def main():
    ap = argparse.ArgumentParser(description="DreamLink PC Proxy")
    ap.add_argument("--config", default=os.path.join(HERE, "config.json"))
    ap.add_argument("--data-dir", default=os.path.join(HERE, "state"))
    ap.add_argument("--host", default=None, help="override api_host")
    ap.add_argument("--port", type=int, default=None, help="override api_port")
    args = ap.parse_args()

    # When launched by pythonw.exe (the autostart .vbs path) there is NO console
    # and sys.stdout / sys.stderr are None; any print() or stderr.write() would
    # raise and kill the server on the first request. Redirect both to devnull.
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")

    cfg = load_config(args.config)
    if args.host:
        cfg["api_host"] = args.host
    if args.port:
        cfg["api_port"] = args.port

    store = Store(args.data_dir)

    # security guard: if bound to a non-loopback address, an api_token is required
    host = cfg["api_host"]
    if host not in ("127.0.0.1", "localhost", "::1") and not cfg.get("api_token"):
        raise SystemExit(
            f"REFUSING to bind {host} without api_token: that exposes your "
            f"links to the LAN. Set api_token in config.json, or bind 127.0.0.1.")

    Handler.store = store
    Handler.cfg = cfg
    store.api_host = host
    store.api_port = cfg["api_port"]
    store.dedup_key = cfg.get("dedup_key", "url")

    stop = threading.Event()
    t = threading.Thread(target=poll_loop, args=(cfg, store, stop), daemon=True)
    t.start()

    httpd = ThreadingHTTPServer((host, cfg["api_port"]), Handler)
    print(f"[boot] console http://{host}:{cfg['api_port']}/  "
          f"(poll every {cfg['poll_seconds']}s, data in {args.data_dir})")
    print("[boot] API: /api/links | /api/links/<id> | /api/status | "
          "/api/autostart | POST /api/sync | POST /api/dedup")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        stop.set()
        httpd.shutdown()
        print("\n[boot] stopped")


if __name__ == "__main__":
    main()
