#!/usr/bin/env python3
"""联调阶段 0：只记录回调请求的接收器（不消费票据）。

用途：在**不部署 DataArk** 的前提下，把身份源签发的真实 ticket 抓下来，
再用 curl 调一次验票接口，问清 claims 的完整字段（方案里的 U1/U4/U5）。

为什么这一步值得单独做：
  * 它是唯一能低成本拿到「对方到底返回什么」的办法——靠读文档和猜是不行的；
  * 接收器**不去调验票接口**，所以票据不会被消费，我们有一整个 TTL 窗口去分析；
  * 拿到真实 claims 之后，账号映射与白名单的设计才算有了实证，而不是按假设实现。

用法（在测试服上）：
    python3 capture-callback.py --port 18101 --log /tmp/sso-callback.log

然后在终端里 tail 这个日志。点一次入口，日志里会出现完整的请求行与 ticket。
"""
import argparse
import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

LOG_PATH = "/tmp/sso-callback.log"


def record(line: str) -> None:
    stamp = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    with open(LOG_PATH, "a", encoding="utf-8") as handle:
        handle.write("[%s] %s\n" % (stamp, line))
        handle.flush()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):  # noqa: N802
        self._handle("GET", b"")

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length") or 0)
        self._handle("POST", self.rfile.read(length) if length else b"")

    def _handle(self, method: str, body: bytes) -> None:
        parsed = urlparse(self.path)
        query = parse_qs(parsed.query)
        record("=" * 70)
        record("%s %s" % (method, self.path))
        for key, values in query.items():
            record("query[%s] = %s" % (key, values[0] if values else ""))
        if body:
            record("body = %s" % body[:2000].decode("utf-8", "replace"))
        # 头也记下来：能确认 Referer/UA，判断票据有没有顺带泄漏到别处
        for header in ("Referer", "User-Agent", "Host"):
            value = self.headers.get(header)
            if value:
                record("%s: %s" % (header, value))

        ticket = (query.get("ticket") or [None])[0]
        if ticket:
            record(">>> TICKET = %s <<<" % ticket)

        html = """<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<title>回调已收到</title>
<style>body{font-family:system-ui,"Microsoft YaHei",sans-serif;margin:0;min-height:100vh;
display:grid;place-items:center;background:#f6f9fc;color:#0f172a}
main{max-width:34rem;padding:2rem;border:1px solid #dbe7f3;border-radius:16px;background:#fff}
code{background:#f1f5f9;padding:.15rem .35rem;border-radius:6px}
p{color:#64748b;line-height:1.7}</style></head><body><main>
<h1>回调已收到</h1>
<p>票据%s已写入服务器日志。这个页面<b>不会</b>消费票据，可以关掉。</p>
</main></body></html>""" % (" <code>%s</code> " % ticket if ticket else "（未带上）")
        payload = html.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):  # 静默：日志只保留我们自己写的那份
        pass


def main() -> int:
    global LOG_PATH
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18101)
    parser.add_argument("--log", default=LOG_PATH)
    args = parser.parse_args()
    LOG_PATH = args.log

    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print("capture receiver on 0.0.0.0:%d -> %s" % (args.port, LOG_PATH), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
