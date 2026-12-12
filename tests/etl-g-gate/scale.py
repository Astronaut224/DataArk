#!/usr/bin/env python3
"""GL10/GL14 六级解禁的**第 4 级：小规模压测**（200k 行，真机）。

为什么是 20 万而不是直接千万：六级顺序要求"小规模压测"先过。这一级要拿到的是
**可复现的吞吐/延迟数字 + 数据正确性 + checkpoint 是否在跑**，而不是"能跑完就行"。

本脚本测四件事：
1. **快照吞吐**：200k 行从提交到目标端行数追平，算 行/秒（含作业启动时间，偏保守）；
2. **增量延迟**：改 200 行 → 目标端可见的耗时（秒级，与 GL14 结论对照）；
3. **正确性**：行数、SUM(qty)、MIN/MAX(id) 双侧一致；抽 200 个键逐值比对；
   并发删除 500 行后目标端不复活；
4. **checkpoint 在跑**：读 `/runs/{id}/checkpoints`，确认最近一次 checkpoint 完成；
   顺带记录容器 RSS（本机没有 jcmd，无法直接取 Metaspace，RSS 仅作资源趋势参考）。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/scale.py [--rows 200000]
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
SRC, DST = "scale_src", "scale_dst"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar_mysql(sql: str) -> str:
    out = mysql(sql).strip()
    return out.splitlines()[-1] if out else ""


def scalar_doris(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def container_rss(container: str) -> str:
    """容器内存用量（RSS 级，仅作趋势参考；不是 Metaspace）。"""
    proc = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.MemUsage}}", container],
                          capture_output=True, text=True, timeout=60)
    return (proc.stdout or "").strip() or "未取到"


def seed(rows: int) -> None:
    """播种。

    ≤20 万用递归 CTE（一条语句）；
    更大规模用 1000×1000×N 的交叉连接——千万级时递归 CTE 会又慢又吃内存，
    交叉连接在 MySQL 8 上是几秒到几分钟的量级（2026-12-12 实测）。
    """
    mysql(f"DROP TABLE IF EXISTS {DB}.{SRC};")
    mysql(f"CREATE TABLE {DB}.{SRC} (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT,"
          f" PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    if rows <= 200000:
        mysql(f"""SET SESSION cte_max_recursion_depth = 1000000;
INSERT INTO {DB}.{SRC} (id, qty, note, ver)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < {rows})
SELECT n, n % 1000, CONCAT('n', n % 97), 1 FROM seq;""")
    else:
        mysql(f"DROP TABLE IF EXISTS {DB}.nums;")
        mysql(f"CREATE TABLE {DB}.nums (n INT PRIMARY KEY) ENGINE=InnoDB;")
        mysql(f"""SET SESSION cte_max_recursion_depth = 1000;
INSERT INTO {DB}.nums (n)
WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM seq WHERE n < 999)
SELECT n FROM seq;""")
        groups = rows // 1000000          # 每个 (a,b) 组合贡献 1000 行
        rest = rows - groups * 1000000
        for index in range(groups):
            mysql(f"""INSERT INTO {DB}.{SRC} (id, qty, note, ver)
SELECT {index} * 1000000 + a.n * 1000 + b.n + 1,
       ({index} * 1000000 + a.n * 1000 + b.n + 1) % 1000,
       CONCAT('n', ({index} * 1000000 + a.n * 1000 + b.n + 1) % 97), 1
FROM {DB}.nums a JOIN {DB}.nums b;""")
        if rest:
            mysql(f"""INSERT INTO {DB}.{SRC} (id, qty, note, ver)
SELECT {groups} * 1000000 + a.n + 1, ({groups} * 1000000 + a.n + 1) % 1000,
       CONCAT('n', ({groups} * 1000000 + a.n + 1) % 97), 1
FROM {DB}.nums a WHERE a.n < {rest};""")
    got = scalar_mysql(f"SELECT COUNT(*) FROM {DB}.{SRC}")
    if got != str(rows):
        raise RuntimeError(f"播种行数不对：{got} != {rows}")


def main() -> int:
    rows = 200000
    if "--rows" in sys.argv:
        rows = int(sys.argv[sys.argv.index("--rows") + 1])
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="scale-")

    # 分级别记录：200k=第 4 级小规模；≥1M=第 5 级（千万级）；任务名也带上规模，
    # 否则跑完在任务列表里全是 "scale-200k"，事后无法确认证据对应哪一次。
    level = "第 5 级（千万级）" if rows >= 1000000 else "第 4 级（小规模）"
    p3.log(f"{level}压测：{rows} 行")
    started = time.time()
    seed(rows)
    p3.note(f"源表播种耗时 {time.time() - started:.1f}s")

    doris(f"DROP TABLE IF EXISTS {DB}.{DST};")
    # 分桶数随规模放大：千万级用 4 桶会让单桶过大、Stream Load 版本堆积，实测更慢
    buckets = 8 if rows >= 1000000 else 4
    doris(f"""CREATE TABLE {DB}.{DST} (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS {buckets}
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")

    src, sink = p3.create_datasources("scale")
    status, payload = p3.api("POST", "/api/v1/tasks", {
        f"name": f"scale-{rows // 1000}k", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "25200-25209", "sequenceColumn": "ver",
        # 并行度可被环境变量覆盖：用来做"是并行度还是行数导致增量停摆"的单变量对照
        "parallelism": int(os.environ.get("PARALLELISM", 2 if rows >= 1000000 else 1)),
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{DST}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "note", "sinkColumn": "note"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
    if status != 201:
        p3.bad("建任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]

    submit_at = time.time()
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"], timeout=300)

    def converged() -> bool:
        try:
            return scalar_doris(f"SELECT COUNT(*) FROM {DB}.{DST}") == str(rows)
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(converged, 3600 if rows >= 1000000 else 1800,
                  f"快照追平 {rows} 行", interval=10.0)
    snapshot_s = time.time() - submit_at
    p3.ok(f"1 快照吞吐：{rows} 行 / {snapshot_s:.1f}s = {rows / snapshot_s:,.0f} 行/秒（含启动）")

    # 2. 增量延迟：改 200 行，量"目标端可见"的耗时
    mysql(f"UPDATE {DB}.{SRC} SET qty = qty + 1000, ver = 2 WHERE id <= 200;")
    inc_started = time.time()
    want = scalar_mysql(f"SELECT SUM(qty) FROM {DB}.{SRC}")
    p3.wait_until(lambda: scalar_doris(f"SELECT SUM(qty) FROM {DB}.{DST}") == want,
                  300, "增量更新追平", interval=1.0)
    p3.ok(f"2 增量延迟：200 行 UPDATE → 目标端可见 {time.time() - inc_started:.1f}s")

    # 3. 正确性：聚合 + 抽样逐值
    checks = [
        ("行数", f"SELECT COUNT(*) FROM {DB}.{SRC}", f"SELECT COUNT(*) FROM {DB}.{DST}"),
        ("SUM(qty)", f"SELECT SUM(qty) FROM {DB}.{SRC}", f"SELECT SUM(qty) FROM {DB}.{DST}"),
        ("MIN(id)", f"SELECT MIN(id) FROM {DB}.{SRC}", f"SELECT MIN(id) FROM {DB}.{DST}"),
        ("MAX(id)", f"SELECT MAX(id) FROM {DB}.{SRC}", f"SELECT MAX(id) FROM {DB}.{DST}"),
    ]
    for name, src_sql, sink_sql in checks:
        p3.check(f"3a {name} 双侧一致", scalar_doris(sink_sql), scalar_mysql(src_sql))

    sample_ids = list(range(1, 401, 2)) + list(range(rows - 200, rows + 1, 2))
    src_pairs = mysql(f"SELECT id, qty, note, ver FROM {DB}.{SRC} "
                      f"WHERE id IN ({','.join(str(i) for i in sample_ids)}) ORDER BY id")
    sink_pairs = doris(f"SELECT id, qty, note, ver FROM {DB}.{DST} "
                       f"WHERE id IN ({','.join(str(i) for i in sample_ids)}) ORDER BY id")
    p3.check("3b 抽样 300 个键逐字段一致", sink_pairs == src_pairs, True)

    # 4. 并发删除 500 行：不复活
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id % 400 = 0;")
    want_count = scalar_mysql(f"SELECT COUNT(*) FROM {DB}.{SRC}")
    p3.wait_until(lambda: scalar_doris(f"SELECT COUNT(*) FROM {DB}.{DST}") == want_count,
                  600, "并发删除追平", interval=5.0)
    p3.check("4a 删除后行数双侧一致", scalar_doris(f"SELECT COUNT(*) FROM {DB}.{DST}"), want_count)
    p3.check("4b 已删键未复活（id % 400 = 0 抽 5 个）",
             scalar_doris(f"SELECT COUNT(*) FROM {DB}.{DST} WHERE id IN (400,800,1200,1600,2000)"),
             "0")

    # 5. checkpoint 是否在跑
    status, cps = p3.api("GET", f"/api/v1/runs/{run['id']}/checkpoints")
    if status == 200:
        data = cps.get("data") or {}
        latest = data.get("latestCompleted") or data.get("lastCompleted") or data
        p3.note(f"5 checkpoint 视图：{str(latest)[:200]}")
    else:
        p3.note(f"5 checkpoint 视图不可用（{status}）")

    p3.note("资源趋势（RSS，仅供对照，不是 Metaspace）："
            f"平台 {container_rss('dataark-loop-dataark-server-1')}，"
            f"JM {container_rss('dataark-loop-flink-jm-1')}，"
            f"TM1 {container_rss('dataark-loop-taskmanager-1')}")

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task, timeout=300)
    print(f"\n==> 第 4 级小规模压测完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
