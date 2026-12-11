#!/usr/bin/env python3
"""上线门禁 G 的真机用例（见 docs/ETL-G-GATE.md）。

当前实现：**GL1 三路口径一致** —— 同一任务上「实时写入的结果」与「补数写入的结果」
必须与「核对（源库按同一份 AST 算出的期望值）」完全一致。

为什么要三段合一：分开验证会出现"各自都对、合起来不一致"的盲区。
例如实时按 v1 规则写、补数按 v2 规则写，两个单独看都能通过自己的断言，
但目标端会变成两种规则的混合物——只有"源库期望值 vs 目标端实际值"这一比对能抓到。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/driver.py
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402


def run_reconcile(task_id: str, compared: list[str], desc: str) -> dict:
    body = {
        "tableName": "p3_orders",
        "keyColumns": ["id"],
        "comparedColumns": compared,
        "maxKeys": 10000,
        "sampleLimit": 200,
        "shards": 1,
        # 实时在跑：GL1 要验的正是"写入过程中/之后"的一致性，显式确认写入活动
        "allowWhileWriting": True,
    }
    status, created = p3.api("POST", f"/api/v1/tasks/{task_id}/reconciliations", body)
    if status != 201:
        raise RuntimeError(f"{desc}：创建核对失败 {status} {created}")
    job_id = created["data"]["id"]
    p3.api("POST", f"/api/v1/reconciliations/{job_id}/start", None)

    def terminal():
        _, payload = p3.api("GET", f"/api/v1/reconciliations/{job_id}")
        view = payload["data"]
        return view if view["status"] in ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED") else None

    return p3.wait_until(terminal, 900, f"{desc}：核对进入终态", interval=3.0)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="p3-")
    p3.cleanup_previous(prefix="p4-")
    p3.cleanup_previous(prefix="p5-")
    p3.cleanup_previous(prefix="g-")

    p3.log("GL1 三路口径一致：实时结果 = 补数结果 = 核对 0 差异")
    p3.seed_source(p3.seed_rows(400))
    p3.reset_sink(sequence_type="BIGINT")   # 有 sequence：允许实时与补数并发
    src, sink = p3.create_datasources("gl1")

    etl = p3.etl_default()
    task = p3.create_task("g-gl1-three-way", src, sink, "23101-23104", etl, "ver")
    compared = ["id", "qty", "amount", "s1", "status", "ver", "updated_at",
                "c_amount", "c_qty_big", "c_upper"]

    # ① 实时写入
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.wait_rows_converge(420, desc="实时写入收敛（400 行）")
    p3.ok("① 实时写入：与源库期望值逐主键逐字段一致")

    view1 = run_reconcile(task, compared, "实时后核对")
    p3.check("① 实时后核对结论", view1["status"], "SUCCEEDED")
    p3.check("① 实时后核对字段差异", view1["fieldDiffs"], 0)
    p3.check("① 实时后核对缺失键", view1["missingKeys"], 0)
    p3.check("① 实时后核对多余键", view1["extraKeys"], 0)

    # ② 补数覆盖同一批数据（有 sequence，允许与实时并发）
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 100,
            "maxAttempts": 1}
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body)
    p3.check("② 补数创建成功", status, 201)
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/backfills/{job}/start", None)

    def job_done():
        _, payload = p3.api("GET", f"/api/v1/backfills/{job}")
        state = payload["data"]["status"]
        return state if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None

    state = p3.wait_until(job_done, 900, "② 补数进入终态", interval=3.0)
    p3.check("② 补数终态", state, "SUCCEEDED")
    p3.ok("② 补数按同一版本规则重写同一批数据")

    # ③ 三路合一：核对必须 0 差异（源库期望值 vs 目标端实际值）
    p3.wait_rows_converge(420, desc="补数后收敛")
    view2 = run_reconcile(task, compared, "补数后核对")
    p3.check("③ 补数后核对结论（三路一致）", view2["status"], "SUCCEEDED")
    p3.check("③ 补数后字段差异", view2["fieldDiffs"], 0)
    p3.check("③ 补数后缺失键", view2["missingKeys"], 0)
    p3.check("③ 补数后多余键", view2["extraKeys"], 0)

    # ④ 之后继续增量：仍必须一致（证明前两步没把状态搞坏）
    p3.apply_sql(f"UPDATE {p3.DB}.p3_orders SET amount = amount + 7.5000, ver = ver + 1"
                 f" WHERE id % 7 = 0;")
    p3.apply_sql(f"DELETE FROM {p3.DB}.p3_orders WHERE id % 97 = 0;")
    p3.wait_rows_converge(360, desc="后续增量收敛")
    view3 = run_reconcile(task, compared, "增量后核对")
    p3.check("④ 增量后核对结论", view3["status"], "SUCCEEDED")
    p3.check("④ 增量后字段差异", view3["fieldDiffs"], 0)

    print(f"\n==> 任务 {task} 保留供人工查看")
    return 0


if __name__ == "__main__":
    sys.exit(main())
