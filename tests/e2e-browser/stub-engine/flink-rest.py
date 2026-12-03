#!/usr/bin/env python3
"""假 Flink REST 服务 —— **仅供浏览器 E2E 使用**，不代表真实 Flink 行为。

平台只用 REST 做三件事：查集群容量、查作业状态、优雅停止（保存点）。
这里把它们最小化实现，让平台的状态机（SUBMITTING → RUNNING → STOPPING → STOPPED）
能在没有集群的情况下跑通，从而在真实浏览器里验证界面与状态流转。

作业状态由共享目录里的文件驱动（`<state>/jobs/<jobId>.state`）：
假 CLI 提交时写 `RUNNING`；本服务在 `POST /jobs/{id}/stop` 时改成 `FINISHED`，
平台据此把 STOPPING 收敛成 STOPPED（B02 的映射规则）。

**它证明什么**：前端 → 平台 HTTP → 平台状态机 → Flink REST 适配层，这一段是真的。
**它不证明什么**：真实 Flink 的提交、消费、保存点、Doris 写入（见 PRD §8）。
"""

import json
import os
import re
import sys
import threading
import time
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

STATE_DIR = os.environ.get("STUB_STATE_DIR", "/stub-state")
JOBS_DIR = os.path.join(STATE_DIR, "jobs")
TRIGGER = "a" * 32
SAVEPOINT_DIR = os.environ.get("STUB_SAVEPOINT_DIR", "file:///tmp/dataark-e2e-savepoints")

# ---------------------------------------------------------------- 请求计数（R7 用）
#
# 为什么需要：R7 要回答"总览自动刷新会不会把 Flink REST 打爆"。
# 只有在这里按路径计数，才能把"平台主动采集"与"页面容量查询"分开，
# 否则状态巡检（2 秒一次 /jobs/...）会把信号淹掉。
# 计数只增不减，`/__stats/reset` 清零；jobId 归一化成 {id}，避免一次运行一个 key。
_STATS = Counter()
_STATS_LOCK = threading.Lock()
_STATS_SINCE = time.time()
_ID_PATTERN = re.compile(r"[0-9a-f]{32}")


def _record(method: str, path: str) -> None:
    key = f"{method} {_ID_PATTERN.sub('{id}', path)}"
    with _STATS_LOCK:
        _STATS[key] += 1


def _snapshot() -> dict:
    with _STATS_LOCK:
        counts = dict(sorted(_STATS.items()))
        total = sum(_STATS.values())
        since = _STATS_SINCE
    return {
        "since": since,
        "elapsedSeconds": round(time.time() - since, 1),
        "total": total,
        "counts": counts,
    }


def _job_file(job_id: str) -> str:
    return os.path.join(JOBS_DIR, f"{job_id}.state")


def _read_state(job_id: str) -> str:
    path = _job_file(job_id)
    if not os.path.exists(path):
        return "NOT_FOUND"
    with open(path, encoding="utf-8") as handle:
        return handle.read().strip() or "RUNNING"


def _write_state(job_id: str, state: str) -> None:
    os.makedirs(JOBS_DIR, exist_ok=True)
    with open(_job_file(job_id), "w", encoding="utf-8") as handle:
        handle.write(state + "\n")


def _now_ms() -> int:
    return int(time.time() * 1000)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    # 少打日志：E2E 输出里主要看断言
    def log_message(self, fmt, *args):  # noqa: A003
        if os.environ.get("STUB_VERBOSE"):
            sys.stderr.write("[stub] " + fmt % args + "\n")

    def _json(self, code: int, payload: dict) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _not_found(self, what: str) -> None:
        self._json(404, {"errors": [f"stub: not found: {what}"]})

    # ---------------------------------------------------------------- GET
    def do_GET(self):  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path

        # 计数探针：不参与业务，只在 /__stats 上暴露；reset 用于分段测量
        if path == "/__stats":
            return self._json(200, _snapshot())
        if path == "/__stats/reset":
            global _STATS_SINCE
            with _STATS_LOCK:
                _STATS.clear()
                _STATS_SINCE = time.time()
            return self._json(200, {"ok": True})

        _record("GET", path)

        if path == "/overview":
            return self._json(200, {
                "taskmanagers": 1,
                "slots-total": 8,
                "slots-available": 8,
                "jobs-running": 0,
                "flink-version": "1.20.1",
            })

        # 空数组 = 平台无法评估内存 → 准入只看 slot（B16 的降级路径，这里正好够用）
        if path == "/taskmanagers":
            return self._json(200, {"taskmanagers": []})

        if path == "/jobs/overview":
            jobs = []
            if os.path.isdir(JOBS_DIR):
                for name in sorted(os.listdir(JOBS_DIR)):
                    if not name.endswith(".state"):
                        continue
                    job_id = name[: -len(".state")]
                    jobs.append({
                        "jid": job_id,
                        "name": "dataark-e2e-stub",
                        "state": _read_state(job_id),
                        "start-time": _now_ms(),
                    })
            return self._json(200, {"jobs": jobs})

        if path.startswith("/jobs/") and "/savepoints/" in path:
            # GET /jobs/{id}/savepoints/{triggerId}：保存点异步操作的结果
            return self._json(200, {
                "status": {"id": "COMPLETED"},
                "operation": {"location": f"{SAVEPOINT_DIR}/savepoint-{TRIGGER}"},
            })

        if path.startswith("/jobs/"):
            job_id = path[len("/jobs/"):]
            state = _read_state(job_id)
            if state == "NOT_FOUND":
                return self._not_found(path)
            body = {
                "jid": job_id,
                "name": "dataark-e2e-stub",
                "state": state,
                "start-time": _now_ms(),
            }
            if state in ("FINISHED", "CANCELED", "FAILED"):
                body["end-time"] = _now_ms()
            return self._json(200, body)

        return self._not_found(path)

    # ---------------------------------------------------------------- POST
    def do_POST(self):  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)  # 读掉 body，避免连接复用出问题

        _record("POST", path)

        if path.startswith("/jobs/") and path.endswith("/stop"):
            job_id = path[len("/jobs/"): -len("/stop")]
            # 优雅停止：立即进入终态，模拟"保存点写完 → 作业结束"
            _write_state(job_id, "FINISHED")
            return self._json(202, {"request-id": TRIGGER})

        return self._not_found(path)

    # ---------------------------------------------------------------- PATCH
    def do_PATCH(self):  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        if path.startswith("/jobs/") and query.get("mode") == ["cancel"]:
            job_id = path[len("/jobs/"):]
            _write_state(job_id, "CANCELED")
            return self._json(202, {})
        return self._not_found(path)


def main() -> None:
    port = int(os.environ.get("STUB_PORT", "18081"))
    os.makedirs(JOBS_DIR, exist_ok=True)
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    sys.stderr.write(f"[stub] flink REST stub on :{port}, state={STATE_DIR}\n")
    server.serve_forever()


if __name__ == "__main__":
    main()
