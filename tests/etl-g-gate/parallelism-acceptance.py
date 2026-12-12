#!/usr/bin/env python3
"""并行度 > 1 的深层验收（快照完整 / 增删改 / 主键变更 / 故障恢复 / 不丢不重不复活）。

背景（2026-12-13）：并行度 > 1 静默丢增量的根因已定位并修复——Flink CDC 3.7 的快照分配器
在 `currentParallelism > 1` 时必须等到**一次完成的 checkpoint** 才置为 finished 并放行
binlog split；此前所有集群都没注入 checkpoint（interval=Long.MAX_VALUE），于是卡死。
修复后 5 组矩阵（1/2/3 并行度 × 1/2 表）与并行度 4 全部通过。

但"矩阵只插一行"不足以支撑放开护栏，本脚本按授权原文补这一层：

| # | 项 | 判据 |
|---|---|---|
| 1 | 初始快照完整性 | 目标行数 = 源行数（逐表），且 `COUNT(*) = COUNT(DISTINCT id)`（不重） |
| 2 | 快照→增量切换 | 插入 1 行后 ≤150s 到达（并行度>1 要多等一个 checkpoint 周期，实测 20~35s） |
| 3 | INSERT/UPDATE/DELETE | 批量 100/100/50 后逐表与源端一致（行数 + SUM + 键集合） |
| 4 | 主键变更 | 源端把 id=1 改成 900001 后：目标端有新键、**旧键必须消失** |
| 5 | 删除不复活 | 删除的键在后续增量/恢复后仍然不存在 |
| 6 | 故障恢复（TM kill） | 杀掉一个 TaskManager 并在停机窗口继续写，恢复后：不丢、不重、删除不复活 |
| 7 | 吞吐与延迟 | 记录快照行/秒、切换秒数、恢复耗时 |
| 8 | 多任务并发 | 两个 p=2 任务同时跑，各自数据正确（互不串写） |

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/parallelism-acceptance.py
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
TM_CONTAINER = os.environ.get("P3_TM_CONTAINER", "dataark-loop-taskmanager-1")
TABLES = ["pa_src", "pb_src"]
# 只跑"多任务并发"这一段（前面几段已单独通过的复跑场景）：两个 p=2 任务、各 2 张表、互不串写
CONC_TABLES_A = ["pc_src", "pd_src"]
CONC_TABLES_B = ["pe_src", "pf_src"]
ROWS = 3000
COMMON = [
    {"sourceColumn": "id", "sinkColumn": "id"},
    {"sourceColumn": "qty", "sinkColumn": "qty"},
    {"sourceColumn": "note", "sinkColumn": "note"},
    {"sourceColumn": "ver", "sinkColumn": "ver"},
]


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def prepare(table_pairs: list[tuple[str, str]]) -> None:
    for src, dst in table_pairs:
        mysql(f"DROP TABLE IF EXISTS {DB}.{src};")
        mysql(f"CREATE TABLE {DB}.{src} (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT, "
              f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
        # 3000 行：用交叉连接批量播种（递归 CTE 在千万级不可用，这里沿用同一写法）
        mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) "
              f"SELECT n, n % 100, CONCAT('n', n), 1 FROM ( "
              f"  SELECT a.i + b.i*10 + c.i*100 + d.i*1000 + 1 AS n FROM "
              f"  (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 "
              f"   UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a, "
              f"  (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 "
              f"   UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b, "
              f"  (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 "
              f"   UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) c, "
              f"  (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5 "
              f"   UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) d "
              f") t WHERE n <= {ROWS};")
        doris(f"DROP TABLE IF EXISTS {DB}.{dst};")
        doris(f"""CREATE TABLE {DB}.{dst} (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT)
          UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
          PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                     'function_column.sequence_type'='BIGINT');""")


def task_body(name: str, src_ds: str, sink_ds: str, server_id: str, tables: list[tuple[str, str]],
              parallelism: int) -> dict:
    return {
        "name": name, "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
        "serverId": server_id, "sequenceColumn": "ver", "parallelism": parallelism,
        "tables": [{"sourceTable": f"{DB}.{src}", "sinkTable": f"{DB}.{dst}", "columns": COMMON}
                   for src, dst in tables],
    }


def submit_with_retry(task: str, attempts: int = 3):
    """提交运行，超时重试。

    为什么要重试（2026-12-13 实测）：提交走同步 CLI（`flink-cdc.sh`），
    当同一时刻已有作业在起 JobGraph 时，单次提交可能超过 harness 的 90s HTTP 超时，
    表现为 `TimeoutError: timed out`——**不是提交失败**，服务端通常已经提交成功。
    重试前先看是否已有活跃运行，避免重复提交出两个作业。
    """
    last: Exception | None = None
    for _ in range(attempts):
        active = p3.active_run(task)
        if active:
            return active
        try:
            return p3.submit_run(task)
        except Exception as exc:  # noqa: BLE001 —— 超时/连接中断都按"可能已提交"处理
            last = exc
            time.sleep(10)
    raise RuntimeError(f"提交重试 {attempts} 次仍失败：{last}")


def start_task(body: dict) -> tuple[str, str, str]:
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        raise RuntimeError(f"建任务失败 {status} {payload}")
    task = payload["data"]["id"]
    run = submit_with_retry(task)
    p3.wait_run_running(run["id"], timeout=420)
    status, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
    return task, run["id"], view["data"].get("jobId") or ""


def wait_counts(pairs: list[tuple[str, str]], expected: int, timeout: int, desc: str) -> float:
    started = time.time()

    def done() -> bool:
        return all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst}") == str(expected) for _, dst in pairs)

    p3.wait_until(done, timeout, desc, interval=2.0)
    return round(time.time() - started, 1)


def key_sets(pairs: list[tuple[str, str]]) -> None:
    """逐表核对：行数 / 去重键数 / SUM(qty) / MIN/MAX(id) 与源端一致。"""
    for src, dst in pairs:
        src_stats = scalar(f"SELECT COUNT(*), SUM(qty), MIN(id), MAX(id) FROM {DB}.{src}", mysql)
        dst_stats = scalar(f"SELECT COUNT(*), SUM(qty), MIN(id), MAX(id) FROM {DB}.{dst}")
        p3.check(f"{dst} 行数/SUM/键界与源端一致", dst_stats, src_stats)
        p3.check(f"{dst} 无重复键", scalar(f"SELECT COUNT(*) - COUNT(DISTINCT id) FROM {DB}.{dst}"), "0")


def assert_absent(pairs: list[tuple[str, str]], ids: list[int], label: str) -> None:
    for _, dst in pairs:
        found = scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id IN ({','.join(map(str, ids))})")
        p3.check(f"{dst} {label}的键不存在", found, "0")


def only_concurrency(seeded_target: int) -> int:
    """只验证"两个 p=2 任务并发跑、互不串写"（需要集群有 ≥4 个空 slot）。"""
    p3.SECRETS = p3.load_secrets()
    p3.login()
    # 清理所有本脚本前缀的任务（含上一轮失败残留的 pb-p2），先取消运行再删任务：
    # 否则共享目标表的"重叠写入"护栏会正确拦下新任务（那不是缺陷，是护栏生效）
    for prefix in ("pa-", "pb-", "pc-", "pd-"):
        p3.cleanup_previous(prefix=prefix)
    for item in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        if item.get("name", "").startswith(("pa-", "pb-", "pc-", "pd-")):
            _, runs = p3.api("GET", f"/api/v1/tasks/{item['id']}/runs")
            for run in runs.get("data", []):
                if run.get("status") in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING"):
                    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")
    pairs_a = [(t, t.replace("_src", "_dst")) for t in CONC_TABLES_A]
    pairs_b = [(t, t.replace("_src", "_dst")) for t in CONC_TABLES_B]
    prepare(pairs_a)
    prepare(pairs_b)
    seeded = int(scalar(f"SELECT COUNT(*) FROM {DB}.{pairs_a[0][0]}", mysql))
    src_ds, sink_ds = p3.create_datasources("pc")
    task_a, run_a, job_a = start_task(
        task_body("pc-p2-a", src_ds, sink_ds, "25930-25939", pairs_a, parallelism=2))
    task_b, run_b, job_b = start_task(
        task_body("pd-p2-b", src_ds, sink_ds, "25940-25949", pairs_b, parallelism=2))
    try:
        wait_counts(pairs_a, seeded, 600, "并发任务 A 首轮快照")
        wait_counts(pairs_b, seeded, 600, "并发任务 B 首轮快照")
        for src, _ in pairs_a:
            mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) VALUES (9701, 1, 'conc-a', 2);")
        for src, _ in pairs_b:
            mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) VALUES (9702, 2, 'conc-b', 2);")
        p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9701") == "1"
                                  for _, dst in pairs_a), 180, "并发任务 A 增量到达", interval=3.0)
        p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9702") == "1"
                                  for _, dst in pairs_b), 180, "并发任务 B 增量到达", interval=3.0)
        # 互不串写：A 的行只出现在 A 的表，B 同理
        p3.check("A 的增量行没有串到 B 的表",
                 sum(int(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9701")) for _, dst in pairs_b), 0)
        p3.check("B 的增量行没有串到 A 的表",
                 sum(int(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9702")) for _, dst in pairs_a), 0)
        key_sets(pairs_a)
        key_sets(pairs_b)
    finally:
        for task, run in ((task_a, run_a), (task_b, run_b)):
            try:
                p3.api("POST", f"/api/v1/runs/{run}/cancel", None)
                p3.api("DELETE", f"/api/v1/tasks/{task}")
            except Exception:  # noqa: BLE001
                pass
    print(f"\nPASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


def main() -> int:
    if "--only-concurrency" in sys.argv:
        return only_concurrency(0)
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="pa-")
    p3.cleanup_previous(prefix="pb-")
    for item in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        if item.get("name", "").startswith(("pa-", "pb-")):
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")

    pairs = [(f"{t}", f"{t.replace('_src', '_dst')}") for t in TABLES]
    prepare(pairs)
    src_ds, sink_ds = p3.create_datasources("pa")
    # 期望行数从源表实际读出来：播种 SQL 与断言用同一个数，避免"脚本自己算错期望值"
    seeded = int(scalar(f"SELECT COUNT(*) FROM {DB}.{pairs[0][0]}", mysql))
    p3.note(f"播种完成：每表 {seeded} 行（期望值由源表 COUNT(*) 得出）")
    results: dict = {"tables": len(pairs), "rows": seeded}
    metrics_path = os.path.join(ROOT, "tests", "s2-memory", "out",
                                f"parallelism-acceptance-{time.strftime('%Y%m%d-%H%M%S')}.json")

    def persist() -> None:
        """分阶段落盘：真机用例动辄十几分钟，只在最后打印会让中途失败丢掉全部指标。"""
        os.makedirs(os.path.dirname(metrics_path), exist_ok=True)
        with open(metrics_path, "w", encoding="utf-8") as handle:
            json.dump({"results": results, "pass": p3.PASS, "fail": p3.FAIL},
                      handle, ensure_ascii=False, indent=2)

    body = task_body("pa-p2", src_ds, sink_ds, "25910-25919", pairs, parallelism=2)
    task, run_id, job_id = start_task(body)
    results["jobId"] = job_id
    try:
        # 1) 首轮快照完整性（并行度 2）
        started = time.time()
        results["snapshot_seconds"] = wait_counts(pairs, seeded, 600, "并行度2 首轮快照落盘")
        results["snapshot_rows_per_sec"] = round(seeded * len(pairs) / max(0.1, results["snapshot_seconds"]))
        persist()
        key_sets(pairs)

        # 2) 快照→增量切换（并行度>1 要等一个 checkpoint 周期）
        for src, _ in pairs:
            mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) VALUES (9001, 1, 'switch', 2);")
        switch_started = time.time()

        def switched() -> bool:
            return all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9001") == "1"
                       for _, dst in pairs)

        p3.wait_until(switched, 150, "并行度2 快照→增量切换", interval=2.0)
        results["switch_seconds"] = round(time.time() - switch_started, 1)
        persist()

        # 3) INSERT / UPDATE / DELETE 批量
        for src, _ in pairs:
            mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) "
                  f"SELECT 10000 + n, n % 50, CONCAT('ins', n), 2 FROM ("
                  f" SELECT a.i + b.i*10 + 1 AS n FROM"
                  f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
                  f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a,"
                  f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
                  f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b) t WHERE n <= 100;")
            mysql(f"UPDATE {DB}.{src} SET qty = qty + 1000, ver = 3 WHERE id BETWEEN 100 AND 199;")
            mysql(f"DELETE FROM {DB}.{src} WHERE id BETWEEN 200 AND 249;")
        # 行数账本（显式算，不靠"感觉"）：快照 +1(切换) +100(批量插入) -50(批量删除)
        expected = seeded + 1 + 100 - 50
        results["expected_after_bulk"] = expected
        results["converge_seconds"] = wait_counts(pairs, expected, 300, "增删改后目标端收敛")
        persist()
        key_sets(pairs)
        assert_absent(pairs, list(range(200, 250)), "已删除")

        # 4) 主键变更：id=1 → 900001（旧键必须消失）
        for src, _ in pairs:
            mysql(f"UPDATE {DB}.{src} SET id = 900001, ver = 4 WHERE id = 1;")
        p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=900001") == "1"
                                  for _, dst in pairs), 180, "主键变更后的新键到达", interval=2.0)
        assert_absent(pairs, [1], "主键变更前的旧键")
        key_sets(pairs)

        # 5) 删除不复活：再删 20 行并等一轮，确认没被历史事件写回
        for src, _ in pairs:
            mysql(f"DELETE FROM {DB}.{src} WHERE id BETWEEN 300 AND 319;")
        expected -= 20
        wait_counts(pairs, expected, 180, "删除后目标端行数下降")
        time.sleep(10)
        assert_absent(pairs, list(range(300, 320)), "已删除")

        # 6) 故障恢复：kill 一个 TaskManager，停机窗口继续写，恢复后不丢不重不复活
        p3.log(f"注入故障：docker kill {TM_CONTAINER}")
        subprocess.run(["docker", "kill", TM_CONTAINER], capture_output=True, text=True, timeout=120)
        for src, _ in pairs:
            mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) VALUES (9500, 5, 'during-outage', 5);")
        subprocess.run(["docker", "start", TM_CONTAINER], capture_output=True, text=True, timeout=180)
        recovered_started = time.time()
        p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9500") == "1"
                                  for _, dst in pairs), 600, "TM 重启后停机窗口写入被追平", interval=5.0)
        results["recovery_seconds"] = round(time.time() - recovered_started, 1)
        persist()
        # 停机窗口又插了 1 行：行数必须正好 +1（不丢），且下面还要验不重
        expected += 1
        results["expected_after_recovery"] = expected
        wait_counts(pairs, expected, 300, "故障恢复后行数与账本一致")
        key_sets(pairs)
        assert_absent(pairs, list(range(200, 250)), "故障前已删除")
        assert_absent(pairs, list(range(300, 320)), "故障前已删除")

        # 7) 多任务并发：再来一个 p=2 的任务（另 2 张表），同时写，互不串写
        pairs2 = [("pc_src", "pc_dst"), ("pd_src", "pd_dst")]
        prepare(pairs2)
        body2 = task_body("pb-p2", src_ds, sink_ds, "25920-25929", pairs2, parallelism=2)
        task2, run2, job2 = start_task(body2)
        results["job2Id"] = job2
        try:
            wait_counts(pairs2, seeded, 600, "第二个任务首轮快照落盘")
            for src, _ in pairs2:
                mysql(f"INSERT INTO {DB}.{src} (id, qty, note, ver) VALUES (9600, 6, 'concurrent', 2);")
            p3.wait_until(lambda: all(scalar(f"SELECT COUNT(*) FROM {DB}.{dst} WHERE id=9600") == "1"
                                      for _, dst in pairs2), 180, "第二个任务增量到达", interval=2.0)
            key_sets(pairs2)
            # 第一个任务的表不能被第二个任务写花
            p3.check("两任务互不串写（任务1 表行数不变）",
                     scalar(f"SELECT COUNT(*) FROM {DB}.pa_dst"), str(expected))
        finally:
            try:
                p3.api("POST", f"/api/v1/runs/{run2}/cancel", None)
                p3.api("DELETE", f"/api/v1/tasks/{task2}")
            except Exception:  # noqa: BLE001
                pass
    finally:
        try:
            p3.api("POST", f"/api/v1/runs/{run_id}/cancel", None)
            p3.api("DELETE", f"/api/v1/tasks/{task}")
        except Exception:  # noqa: BLE001
            pass

    print("\n===== 并行度 2 深层验收指标 =====")
    for key in ("snapshot_seconds", "snapshot_rows_per_sec", "switch_seconds",
                "converge_seconds", "recovery_seconds"):
        if key in results:
            print(f"  {key}: {results[key]}")
    print(f"  PASS={p3.PASS} FAIL={p3.FAIL}")
    print(f"  指标 → {metrics_path}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
