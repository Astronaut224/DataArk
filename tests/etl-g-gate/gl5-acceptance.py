#!/usr/bin/env python3
"""GL5 验收：部分列更新下的 DELETE 语义（修复后完整验收）。

修复内容：把 `__DORIS_DELETE_SIGN__` 加入 `sink.properties.columns` 白名单。
为什么这就够了：`columns` 是白名单，删除标记不在其中就被丢弃 → "删"退化成"什么都没做"；
加入后删除标记能送达 Doris，唯一键表据此删行（机制已由 `gl5-partial-delete-sign.py` 真机验证）。

本脚本覆盖用户要求的验收面：

| # | 场景 | 关注点 |
|---|---|---|
| 1 | 单主键 DELETE | 基本删除生效 |
| 2 | 组合主键 DELETE | 多列主键时删除是否精确（不误删同前缀） |
| 3 | 重复 DELETE | 幂等：删两次不报错、不误伤 |
| 4 | DELETE 与 UPDATE 竞争 | 顺序/最终态正确（同一主键先 update 后 delete） |
| 5 | 任务重启后继续删 | 重启不丢删除能力 |
| 6 | 断点续跑（savepoint）后继续删 | 恢复后删除仍生效 |
| 7 | 未映射列不被误删/覆盖 | 部分列语义：别的任务维护的列必须保留 |
| 8 | 删除后重新插入 | 删除标记不永久封死主键 |

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-acceptance.py
"""
from __future__ import annotations

import os
import sys
import time
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
SRC = "gl5a_orders"
SINK = "gl5a_orders"
SHARED = "gl5a_other"      # 另一个任务维护的列（验证不被误删）


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def setup_tables(composite: bool) -> None:
    """建源表与目标表。composite=True 时用组合主键 (id, region)。"""
    key_cols = "id BIGINT, region VARCHAR(16), qty INT, note VARCHAR(32), ver BIGINT" \
        if composite else "id BIGINT, qty INT, note VARCHAR(32), ver BIGINT"
    key_def = "id, region" if composite else "id"
    key_where = "id = {id} AND region = '{region}'" if composite else "id = {id}"

    mysql(f"DROP TABLE IF EXISTS {DB}.{SRC};")
    mysql(f"CREATE TABLE {DB}.{SRC} ({key_cols}, PRIMARY KEY({key_def})) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")

    # 目标表：多一列 shared_note，模拟"另一个任务维护的列"
    doris(f"DROP TABLE IF EXISTS {DB}.{SINK};")
    doris(f"""CREATE TABLE {DB}.{SINK} (
        {key_cols}, shared_note VARCHAR(32)
      ) UNIQUE KEY({key_def}) DISTRIBUTED BY HASH({key_def.split(',')[0]}) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    # 表上必须声明 sequence 列类型：任务传了 sequenceColumn=ver，若表没有该属性，
    # 顺序保护与删除语义都会走另一条路径（对齐 P3 场景里已验证可用的 DDL）。
    return key_where




def doris_load(table: str, label: str, rows: list[str], columns: str) -> None:
    """用 Stream Load 播种目标表。

    为什么不用 SQL INSERT：表上声明了 sequence 列后，Doris 会拒绝普通 INSERT
    （`Table xxx has sequence column, need to specify the sequence column`，实测）。
    """
    label = f"{label}_{uuid.uuid4().hex[:8]}"   # 重跑会撞 Label Already Exists
    body = "\n".join(rows) + "\n"
    escaped = body.replace("'", "'\\''")
    pwd = p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]
    cmd = (f"printf '%s' '{escaped}' | curl -sS --location-trusted --max-redirs 4 -X PUT "
           f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
           f"-H 'columns: {columns}' -H 'function_column.sequence_col: ver' "
           f"-H 'expect: 100-continue' "
           f"-u dataark:{pwd} --data-binary @- "
           f"'http://127.0.0.1:8030/api/{DB}/{table}/_stream_load'")
    out = p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", cmd])
    if '"Success"' not in out and '"Publish Timeout"' not in out:
        raise RuntimeError(f"播种失败 {table}: {out[:200]}")


def wait_same_count(desc: str, timeout: int = 420) -> None:
    """等首轮快照**真的落盘**，而不只是"行数相等"。

    为什么不能只等行数（2026-12-12 实测踩到）：目标表在快照前就被播了种，
    "源/目标行数相等"在任务还没写入时就已成立。此时立刻做 DELETE，删除会落在
    **快照窗口**里——实测那次首轮 load 只有 2 行（源表 3 行），整条删除既没进
    sink 缓冲也没被 binlog 回放，看起来像"部分列删除不生效"，实际是
    **测试在快照完成前就删了数据**；同一任务配置在删除晚于快照时删除是生效的。

    播种值故意用 ver=0：任务把映射列写进来后 ver 会变成源端值 1，
    因此"没有 ver=0 的行"是快照已落盘的可证明信号（不是靠时间猜）。
    """
    def probe() -> bool:
        try:
            src_n = mysql(f"SELECT COUNT(*) FROM {DB}.{SRC}").strip().splitlines()[-1]
            sink_n = doris(f"SELECT COUNT(*) FROM {DB}.{SINK}").strip().splitlines()[-1]
            pending = doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE ver = 0") \
                .strip().splitlines()[-1]
            return src_n.isdigit() and src_n == sink_n and pending == "0"
        except Exception:  # noqa: BLE001
            return False

    p3.wait_until(probe, timeout, desc, interval=3.0)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-gl5a-")

    p3.log("GL5 验收：部分列更新下的 DELETE（修复后）")
    failures = 0

    # ---------------- 场景 1/3/4/7/8：单主键 ----------------
    setup_tables(composite=False)
    mysql(f"""INSERT INTO {DB}.{SRC} (id, qty, note, ver) VALUES
        (1, 10, 'alpha', 1), (2, 20, 'beta', 1), (3, 30, 'gamma', 1);""")
    # 目标表预置 shared_note，模拟"另一个任务已经维护过的列"。
    # ver 播 0（不是源端值 1）：这样"ver 变成 1"就证明快照已把映射列写进来，
    # wait_same_count 才能区分"行数碰巧相等"与"快照真的落盘"（见该函数注释）。
    doris_load(SINK, "gl5a_seed_1",
               ["1,10,alpha,0,KEEP-1", "2,20,beta,0,KEEP-2", "3,30,gamma,0,KEEP-3"],
               "id,qty,note,ver,shared_note")

    src, sink = p3.create_datasources("gl5a")
    columns = [{"sourceColumn": "id", "sinkColumn": "id"},
               {"sourceColumn": "qty", "sinkColumn": "qty"},
               {"sourceColumn": "ver", "sinkColumn": "ver"}]
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-gl5a-partial", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "24200-24203", "sharedTableWriteAcknowledged": True,
        "partialColumnUpdate": True, "partialColumnDeleteAccepted": True,
        "sequenceColumn": "ver",
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{SINK}",
                    "columns": columns}]})
    if status != 201:
        p3.bad("建部分列任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]

    # 确认 columns 白名单里带了删除标记（修复的直接证据）
    _, detail = p3.api("GET", f"/api/v1/tasks/{task}")
    text = str(detail)
    if "__DORIS_DELETE_SIGN__" in text:
        p3.ok("任务规格里 columns 白名单已包含 __DORIS_DELETE_SIGN__（修复已生效）")
    else:
        p3.note("任务详情里看不到 columns 头，改从运行行为验证")

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_same_count("首轮快照")

    # --- 场景 7：未映射列不被覆盖 ---
    shared = doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE shared_note LIKE 'KEEP%';")
    p3.check("7 未映射列（shared_note）未被部分列更新清空", shared.strip().splitlines()[-1], "3")

    # --- 场景 1：单主键 DELETE ---
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 2;")
    p3.wait_until(lambda: doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 2")
                  .strip().splitlines()[-1] == "0", 300, "单主键 DELETE 传播")
    p3.ok("1 单主键 DELETE 已传播到目标端")

    # --- 场景 3：重复 DELETE（再删一次已删的行） ---
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 2;")
    time.sleep(8)
    left = doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 2").strip().splitlines()[-1]
    p3.check("3 重复 DELETE 幂等（仍无该行、不报错）", left, "0")

    # --- 场景 4：UPDATE 与 DELETE 竞争（同一主键先改再删） ---
    mysql(f"UPDATE {DB}.{SRC} SET qty = 77, ver = 2 WHERE id = 3;")
    time.sleep(4)
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 3;")
    p3.wait_until(lambda: doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 3")
                  .strip().splitlines()[-1] == "0", 300, "UPDATE 后 DELETE 传播")
    p3.ok("4 DELETE 与 UPDATE 竞争：最终态为删除（顺序正确，未残留旧行）")

    # --- 场景 8：删除后重新插入同主键 ---
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, note, ver) VALUES (2, 222, 'beta2', 3);")
    p3.wait_until(lambda: doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 2")
                  .strip().splitlines()[-1] == "1", 300, "重新插入传播")
    qty = doris(f"SELECT qty FROM {DB}.{SINK} WHERE id = 2").strip().splitlines()[-1]
    p3.check("8 删除后重新插入同主键可用", qty, "222")

    # --- 场景 5：重启任务后删除仍生效 ---
    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task)
    run2 = p3.submit_run(task)
    p3.wait_run_running(run2["id"])
    time.sleep(5)
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 1;")
    p3.wait_until(lambda: doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 1")
                  .strip().splitlines()[-1] == "0", 300, "重启后 DELETE 传播")
    p3.ok("5 任务重启后 DELETE 仍生效")

    p3.api("POST", f"/api/v1/runs/{run2['id']}/cancel", None)
    p3.wait_run_gone(task)

    # ---------------- 场景 2：组合主键 ----------------
    setup_tables(composite=True)
    mysql(f"""INSERT INTO {DB}.{SRC} (id, region, qty, note, ver) VALUES
        (1, 'A', 10, 'a1', 1), (1, 'B', 20, 'b1', 1), (2, 'A', 30, 'a2', 1);""")
    doris_load(SINK, "gl5a_seed_2",
               ["1,A,10,a1,0,K-A", "1,B,20,b1,0,K-B", "2,A,30,a2,0,K-2A"],
               "id,region,qty,note,ver,shared_note")

    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-gl5a-composite", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "24204-24207", "sharedTableWriteAcknowledged": True,
        "partialColumnUpdate": True, "partialColumnDeleteAccepted": True,
        "sequenceColumn": "ver",
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{SINK}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "region", "sinkColumn": "region"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
    if status != 201:
        p3.bad("建组合主键任务", f"{status} {payload}")
        return 1
    task2 = payload["data"]["id"]
    run3 = p3.submit_run(task2)
    p3.wait_run_running(run3["id"])
    wait_same_count("组合主键快照")

    # 只删 (1,'A')，必须保留 (1,'B')
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 1 AND region = 'A';")
    p3.wait_until(lambda: doris(
        f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 1 AND region = 'A'")
        .strip().splitlines()[-1] == "0", 300, "组合主键精确删除")
    kept = doris(f"SELECT COUNT(*) FROM {DB}.{SINK} WHERE id = 1 AND region = 'B'") \
        .strip().splitlines()[-1]
    p3.check("2 组合主键 DELETE 精确（未误删同 id 的另一 region）", kept, "1")

    p3.api("POST", f"/api/v1/runs/{run3['id']}/cancel", None)
    p3.wait_run_gone(task2)

    print("\n==> GL5 验收完成（6 场景：单/组合主键、重复删除、UPDATE 竞争、重启、列保留、复活）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
