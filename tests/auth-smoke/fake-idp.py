#!/usr/bin/env python3
"""鉴权冒烟的假身份源（znws ticket 模式的收票方视角）。

为什么冒烟要起一个真 HTTP 服务，而不是在单元测试里 mock 验票客户端：
本脚本要证明的是「真实进程 + 真实 Servlet 容器 + 真实出站 HTTP」这条链路能跑通，
mock 掉客户端之后，剩下的就只是"验证我自己写的 if"。

票据协议（只服务冒烟用，故意做小）：
  ok:<username>  -> 200 {"claims":{"username": ..., "landing_path": "/overview"}}
  slow           -> 睡 8 秒（验证我方 5 秒整请求超时 → 502）
  其它            -> 401 {"detail":"invalid or expired ticket"}

鉴权：请求头必须是 `Authorization: Bearer <PSK>`，PSK 由命令行传入。
"""
import argparse
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PSK = ""


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):  # noqa: N802 - BaseHTTPRequestHandler 的命名约定
        if self.path != "/api/sso/verify":
            self._send(404, {"detail": "not found"})
            return

        auth = self.headers.get("Authorization", "")
        if auth != "Bearer " + PSK:
            # 缺/错 PSK 一律 401，且不区分原因（避免泄漏"密钥对不对"）
            self._send(401, {"detail": "invalid or expired ticket"})
            return

        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            ticket = json.loads(raw.decode("utf-8")).get("ticket", "")
        except (ValueError, UnicodeDecodeError):
            self._send(400, {"detail": "bad request"})
            return

        if ticket == "slow":
            time.sleep(8)
            self._send(200, {"claims": {"username": "slow-user", "landing_path": "/overview"}})
            return

        if ticket.startswith("ok:"):
            username = ticket[len("ok:"):]
            self._send(200, {"claims": {"username": username, "landing_path": "/overview"}})
            return

        self._send(401, {"detail": "invalid or expired ticket"})

    def _send(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):  # 静默：冒烟输出只保留断言结果
        pass


def main():
    global PSK
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--psk", required=True)
    args = parser.parse_args()
    PSK = args.psk

    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print("fake idp listening on 127.0.0.1:%d" % args.port, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
