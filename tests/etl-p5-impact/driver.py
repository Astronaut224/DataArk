#!/usr/bin/env python3
"""P5 影响预览真机验证：只读计数接口在真实 MySQL/Doris 上给出正确数字与风险。

为什么必须有：行过滤是「当前状态型」语义，收紧条件会**删除**目标端既有行且不可回滚。
界面上的"影响预览"如果数字不对，比没有这个功能更危险——用户会照着假数字按保存。

用法：
    PYTHONUTF8=1 python3 tests/etl-p5-impact/driver.py

断言口径（全部由脚本独立计算，不拿服务端回显当答案）：
    matchedRows      == 源端按同一条件实际满足的行数
    filteredOutRows  == 总行数 - matchedRows
    estimatedDeleted == 目标现有行数 - matchedRows
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402  —— 复用 P3 的登录/建任务/收敛/比对工具


def preview(task_id: str, etl: dict | None, desc: str) -> dict | None:
    status, payload = p3.api("POST", f"/api/v1/etl/tasks/{task_id}/impact-preview",
                             {"tableName": "p3_orders", "etl": etl})
    if status != 200:
        p3.bad(desc, f"{status} {payload}")
        return None
    return payload["data"]


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="p4-")
    p3.cleanup_previous(prefix="p5-")

    rows = p3.seed_rows(200)
    p3.seed_source(rows)
    p3.reset_sink()
    src, sink = p3.create_datasources("p5impact")
    task = p3.create_task("p5-impact", src, sink, "23091-23094", p3.etl_default(), None)

    # 先跑一次实时，让目标端真实存在 200 行（否则"会删多少行"没有意义）
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.wait_rows_converge(420, desc="首次快照收敛（200 行）")

    # 1) 无过滤：源 200 / 目标 200 / 预计删除 0
    view = preview(task, {"computedColumns": []}, "无过滤预览")
    if view:
        p3.check("源表行数=200", view["sourceRows"], 200)
        p3.check("目标行数=200", view["sinkRows"], 200)
        p3.check("无过滤时风险=NONE", view["risk"], "NONE")
        p3.check("无过滤时预计删除=0", view["estimatedDeleted"], 0)
        p3.check("estimated=true", view["estimated"], True)

    # 2) 收紧过滤（qty > 8）：目标端会删掉不满足的行
    tight = {"computedColumns": [], "filter": {"expression": {
        "type": "binary", "operator": "GT",
        "left": {"type": "column", "name": "qty"},
        "right": {"type": "literal", "kind": "number", "value": "8"}}}}
    view2 = preview(task, tight, "收紧过滤预览")
    if view2:
        expected_matched = sum(1 for row in rows if int(row[1]) > 8)
        p3.check("满足过滤的行数与源端实际一致", view2["matchedRows"], expected_matched)
        p3.check("过滤掉的行数 = 200 - 满足数", view2["filteredOutRows"], 200 - expected_matched)
        p3.check("风险=DANGER（会删目标行）", view2["risk"], "DANGER")
        p3.check("预计删除 = 目标200 - 满足数", view2["estimatedDeleted"], 200 - expected_matched)
        print(f"    服务端文案：{view2['message']}")

    print(f"\n==> 任务 {task} 保留供人工查看")
    return 0


if __name__ == "__main__":
    sys.exit(main())
