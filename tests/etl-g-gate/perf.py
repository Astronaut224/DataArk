#!/usr/bin/env python3
"""GL14 性能基线（小规模对照）：原始 CDC 同步 vs 带 ETL 的同步。

**这不是 GL14 的完整验证**。GL14 要的是"千万级规模 + 完整参数记录"，
而千万级压测需要反复提交作业，与 S1（JM 每提交 +18MB 且不可回收）冲突，须等 S1 受控。
本脚本给的是**可复现的小规模对照**：同样数据、同样并行度，只切换"是否带 ETL"，
测 concurrency 到收敛的墙钟时间与吞吐，用来发现明显的性能回退。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/perf.py            # 默认 50000 行
    PYTHONUTF8=1 python3 tests/etl-g-gate/perf.py --rows 20000

记录口径（写进报告，避免"数字来源不明"）：
    - 行数：目标端 COUNT(*) 达到源端行数的时刻；
    - 起点：任务提交成功（runs 返回）时刻；
    - 环境：本机 Docker，MySQL/Doris/Flink 同机，2 slots，并行度 1。
"""
from __future__ import annotations

import argparse
import os
import sys
import time
from decimal import Decimal

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402


def seed_bulk(rows: int) -> None:
    """批量灌数（比逐行 INSERT 快得多，避免把灌数时间混进同步耗时）。"""
    p3.mysql_root_script(
        f"DROP TABLE IF EXISTS {p3.DB}.p3_orders;"
        f"CREATE TABLE {p3.DB}.p3_orders ("
        f"  id BIGINT PRIMARY KEY, qty INT NOT NULL, amount DECIMAL(12,4) NOT NULL,"
        f"  s1 VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL, ver BIGINT NOT NULL,"
        f"  updated_at DATETIME NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")

    chunk = 1000
    for start in range(1, rows + 1, chunk):
        values = []
        for rid in range(start, min(start + chunk, rows + 1)):
            qty = (rid % 17) + 1
            amount = Decimal(rid) * Decimal("1.2500")
            s1 = f"s{rid:06d}"
            status = "PAID" if rid % 2 == 0 else "NEW"
            values.append(f"({rid},{qty},{amount},'{s1}','{status}',1,'2026-01-01 00:00:00')")
        p3.mysql_root_script(
            f"INSERT INTO {p3.DB}.p3_orders (id,qty,amount,s1,status,ver,updated_at)"
            f" VALUES {','.join(values)};")


def _compare_base_columns() -> list[str]:
    """只比源端存在的 7 列（基线任务不产生计算列，比 c_* 会得到一片 NULL 假差异）。"""
    src = p3.source_rows()
    sink = p3.doris_rows()
    diffs: list[str] = []
    for rid, row in src.items():
        got = sink.get(rid)
        if got is None:
            diffs.append(f"id={rid} 缺失")
            continue
        if int(got[0]) != int(row[0]) or int(got[1]) != int(row[1]):
            diffs.append(f"id={rid} 整数列不一致")
            continue
        try:
            if p3.as_decimal(got[2]) != p3.as_decimal(row[2]):
                diffs.append(f"id={rid} amount 不一致：{got[2]} != {row[2]}")
        except Exception:  # noqa: BLE001
            diffs.append(f"id={rid} amount 解析失败")
            continue
        if got[3] != row[3] or got[4] != row[4]:
            diffs.append(f"id={rid} 字符串列不一致")
            continue
        if int(got[5]) != int(row[5]) or got[6] != row[6]:
            diffs.append(f"id={rid} ver/updated_at 不一致")
    unexpected = sorted(set(sink) - set(src), key=lambda x: int(x))
    if unexpected:
        diffs.append(f"目标端多余键：{unexpected[:5]}")
    return diffs


def _measure_lag(sample_ids: list[int]) -> float:
    """量"源端改一行 → 目标端可见"的墙钟时间（取这批里最慢的一条）。"""
    ids = ",".join(str(i) for i in sample_ids)
    before = p3.doris_root(
        f"SELECT COALESCE(MAX(ver),0) FROM {p3.DB}.p3_orders WHERE id IN ({ids})").strip()
    started = time.time()
    p3.apply_sql(f"UPDATE {p3.DB}.p3_orders SET ver = ver + 1000, updated_at = NOW()"
                 f" WHERE id IN ({ids});")

    def visible():
        raw = p3.doris_root(
            f"SELECT COUNT(*) FROM {p3.DB}.p3_orders WHERE id IN ({ids})"
            f" AND ver >= {int(before or 0) + 1000}").strip()
        return int(raw or 0) >= len(sample_ids)

    p3.wait_until(visible, 300, "增量延迟测量", interval=0.5)
    return time.time() - started


def run_once(label: str, rows: int, etl: dict | None) -> dict:
    """提交一个任务并计时到收敛。"""
    src, sink = p3.create_datasources(f"perf-{label}")
    name = f"g-perf-{label}"
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": name,
        "sourceDatasourceId": src,
        "sinkDatasourceId": sink,
        "serverId": "23201-23204" if label == "base" else "23211-23214",
        "sharedTableWriteAcknowledged": True,
        "tables": [{"sourceTable": f"{p3.DB}.p3_orders",
                    "sinkTable": f"{p3.DB}.p3_orders",
                    "columns": p3.columns_of("p3"),
                    **({"etl": etl} if etl else {})}],
        **({"etlEnabled": True} if etl else {}),
    })
    if status != 201:
        raise RuntimeError(f"{label} 建任务失败 {status} {payload}")
    task = payload["data"]["id"]

    started = time.time()
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])

    def converged():
        raw = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
        return int(raw or 0) >= rows

    p3.wait_until(converged, 1800, f"{label}：{rows} 行收敛", interval=1.0)
    elapsed = time.time() - started

    # 增量延迟：全量收敛只说明"吞吐"，流式系统还必须测"一条变更多久能到目标端"。
    # 做法：改 20 行的 ver/updated_at，量到目标端全部可见的时间。
    lag_seconds = _measure_lag(sample_ids=list(range(1, 21)))

    # 一致性不能只看行数：快但错没有意义。
    # 基线任务没有计算列（本来就不写那三列），所以只比 7 个基础列；
    # ETL 任务用完整比对（含 3 个计算列的期望值）。
    diffs = p3.compare_rows() if etl else _compare_base_columns()
    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    return {"label": label, "task": task, "seconds": elapsed,
            "rows_per_sec": rows / elapsed if elapsed > 0 else 0,
            "lag_seconds": lag_seconds, "diffs": diffs}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--rows", type=int, default=50000)
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    for prefix in ("g-", "p3-", "p4-", "p5-"):
        p3.cleanup_previous(prefix=prefix)

    p3.log(f"GL14 性能基线（小规模）：{args.rows} 行，原始 CDC vs ETL")
    p3.reset_sink()          # 先建目标表，再灌源表
    seed_bulk(args.rows)
    src_rows = p3.mysql_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
    p3.check("源端灌数行数", src_rows, str(args.rows))

    base = run_once("base", args.rows, None)
    p3.ok(f"基线（无 ETL）：{base['seconds']:.1f}s，{base['rows_per_sec']:.0f} 行/秒")
    if base["diffs"]:
        p3.bad("基线一致性", base["diffs"][:2])

    # 换一张空目标表再跑 ETL 版本（避免两轮数据互相覆盖导致计时失真）
    p3.reset_sink()
    etl = run_once("etl", args.rows, p3.etl_default())
    p3.ok(f"ETL（3 个计算列）：{etl['seconds']:.1f}s，{etl['rows_per_sec']:.0f} 行/秒")
    if etl["diffs"]:
        p3.bad("ETL 一致性（逐主键逐字段）", etl["diffs"][:2])
    else:
        p3.ok("ETL 任务逐主键逐字段一致（快但错没有意义，所以必须一起断言）")

    ratio = etl["seconds"] / base["seconds"] if base["seconds"] > 0 else 0
    print("\n==> GL14 小规模对照结果")
    print(f"    行数        : {args.rows}")
    print(f"    基线耗时    : {base['seconds']:.1f}s（{base['rows_per_sec']:.0f} 行/秒）")
    print(f"    ETL 耗时    : {etl['seconds']:.1f}s（{etl['rows_per_sec']:.0f} 行/秒）")
    print(f"    ETL 相对开销: {ratio:.2f}x")
    print(f"    增量延迟    : 基线 {base['lag_seconds']:.2f}s / ETL {etl['lag_seconds']:.2f}s"
          f"（改 20 行到目标端全部可见）")
    print("    环境        : 本机 Docker；MySQL/Doris/Flink 同机；2 slots；并行度 1")
    print("    局限        : **小规模**，不等于 GL14 的千万级结论；千万级须等 S1 受控")
    return 0


if __name__ == "__main__":
    sys.exit(main())
