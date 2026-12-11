#!/usr/bin/env python3
"""P3 补强：**长序列值 + 大 batch** 的补数，与"补数进行中删除"竞争——验证不复活、不丢、不错序。

为什么这项一直没做：handoff 里列为"未覆盖"。它不需要千万级、也不需要反复提交
（1 个实时 + 1 个补数），但覆盖了两个真实风险：

1. **长序列值**：`ver` 用的是 10^12 量级的数（不是 1..N 的小整数），
   检验序列比较/写入没有溢出或精度问题（Doris `function_column.sequence_type=BIGINT`）；
2. **大 batch**：`batchSize=5000`（而不是 200/500），一批里就有几千个 label 与几千行，
   检验"同一分片多批、label 每批唯一"确实成立（历史上踩过 label 复用导致静默丢数据）；
3. **补数与删除竞争**：补数跑到一半在源端物理删除一批行，
   补数后续批次不能把已删除的行**重新写回**（这就是 GL5 场景，但这次用正常任务 + 大 batch）。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/longseq-bigbatch.py
"""
from __future__ import annotations

import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
ROWS = 30_000
# 长序列：10^12 起步，远超 int32，检验 BIGINT 序列比较
SEQ_BASE = 10**12


def rows_with_long_sequence(count: int) -> list[tuple]:
    from decimal import Decimal
    out = []
    for rid in range(1, count + 1):
        qty = (rid % 17) + 1
        amount = Decimal(rid) * Decimal("1.2500")
        out.append((rid, qty, amount, f"s{rid:05d}",
                    "PAID" if rid % 2 == 0 else "NEW",
                    SEQ_BASE + rid, "2026-12-11 00:00:00"))
    return out


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-lseq-")

    p3.log(f"P3 补强：长序列(10^12+id) + 大 batch(5000) 补数，与补数中删除竞争")
    p3.seed_source(rows_with_long_sequence(ROWS))
    # 目标表要带 sequence 列，否则乱序保护不生效
    p3.reset_sink(sequence_type="BIGINT")

    src, sink = p3.create_datasources("lseq")
    table = {"sourceTable": f"{DB}.p3_orders", "sinkTable": f"{DB}.p3_orders",
             "columns": p3.columns_of("p3")}
    # 必须配 ETL：columns_of("p3") 里包含计算列（c_amount/c_qty_big/c_upper），
    # 不配 ETL 时它们会一直是 NULL，而 compare_rows 会比对它们 → 永远"不收敛"。
    # （这个坑我踩过两次，写在这里省下一次。）
    table["etl"] = p3.etl_default()
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-lseq-1", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "24040-24043", "sharedTableWriteAcknowledged": True,
        "etlEnabled": True, "sequenceColumn": "ver", "tables": [table]})
    if status != 201:
        p3.bad("建任务（带 sequence）", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.wait_rows_converge(600, desc=f"首次快照 {ROWS} 行（长序列值）")
    p3.ok(f"首次快照：{ROWS} 行按长序列值（10^12 量级）写入且逐字段一致")

    # ---------- 补数：大 batch ----------
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": str(ROWS + 1),
            "shardCount": 2, "batchSize": 5000, "maxAttempts": 1}
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body)
    if status != 201:
        p3.bad("建补数（batchSize=5000）", f"{status} {created}")
        return 1
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/backfills/{job}/start", None)
    p3.note("补数已启动（2 分片 × 5000/批）；准备在运行中删除源端数据")

    # ---------- 补数进行中：源端物理删除 ----------
    time.sleep(4)
    p3.run(["docker", "exec", p3.MYSQL_C, "sh", "-c",
            f"mysql -uroot -p{p3.SECRETS['DATAARK_LOOP_MYSQL_PASSWORD']} -e "
            f"\"DELETE FROM {DB}.p3_orders WHERE id % 7 = 0\""])
    deleted = ROWS // 7
    p3.note(f"补数运行期间源端删除 id%7=0 的行（约 {deleted} 行）")

    def done():
        _, view = p3.api("GET", f"/api/v1/backfills/{job}")
        state = view["data"]["status"]
        return view["data"] if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None

    view = p3.wait_until(done, 900, "补数进入终态", interval=5.0)
    # 注意：作业视图里**没有 rowsRead**（只有 rowsLoaded）；rowsRead 在**分片**级。
    # 早期版本读 view['rowsRead'] 会一直是 None，断言等于没做——这里改用分片级数据。
    _, shard_view = p3.api("GET", f"/api/v1/backfills/{job}/shards")
    shards = shard_view.get("data") or []
    total_read = sum(sh.get("rowsRead") or 0 for sh in shards)
    total_loaded = sum(sh.get("rowsLoaded") or 0 for sh in shards)
    p3.note(f"补数终态：{view['status']}；分片 {len(shards)} 个，"
            f"读取合计 {total_read} 行、写入合计 {total_loaded} 行")

    # label 幂等：每片"读多少就得写多少"（历史上 label 按分片复用导致第 2 批起静默丢弃）
    mismatched = [sh["shardIndex"] for sh in shards
                  if (sh.get("rowsRead") or 0) != (sh.get("rowsLoaded") or 0)]
    if mismatched:
        p3.bad("每片 rowsRead == rowsLoaded（label 每批唯一）", f"不一致的分片 {mismatched}")
    else:
        p3.ok(f"每片 rowsRead == rowsLoaded（{len(shards)} 片，每片 {total_read // max(len(shards), 1)} 行，"
              f"batchSize=5000 即每片多批）")

    # ---------- 校验 ----------
    p3.wait_rows_converge(600, desc="删除后目标端收敛")
    src_count = p3.mysql_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip()
    sink_count = p3.doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip()
    p3.check("目标行数 = 源端行数（删除后不丢不多）", sink_count, src_count)

    # 关键断言：补数不能把已删除的行"复活"
    resurrected = p3.doris_root(
        f"SELECT COUNT(*) FROM {DB}.p3_orders WHERE id % 7 = 0").strip()
    p3.check("已删除的行没有被补数写回（不复活）", resurrected, "0")

    # 长序列值本身要正确（不是被截断成 32 位）
    seq = p3.doris_root(
        f"SELECT ver FROM {DB}.p3_orders WHERE id = 1").strip()
    p3.check("长序列值完整写入（10^12+1，未溢出/未截断）", seq, str(SEQ_BASE + 1))

    # 逐主键逐字段（抽样）
    p3.wait_rows_converge(300, desc="逐主键逐字段复核")
    p3.ok("逐主键逐字段复核通过（长序列 + 大 batch + 删除竞争）")

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    print(f"\n==> 任务 {task} 保留供人工查看")
    return 0


if __name__ == "__main__":
    sys.exit(main())
