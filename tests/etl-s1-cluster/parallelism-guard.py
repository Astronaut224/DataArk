#!/usr/bin/env python3
"""并行度护栏的真机验收：保存时拦截 + 提交时拦截（覆盖历史任务）。

背景：2026-12-12 实测——并行度 > 1 时快照正常、增量断供（静默丢数据，5 组对照见
`tests/etl-g-gate/parallelism-matrix.py`）。平台因此加了两道护栏：

1. **保存时**（`TaskService.validate`）：新建/修改任务时拒绝 `parallelism > max-sync-parallelism`；
2. **提交时**（`TaskRunService.launchInternal`）：拒绝已存在的历史任务（它们建任务时还没这条校验）。

本脚本验证两道都在，并验证"并行度 1 仍然能正常同步"（护栏不能把正常配置一起拦掉）。

关于"历史任务"怎么造：先把阈值临时放到 2 建出 p=2 的任务，再把阈值恢复成 1 重新提交 ——
这正是真实升级场景（任务先存在、护栏后上线）。脚本用环境变量 PARALLELISM_LIMIT 读取当前阈值，
若当前不是 1 则跳过"提交时拦截"这一段并明确说明（避免假通过）。

用法：
  # 阈值=1（默认，验证两道护栏）
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/parallelism-guard.py
  # 先把任务造出来（阈值=2 时运行一次，只做"造历史任务"部分）
  PARALLELISM_LIMIT=2 MODE=prepare PYTHONUTF8=1 python3 tests/etl-s1-cluster/parallelism-guard.py
"""
from __future__ import annotations

import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def scalar(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def tables(suffix: str) -> None:
    mysql(f"DROP TABLE IF EXISTS {DB}.pg_src{suffix};")
    mysql(f"CREATE TABLE {DB}.pg_src{suffix} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.pg_src{suffix} (id,qty,ver) VALUES (1,10,1);")
    doris(f"DROP TABLE IF EXISTS {DB}.pg_dst{suffix};")
    doris(f"""CREATE TABLE {DB}.pg_dst{suffix} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")


def body(name: str, suffix: str, src: str, sink: str, parallelism: int, server_id: str) -> dict:
    return {"name": name, "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": server_id, "sequenceColumn": "ver", "parallelism": parallelism,
            "tables": [{"sourceTable": f"{DB}.pg_src{suffix}", "sinkTable": f"{DB}.pg_dst{suffix}",
                        "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                    {"sourceColumn": "qty", "sinkColumn": "qty"},
                                    {"sourceColumn": "ver", "sinkColumn": "ver"}]}]}


def main() -> int:
    limit = int(os.environ.get("PARALLELISM_LIMIT", "1"))
    mode = os.environ.get("MODE", "verify")
    p3.SECRETS = p3.load_secrets()
    p3.login()

    src, sink = p3.create_datasources("pg")

    if mode == "prepare":
        # 在阈值放宽时造一个 p=2 的"历史任务"，供随后恢复阈值后验证提交时拦截
        tables("legacy")
        status, payload = p3.api("POST", "/api/v1/tasks",
                                 body("pg-legacy", "legacy", src, sink, 2, "25910-25919"))
        p3.check(f"阈值={limit} 时允许建 p=2 任务（用于制造历史任务）", status, 201)
        if status == 201:
            print("LEGACY_TASK=" + payload["data"]["id"])
        return 0 if status == 201 else 1

    # ---- 1. 保存时拦截
    tables("save")
    status, payload = p3.api("POST", "/api/v1/tasks",
                             body("pg-save", "save", src, sink, 2, "25920-25929"))
    message = payload.get("message") or ""
    p3.check("1 保存时拒绝 parallelism=2（400）", status, 400)
    p3.check("2 文案说明真实后果（快照能写、之后增量不再同步）",
             ("增量" in message) and ("快照" in message), True)
    p3.note(f"保存拒绝文案：{message[:200]}")

    # ---- 3. 并行度 1 仍可正常建 + 同步（护栏不能误伤）
    tables("ok")
    status, payload = p3.api("POST", "/api/v1/tasks",
                             body("pg-ok", "ok", src, sink, 1, "25930-25939"))
    p3.check("3 并行度 1 仍可保存", status, 201)
    task_ok = payload["data"]["id"] if status == 201 else None
    if task_ok:
        run = p3.submit_run(task_ok)
        p3.wait_run_running(run["id"], timeout=420)
        p3.wait_until(lambda: scalar(f"SELECT COUNT(*) FROM {DB}.pg_dstok") == "1",
                      300, "3a 快照落盘", interval=3.0)
        mysql(f"INSERT INTO {DB}.pg_srcok (id,qty,ver) VALUES (2,20,1);")
        p3.wait_until(lambda: scalar(f"SELECT COUNT(*) FROM {DB}.pg_dstok") == "2",
                      180, "3b 并行度 1 的增量可达", interval=5.0)
        p3.ok("并行度 1 的增量同步正常（护栏没有误伤正确配置）")
        p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
        p3.wait_run_gone(task_ok, timeout=300)
        p3.api("DELETE", f"/api/v1/tasks/{task_ok}")

    # ---- 4. 提交时拦截历史任务
    legacy = os.environ.get("LEGACY_TASK")
    if not legacy:
        _, listing = p3.api("GET", "/api/v1/tasks")
        for item in listing["data"]:
            if item.get("name") == "pg-legacy":
                legacy = item["id"]
                break
    if limit != 1:
        p3.note(f"当前阈值={limit}（不是 1），跳过提交时拦截验证——避免假通过")
    elif not legacy:
        p3.note("没有找到历史 p=2 任务（先以 PARALLELISM_LIMIT=2 MODE=prepare 造一个）")
    else:
        status, payload = p3.api("POST", f"/api/v1/tasks/{legacy}/submit", {})
        message = payload.get("message") or ""
        p3.check("4 历史 p=2 任务在提交时被拦（409）", status, 409)
        p3.check("5 提交拒绝文案给出下一步（改为 1 / 拆任务）",
                 ("并行度" in message) and ("1" in message), True)
        p3.note(f"提交拒绝文案：{message[:200]}")
        p3.api("DELETE", f"/api/v1/tasks/{legacy}")

    print(f"\n==> 并行度护栏验收完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
