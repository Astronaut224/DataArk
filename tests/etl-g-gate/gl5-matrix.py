#!/usr/bin/env python3
"""GL5 回归矩阵：部分列/sequence/删除语义的 12 项真机验收。

为什么单独一个脚本：`gl5-acceptance.py` 覆盖"参考 + 自建两个场景"，而决策要求
**新增回归矩阵**全部真实通过才谈解除护栏。矩阵项来自授权原文：

| # | 项 | 关注点 |
|---|---|---|
| 1 | 全列 + sequence：INSERT/UPDATE/DELETE | 基础正确性 |
| 2 | 部分列 + sequence：删除与未映射列保留 | 部分列更新的核心语义 |
| 3 | 组合主键 + 部分列：精确删除 | 不误删同 id 另一 region |
| 4 | 主键变更（UPDATE PK） | Doris 端最终只有新键（旧键必须消失） |
| 5 | 无 sequence 列 | 不依赖 sequence 也能删 |
| 6 | 相同版本 + 乱序事件 | 旧 ver 不覆盖新 ver（sequence 保护） |
| 7 | DELETE 与 UPDATE 竞争 | 最终态为删除，不被迟到 UPDATE 复活 |
| 8 | DELETE 与历史补数竞争 | 补数不复活已删行 |
| 9 | stop(savepoint) → resume 后继续删 | Checkpoint/保存点恢复后删除仍生效 |
| 10 | TM 失效重启后继续删 | 失败重试后删除仍生效（重启策略生效） |
| 11 | 非 ETL 旧任务（部分列、无 sequence） | 旧任务兼容：能删 + 未映射列不被清空 |
| 12 | 不同映射列集合（3 列 vs 4 列） | 本轮根因澄清的复现项：两者都应能删 |

每条独立成败（一个失败不影响其余），最后汇总。判据统一使用"可证明快照已落盘"的标记法：
目标端预置 `ver=0`，任务写入后 ver 变成源端值 —— 避免 `gl5-acceptance.py` 早期那种
"行数碰巧相等就当成同步完成"的假收敛（会让删除落在快照窗口里，误判为删除失效）。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-matrix.py [--only 3,7]
"""
from __future__ import annotations

import os
import subprocess
import sys
import time
import traceback
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
RESULTS: list[tuple[str, bool, str]] = []


# --------------------------------------------------------------------------- 基础设施
def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris_scalar(sql: str) -> str:
    return doris(sql).strip().splitlines()[-1] if doris(sql).strip() else ""


def seeded_load(table: str, rows: list[str], columns: str, seq: str | None = "ver") -> None:
    """目标端播种（Stream Load 直连 FE；宿主机到 BE 会被 307 拦，必须在 FE 容器内发）。"""
    label = f"mx_seed_{uuid.uuid4().hex[:10]}"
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


def setup(composite: bool, seq: bool, with_shared_col: bool) -> tuple[str, str, list[str]]:
    """建源表/目标表，返回 (key_cols, 映射列名列表, 列定义)。"""
    if composite:
        key_cols = "id BIGINT, region VARCHAR(16), qty INT, note VARCHAR(32), ver BIGINT"
        key_def = "id, region"
    else:
        key_cols = "id BIGINT, qty INT, note VARCHAR(32), ver BIGINT"
        key_def = "id"
    shared = ", shared_note VARCHAR(32)" if with_shared_col else ""
    mysql(f"DROP TABLE IF EXISTS {DB}.mx_src;")
    mysql(f"CREATE TABLE {DB}.mx_src ({key_cols}, PRIMARY KEY({key_def})) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.mx_dst;")
    props = "'replication_num'='1','enable_unique_key_merge_on_write'='true'"
    if seq:
        props += ",'function_column.sequence_type'='BIGINT'"
    doris(f"CREATE TABLE {DB}.mx_dst ({key_cols}{shared}) UNIQUE KEY({key_def}) "
          f"DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES({props});")
    return key_cols, key_def, shared


def make_task(name: str, src: str, sink: str, server_id: str, columns: list[tuple[str, str]],
              partial: bool, sequence: str | None, etl: bool = False) -> str:
    body = {
        "name": name, "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": server_id, "sharedTableWriteAcknowledged": True,
        "partialColumnUpdate": partial,
        "partialColumnDeleteAccepted": True if partial else False,
        "etlEnabled": etl,
        "tables": [{"sourceTable": f"{DB}.mx_src", "sinkTable": f"{DB}.mx_dst",
                    "columns": [{"sourceColumn": a, "sinkColumn": b} for a, b in columns]}],
    }
    if sequence:
        body["sequenceColumn"] = sequence
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        raise RuntimeError(f"建任务失败 {name}: {status} {payload}")
    return payload["data"]["id"]


def wait_value(desc: str, sql: str, expected: str, timeout: int = 180) -> None:
    def probe() -> bool:
        try:
            return doris_scalar(sql) == expected
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(probe, timeout, desc, interval=2.0)


def wait_snapshot_done(timeout: int = 180) -> None:
    """可证明"快照已落盘"：预置 ver=0 的行全部被源端值覆盖。"""
    wait_value("首轮快照已落盘（ver 标记被覆盖）",
               f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE ver = 0", "0", timeout)


def wait_cluster_ready(need: int = 2, timeout: int = 240) -> None:
    """等集群恢复到"有足够空闲 slot"再跑下一项。

    为什么必须等（2026-12-12 实测教训）：场景 10 会 kill 一个 TaskManager 做故障注入，
    紧接着的场景 11 若在 TM 还没重新注册时提交，作业会排队/起不来，表现为
    "删除不传播"——看起来像产品缺陷，其实是**上一项把环境打坏了**。
    矩阵要有"每项之间环境干净"的前提，否则结论不可信。
    """
    def probe() -> bool:
        try:
            _, view = p3.api("GET", "/api/v1/engine/capacity")
            return int(view["data"].get("slotsAvailable") or 0) >= need
        except Exception:  # noqa: BLE001
            return False
    try:
        p3.wait_until(probe, timeout, f"集群恢复可用 slot >= {need}", interval=3.0)
    except TimeoutError as exc:
        p3.note(f"集群未恢复到 {need} 个空闲 slot（后续结论需谨慎）：{exc}")


def cancel_all() -> None:
    _, listing = p3.api("GET", "/api/v1/tasks")
    for item in listing["data"]:
        if not item.get("name", "").startswith("mx-"):
            continue
        _, runs = p3.api("GET", f"/api/v1/tasks/{item['id']}/runs")
        for run in runs.get("data", []):
            if run.get("status") in ("RUNNING", "RESTARTING", "QUEUED", "SUBMITTING", "STOPPING"):
                p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)


def scenario(number: str, title: str):
    """装饰器：独立成败，失败也继续跑下一项（矩阵要的是逐项结论）。"""
    def wrap(fn):
        def run() -> None:
            p3.log(f"[{number}] {title}")
            try:
                fn()
                RESULTS.append((f"{number} {title}", True, ""))
            except Exception as exc:  # noqa: BLE001
                RESULTS.append((f"{number} {title}", False, str(exc)[:300]))
                p3.bad(f"{number} {title}", str(exc)[:200])
                traceback.print_exc()
            finally:
                cancel_all()
                # 无论成败，都等集群回到可用状态：矩阵的下一条依赖这个前提
                wait_cluster_ready()
        run.__name__ = fn.__name__
        run.matrix_number = number
        return run
    return wrap


# --------------------------------------------------------------------------- 矩阵项
@scenario("1", "全列 + sequence：INSERT/UPDATE/DELETE")
def full_columns() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1),(3,30,'c',1);")
    seeded_load("mx_dst", ["1,10,a,0", "2,20,b,0", "3,30,c,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx1")
    task = make_task("mx-full", src, sink, "24600-24609",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    p3.ok("1a 首轮快照 3 行落盘")

    mysql(f"UPDATE {DB}.mx_src SET qty = 11, ver = 2 WHERE id = 1;")
    wait_value("1b UPDATE 传播", f"SELECT qty FROM {DB}.mx_dst WHERE id=1", "11")
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 2;")
    wait_value("1c DELETE 传播", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=2", "0")
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (4,40,'d',1);")
    wait_value("1d INSERT 传播", f"SELECT COUNT(*) FROM {DB}.mx_dst", "3")


@scenario("2", "部分列 + sequence：删除生效，未映射列保留")
def partial_columns() -> None:
    setup(composite=False, seq=True, with_shared_col=True)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1),(3,30,'c',1);")
    seeded_load("mx_dst", ["1,10,a,0,K1", "2,20,b,0,K2", "3,30,c,0,K3"], "id,qty,note,ver,shared_note")
    src, sink = p3.create_datasources("mx2")
    task = make_task("mx-partial", src, sink, "24610-24619",
                     [("id", "id"), ("qty", "qty"), ("ver", "ver")],
                     partial=True, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    p3.check("2a 未映射列（shared_note）未被清空",
             doris_scalar(f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE shared_note LIKE 'K%'"), "3")
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 2;")
    wait_value("2b 部分列下 DELETE 传播", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=2", "0")
    mysql(f"UPDATE {DB}.mx_src SET qty = 33, ver = 2 WHERE id = 3;")
    wait_value("2c 部分列下 UPDATE 传播", f"SELECT qty FROM {DB}.mx_dst WHERE id=3", "33")
    p3.check("2d UPDATE 后未映射列仍保留",
             doris_scalar(f"SELECT shared_note FROM {DB}.mx_dst WHERE id=3"), "K3")


@scenario("3", "组合主键 + 部分列：精确删除")
def composite_pk() -> None:
    setup(composite=True, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, region, qty, note, ver) VALUES "
          f"(1,'A',10,'a1',1),(1,'B',20,'b1',1),(2,'A',30,'a2',1);")
    seeded_load("mx_dst", ["1,A,10,a1,0", "1,B,20,b1,0", "2,A,30,a2,0"],
                "id,region,qty,note,ver")
    src, sink = p3.create_datasources("mx3")
    task = make_task("mx-composite", src, sink, "24620-24629",
                     [("id", "id"), ("region", "region"), ("qty", "qty"), ("ver", "ver")],
                     partial=True, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 1 AND region = 'A';")
    wait_value("3a 精确删除 (1,A)", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=1 AND region='A'", "0")
    p3.check("3b 同 id 另一 region 未被误删",
             doris_scalar(f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=1 AND region='B'"), "1")


@scenario("4", "主键变更：旧键消失、新键出现")
def pk_change() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1);")
    seeded_load("mx_dst", ["1,10,a,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx4")
    task = make_task("mx-pkchange", src, sink, "24630-24639",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    # MySQL 里改主键 = DELETE(old) + INSERT(new)；Doris 端必须同步成"只有新键"
    mysql(f"UPDATE {DB}.mx_src SET id = 10, ver = 2 WHERE id = 1;")
    wait_value("4a 新键出现", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=10", "1")
    wait_value("4b 旧键消失（主键变更必须删旧行）", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=1", "0")


@scenario("5", "无 sequence 列：删除仍然生效")
def no_sequence() -> None:
    setup(composite=False, seq=False, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1);")
    src, sink = p3.create_datasources("mx5")
    # 注意：不配 sequenceColumn，但映射必须覆盖全部 4 列 ——
    # 只映射 3 列而不开部分列更新会被平台正确拒绝（未同步列会被覆盖成 NULL）。
    task = make_task("mx-noseq", src, sink, "24640-24649",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence=None)
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_value("5a 快照落盘", f"SELECT COUNT(*) FROM {DB}.mx_dst", "2")
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 1;")
    wait_value("5b 无 sequence 下 DELETE 传播", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=1", "0")


@scenario("6", "相同版本 + 乱序事件：旧 ver 不覆盖新 ver")
def same_and_out_of_order() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',5);")
    seeded_load("mx_dst", ["1,10,a,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx6")
    task = make_task("mx-seq", src, sink, "24650-24659",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    # 相同版本：ver 不变、qty 变（Doris 上 >= 应当接受同版本覆盖）
    mysql(f"UPDATE {DB}.mx_src SET qty = 55 WHERE id = 1;")
    wait_value("6a 同版本更新被接受", f"SELECT qty FROM {DB}.mx_dst WHERE id=1", "55")
    # 乱序：把源端 ver 改小再改值（真实世界里这是"迟到的旧版本事件"）
    mysql(f"UPDATE {DB}.mx_src SET qty = 30, ver = 3 WHERE id = 1;")
    time.sleep(12)
    p3.check("6b 低版本事件未覆盖高版本值（sequence 保护）",
             doris_scalar(f"SELECT qty FROM {DB}.mx_dst WHERE id=1"), "55")


@scenario("7", "DELETE 与 UPDATE 竞争：最终态为删除")
def delete_vs_update() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (3,30,'c',1);")
    seeded_load("mx_dst", ["3,30,c,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx7")
    task = make_task("mx-race", src, sink, "24660-24669",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()
    mysql(f"UPDATE {DB}.mx_src SET qty = 99, ver = 2 WHERE id = 3;")
    time.sleep(3)
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 3;")
    wait_value("7 最终态为删除（未被迟到 UPDATE 复活）",
               f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=3", "0")


@scenario("8", "DELETE 与历史补数竞争：补数不复活已删行")
def delete_vs_backfill() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    rows = ",".join(f"({i}, {i * 10}, 'n{i}', 1)" for i in range(1, 41))
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES {rows};")
    seeded_load("mx_dst", [f"{i},{i * 10},n{i},0" for i in range(1, 41)], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx8")
    task = make_task("mx-backfill", src, sink, "24670-24679",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()

    # 停实时后建补数（有 sequence 时允许并发，这里用"停实时再补"的更稳形态）
    p3.api("POST", f"/api/v1/runs/{run['id']}/stop", None)
    p3.wait_run_gone(task, timeout=300)
    # tableName 必须是**源表**（补数从源端读）：写目标表名会被 400 拒绝（实测）
    body = {"tableName": "mx_src", "mode": "KEY", "rangeColumn": "id", "rangeStart": "1",
            "rangeEnd": "1000", "shardCount": 2, "batchSize": 100, "maxAttempts": 1}  # batchSize 必须 100-100000
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body)
    p3.check("8a 建补数作业", status, 201)
    if status != 201:
        raise RuntimeError(f"建补数作业失败：{status} {str(created)[:300]}")
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/backfills/{job}/start", None)
    time.sleep(2)
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 7;")
    time.sleep(2)

    def done() -> bool:
        _, view = p3.api("GET", f"/api/v1/backfills/{job}")
        return view["data"]["status"] in ("SUCCEEDED", "FAILED", "PARTIAL")
    p3.wait_until(done, 300, "8b 补数作业结束", interval=3.0)
    time.sleep(5)
    p3.check("8c 补数未复活已删行（id=7 不存在）",
             doris_scalar(f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=7"), "0")


@scenario("9", "stop(savepoint) → resume 后删除仍生效")
def stop_and_resume() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1);")
    seeded_load("mx_dst", ["1,10,a,0", "2,20,b,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx9")
    task = make_task("mx-resume", src, sink, "24680-24689",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()

    p3.api("POST", f"/api/v1/runs/{run['id']}/stop", None)

    def has_savepoint() -> str | None:
        _, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
        return view["data"].get("savepointPath")
    savepoint = p3.wait_until(has_savepoint, 300, "9a 保存点已生成", interval=3.0)
    p3.check("9a 停止后拿到保存点路径", bool(savepoint), True)
    p3.wait_run_gone(task, timeout=300)

    status, payload = p3.api("POST", f"/api/v1/tasks/{task}/resume", {"savepointPath": savepoint})
    p3.check("9b 从保存点恢复", status, 201)
    run2 = payload["data"]
    p3.wait_run_running(run2["id"])
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 2;")
    wait_value("9c 恢复后 DELETE 仍生效", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=2", "0")


@scenario("10", "TM 失效重启后继续删（失败重试）")
def tm_failure_retry() -> None:
    setup(composite=False, seq=True, with_shared_col=False)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1),(3,30,'c',1);")
    seeded_load("mx_dst", ["1,10,a,0", "2,20,b,0", "3,30,c,0"], "id,qty,note,ver")
    src, sink = p3.create_datasources("mx10")
    task = make_task("mx-tmkill", src, sink, "24690-24699",
                     [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")],
                     partial=False, sequence="ver")
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_snapshot_done()

    victim = "dataark-loop-taskmanager-1"
    p3.log(f"注入故障：docker kill {victim}（模拟 TM 进程死亡）")
    subprocess.run(["docker", "kill", victim], capture_output=True, text=True, timeout=60)
    try:
        # 先确认"作业真的回到 RUNNING"再删：否则测到的是"故障期删除丢了"，
        # 与"删除通道是否可靠"是两件事，混在一起会得出错误结论（第一版矩阵就这么误报过）。
        deadline = time.time() + 300
        state = ""
        while time.time() < deadline:
            _, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
            state = view["data"]["status"]
            if state == "RUNNING":
                break
            time.sleep(5)
        p3.check("10a 故障后作业被重启策略拉回 RUNNING", state, "RUNNING")
        if state != "RUNNING":
            raise RuntimeError(f"作业未恢复（最后状态 {state}），无法判断删除语义")

        # 恢复后先做一次"存活探针"：插入一行并确认它到达目标端。
        # 为什么必须这样（2026-12-12 实测）：故障恢复后作业要从 checkpoint 回放 binlog，
        # 期间平台状态已是 RUNNING 但**还没有追平**；此时立刻删除，
        # 删除会在回放队列里排队，看起来像"删不掉"（等 5 分钟以上才生效，上一轮就这样误报）。
        mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (9, 90, 'probe', 1);")
        wait_value("10b 恢复后作业已追平（存活探针到达目标端）",
                   f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=9", "1", timeout=600)

        mysql(f"DELETE FROM {DB}.mx_src WHERE id = 2;")
        wait_value("10c TM 故障恢复后 DELETE 仍生效",
                   f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=2", "0", timeout=600)
    finally:
        subprocess.run(["docker", "start", victim], capture_output=True, text=True, timeout=120)


@scenario("11", "非 ETL 旧任务兼容（部分列 + 无 sequence）")
def legacy_task() -> None:
    setup(composite=False, seq=False, with_shared_col=True)
    mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1);")
    seeded_load("mx_dst", ["1,10,a,1,KEEP1", "2,20,b,1,KEEP2"], "id,qty,note,ver,shared_note", seq=None)
    src, sink = p3.create_datasources("mx11")
    task = make_task("mx-legacy", src, sink, "24700-24709",
                     [("id", "id"), ("qty", "qty")],
                     partial=True, sequence=None, etl=False)
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    wait_value("11a 快照落盘（qty 被写入）",
               f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE qty IS NOT NULL", "2")
    p3.check("11b 未映射列保留（旧任务兼容）",
             doris_scalar(f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE shared_note LIKE 'KEEP%'"), "2")
    mysql(f"DELETE FROM {DB}.mx_src WHERE id = 1;")
    wait_value("11c 旧任务（无 sequence）DELETE 传播", f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=1", "0")


@scenario("12", "不同映射列集合（3 列 vs 4 列）都能删")
def different_column_sets() -> None:
    results: list[str] = []
    # 注意：只能映射源表真实存在的列。`shared_note` 只存在于目标端，映射它会让作业
    # 在运行期因为"源端没有该列"而失败（第一版矩阵就因此误报过一次）。
    for tag, columns in (("3", [("id", "id"), ("qty", "qty"), ("ver", "ver")]),
                         ("5", [("id", "id"), ("qty", "qty"), ("note", "note"), ("ver", "ver")])):
        setup(composite=False, seq=True, with_shared_col=True)
        mysql(f"INSERT INTO {DB}.mx_src (id, qty, note, ver) VALUES (1,10,'a',1),(2,20,'b',1);")
        seed_cols = ",".join(sink for _, sink in columns)
        if tag == "3":
            seeded_load("mx_dst", ["1,10,a,0,K1", "2,20,b,0,K2"], "id,qty,note,ver,shared_note")
        else:
            seeded_load("mx_dst", ["1,10,a,0,K1", "2,20,b,0,K2"], "id,qty,note,ver,shared_note")
        src, sink = p3.create_datasources(f"mx12{tag}")
        server = "24710-24719" if tag == "3" else "24720-24729"
        task = make_task(f"mx-cols{tag}", src, sink, server,
                         columns, partial=True, sequence="ver")
        run = p3.submit_run(task)
        p3.wait_run_running(run["id"])
        wait_snapshot_done()
        mysql(f"DELETE FROM {DB}.mx_src WHERE id = 2;")
        wait_value(f"12 映射 {tag} 列的 DELETE 传播",
                   f"SELECT COUNT(*) FROM {DB}.mx_dst WHERE id=2", "0")
        p3.ok(f"12 映射 {tag} 列：删除生效（seed_cols={seed_cols}）")
        results.append(tag)
        cancel_all()


def main() -> int:
    only = os.environ.get("MATRIX_ONLY")
    only = set(only.split(",")) if only else None
    p3.SECRETS = p3.load_secrets()
    p3.login()
    # 上一套 g-gate 场景（gl1/gl2/gl5）会留下 g- 任务并占着 slot；矩阵只看 mx-，
    # 不先清掉它们会让后续任务因 slot 不足排队，表现成“功能失败”。
    p3.cleanup_previous(prefix="g-")
    cancel_all()
    # 清掉上轮同名任务，避免 server-id 段冲突与残留 slot 占用
    _, listing = p3.api("GET", "/api/v1/tasks")
    for item in listing["data"]:
        if item.get("name", "").startswith("mx-"):
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")
            p3.note(f"清理上轮任务 {item['name']}")

    scenarios = [full_columns, partial_columns, composite_pk, pk_change, no_sequence,
                 same_and_out_of_order, delete_vs_update, delete_vs_backfill,
                 stop_and_resume, tm_failure_retry, legacy_task, different_column_sets]
    for fn in scenarios:
        if only and fn.matrix_number not in only:
            continue
        fn()

    print("\n===== GL5 回归矩阵汇总 =====")
    passed = sum(1 for _, ok, _ in RESULTS if ok)
    for name, ok, err in RESULTS:
        mark = "PASS" if ok else "FAIL"
        print(f"  [{mark}] {name}" + (f" —— {err}" if err else ""))
    print(f"\n合计：{passed}/{len(RESULTS)} 通过")
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
