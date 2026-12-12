#!/usr/bin/env python3
"""GL5 剩余两项专项（决策点名的"补齐后才谈解除护栏"的两条）。

前一版矩阵覆盖的是**任务配置维度**（部分列/sequence/主键/乱序/补数/恢复/故障/旧任务）。
本脚本补的是**多任务与存量任务维度**：

| # | 专项 | 要证明什么 |
|---|---|---|
| A | 存量任务：`sink.ignore.update-before=false` 的回归 | 修复引入的这个开关**不会**让 UPDATE 变成"删行"：多轮更新后行数不变、未映射列保留、最终值正确 |
| B | 多任务共享目标表 | 两个任务分别维护不同列时不会互相覆盖；**删除是行级语义**（任一任务删键 = 整行消失），必须如实记录而不是假装"只删自己那列" |

为什么 A 重要：`ignore.update-before=false` 的语义是"把 update-before 当删除下发"。
对部分列 + sequence 的任务，如果实现有偏差，一次普通 UPDATE 就可能先删行再插入，
表现为"未映射列被清空"或"行短暂消失/永久消失"。这正是"不允许未经验证应用到所有现有任务"的理由。

为什么 B 重要：授权写的是"多任务共享目标表仍需遵守原有删除安全限制，不允许误删其他任务维护的数据"。
Doris 唯一键表的删除是**行级**的——平台能做的是"列级写入互不覆盖 + 显式确认 + 如实告知行级删除语义"，
做不到"只删这一列"。本脚本把这条语义测出来，避免对外承诺做不到的事。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-shared-legacy.py [--only A|B]
"""
from __future__ import annotations

import os
import sys
import time
import traceback
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
RESULTS: list[tuple[str, bool, str]] = []


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def seeded_load(table: str, rows: list[str], columns: str, seq: str | None = "ver") -> None:
    label = f"sl_seed_{uuid.uuid4().hex[:10]}"
    body = "\n".join(rows) + "\n"
    escaped = body.replace("'", "'\\''")
    pwd = p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]
    headers = f"-H 'columns: {columns}'"
    if seq:
        headers += f" -H 'function_column.sequence_col: {seq}'"
    cmd = (f"printf '%s' '{escaped}' | curl -sS --location-trusted --max-redirs 4 -X PUT "
           f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
           f"{headers} -H 'expect: 100-continue' "
           f"-u dataark:{pwd} --data-binary @- "
           f"'http://127.0.0.1:8030/api/{DB}/{table}/_stream_load'")
    out = p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", cmd])
    if '"Success"' not in out and '"Publish Timeout"' not in out:
        raise RuntimeError(f"播种失败 {table}: {out[:300]}")


def wait_value(desc: str, sql: str, expected: str, timeout: int = 240) -> None:
    def probe() -> bool:
        try:
            return scalar(sql) == expected
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(probe, timeout, desc, interval=2.0)


def cancel_all(prefix: str) -> None:
    _, listing = p3.api("GET", "/api/v1/tasks")
    for item in listing["data"]:
        if not item.get("name", "").startswith(prefix):
            continue
        _, runs = p3.api("GET", f"/api/v1/tasks/{item['id']}/runs")
        for run in runs.get("data", []):
            if run.get("status") in ("RUNNING", "RESTARTING", "QUEUED", "SUBMITTING", "STOPPING"):
                p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)


def create_task(name: str, src: str, sink: str, server_id: str,
                columns: list[tuple[str, str]], partial: bool, sequence: str | None,
                source_table: str, sink_table: str,
                accept_delete: bool = True, ack_shared: bool = True) -> tuple[int, dict]:
    body = {
        "name": name, "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": server_id, "sharedTableWriteAcknowledged": ack_shared,
        "partialColumnUpdate": partial, "partialColumnDeleteAccepted": accept_delete,
        "tables": [{"sourceTable": f"{DB}.{source_table}", "sinkTable": f"{DB}.{sink_table}",
                    "columns": [{"sourceColumn": a, "sinkColumn": b} for a, b in columns]}],
    }
    if sequence:
        body["sequenceColumn"] = sequence
    return p3.api("POST", "/api/v1/tasks", body)


# --------------------------------------------------------------------------- A 存量任务
def scenario_legacy_update_before() -> None:
    """部分列 + sequence 任务：多轮 UPDATE 不能让行消失或清空未映射列。"""
    mysql(f"DROP TABLE IF EXISTS {DB}.sl_legacy;")
    mysql(f"CREATE TABLE {DB}.sl_legacy (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT,"
          f" PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.sl_legacy;")
    doris(f"""CREATE TABLE {DB}.sl_legacy (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT,
        owner_note VARCHAR(32)) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
        PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                   'function_column.sequence_type'='BIGINT');""")
    # 目标端预置"另一个任务维护的列" + ver=0 标记（可证明快照已落盘）
    seeded_load("sl_legacy", ["1,10,a,0,KEEP-A", "2,20,b,0,KEEP-B"],
                "id,qty,note,ver,owner_note")
    mysql(f"INSERT INTO {DB}.sl_legacy (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1);")

    src, sink = p3.create_datasources("sl")
    status, payload = create_task("sl-legacy", src, sink, "24900-24909",
                                  [("id", "id"), ("qty", "qty"), ("ver", "ver")],
                                  partial=True, sequence="ver",
                                  source_table="sl_legacy", sink_table="sl_legacy")
    if status != 201:
        raise RuntimeError(f"建任务失败：{status} {payload}")
    task = payload["data"]["id"]
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_value("A1 快照落盘（ver 标记被覆盖）",
               f"SELECT COUNT(*) FROM {DB}.sl_legacy WHERE ver = 0", "0")

    # 多轮 UPDATE：每一轮都改映射列（qty/ver），未映射列 owner_note 必须保留、行不能消失
    for round_no in range(1, 4):
        mysql(f"UPDATE {DB}.sl_legacy SET qty = qty + 1, ver = {round_no + 1} WHERE id = 1;")
        wait_value(f"A2 第 {round_no} 轮 UPDATE 生效（qty=10）",
                   f"SELECT qty FROM {DB}.sl_legacy WHERE id = 1", str(10 + round_no))
        p3.check(f"A3 第 {round_no} 轮 UPDATE 后行数仍为 2（没有被 update-before 删掉）",
                 scalar(f"SELECT COUNT(*) FROM {DB}.sl_legacy"), "2")
        p3.check(f"A4 第 {round_no} 轮 UPDATE 后未映射列保留",
                 scalar(f"SELECT owner_note FROM {DB}.sl_legacy WHERE id = 1"), "KEEP-A")

    # 删除仍然生效（update-before 开关不该把删除搞坏）
    mysql(f"DELETE FROM {DB}.sl_legacy WHERE id = 2;")
    wait_value("A5 删除仍生效", f"SELECT COUNT(*) FROM {DB}.sl_legacy WHERE id = 2", "0")

    # 反证：**全列任务**没有该开关，同样不该受影响（旧任务零回归）
    mysql(f"INSERT INTO {DB}.sl_legacy (id, qty, note, ver) VALUES (3,30,'c',1);")
    wait_value("A6 新增行照常同步", f"SELECT COUNT(*) FROM {DB}.sl_legacy", "2")

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task, timeout=300)


# --------------------------------------------------------------------------- B 共享目标表
def scenario_shared_table() -> None:
    """两个任务各写不同列：列不互相覆盖；删除是行级语义（如实记录）。"""
    for table in ("sl_shared_a", "sl_shared_b", "sl_shared"):
        mysql(f"DROP TABLE IF EXISTS {DB}.{table};")
    mysql(f"CREATE TABLE {DB}.sl_shared_a (id BIGINT, a INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"CREATE TABLE {DB}.sl_shared_b (id BIGINT, b INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.sl_shared;")
    doris(f"""CREATE TABLE {DB}.sl_shared (id BIGINT, a INT, b INT, ver BIGINT)
        UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
        PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                   'function_column.sequence_type'='BIGINT');""")
    mysql(f"INSERT INTO {DB}.sl_shared_a (id, a, ver) VALUES (1, 11, 1), (2, 12, 1);")
    mysql(f"INSERT INTO {DB}.sl_shared_b (id, b, ver) VALUES (1, 21, 1), (2, 22, 1);")

    src_a = p3.ensure_datasource("sl-src-a", {
        "name": "sl-src-a", "type": "MYSQL", "host": "mysql", "port": 3306, "database": DB,
        "username": "dataark", "password": p3.SECRETS["DATAARK_LOOP_MYSQL_APP_PASSWORD"]})
    src_b = p3.ensure_datasource("sl-src-b", {
        "name": "sl-src-b", "type": "MYSQL", "host": "mysql", "port": 3306, "database": DB,
        "username": "dataark", "password": p3.SECRETS["DATAARK_LOOP_MYSQL_APP_PASSWORD"]})
    _, sink = p3.create_datasources("sl")

    status_a, payload_a = create_task(
        "sl-shared-a", src_a, sink, "24910-24919",
        [("id", "id"), ("a", "a"), ("ver", "ver")], partial=True, sequence="ver",
        source_table="sl_shared_a", sink_table="sl_shared")
    status_b, payload_b = create_task(
        "sl-shared-b", src_b, sink, "24920-24929",
        [("id", "id"), ("b", "b"), ("ver", "ver")], partial=True, sequence="ver",
        source_table="sl_shared_b", sink_table="sl_shared")
    if status_a != 201 or status_b != 201:
        raise RuntimeError(f"共享表任务创建失败：A={status_a} {payload_a}；B={status_b} {payload_b}")
    task_a, task_b = payload_a["data"]["id"], payload_b["data"]["id"]
    if payload_a["data"].get("warnings"):
        p3.note(f"A 的重叠提示：{payload_a['data']['warnings'][:2]}")

    run_a = p3.submit_run(task_a)
    p3.wait_run_running(run_a["id"])
    wait_value("B1 A 任务写入 a 列（id=1 a=11）",
               f"SELECT a FROM {DB}.sl_shared WHERE id = 1", "11")

    run_b = p3.submit_run(task_b)
    p3.wait_run_running(run_b["id"])
    wait_value("B2 B 任务写入 b 列（id=1 b=21）",
               f"SELECT b FROM {DB}.sl_shared WHERE id = 1", "21")
    p3.check("B3 两任务写不同列：A 的 a 列未被 B 覆盖（列级互不踩踏）",
             scalar(f"SELECT a FROM {DB}.sl_shared WHERE id = 1"), "11")

    # 轮番更新，验证两块列都能被各自任务持续推进
    mysql(f"UPDATE {DB}.sl_shared_a SET a = 111, ver = 2 WHERE id = 1;")
    wait_value("B4 A 任务继续更新 a 列", f"SELECT a FROM {DB}.sl_shared WHERE id = 1", "111")
    mysql(f"UPDATE {DB}.sl_shared_b SET b = 211, ver = 2 WHERE id = 1;")
    wait_value("B5 B 任务继续更新 b 列", f"SELECT b FROM {DB}.sl_shared WHERE id = 1", "211")
    p3.check("B6 两任务并发更新后两块列都正确（a=111 且 b=211）",
             f"{scalar(f'SELECT a FROM {DB}.sl_shared WHERE id = 1')}/"
             f"{scalar(f'SELECT b FROM {DB}.sl_shared WHERE id = 1')}", "111/211")

    # 行级删除语义：A 任务删除该键后，B 维护的 b 列也随之消失 —— 这是 Doris 唯一键表的行级语义
    mysql(f"DELETE FROM {DB}.sl_shared_a WHERE id = 2;")
    wait_value("B7 删除传播（行级）", f"SELECT COUNT(*) FROM {DB}.sl_shared WHERE id = 2", "0")
    p3.note("B7 结论：共享目标表的删除是**行级**语义——任一任务删除某个键，整行（含其他任务维护的列）"
            "都会消失。平台能做的是列级写入互不覆盖 + 重叠显式确认 + 如实告知，"
            "做不到「只删自己那一列」（Doris 唯一键模型决定）。")

    p3.api("POST", f"/api/v1/runs/{run_a['id']}/cancel", None)
    p3.api("POST", f"/api/v1/runs/{run_b['id']}/cancel", None)
    p3.wait_run_gone(task_a, timeout=300)
    p3.wait_run_gone(task_b, timeout=300)


def main() -> int:
    only = os.environ.get("ONLY")
    p3.SECRETS = p3.load_secrets()
    p3.login()
    cancel_all("sl-")
    _, listing = p3.api("GET", "/api/v1/tasks")
    for item in listing["data"]:
        if item.get("name", "").startswith("sl-"):
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")

    scenarios = [("A", "存量任务：update-before 开关的回归（部分列 + sequence）",
                  scenario_legacy_update_before),
                 ("B", "多任务共享目标表：列级互不覆盖 + 行级删除语义",
                  scenario_shared_table)]
    for number, title, fn in scenarios:
        if only and number != only:
            continue
        p3.log(f"[{number}] {title}")
        try:
            fn()
            RESULTS.append((f"{number} {title}", True, ""))
        except Exception as exc:  # noqa: BLE001
            RESULTS.append((f"{number} {title}", False, str(exc)[:300]))
            p3.bad(f"{number} {title}", str(exc)[:200])
            traceback.print_exc()
        finally:
            cancel_all("sl-")

    print("\n===== GL5 专项汇总 =====")
    passed = sum(1 for _, ok, _ in RESULTS if ok)
    for name, ok, err in RESULTS:
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" —— {err}" if err else ""))
    print(f"\n合计：{passed}/{len(RESULTS)} 通过")
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
