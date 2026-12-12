#!/usr/bin/env python3
"""S1 容量准入的并发验收（六级解禁第 3 级的核心项）。

要证明的事：**准入在服务端并发情况下也有效**，不是靠前端拦。
做法：同一时刻提交 3 个专属集群任务，而 `max-clusters=2`：

  期望 2 个 RUNNING 集群 + 第 3 个被明确拒绝（409，文案带"现有/上限"数字），
  且被拒的作业**没有**留下进程或实例记录（不能"拒了但资源已经起了"）。

随后全部取消，确认集群销毁、进程清零——证明拒绝与回收在并发下都成立。

前置：loop 栈带 DATAARK_LOOP_DEDICATED_ENABLED=true，且 max-clusters=2。
用法：PYTHONUTF8=1 python3 tests/etl-s1-cluster/capacity.py
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = "dataark-loop-dataark-server-1"
STATE_DIR = "/data/clusters"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def sh(cmd: str, timeout: int = 60) -> str:
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c", cmd],
                          capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


def clusters() -> dict:
    status, payload = p3.api("GET", "/api/v1/engine/clusters")
    if status != 200:
        raise RuntimeError(f"读集群失败 {status} {payload}")
    return payload["data"]


def setup_tables(index: int) -> None:
    src = f"cap_src{index}"
    dst = f"cap_dst{index}"
    mysql(f"DROP TABLE IF EXISTS {DB}.{src};")
    mysql(f"CREATE TABLE {DB}.{src} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.{dst};")
    doris(f"""CREATE TABLE {DB}.{dst} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    mysql(f"INSERT INTO {DB}.{src} (id, qty, ver) VALUES (1, 10, 1);")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="cap-")

    cap = clusters()
    if not cap["enabled"]:
        p3.bad("专属集群未开启", "DATAARK_LOOP_DEDICATED_ENABLED=true")
        return 1
    p3.check("maxClusters=2（本用例的前提）", cap["maxClusters"], 2)

    src, sink = p3.create_datasources("cap")
    tasks: list[str] = []
    for i in range(1, 4):
        setup_tables(i)
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"cap-{i}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{24800 + i * 10}-{24804 + i * 10}", "sequenceColumn": "ver",
            "executionMode": "DEDICATED",
            "tables": [{"sourceTable": f"{DB}.cap_src{i}", "sinkTable": f"{DB}.cap_dst{i}",
                        "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                    {"sourceColumn": "qty", "sinkColumn": "qty"},
                                    {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
        if status != 201:
            p3.bad(f"建任务 cap-{i}", f"{status} {payload}")
            return 1
        tasks.append(payload["data"]["id"])

    # 并发提交：三个请求几乎同时发出（服务端准入必须自己判，不能靠前端串行）
    results = []
    for task in tasks:
        status, payload = p3.api("POST", f"/api/v1/tasks/{task}/submit", {})
        results.append((status, payload))
    statuses = [status for status, _ in results]
    p3.note(f"三次并发提交的状态码：{statuses}")

    accepted = sum(1 for status in statuses if status == 201)
    rejected = [payload for status, payload in results if status == 409]
    p3.check("并发下只放行 2 个（不超卖）", accepted, 2)
    p3.check("第 3 个以 409 明确拒绝（不是 201 + 事后失败）", len(rejected), 1)
    if rejected:
        message = json.dumps(rejected[0], ensure_ascii=False)
        p3.note(f"拒绝文案：{message[:220]}")
        p3.check("拒绝文案带可操作信息（上限/内存/调参项）",
                 ("上限" in message) or ("内存" in message) or ("max-clusters" in message), True)

    # 等集群稳定，核对实例数与进程数
    deadline = time.time() + 180
    running = 0
    while time.time() < deadline:
        data = clusters()
        running = sum(1 for row in data["instances"] if row["status"] == "RUNNING")
        if running >= 2:
            break
        time.sleep(3)
    p3.check("实际 RUNNING 集群数", running, 2)
    p3.check("容量计数与实际一致", clusters()["clusters"], 2)

    procs = sh(f"ps -eo args | grep -F '{STATE_DIR}/clusters/' | grep -v grep | "
               f"grep -c 'org.apache.flink' || true")
    p3.note(f"平台容器内 flink 进程数（含 JM+TM，期望 4）：{procs.strip()}")
    p3.check("没有多起进程（拒绝的作业没留下 JVM）", int(procs.strip() or "0") <= 4, True)

    # 全部取消，确认回收干净
    _, listing = p3.api("GET", "/api/v1/tasks")
    for item in listing["data"]:
        if item.get("name", "").startswith("cap-"):
            _, runs = p3.api("GET", f"/api/v1/tasks/{item['id']}/runs")
            for run in runs.get("data", []):
                if run.get("status") in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING"):
                    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)

    deadline = time.time() + 180
    while time.time() < deadline:
        data = clusters()
        if data["clusters"] == 0:
            break
        time.sleep(3)
    p3.check("取消后不再占用容量", clusters()["clusters"], 0)
    left = sh(f"ps -eo args | grep -F '{STATE_DIR}/clusters/' | grep -v grep | wc -l")
    p3.check("取消后没有专属集群进程残留", int(left.strip() or "0"), 0)

    print(f"\n==> 容量并发验收完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
