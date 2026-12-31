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


def gl5_partial_columns_sequence_delete() -> int:
    """GL5 组合项：部分列更新 × sequence 列 × DELETE。

    为什么单列这一条：这是目前唯一"部分证据"的门禁项，也是真实事故高发组合——
    部分列更新只写映射列，若删除/更新语义处理不当，会出现"该删没删"或
    "没映射的列被写成 NULL"。三个机制叠加时的行为必须实测，不能靠推理。
    """
    p3.log("GL5 组合：部分列更新 × sequence × DELETE")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink(sequence_type="BIGINT")
    src, sink = p3.create_datasources("gl5")

    # 只映射 id/qty/amount/ver/updated_at（不含 s1/status 与 3 个计算列）
    columns = [
        {"sourceColumn": "id", "sinkColumn": "id"},
        {"sourceColumn": "qty", "sinkColumn": "qty"},
        {"sourceColumn": "amount", "sinkColumn": "amount"},
        {"sourceColumn": "ver", "sinkColumn": "ver"},
        {"sourceColumn": "updated_at", "sinkColumn": "updated_at"},
    ]
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": columns}
    body = {"name": "g-gl5-partial", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": "23121-23124", "sharedTableWriteAcknowledged": True,
            "tables": [table], "sequenceColumn": "ver",
            # 字段名是 partialColumnUpdate（不是 partialColumns）：只同步部分列时必须开，
            # 否则 Doris 会把未同步列覆盖成 NULL（平台在提交期硬拦）
            "partialColumnUpdate": True,
            # 显式接受"删除可能丢失"的风险，否则保存期会被硬拦（护栏必须存在，
            # 直到新实现通过真实 Doris 验收）。2026-12-11 修复后重开本场景：
            # 删除若能传播，说明把 __DORIS_DELETE_SIGN__ 加进 columns 白名单生效了。
            "partialColumnDeleteAccepted": True}
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        p3.bad("部分列任务创建", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]
    p3.check("部分列 + sequence 任务可以创建", status, 201)

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])

    # ① 首轮写入：映射列必须有值
    def mapped_ready():
        raw = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders WHERE qty IS NOT NULL")
        return int(raw.strip() or 0) >= 200
    p3.wait_until(mapped_ready, 420, "① 映射列写入完成（200 行）", interval=3.0)
    p3.ok("① 映射列已写入")

    # ② 映射列与源端一致（逐主键）
    src_rows = p3.source_rows()
    sink_rows = p3.doris_rows()
    mismatched = []
    for rid, src_row in src_rows.items():
        got = sink_rows.get(rid)
        if got is None:
            mismatched.append(f"{rid}: 缺失")
            continue
        # 只比映射列，按各自语义比（不引入通用归一化，避免把 DECIMAL/时间比错）：
        #   索引 1=qty 整数、2=amount DECIMAL 数值、5=ver 整数、6=updated_at 时刻文本
        try:
            if int(got[1]) != int(src_row[1]):
                mismatched.append(f"{rid} qty: {got[1]} != {src_row[1]}")
            if p3.as_decimal(got[2]) != p3.as_decimal(src_row[2]):
                mismatched.append(f"{rid} amount: {got[2]} != {src_row[2]}")
        except Exception:  # noqa: BLE001 —— 解析不了就是不一致，不能静默跳过
            mismatched.append(f"{rid} 数值解析失败: {got[1:3]}")
        if int(got[5]) != int(src_row[5]):
            mismatched.append(f"{rid} ver: {got[5]} != {src_row[5]}")
        if got[6] != src_row[6]:
            mismatched.append(f"{rid} updated_at: {got[6]} != {src_row[6]}")
    if not mismatched:
        p3.ok("② 映射列与源端逐主键一致")
    else:
        p3.bad("② 映射列与源端逐主键一致", mismatched[:3])

    # ③ 未映射列：部分列更新**只能**不碰它们（不能写入伪造值/不能清空）
    #
    # 说明：Doris 的 sequence 表要求写入时显式带序列表，普通 SQL INSERT 无法满足
    # （报 "Table p3_orders has sequence column, need to specify the sequence column"），
    # 所以这里不做"预先给未映射列塞值"的构造，改为断言部分列任务下未映射列**始终为 NULL**
    # ——这正是"只写映射列"的直接证据；若实现误把未映射列写成空串/默认值，这里会失败。
    p3.apply_sql(f"UPDATE {p3.DB}.p3_orders SET qty = qty + 1, ver = ver + 1 WHERE id = 7;")
    import time as _t
    _t.sleep(8)

    nulls = p3.doris_root(
        f"SELECT COUNT(*) FROM {p3.DB}.p3_orders"
        f" WHERE s1 IS NOT NULL OR status IS NOT NULL OR c_amount IS NOT NULL").strip()
    p3.check("③ 未映射列始终为 NULL（只写了映射列）", nulls, "0")

    # 映射列必须被更新（不能为了"不碰未映射列"而整行不写）
    ver7 = p3.doris_root(f"SELECT ver FROM {p3.DB}.p3_orders WHERE id = 7").strip()
    src7 = p3.source_rows().get("7")
    p3.check("③ 更新后映射列 ver 与源端一致", ver7, src7[5] if src7 else "?")

    # ④ DELETE：源端删除后目标行必须消失（部分列更新不得让删除失效）
    victims = [5, 15, 25]
    p3.apply_sql(f"DELETE FROM {p3.DB}.p3_orders WHERE id IN (5, 15, 25);")

    def deleted_gone():
        listing = ",".join(str(v) for v in victims)
        raw = p3.doris_root(
            f"SELECT COUNT(*) FROM {p3.DB}.p3_orders WHERE id IN ({listing})")
        return int(raw.strip() or -1) == 0
    try:
        p3.wait_until(deleted_gone, 300, "④ 删除生效", interval=3.0)
        p3.ok("④ 部分列任务下 DELETE 依然生效（目标行被删除）")
    except TimeoutError:
        p3.bad("④ 删除生效", "目标端仍存在被删键")

    # ⑤ 删除后不被补数复活：并发补数覆盖同一范围
    body_bf = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
               "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 100,
               "maxAttempts": 1}
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body_bf)
    if status == 201:
        p3.api("POST", f"/api/v1/backfills/{created['data']['id']}/start", None)

        def bf_done():
            _, view = p3.api("GET", f"/api/v1/backfills/{created['data']['id']}")
            st = view["data"]["status"]
            return st if st in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None

        p3.wait_until(bf_done, 600, "⑤ 补数终态", interval=3.0)
        try:
            p3.wait_until(deleted_gone, 120, "⑤ 补数后仍不复活", interval=3.0)
            p3.ok("⑤ 补数未让已删行复活")
        except TimeoutError:
            p3.bad("⑤ 补数后仍不复活", "已删行被补数写回")
    else:
        p3.note(f"补数未创建（{status}），跳过并发清理验证")

    print(f"\n==> GL5 任务 {task} 保留供人工查看")
    return 0


def main() -> int:
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("scenario", nargs="?", default="gl1",
                        choices=["gl1", "gl2", "gl5"],
                        help="gl1=三路一致；gl2=故障注入(GL2/GL3)；gl5=部分列×sequence×删除")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    # 统一在分派前清理：两个场景都会留下同名任务，不清理会撞"任务名已存在/serverId 已占用"
    for prefix in ("p3-", "p4-", "p5-", "g-"):
        p3.cleanup_previous(prefix=prefix)
    if args.scenario == "gl2":
        code = gl2_gl3_fault_injection()
    elif args.scenario == "gl5":
        code = gl5_partial_columns_sequence_delete()
    else:
        code = gl1_three_way()
    # 断言失败必须反映为进程失败；否则外层发布验证会把 FAIL 当成 PASS。
    if code != 0:
        return code
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
