#!/usr/bin/env python3
"""GL5 根因定位：在宿主机上做 Stream Load 抓包代理，比较两个任务真实发出的请求。

为什么要抓包而不是继续猜：
  参考场景（映射 5 列）DELETE 生效，自建场景（映射 3 列）DELETE 静默失效；
  两表 DDL 一致，而 `gl5-column-probe.py` 已证明 **Doris 对两种列白名单形状行为完全相同**
  —— 删除是否生效只取决于删除行里 sequence 列（ver）有没有值。
  所以"列集合"不是根因，必须看**两个任务实际发出的请求**：columns 头、删除行的字段值、
  sequence_col 头、partial_columns。抓包是唯一能同时看到这四样的办法。

做法：
  * `host.docker.internal:18030` → HTTP 代理，记录请求头 + body，转发到本机 8030（Doris FE）；
  * `host.docker.internal:19030` → 裸 TCP 转发到本机 9030（FE MySQL 协议，给 JDBC 用）；
  * 用这个地址建一个**专用 sink 数据源**，两个任务都用它，避免把真实数据源改脏。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-capture.py
产物：
    /tmp/gl5-capture.jsonl（每个请求一条，含 body 尾部）
"""
from __future__ import annotations

import http.client
import json
import os
import socket
import socketserver
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
HTTP_PORT = 18030
TCP_PORT = 19030
FE_HOST, FE_HTTP, FE_TCP = "127.0.0.1", 8030, 9030
CAPTURE = os.environ.get("GL5_CAPTURE", "/tmp/gl5-capture.jsonl")
_lock = threading.Lock()


def record(entry: dict) -> None:
    with _lock:
        with open(CAPTURE, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(entry, ensure_ascii=False) + "\n")


class Proxy(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):  # 静音默认访问日志
        pass

    def _proxy(self) -> None:
        length = int(self.headers.get("content-length") or 0)
        body = self.rfile.read(length) if length else b""
        entry = {
            "ts": time.time(),
            "method": self.command,
            "path": self.path,
            "headers": {k.lower(): v for k, v in self.headers.items()},
            "body": body.decode("utf-8", "replace"),
        }
        record(entry)
        try:
            conn = http.client.HTTPConnection(FE_HOST, FE_HTTP, timeout=30)
            headers = {k: v for k, v in self.headers.items()
                       if k.lower() not in ("host", "connection", "content-length")}
            conn.request(self.command, self.path, body=body, headers=headers)
            resp = conn.getresponse()
            data = resp.read()
            self.send_response(resp.status)
            for key, value in resp.getheaders():
                if key.lower() in ("transfer-encoding", "connection", "content-length"):
                    continue
                self.send_header(key, value)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            conn.close()
        except Exception as exc:  # noqa: BLE001 —— 代理出错必须让调用方看到，不能假装成功
            self.send_response(502)
            self.end_headers()
            self.wfile.write(f"proxy error: {exc}".encode())

    do_PUT = _proxy
    do_POST = _proxy
    do_GET = _proxy
    do_HEAD = _proxy


class Forward(socketserver.BaseRequestHandler):
    def handle(self):
        try:
            upstream = socket.create_connection((FE_HOST, FE_TCP), timeout=30)
        except OSError:
            return

        def pump(src, dst):
            try:
                while True:
                    chunk = src.recv(65536)
                    if not chunk:
                        break
                    dst.sendall(chunk)
            except OSError:
                pass
            finally:
                try:
                    dst.shutdown(socket.SHUT_WR)
                except OSError:
                    pass

        threads = [threading.Thread(target=pump, args=(self.request, upstream), daemon=True),
                   threading.Thread(target=pump, args=(upstream, self.request), daemon=True)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        upstream.close()


def start_forwarders() -> None:
    ThreadingHTTPServer.allow_reuse_address = True
    server = ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), Proxy)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    socketserver.ThreadingTCPServer.allow_reuse_address = True
    tcp = socketserver.ThreadingTCPServer(("0.0.0.0", TCP_PORT), Forward)
    threading.Thread(target=tcp.serve_forever, daemon=True).start()
    # 等监听就绪，避免第一条请求 connection refused
    for port in (HTTP_PORT, TCP_PORT):
        for _ in range(50):
            try:
                socket.create_connection(("127.0.0.1", port), timeout=0.2).close()
                break
            except OSError:
                time.sleep(0.1)


# --------------------------------------------------------------------------- 环境准备
def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def setup(table: str, columns: str) -> None:
    mysql(f"DROP TABLE IF EXISTS {DB}.{table};")
    mysql(f"CREATE TABLE {DB}.{table} (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT,"
          f" PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.{table};")
    doris(f"""CREATE TABLE {DB}.{table} (
        id BIGINT, qty INT, note VARCHAR(32), ver BIGINT, shared_note VARCHAR(32)
      ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    # 目标端先播种（走直连，不进抓包），排除"目标表本来就没这行"的干扰
    seed = "1,10,alpha,1,K1\n2,20,beta,1,K2\n3,30,gamma,1,K3\n"
    pwd = p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]
    cmd = (f"printf '%s' '{seed}' | curl -sS --location-trusted --max-redirs 4 -X PUT "
           f"-H 'label: cap_seed_{uuid.uuid4().hex[:8]}' -H 'format: csv' -H 'column_separator: ,' "
           f"-H 'columns: id,qty,note,ver,shared_note' -H 'function_column.sequence_col: ver' "
           f"-H 'expect: 100-continue' -u dataark:{pwd} --data-binary @- "
           f"'http://127.0.0.1:8030/api/{DB}/{table}/_stream_load'")
    p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", cmd])
    mysql(f"INSERT INTO {DB}.{table} (id, qty, note, ver) VALUES "
          f"(1, 10, 'alpha', 1), (2, 20, 'beta', 1), (3, 30, 'gamma', 1);")


def wait_count(table: str, expected: int, timeout: int = 300) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            got = doris(f"SELECT COUNT(*) FROM {DB}.{table}").strip().splitlines()[-1]
            if got == str(expected):
                return True
        except Exception:  # noqa: BLE001
            pass
        time.sleep(3)
    return False


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    if os.path.exists(CAPTURE):
        os.remove(CAPTURE)
    start_forwarders()
    print(f"== 抓包代理已就绪：HTTP {HTTP_PORT} → FE 8030，TCP {TCP_PORT} → FE 9030 ==")

    p3.cleanup_previous(prefix="g-gl5cap-")
    sink = p3.ensure_datasource("gl5cap-sink", {
        "name": "gl5cap-sink", "type": "DORIS", "host": "host.docker.internal",
        "port": TCP_PORT, "httpPort": HTTP_PORT, "database": DB, "username": "dataark",
        "password": p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]})
    src, _ = p3.create_datasources("gl5cap")

    cases = {
        # 3 列（gl5a 形状）
        "gl5cap3": [("id", "id"), ("qty", "qty"), ("ver", "ver")],
        # 5 列（p3 形状，含 note/amount 类似的未映射列差异）
        "gl5cap5": [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
    }
    tasks = {}
    for index, (table, pairs) in enumerate(cases.items()):
        setup(table, "")
        # server-id 段必须互不重叠：重叠时两个 CDC 作业会抢同一个 binlog 流的身份，
        # 表现为其中一个作业"看不到"后续变更（本脚本第一版就踩了，5 列任务没收到 DELETE）。
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"g-gl5cap-{table}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{24400 + index * 10}-{24404 + index * 10}",
            "sharedTableWriteAcknowledged": True,
            "partialColumnUpdate": True, "partialColumnDeleteAccepted": True,
            "sequenceColumn": "ver",
            "tables": [{"sourceTable": f"{DB}.{table}", "sinkTable": f"{DB}.{table}",
                        "columns": [{"sourceColumn": a, "sinkColumn": b} for a, b in pairs]}]})
        if status != 201:
            print(f"建任务失败 {table}: {status} {payload}")
            return 1
        tasks[table] = payload["data"]["id"]

    for table, task in tasks.items():
        run = p3.submit_run(task)
        p3.wait_run_running(run["id"])
        ok = wait_count(table, 3)
        print(f"  {table}: 首轮快照 {'OK' if ok else '超时'}")

    # 删同一个主键（id=2），看两个任务各自发出什么
    for table in cases:
        mysql(f"DELETE FROM {DB}.{table} WHERE id = 2;")
    time.sleep(25)
    results = {}
    for table in cases:
        left = doris(f"SELECT COUNT(*) FROM {DB}.{table} WHERE id = 2").strip().splitlines()[-1]
        results[table] = left
        print(f"  {table}: 删除后 id=2 剩 {left}")

    # ------------------------------------------------------------------ 抓包对比
    entries = []
    with open(CAPTURE, encoding="utf-8") as handle:
        for line in handle:
            entries.append(json.loads(line))
    loads = [e for e in entries if "_stream_load" in e["path"]]
    print(f"\n== 抓到 {len(loads)} 条 Stream Load（{len(entries)} 条请求）==")
    interesting = []
    for entry in loads:
        headers = entry["headers"]
        columns = headers.get("columns", "")
        body = entry["body"]
        # 只看含删除标记的行（body 里 delete sign 为 1 的那条）
        marker_rows = [row for row in body.splitlines() if row.rstrip().endswith(",1")]
        if not marker_rows and "__DORIS_DELETE_SIGN__" not in columns:
            continue
        interesting.append({
            "path": entry["path"],
            "columns": columns,
            "sequence_col": headers.get("function_column.sequence_col", ""),
            "partial_columns": headers.get("partial_columns", ""),
            "delete_rows": marker_rows,
            "body_rows": len(body.splitlines()),
        })
    for item in interesting:
        print(json.dumps(item, ensure_ascii=False))
    print("\n（完整请求见 " + CAPTURE + "）")

    for table, task in tasks.items():
        p3.api("POST", f"/api/v1/tasks/{task}/cancel", None)
    if results.get("gl5cap3") == "0" and results.get("gl5cap5") == "0":
        print("\n两个任务都删除成功 —— 未复现差异（可能是环境/时序差异，需要重跑）")
    else:
        print(f"\n复现差异：gl5cap3 剩 {results.get('gl5cap3')}，gl5cap5 剩 {results.get('gl5cap5')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
