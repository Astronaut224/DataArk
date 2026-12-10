#!/usr/bin/env python3
"""联调阶段 1：把前端静态资源与 /api 反代放在同一个源上。

为什么要这个：
  * DataArk 后端**不托管静态资源**（生产由 dataark-web 的 Nginx 负责），单机联调又不想为一次
    验证去构建两个镜像；
  * 前端是 SPA，`createWebHistory` 需要「找不到文件就回落 index.html」；
  * 页面与接口必须**同源**，否则要处理 CORS，而生产本来就靠 Nginx 同源反代（ADR-0003）。

用法（在测试服上，后端跑在 18080）：
    python3 serve-spa.py --dist ./dist --listen 18081 --backend http://127.0.0.1:18080
"""
import argparse
import http.client
import os
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

DIST = "dist"
BACKEND = "http://127.0.0.1:18080"
HOP_HEADERS = {"connection", "keep-alive", "transfer-encoding", "upgrade", "proxy-authenticate",
               "proxy-authorization", "te", "trailer", "content-length"}

CONTENT_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".ico": "image/x-icon",
    ".woff": "font/woff",
    ".woff2": "font/woff2",
    ".txt": "text/plain; charset=utf-8",
    ".map": "application/json; charset=utf-8",
}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):  # noqa: N802
        self._dispatch("GET")

    def do_POST(self):  # noqa: N802
        self._dispatch("POST")

    def do_PUT(self):  # noqa: N802
        self._dispatch("PUT")

    def do_PATCH(self):  # noqa: N802
        self._dispatch("PATCH")

    def do_DELETE(self):  # noqa: N802
        self._dispatch("DELETE")

    def _dispatch(self, method: str) -> None:
        if self.path.startswith("/api/"):
            self._proxy(method)
        elif method in ("GET", "HEAD"):
            self._static()
        else:
            self._send(405, b"method not allowed", "text/plain; charset=utf-8")

    # ---------------- 静态资源（SPA 回落） ----------------
    def _static(self) -> None:
        parsed = urlparse(self.path)
        relative = parsed.path.lstrip("/") or "index.html"
        candidate = os.path.normpath(os.path.join(DIST, relative))
        # 目录穿越防护：解析后必须仍在 dist 之内
        if not candidate.startswith(os.path.abspath(DIST)):
            self._send(403, b"forbidden", "text/plain; charset=utf-8")
            return
        if not os.path.isfile(candidate):
            # 带扩展名却没这个文件 → 真 404（否则浏览器会拿到 HTML 却当 JS 解析）
            if os.path.splitext(relative)[1]:
                self._send(404, b"not found", "text/plain; charset=utf-8")
                return
            candidate = os.path.join(DIST, "index.html")
        try:
            with open(candidate, "rb") as handle:
                payload = handle.read()
        except OSError:
            self._send(404, b"not found", "text/plain; charset=utf-8")
            return
        ext = os.path.splitext(candidate)[1].lower()
        ctype = CONTENT_TYPES.get(ext, "application/octet-stream")
        self._send(200, payload, ctype, cache=ext not in (".html",))

    # ---------------- /api 反代 ----------------
    def _proxy(self, method: str) -> None:
        target = urlparse(BACKEND)
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None

        headers = {}
        for key, value in self.headers.items():
            if key.lower() in HOP_HEADERS:
                continue
            headers[key] = value
        headers["Host"] = target.netloc

        connection = http.client.HTTPConnection(target.hostname, target.port or 80, timeout=180)
        try:
            connection.request(method, self.path, body=body, headers=headers)
            response = connection.getresponse()
            payload = response.read()
            self.send_response(response.status)
            for key, value in response.getheaders():
                if key.lower() in HOP_HEADERS:
                    continue
                self.send_header(key, value)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except Exception as error:  # noqa: BLE001 - 反代失败要给出可读原因
            self._send(502, ("backend error: %s" % error).encode("utf-8"),
                       "text/plain; charset=utf-8")
        finally:
            connection.close()

    def _send(self, status: int, payload: bytes, ctype: str, cache: bool = False) -> None:
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "public, max-age=60" if cache else "no-store")
        # 票据会短暂出现在 URL 里：不允许通过 Referer 外泄
        self.send_header("Referrer-Policy", "no-referrer")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(payload)

    def log_message(self, fmt, *args):
        print("%s - %s" % (self.address_string(), fmt % args), flush=True)


def resolve_path(value: str) -> str:
    """把命令行给的路径解析成真实目录。

    额外处理一种 Windows 上的常见坑：Git-Bash/MSYS 形态的 `/d/xxx` 交给 **Windows 原生 python**
    会变成 `D:\\d\\xxx`（不存在）。开发机联调时容易撞上，所以这里做一次兜底转换，
    而不是要求调用方自己记得用盘符路径。（Linux 服务器上不触发。）
    """
    if os.path.exists(value):
        return os.path.abspath(value)
    if sys.platform == "win32" and re.match(r"^/[a-zA-Z]/", value):
        candidate = value[1].upper() + ":\\" + value[3:].replace("/", "\\")
        if os.path.exists(candidate):
            return os.path.abspath(candidate)
    return os.path.abspath(value)


def main() -> int:
    global DIST, BACKEND
    parser = argparse.ArgumentParser()
    parser.add_argument("--dist", default="dist")
    parser.add_argument("--listen", type=int, default=18081)
    parser.add_argument("--backend", default="http://127.0.0.1:18080")
    args = parser.parse_args()
    DIST = resolve_path(args.dist)
    BACKEND = args.backend
    if not os.path.isdir(DIST):
        print("dist 目录不存在：%s（先在本地 pnpm build 再上传）" % DIST)
        return 1

    server = ThreadingHTTPServer(("0.0.0.0", args.listen), Handler)
    print("spa server on 0.0.0.0:%d  dist=%s  backend=%s" % (args.listen, DIST, BACKEND), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
