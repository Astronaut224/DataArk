#!/usr/bin/env python3
"""P4 真机验证：核对能否覆盖**计算列**（期望值由源库按同一份 AST 快照算出）。

为什么必须有这个脚本：核对改动目前只有单测（SQL 形状 / 谓词组合），而 P4 的核心主张是
"计算列的期望值由源库按同一套规则算，能得到 0 差异；目标端被改坏时能被发现"。
按仓库铁律，这类主张必须有真实 MySQL + Doris + 平台 API 的证据。

用到的能力（复用 P3 的驱动，不另写一套）：
    tests/etl-p3-orchestration/driver.py 里的环境准备 / 任务创建 / 收敛等待 / 逐字段比对

用法：
    PYTHONUTF8=1 python3 tests/etl-p4-reconcile/driver.py
    PYTHONUTF8=1 python3 tests/etl-p4-reconcile/driver.py --keep-previous
"""
from __future__ import annotations

import argparse
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(HERE), "etl-p3-orchestration"))

import driver as p3  # noqa: E402  —— 复用 P3 的登录/建任务/收敛/比对工具

PREFIX = "p4-"


def seed(rows: int = 200) -> None:
    p3.seed_source(p3.seed_rows(rows))


def start_realtime(task_id: str) -> dict:
    run = p3.submit_run(task_id)
    p3.wait_run_running(run["id"])
    return run


def reconcile_create(task_id: str, compared: list[str], allow_while_writing: bool | None = None):
    """建核对作业（不启动）。返回 (status, payload)，让调用方自己断言状态码。"""
    body = {
        "tableName": "p3_orders",
        "keyColumns": ["id"],
        "comparedColumns": compared,
        "maxKeys": 5000,
        "sampleLimit": 200,
        "shards": 1,
    }
    if allow_while_writing is not None:
        body["allowWhileWriting"] = allow_while_writing
    return p3.api("POST", f"/api/v1/tasks/{task_id}/reconciliations", body)


def reconcile_round(task_id: str, compared: list[str], desc: str) -> dict:
    """建一条核对作业并跑到终态，返回作业视图。"""
    status, created = reconcile_create(task_id, compared, allow_while_writing=True)
    if status != 201:
        raise RuntimeError(f"{desc}：创建核对失败 {status} {created}")
    job_id = created["data"]["id"]
    p3.api("POST", f"/api/v1/reconciliations/{job_id}/start", None, expect=200)

    def terminal():
        _, payload = p3.api("GET", f"/api/v1/reconciliations/{job_id}")
        st = payload["data"]["status"]
        return payload["data"] if st in ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED") else None

    view = p3.wait_until(terminal, 600, f"{desc}：核对进入终态", interval=3.0)
    return view


def corrupt_computed_value(row_id: int) -> None:
    """用同主键写一行，把 c_amount 改成一个明显错误的值（MoW 会覆盖）。

    目标表没有 sequence 列，所以后写的覆盖先写的——这正是我们要的"目标端被改坏"。
    """
    p3.doris_root_script(
        f"INSERT INTO {p3.DB}.p3_orders (id, qty, amount, s1, status, ver, updated_at,"
        f" c_amount, c_qty_big, c_upper) VALUES"
        f" ({row_id}, 1, 1.0000, 'corrupt', 'NEW', 1, '2026-01-01 00:00:00',"
        f" 999.990000, 1, 'CORRUPT');")


def fix_row(row_id: int) -> None:
    """按源端当前值 + 原始规则，把目标端某行写回正确内容（模拟人工修复）。"""
    row = p3.source_rows().get(str(row_id))
    if row is None:
        raise RuntimeError(f"源端没有 id={row_id}，无法修复")
    # 索引与 p3.driver 的列序一致：id qty amount s1 status ver updated_at
    _id, qty, amount, s1, status, ver, updated_at = row[:7]
    c_amount = p3.as_decimal(amount) / p3.Decimal(2)
    c_amount = c_amount.quantize(p3.Decimal("0.01"), rounding=p3.ROUND_HALF_UP)
    p3.doris_root_script(
        f"INSERT INTO {p3.DB}.p3_orders (id, qty, amount, s1, status, ver, updated_at,"
        f" c_amount, c_qty_big, c_upper) VALUES ({row_id}, {qty}, {amount}, '{s1}',"
        f" '{status}', {ver}, '{updated_at}', {c_amount}, {int(qty) * int(qty)}, '{s1.upper()}');")
    p3.note(f"已按原始规则把 id={row_id} 写回（c_amount={c_amount}）")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--keep-previous", action="store_true")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()   # load_secrets 是返回值式，必须回填模块变量
    p3.login()
    if not args.keep_previous:
        # 连同上一轮 P3 验收残留的 p3-* 一起清：同一张目标表上任何残留任务都会
        # 被"filter 任务不得共享目标表"的护栏判为冲突（这是正确行为，不是缺陷）
        p3.cleanup_previous(prefix=PREFIX)
        p3.cleanup_previous(prefix="p3-")

    p3.log("P4 核对期望值渲染：计算列必须能被核对，且能发现目标端被改坏")
    seed(200)
    p3.reset_sink()
    src_id, sink_id = p3.create_datasources("p4rec")
    task_id = p3.create_task("p4-reconcile-computed", src_id, sink_id, "23081-23084",
                             p3.etl_default(), None)

    start_realtime(task_id)
    p3.wait_rows_converge(420, desc="首次快照收敛（200 行，含计算列）")
    p3.ok("实时同步完成，源与目标逐主键逐字段一致")

    computed = ["c_amount", "c_qty_big", "c_upper"]

    # 1) 计算列参与核对 → 必须 0 差异
    view = reconcile_round(task_id, ["id", "qty", "amount", "s1", "status", "ver", "updated_at",
                                     *computed], "首次核对")
    p3.check("计算列参与核对时结论为一致", view["status"], "SUCCEEDED")
    p3.check("缺失键为 0", view["missingKeys"], 0)
    p3.check("多余键为 0", view["extraKeys"], 0)
    p3.check("字段差异为 0", view["fieldDiffs"], 0)

    # 2) 只比计算列（证明它真的被单独纳入，而不是"因为比了别的列才碰巧一致"）
    view2 = reconcile_round(task_id, ["id", *computed], "只比计算列")
    p3.check("只比计算列（含键）时仍一致", view2["status"], "SUCCEEDED")

    # 2.5) settle：实时**正在写入**时，默认必须拒绝核对（R-6）
    status, payload = reconcile_create(task_id, ["id", *computed])
    p3.check("实时运行中默认拒绝核对（409）", status, 409)
    p3.check("拒绝文案给出 allowWhileWriting 这条路",
             "allowWhileWriting" in payload.get("message", ""), True)

    status, created_w = reconcile_create(task_id, ["id", *computed], allow_while_writing=True)
    p3.check("显式确认后允许核对（201）", status, 201)
    p3.check("结论首行留痕：存在写入活动",
             "存在写入活动" in (created_w["data"].get("message") or ""), True)

    # 3) 把目标端某一行的 c_amount 改坏 → 必须被发现，且定位到 c_amount
    corrupt_computed_value(11)
    time.sleep(3)
    view3 = reconcile_round(task_id, ["id", *computed], "改坏目标端后的核对")
    p3.check("目标端计算列被改坏后结论为发现差异", view3["status"], "DIFF_FOUND")
    if view3["fieldDiffs"] >= 1:
        p3.ok(f"识别到字段差异（fieldDiffs={view3['fieldDiffs']}）")
    else:
        p3.bad("识别到字段差异", f"fieldDiffs={view3['fieldDiffs']}")

    _, diffs = p3.api("GET", f"/api/v1/reconciliations/{view3['id']}/diffs?limit=50")
    columns = {item.get("columnName") for item in diffs["data"]}
    if "c_amount" in columns:
        p3.ok("差异样本定位到具体列 c_amount")
    else:
        p3.bad("差异样本定位到 c_amount", f"实际列={sorted(x for x in columns if x)}")

    # 3.5) 全表残留扫描（P4 第 5 维度）：边界外的残留必须能被发现
    #      造两条"目标端有、源端没有"的行，id 都在分片范围之外
    p3.doris_root_script(
        f"INSERT INTO {p3.DB}.p3_orders (id, qty, amount, s1, status, ver, updated_at,"
        f" c_amount, c_qty_big, c_upper) VALUES"
        f" (900001, 1, 2.0000, 'residual', 'NEW', 1, '2026-01-01 00:00:00', 1.0, 1, 'RESIDUAL'),"
        f" (900002, 1, 4.0000, 'residual2', 'NEW', 1, '2026-01-01 00:00:00', 2.0, 1, 'RESIDUAL2');")

    # 先建一个只覆盖 id<1000 的核对作业：它的 extraKeys 里看不到 900001/900002
    narrow_body = {
        "tableName": "p3_orders", "keyColumns": ["id"], "comparedColumns": ["id", *computed],
        "rangeMode": "KEY", "rangeColumn": "id", "rangeStart": "1", "rangeEnd": "1000",
        "maxKeys": 5000, "sampleLimit": 100, "shards": 1, "allowWhileWriting": True,
    }
    status, narrow = p3.api("POST", f"/api/v1/tasks/{task_id}/reconciliations", narrow_body)
    if status == 201:
        nid = narrow["data"]["id"]
        p3.api("POST", f"/api/v1/reconciliations/{nid}/start", None)
        def narrow_done():
            _, payload = p3.api("GET", f"/api/v1/reconciliations/{nid}")
            st = payload["data"]["status"]
            return payload["data"] if st in ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED") else None
        nview = p3.wait_until(narrow_done, 600, "窄范围核对终态", interval=3.0)
        p3.check("窄范围核对看不到边界外的残留（extraKeys=0）", nview["extraKeys"], 0)

        # limit 必须 ≥ 目标端总行数：残留扫描是"取目标端前 N 个键再和源端比"，
        # 触顶就会漏（API 会诚实返回 truncated=true，但断言必须用够大的窗口）
        sink_total = len(p3.doris_rows())
        _, residual = p3.api("GET", f"/api/v1/reconciliations/{nid}/residual-scan?limit={sink_total + 100}")
        keys = {item["keyText"] for item in residual["data"]["extras"]}
        if {"1=900001", "1=900002"} <= keys or any("900001" in key for key in keys):
            p3.ok(f"全表残留扫描发现了边界外的残留（{len(keys)} 个）")
        else:
            p3.bad("全表残留扫描发现边界外残留", f"实际={sorted(keys)[:5]}")
        p3.check("残留扫描未触顶", residual["data"]["truncated"], False)

        # 清理这两条残留，避免影响后续断言
        p3.doris_root_script(f"DELETE FROM {p3.DB}.p3_orders WHERE id IN (900001, 900002);")
    else:
        p3.bad("创建窄范围核对", f"{status} {narrow}")

    # 4) 修回后必须恢复一致（只验证"能被重新判定为一致"，修复动作本身仍走 B29 流程）
    fix_row(11)
    view4 = reconcile_round(task_id, ["id", *computed], "修复后的核对")
    p3.check("按原始规则修回后重新判定为一致", view4["status"], "SUCCEEDED")

    print("\n==> 说明：本脚本断言的是核对能力（期望值渲染），修复动作仍走既有 B29 流程。")
    print(f"    任务 {task_id} 保留供人工查看（--keep-previous 可跳过下一次清理）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
