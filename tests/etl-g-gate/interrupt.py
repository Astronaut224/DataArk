#!/usr/bin/env python3
"""真中断恢复：补数进行中**强杀平台容器**，验证"不丢、不重、状态不卡死、续跑用原版本"。

为什么必须做这个：真实故障不是"优雅停止"，而是进程突然消失——
数据库里会留下"状态写着 RUNNING、进程其实已经没了"的记录，Doris 里可能留着
未提交的 Stream Load 事务。这类半成品状态是补数最危险的地方：
如果恢复逻辑把它当成"还在跑"，任务就永久卡住；如果当成"什么都没发生"，就可能写重。

断言的落点：
1. 平台重启后，作业状态必须被收敛（不能永远 RUNNING）；
2. 重试续跑后行数**精确等于**源端（不丢）；
3. 重试续跑后用**原绑定版本**（补数作业的 etl 绑定不能被换成当前最新版本）；
4. 内容逐主键逐字段一致（不只是行数对）。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/interrupt.py
"""
from __future__ import annotations

import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

PLATFORM = "dataark-loop-dataark-server-1"


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-int-")

    p3.log("真中断恢复：补数进行中强杀平台，验证收敛/不丢/不重/用原版本")
    p3.seed_source(p3.seed_rows(20000))
    p3.reset_sink(sequence_type="BIGINT")
    src, sink = p3.create_datasources("int")

    etl = p3.etl_default()
    task = p3.create_task("g-int-crash", src, sink, "23401-23404", etl, "ver")
    _, view = p3.api("GET", f"/api/v1/tasks/{task}")
    bound_version = view["data"]["currentVersion"]
    p3.note(f"任务当前版本 v{bound_version}（补数会绑定它）")

    # 小 batch、多分片 → 保证能在"跑了一半"的时候动手
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "2000001", "shardCount": 4, "batchSize": 200,
            "maxAttempts": 1}
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body)
    if status != 201:
        p3.bad("建补数", f"{status} {created}")
        return 1
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/backfills/{job}/start", None)

    # 等它真的开始写（有行进入目标端），再动手
    def started():
        raw = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
        return int(raw or 0) > 0

    p3.wait_until(started, 300, "补数已开始写入", interval=2.0)
    rows_before = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
    p3.note(f"中断前目标已有 {rows_before} 行")

    # ① 强杀平台（不是优雅停止：模拟进程突然消失）
    p3.note(f"注入：docker kill {PLATFORM}")
    p3.run(["docker", "kill", PLATFORM])
    p3.run(["docker", "start", PLATFORM])

    # ② 等平台重新可用（登录成功即视为可用）
    def platform_up():
        try:
            p3.SECRETS = p3.load_secrets()
            p3.login()
            return True
        except Exception:  # noqa: BLE001 —— 起动过程中任何异常都算"还没好"
            return False

    p3.wait_until(platform_up, 300, "平台重新可用", interval=5.0)
    p3.ok("平台已重启并可用")

    # ③ 状态必须收敛：不能永远 RUNNING（否则任务永久卡死）
    def settled():
        _, payload = p3.api("GET", f"/api/v1/backfills/{job}")
        return payload["data"]["status"]

    deadline = time.time() + 180
    st = settled()
    while st in ("RUNNING", "PENDING") and time.time() < deadline:
        time.sleep(5)
        st = settled()
    if st in ("RUNNING", "PENDING"):
        p3.bad("③ 重启后作业状态收敛", f"仍是 {st}（进程已死但状态没收敛，任务会卡死）")
    else:
        p3.ok(f"③ 重启后作业状态已收敛（{st}）")

    # ④ 续跑：用同一作业重试（复用同一批 label）
    # 接口是 retry-failed（不是 retry）：只重置失败/未完成分片，复用同一批 label
    p3.api("POST", f"/api/v1/backfills/{job}/retry-failed", None)

    def done():
        _, payload = p3.api("GET", f"/api/v1/backfills/{job}")
        state = payload["data"]["status"]
        return state if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None

    final = p3.wait_until(done, 900, "④ 续跑进入终态", interval=5.0)
    p3.check("④ 续跑终态", final, "SUCCEEDED")

    # ⑤ 不丢：行数精确等于源端
    src_count = p3.mysql_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
    sink_count = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders").strip()
    p3.check("⑤ 目标行数 = 源端行数（不丢）", sink_count, src_count)

    # ⑥ 不重：无重复主键
    dup = p3.doris_root(
        f"SELECT COUNT(*) - COUNT(DISTINCT id) FROM {p3.DB}.p3_orders").strip()
    p3.check("⑥ 无重复主键（不重）", dup, "0")

    # ⑦ 用原绑定版本：补数作业的 etl 绑定版本必须还是中断前那一版
    _, jobs = p3.api("GET", f"/api/v1/tasks/{task}/backfills")
    record = [item for item in jobs["data"] if item["id"] == job]
    if record:
        job_version = record[0].get("taskVersion")
        p3.check("⑦ 续跑仍使用原绑定版本", job_version, bound_version)
    else:
        p3.bad("⑦ 能查到补数作业记录", "列表里没有该作业")

    # ⑧ 内容正确（行数对但内容错也是失败）
    p3.wait_rows_converge(600, desc="⑧ 内容逐主键逐字段一致")
    p3.ok("⑧ 内容逐主键逐字段一致")

    print(f"\n==> 任务 {task} 保留供人工查看")
    return 0


if __name__ == "__main__":
    sys.exit(main())
