#!/usr/bin/env python3
"""GL14 门禁项：多任务并发（≥3）——单任务失败不能影响其它任务。

门禁原文（ETL-PLAN §8.4）："多任务并发（≥3）｜相互影响｜单任务失败不影响其它任务"。
本脚本用 3 个任务同时跑在同一共享集群上，然后**只让其中一个失败**，验证另外两个
仍能继续同步、且失败的那个不会把集群带崩。

失败注入方式的选择（都做，覆盖两种"失败"）：
1. **业务侧停止**：取消任务 1 —— 验证"停止一个任务"完全是本地事件，不影响 2/3；
2. **依赖侧故障**：kill 掉一个 TaskManager（共享资源层面的真实故障）——
   验证 2/3 能被重启策略拉回并继续同步（这是"相互影响但不互相拖死"）。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/concurrency.py
"""
from __future__ import annotations

import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
TASKS = 3


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def wait_count(table: str, expected: int, desc: str, timeout: int = 300) -> None:
    def probe() -> bool:
        try:
            return scalar(f"SELECT COUNT(*) FROM {DB}.{table}") == str(expected)
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(probe, timeout, desc, interval=3.0)


def setup(index: int) -> None:
    src, dst = f"cc_src{index}", f"cc_dst{index}"
    mysql(f"DROP TABLE IF EXISTS {DB}.{src};")
    mysql(f"CREATE TABLE {DB}.{src} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.{dst};")
    doris(f"""CREATE TABLE {DB}.{dst} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    mysql(f"INSERT INTO {DB}.{src} (id, qty, ver) VALUES (1,10,1),(2,20,1);")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="cc-")

    src, sink = p3.create_datasources("cc")
    tasks: list[str] = []
    for index in range(1, TASKS + 1):
        setup(index)
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"cc-{index}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{25400 + index * 10}-{25404 + index * 10}", "sequenceColumn": "ver",
            "tables": [{"sourceTable": f"{DB}.cc_src{index}", "sinkTable": f"{DB}.cc_dst{index}",
                        "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                    {"sourceColumn": "qty", "sinkColumn": "qty"},
                                    {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
        if status != 201:
            p3.bad(f"建任务 cc-{index}", f"{status} {payload}")
            return 1
        tasks.append(payload["data"]["id"])

    runs = []
    submit_at = time.time()
    for task in tasks:
        runs.append(p3.submit_run(task))
    for run in runs:
        p3.wait_run_running(run["id"], timeout=420)
    elapsed = time.time() - submit_at
    p3.check("1 三个任务同时 RUNNING（共享 4 slot）",
             all(p3.api("GET", f"/api/v1/runs/{run['id']}")[1]["data"]["status"] == "RUNNING"
                 for run in runs), True)
    p3.note(f"三任务并发提交→全部 RUNNING 用时 {elapsed:.1f}s")
    for index in range(1, TASKS + 1):
        wait_count(f"cc_dst{index}", 2, f"2.{index} 任务 {index} 首轮同步 2 行")

    # ---- 失败注入 1：只取消任务 1（业务侧"单任务失败"）
    p3.log("注入失败 1：取消任务 1")
    p3.api("POST", f"/api/v1/runs/{runs[0]['id']}/cancel", None)
    p3.wait_run_gone(tasks[0], timeout=300)

    # 任务 2/3 必须继续同步（互不影响）
    for index in (2, 3):
        mysql(f"INSERT INTO {DB}.cc_src{index} (id, qty, ver) VALUES (3, 30, 1);")
        wait_count(f"cc_dst{index}", 3, f"3.{index} 任务 1 被取消后任务 {index} 仍在同步")
    status, view = p3.api("GET", f"/api/v1/runs/{runs[1]['id']}")
    p3.check("3.z 任务 2 仍 RUNNING", view["data"]["status"], "RUNNING")
    p3.ok("单任务取消不影响其它任务（并发隔离成立）")

    # ---- 失败注入 2：kill 一个 TM（共享资源层面的真实故障）
    victim = "dataark-loop-taskmanager-1"
    p3.log(f"注入失败 2：docker kill {victim}（共享 TM 故障）")
    subprocess.run(["docker", "kill", victim], capture_output=True, text=True, timeout=60)
    try:
        # 恢复后两条任务都要能继续写入
        for index in (2, 3):
            mysql(f"INSERT INTO {DB}.cc_src{index} (id, qty, ver) VALUES (4, 40, 1);")
        for index in (2, 3):
            wait_count(f"cc_dst{index}", 4,
                       f"4.{index} TM 故障恢复后任务 {index} 继续同步", timeout=600)
        p3.ok("TM 故障后剩余任务均能恢复并继续同步")
    finally:
        subprocess.run(["docker", "start", victim], capture_output=True, text=True, timeout=180)
        for _ in range(60):
            out = subprocess.run(["curl", "-s", "-m", "5", "http://127.0.0.1:18081/overview"],
                                 capture_output=True, text=True).stdout
            if '"taskmanagers":2' in out:
                break
            time.sleep(3)

    for run in runs[1:]:
        p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    for task in tasks[1:]:
        p3.wait_run_gone(task, timeout=300)

    print(f"\n==> 多任务并发（≥3）验收完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
