#!/usr/bin/env python3
"""并行度 × 表数量的增量同步矩阵：定位"并行度 ≥ 2 丢增量"的真实边界。

背景：2026-12-12 实测发现 **1 张表 + 并行度 2** 时，首轮快照正常但之后增量一条不到
（3 行数据可复现；100 万行同样复现）。`docs/SIZING-onepage.md` 又写着
"并行度建议 **≥** 该任务同步的表数量"，两者方向相反，必须用单变量实验把规则钉死。

本脚本跑 5 组，每组只改两个变量（表数量 / 并行度）：

| 组 | 表数 | 并行度 | 关注 |
|---|---|---|---|
| A | 1 | 1 | 基线（已知正常） |
| B | 1 | 2 | 已知失败，复现确认 |
| C | 2 | 1 | 多表 + 并行度 1 是否正常 |
| D | 2 | 2 | **并行度 = 表数**（SIZING 建议的配置） |
| E | 2 | 3 | 并行度 > 表数 |

判定：首轮快照落盘后插一行，**60s 内到达 = 增量可用**；否则记为"增量断供"。
同时抓作业顶点指标（source read-records 的变化），区分"事件没进管道"与"写 Doris 失败"。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/parallelism-matrix.py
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
FLINK = "http://127.0.0.1:18081"
GROUPS = [
    ("A", 1, 1, "25800-25809"),
    ("B", 1, 2, "25810-25819"),
    ("C", 2, 1, "25820-25829"),
    ("D", 2, 2, "25830-25839"),
    ("E", 2, 3, "25840-25849"),
]


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def rest(path: str) -> dict:
    proc = subprocess.run(["curl", "-s", "-m", "8", FLINK + path],
                          capture_output=True, text=True, timeout=30)
    try:
        return json.loads(proc.stdout or "{}")
    except json.JSONDecodeError:
        return {}


def source_reads(job_id: str) -> int:
    """source 顶点累计读入记录数（用来判断事件是否进过管道）。"""
    if not job_id:
        return -1
    view = rest(f"/jobs/{job_id}")
    for vertex in view.get("vertices", []):
        if vertex.get("name", "").startswith("Source"):
            return int(vertex.get("metrics", {}).get("read-records") or 0)
    return -1


def prepare(group: str, tables: int) -> list[str]:
    """建表、播种，返回任务要映射的表名（src 与 dst 同名后缀）。"""
    names = []
    for index in range(1, tables + 1):
        suffix = f"{group.lower()}{index}"
        src_t, dst_t = f"pm_src{suffix}", f"pm_dst{suffix}"
        mysql(f"DROP TABLE IF EXISTS {DB}.{src_t};")
        mysql(f"CREATE TABLE {DB}.{src_t} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
              f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
        mysql(f"INSERT INTO {DB}.{src_t} (id, qty, ver) VALUES (1,10,1),(2,20,1);")
        doris(f"DROP TABLE IF EXISTS {DB}.{dst_t};")
        doris(f"""CREATE TABLE {DB}.{dst_t} (id BIGINT, qty INT, ver BIGINT)
          UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
          PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                     'function_column.sequence_type'='BIGINT');""")
        names.append((src_t, dst_t))
    return names


def run_group(group: str, tables: int, parallelism: int, server_id: str,
              src_ds: str, sink_ds: str) -> dict:
    pairs = prepare(group, tables)
    body = {
        "name": f"pm-{group}", "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
        "serverId": server_id, "sequenceColumn": "ver", "parallelism": parallelism,
        "tables": [{"sourceTable": f"{DB}.{src_t}", "sinkTable": f"{DB}.{dst_t}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}
                   for src_t, dst_t in pairs],
    }
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        return {"group": group, "ok": False, "note": f"建任务失败 {status} {payload}"}
    task = payload["data"]["id"]
    result: dict = {"group": group, "tables": tables, "parallelism": parallelism}
    try:
        run = p3.submit_run(task)
        p3.wait_run_running(run["id"], timeout=420)
        # 等首轮快照：每张目标表都要有 2 行
        def snapshot_done() -> bool:
            return all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst_t}") == "2" for _, dst_t in pairs)
        p3.wait_until(snapshot_done, 420, f"{group} 首轮快照落盘", interval=3.0)
        result["snapshot"] = "ok"

        status, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
        job_id = view["data"].get("jobId")
        result["jobId"] = job_id
        reads_before = source_reads(job_id)

        # 增量：每张源表插一行
        for src_t, _ in pairs:
            mysql(f"INSERT INTO {DB}.{src_t} (id, qty, ver) VALUES (99, 9, 2);")
        # 2026-12-13：等待上限从 60s 提到 150s。并行度 > 1 时 binlog split 要等**一次完成的
        # checkpoint** 才被分配（Flink CDC 3.7 的快照分配器设计），因此"快照落盘 → 增量可见"
        # 天然比并行度 1 多一个 checkpoint 周期；60s 会把"正在交接"误判成"断供"。
        insert_started = time.time()
        deadline = insert_started + 150
        arrived = False
        while time.time() < deadline:
            arrived = all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst_t} WHERE id=99") == "1"
                          for _, dst_t in pairs)
            if arrived:
                break
            time.sleep(5)
        result["incremental"] = "ok" if arrived else "MISSING"
        result["switch_seconds"] = round(time.time() - insert_started, 1) if arrived else None
        result["reads_before"] = reads_before
        result["reads_after"] = source_reads(job_id)
        result["delta_reads"] = (result["reads_after"] - reads_before
                                 if reads_before >= 0 and result["reads_after"] >= 0 else None)
        result["ok"] = arrived
        return result
    finally:
        try:
            _, runs = p3.api("GET", f"/api/v1/tasks/{task}/runs")
            for run in runs.get("data", []):
                if run.get("status") in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING"):
                    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
            p3.api("DELETE", f"/api/v1/tasks/{task}")
        except Exception:  # noqa: BLE001
            pass


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="pm-")
    for item in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        if item.get("name", "").startswith("pm-"):
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")
    src_ds, sink_ds = p3.create_datasources("pm")

    # 2026-12-13：支持只跑一组自定义（用于并行度 4 等后续验证），
    # 例：--only X --tables 4 --parallelism 4
    groups = GROUPS
    if "--only" in sys.argv:
        name = sys.argv[sys.argv.index("--only") + 1]
        tables = int(sys.argv[sys.argv.index("--tables") + 1]) if "--tables" in sys.argv else 1
        parallelism = int(sys.argv[sys.argv.index("--parallelism") + 1]) if "--parallelism" in sys.argv else tables
        groups = [(name, tables, parallelism, "25900-25909")]

    rows = []
    for group, tables, parallelism, server_id in groups:
        p3.log(f"[{group}] 表数={tables} 并行度={parallelism}")
        try:
            row = run_group(group, tables, parallelism, server_id, src_ds, sink_ds)
        except Exception as exc:  # noqa: BLE001
            row = {"group": group, "tables": tables, "parallelism": parallelism,
                   "ok": False, "note": str(exc)[:200]}
        rows.append(row)
        p3.note(f"[{group}] {json.dumps(row, ensure_ascii=False)}")

    print("\n===== 并行度 × 表数 矩阵 =====")
    print(f"{'组':<3}{'表数':<5}{'并行度':<7}{'快照':<8}{'增量':<9}{'source读入增量':<14}")
    for row in rows:
        print(f"{row['group']:<3}{row.get('tables',''):<5}{row.get('parallelism',''):<7}"
              f"{row.get('snapshot','-'):<8}{row.get('incremental','-'):<9}"
              f"{row.get('delta_reads','-')}")
    print("\n结论口径：增量陈旧=断供；delta_reads≈0 说明事件没进管道（不是写 Doris 失败）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
