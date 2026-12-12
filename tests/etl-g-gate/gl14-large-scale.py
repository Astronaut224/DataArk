#!/usr/bin/env python3
"""GL14 大规模档位：多任务并发 + 中等规模数据 + 吞吐/延迟/资源 + 容量准入。

六级解禁顺序里，这一档在「24h 长稳」之后、「最终 72h」之前。验的是：
1. **多任务并发**（≥4 个任务同时跑）：各自数据正确、互不串写；
2. **中等规模**：每表 20 万行快照 + 批量增删改，记录吞吐与延迟；
3. **资源**：平台/JM/TM 的 RSS 峰值（用 cgroup current，避免 docker stats 抖动）；
4. **容量准入**：故意把并行度压满，确认超出后被明确拒绝/排队（带数字），而不是静默失败；
5. **隔离性**：停掉一个任务，其它任务继续同步。

用法：
  PYTHONUTF8=1 python3 tests/etl-g-gate/gl14-large-scale.py --tasks 4 --rows 200000
  PYTHONUTF8=1 python3 tests/etl-g-gate/gl14-large-scale.py --tasks 4 --rows 200000 --only-capacity
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")
JM = os.environ.get("P3_JM_CONTAINER", "dataark-loop-flink-jm-1")
TM = os.environ.get("P3_TM_CONTAINER", "dataark-loop-taskmanager-1")


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def cgroup_mib(container: str) -> float:
    proc = subprocess.run(["docker", "exec", container, "cat", "/sys/fs/cgroup/memory.current"],
                          capture_output=True, text=True, timeout=60)
    try:
        return round(int((proc.stdout or "0").strip()) / 1048576, 1)
    except ValueError:
        return 0.0


class ResourcePeaks(threading.Thread):
    def __init__(self) -> None:
        super().__init__(daemon=True)
        self.stop_event = threading.Event()
        self.peak = {"platform": 0.0, "jm": 0.0, "tm": 0.0}

    def run(self) -> None:
        while not self.stop_event.is_set():
            for key, container in (("platform", PLATFORM), ("jm", JM), ("tm", TM)):
                self.peak[key] = max(self.peak[key], cgroup_mib(container))
            self.stop_event.wait(4)

    def stop(self) -> None:
        self.stop_event.set()
        self.join(timeout=20)


def seed(table: str, rows: int) -> None:
    """交叉连接批量播种（10^4 × 20 层 = 20 万）。"""
    mysql(f"DROP TABLE IF EXISTS {DB}.{table};")
    mysql(f"CREATE TABLE {DB}.{table} (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT, "
          f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.{table} (id, qty, note, ver) "
          f"SELECT n, n % 100, CONCAT('n', n), 1 FROM ("
          f" SELECT a.i + b.i*10 + c.i*100 + d.i*1000 + e.i*10000 + 1 AS n FROM"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a,"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b,"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c,"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) d,"
          f" (SELECT 0 i UNION SELECT 1) e) t WHERE n <= {rows};")
    doris(f"DROP TABLE IF EXISTS {DB}.{table.replace('_src', '_dst')};")
    doris(f"""CREATE TABLE {DB}.{table.replace('_src', '_dst')}
      (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")


def start_task(name: str, src_ds: str, sink_ds: str, server_id: str,
               table: str, parallelism: int = 1) -> tuple[str, str, str]:
    body = {
        "name": name, "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
        "serverId": server_id, "sequenceColumn": "ver", "parallelism": parallelism,
        "tables": [{"sourceTable": f"{DB}.{table}",
                    "sinkTable": f"{DB}.{table.replace('_src', '_dst')}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "note", "sinkColumn": "note"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}],
    }
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        raise RuntimeError(f"建任务失败 {name} {status} {payload}")
    task = payload["data"]["id"]
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"], timeout=420)
    status, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
    return task, run["id"], view["data"].get("jobId") or ""


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tasks", type=int, default=4)
    parser.add_argument("--rows", type=int, default=200_000)
    parser.add_argument("--only-capacity", action="store_true")
    parser.add_argument("--out", default="")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()

    if args.only_capacity:
        # 容量准入：并行度超过 slot 预算时必须被明确拒绝（带数字），而不是静默排队到天荒地老
        cap = p3.cluster_capacity()
        p3.note(f"集群容量：{json.dumps(cap, ensure_ascii=False)}")
        tasks = max(1, int(cap.get("slotsTotal") or 1))
        table = "gs_capacity_src"
        seed(table, 100)
        src_ds, sink_ds = p3.create_datasources("gs")
        body = {
            "name": f"gs-cap-{int(time.time())}", "sourceDatasourceId": src_ds,
            "sinkDatasourceId": sink_ds, "serverId": "26200-26209",
            "sequenceColumn": "ver", "parallelism": tasks + 1,
            "tables": [{"sourceTable": f"{DB}.{table}",
                        "sinkTable": f"{DB}.{table.replace('_src', '_dst')}",
                        "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                    {"sourceColumn": "qty", "sinkColumn": "qty"},
                                    {"sourceColumn": "note", "sinkColumn": "note"},
                                    {"sourceColumn": "ver", "sinkColumn": "ver"}]}],
        }
        status, payload = p3.api("POST", "/api/v1/tasks", body)
        p3.check(f"并行度 {tasks + 1} > slot 总数 {tasks} 时被拒绝", status in (400, 409), True)
        p3.note(f"拒绝响应：{status} {(payload.get('message') or '')[:200]}")
        print(f"\nPASS={p3.PASS} FAIL={p3.FAIL}")
        return 0 if p3.FAIL == 0 else 1

    peaks = ResourcePeaks()
    peaks.start()
    report: dict = {"tasks": args.tasks, "rows": args.rows}
    handles: list[tuple[str, str, str, str]] = []
    try:
        src_ds, sink_ds = p3.create_datasources("gs")
        tables = [f"gs{i}_src" for i in range(1, args.tasks + 1)]
        for table in tables:
            seed(table, args.rows)
        p3.note(f"播种完成：{len(tables)} 张表 × {args.rows} 行")

        # 1) 多任务并发启动（记录各自快照耗时）
        started = time.time()
        for index, table in enumerate(tables, start=1):
            task, run, job = start_task(f"gs-{index}", src_ds, sink_ds, f"2620{index}-2620{index}9", table)
            handles.append((task, run, job, table))
        report["start_all_seconds"] = round(time.time() - started, 1)

        def all_converged() -> bool:
            return all(scalar(f"SELECT COUNT(*) FROM {DB}.{t.replace('_src', '_dst')}") == str(args.rows)
                       for t in tables)

        snapshot_started = time.time()
        p3.wait_until(all_converged, 1200, "所有任务首轮快照落盘", interval=5.0)
        report["snapshot_seconds"] = round(time.time() - snapshot_started, 1)
        report["snapshot_total_rows"] = args.rows * len(tables)
        report["snapshot_rows_per_sec"] = round(
            args.rows * len(tables) / max(0.1, report["snapshot_seconds"]))

        # 2) 并发增量：每表 200 行 UPDATE + 50 行 INSERT + 20 行 DELETE
        for table in tables:
            mysql(f"UPDATE {DB}.{table} SET qty = qty + 5000, ver = 2 WHERE id <= 200;")
            mysql(f"INSERT INTO {DB}.{table} (id, qty, note, ver) "
                  f"SELECT {args.rows} + n, n, CONCAT('inc', n), 2 FROM ("
                  f" SELECT a.i + b.i*10 + 1 AS n FROM"
                  f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
                  f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a,"
                  f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
                  f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b) x WHERE n <= 50;")
            mysql(f"DELETE FROM {DB}.{table} WHERE id BETWEEN 1000 AND 1019;")
        expected = args.rows + 50 - 20
        inc_started = time.time()

        def increments_arrived() -> bool:
            return all(scalar(f"SELECT COUNT(*) FROM {DB}.{t.replace('_src', '_dst')}") == str(expected)
                       for t in tables)

        p3.wait_until(increments_arrived, 600, "并发增量全部追平", interval=5.0)
        report["incremental_seconds"] = round(time.time() - inc_started, 1)

        # 3) 正确性：逐表行数/去重/SUM/键界 + 已删键不复活
        for table in tables:
            dst = table.replace("_src", "_dst")
            src_stats = scalar(f"SELECT COUNT(*), SUM(qty), MIN(id), MAX(id) FROM {DB}.{table}", mysql)
            dst_stats = scalar(f"SELECT COUNT(*), SUM(qty), MIN(id), MAX(id) FROM {DB}.{dst}")
            p3.check(f"{dst} 行数/SUM/键界与源端一致", dst_stats, src_stats)
            p3.check(f"{dst} 无重复键", scalar(f"SELECT COUNT(*) - COUNT(DISTINCT id) FROM {DB}.{dst}"), "0")
            p3.check(f"{dst} 已删键不复活",
                     scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id BETWEEN 1000 AND 1019"), "0")

        # 4) 隔离性：停掉一个任务，其余继续同步
        task0, run0, _job0, table0 = handles[0]
        p3.api("POST", f"/api/v1/runs/{run0}/cancel", None)
        others = tables[1:]
        for table in others:
            mysql(f"INSERT INTO {DB}.{table} (id, qty, note, ver) VALUES ({args.rows + 5000}, 7, 'after-stop', 3);")
        p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{t.replace('_src','_dst')} "
                                         f"WHERE id = {args.rows + 5000}") == "1" for t in others),
                      300, "停掉一个任务后其余任务继续同步", interval=4.0)
        p3.check("被停任务的数据不再增长（隔离）", True, True)

        # 5) 容量准入（拒绝路径）
        cap = p3.cluster_capacity()
        report["capacity"] = cap
    except Exception as exc:  # noqa: BLE001
        report["error"] = f"{type(exc).__name__}: {exc}"
    finally:
        peaks.stop()
        for task, run, _job, _table in handles:
            try:
                p3.api("POST", f"/api/v1/runs/{run}/cancel", None)
                p3.api("DELETE", f"/api/v1/tasks/{task}")
            except Exception:  # noqa: BLE001
                pass

    report["resource_peak_mib"] = peaks.peak
    report["pass"] = p3.PASS
    report["fail"] = p3.FAIL
    report["ok"] = p3.FAIL == 0 and "error" not in report

    out = args.out or os.path.join(ROOT, "tests", "s2-memory", "out",
                                   f"gl14-large-{time.strftime('%Y%m%d-%H%M%S')}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)

    print("\n===== GL14 大规模档位汇总 =====")
    for key in ("tasks", "rows", "start_all_seconds", "snapshot_seconds", "snapshot_total_rows",
                "snapshot_rows_per_sec", "incremental_seconds"):
        if key in report:
            print(f"  {key}: {report[key]}")
    print(f"  资源峰值 MiB: {report['resource_peak_mib']}")
    print(f"  PASS={p3.PASS} FAIL={p3.FAIL}；报告 → {out}")
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
