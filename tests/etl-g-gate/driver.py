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


def gl1_three_way() -> int:
    """GL1 三路口径一致（实时 = 补数 = 核对 0 差异）。"""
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

    print(f"\n==> GL1 任务 {task} 保留供人工查看")
    return 0


def gl2_gl3_fault_injection() -> int:
    """GL2/GL3：TM 被杀 + 断网注入后，逐键核对无缺失、无重复。

    只杀 TM（不重提作业）：Flink 会从最近 checkpoint 恢复，平台侧只看到 runs（提交次数不变），
    因此这条用例不受 S1 的"每提交 +18MB"约束——这正是它现在就能跑的原因。
    """
    p3.log("GL2/GL3 故障注入：TM kill + 断网 → 不丢键、不重复")
    p3.seed_source(p3.seed_rows(600))
    p3.reset_sink(sequence_type="BIGINT")
    src, sink = p3.create_datasources("gl2")
    task = p3.create_task("g-gl2-fault", src, sink, "23111-23114", p3.etl_default(), "ver")

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.wait_rows_converge(420, desc="首次快照收敛（600 行）")
    p3.ok("首次快照完成")

    # ① 注入：杀掉 TaskManager（作业会失败并自动重启）
    p3.note("注入：docker kill taskmanager")
    p3.run(["docker", "kill", "dataark-loop-taskmanager-1"])
    p3.run(["docker", "start", "dataark-loop-taskmanager-1"])
    p3.note("TM 已重启，等待 Flink 重新分配 slot 并从 checkpoint 恢复")

    # 故障窗口里继续写：这段时间的变化必须在恢复后被追上
    p3.apply_sql(f"INSERT INTO {p3.DB}.p3_orders (id, qty, amount, s1, status, ver, updated_at)"
                 f" SELECT id + 10000, qty, amount, s1, status, ver, updated_at"
                 f" FROM {p3.DB}.p3_orders WHERE id <= 50;")
    p3.note("故障窗口内新增 50 行（模拟源端持续写入）")

    # ② 等恢复并追平：这是"不丢"的核心断言
    p3.wait_rows_converge(900, desc="故障恢复后追平（650 行）")
    p3.ok("故障恢复后与源端逐主键逐字段一致（不丢）")

    # ③ 不重：目标端键数 == 源端键数，且无重复键
    src_rows = p3.source_rows()
    sink_rows = p3.doris_rows()
    p3.check("目标端键数 = 源端键数（不重复）", len(sink_rows), len(src_rows))
    dup = p3.doris_root(
        f"SELECT COUNT(*) - COUNT(DISTINCT id) FROM {p3.DB}.p3_orders").strip()
    p3.check("目标端无重复主键", dup, "0")

    # ④ 断网注入：临时断开 TM 的网络，再恢复
    p3.note("注入：断开 TM 网络 10 秒")
    p3.run(["docker", "network", "disconnect", "dataark-loop-net",
            "dataark-loop-taskmanager-1"])
    import time as _time
    _time.sleep(10)
    p3.run(["docker", "network", "connect", "dataark-loop-net",
            "dataark-loop-taskmanager-1"])
    p3.apply_sql(f"UPDATE {p3.DB}.p3_orders SET amount = amount + 1.2500, ver = ver + 1"
                 f" WHERE id <= 30;")
    p3.wait_rows_converge(900, desc="断网恢复后追平")
    p3.ok("断网恢复后仍逐主键逐字段一致")

    # ⑤ 最终核对：三路口径下的独立判定
    view = run_reconcile(task, ["id", "qty", "amount", "s1", "status", "ver", "updated_at",
                                "c_amount", "c_qty_big", "c_upper"], "故障注入后核对")
    p3.check("故障注入后核对结论", view["status"], "SUCCEEDED")
    p3.check("故障注入后字段差异", view["fieldDiffs"], 0)
    p3.check("故障注入后缺失键", view["missingKeys"], 0)
    p3.check("故障注入后多余键", view["extraKeys"], 0)

    print(f"\n==> GL2/GL3 任务 {task} 保留供人工查看")
    return 0


def main() -> int:
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", nargs="?", default="gl1",
                        choices=["gl1", "gl2"], help="gl1=三路一致；gl2=故障注入(GL2/GL3)")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    # 统一在分派前清理：两个场景都会留下同名任务，不清理会撞"任务名已存在/serverId 已占用"
    for prefix in ("p3-", "p4-", "p5-", "g-"):
        p3.cleanup_previous(prefix=prefix)
    if args.scenario == "gl2":
        return gl2_gl3_fault_injection()
    return gl1_three_way()


if __name__ == "__main__":
    sys.exit(main())
