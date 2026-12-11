#!/usr/bin/env python3
"""GL5 可行性实验：Doris 唯一键表到底有哪几种"真的能删行"的通道？

背景：实测确认 `partial_columns=true` 的 Stream Load **不会**传播 DELETE（源端删了、目标端永久留着，
且不报错）。要修就得另开删除通道。但"另开通道"的成本差别很大：
- 若 `DELETE FROM ... WHERE` 在 MoW 唯一键表上可用 → 平台已有 JDBC 通道，改动小；
- 若只能靠 Stream Load `merge_type: DELETE` → 需要新写一套 load 逻辑。

所以先花一次实验把机制问清楚，再谈要不要立项——**这是实验，不是功能实现**。

做三组对照（每组独立表，互不干扰）：
  ① Stream Load 正常写入 3 行 → 用 `merge_type: DELETE` 再导一行同主键 → 该行应消失；
  ② Stream Load 正常写入 3 行 → `DELETE FROM t WHERE id=?` → 该行应消失；
  ③ 对照：`partial_columns:true` 的正常 Stream Load 不改数量（确认它确实"只更新不带删"）。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-delete-channel.py
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = "gl5_verify"
DORIS_USER = "dataark"
COLUMNS = "id,qty,note"


def doris_sql(sql: str) -> str:
    """在 FE 容器内执行 SQL（免密 root）。"""
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c",
                   f"mysql -h127.0.0.1 -P9030 -uroot -N -e {p3_shell_quote(sql)}"])


def p3_shell_quote(text: str) -> str:
    return "'" + text.replace("'", "'\\''") + "'"


def http_load(table: str, label: str, rows: str, extra_headers: dict[str, str]) -> str:
    """容器内 curl 发 Stream Load（--location-trusted 必需：307 会跳到 BE 内网地址）。"""
    headers = " ".join(f"-H '{k}: {v}'" for k, v in extra_headers.items())
    escaped = rows.replace("'", "'\\''")
    command = (
        f"printf '%s' '{escaped}' | "
        f"curl -sS --location-trusted --max-redirs 4 -X PUT "
        f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
        f"-H 'columns: {COLUMNS}' -H 'expect: 100-continue' {headers} "
        f"-u {DORIS_USER}:{p3.SECRETS['DATAARK_LOOP_DORIS_PASSWORD']} --data-binary @- "
        f"'http://127.0.0.1:8030/api/{DB}/{table}/_stream_load'"
    )
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", command], timeout=120)


def create_table(table: str) -> None:
    doris_sql(f"""
        DROP TABLE IF EXISTS {DB}.{table};
        CREATE TABLE {DB}.{table} (
          id BIGINT, qty INT, note VARCHAR(32)
        ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
        PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
        """)


def count(table: str) -> int:
    raw = doris_sql(f"SELECT COUNT(*) FROM {DB}.{table};").strip()
    return int(raw or 0)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()

    p3.log("GL5 可行性：Doris 唯一键表（MoW）有哪些真能删行的通道")
    doris_sql(f"CREATE DATABASE IF NOT EXISTS {DB};")

    seed = "1,10,alpha\n2,20,beta\n3,30,gamma\n"

    # ---------- ① Stream Load merge_type=DELETE ----------
    print("\n    ① merge_type: DELETE")
    create_table("t_merge_delete")
    body = http_load("t_merge_delete", "gl5_seed_1", seed, {})
    first_ok = "Success" in body
    print(f"      首次导入：{'Success' if first_ok else body[:120]}")
    p3.check("① 首次写入 3 行", count("t_merge_delete"), 3)

    body = http_load("t_merge_delete", "gl5_del_1", "2,20,beta\n",
                     {"merge_type": "DELETE"})
    ok = '"Success"' in body or '"Publish Timeout"' in body
    print(f"      删除导入：{'Status=Success' if ok else body[:200]}")
    rows = count("t_merge_delete")
    if ok and rows == 2:
        p3.ok("① merge_type:DELETE 可用 —— 导一行同主键即可删掉该行（通道可行）")
    else:
        p3.bad("① merge_type:DELETE 结果", f"HTTP 响应={body[:160]!r}，剩余行数={rows}（期望 2）")

    # ---------- ② DELETE FROM ... WHERE ----------
    print("\n    ② DELETE FROM ... WHERE")
    create_table("t_sql_delete")
    body = http_load("t_sql_delete", "gl5_seed_2", seed, {})
    p3.check("② 首次写入 3 行", count("t_sql_delete"), 3)
    try:
        doris_sql("DELETE FROM gl5_verify.t_sql_delete WHERE id = 2;")
        rows = count("t_sql_delete")
        if rows == 2:
            p3.ok("② DELETE FROM ... WHERE 可用 —— 平台已有 JDBC 通道，改动面最小")
        else:
            p3.bad("② DELETE FROM 后行数", f"{rows}（期望 2）")
    except Exception as e:  # noqa: BLE001
        p3.bad("② DELETE FROM 语法不可用", str(e)[:200])

    # ---------- ③ 对照：partial_columns 不传播删除 ----------
    print("\n    ③ 对照：partial_columns:true 的写入")
    create_table("t_partial")
    body = http_load("t_partial", "gl5_seed_3", seed, {})
    p3.check("③ 首次写入 3 行", count("t_partial"), 3)
    # 只更新 qty 列（不减行）：行数应保持 3
    body = http_load("t_partial", "gl5_upd_3", "2,999,beta\n", {"partial_columns": "true"})
    p3.check("③ partial_columns 更新后行数不变", count("t_partial"), 3)
    qty = doris_sql("SELECT qty FROM gl5_verify.t_partial WHERE id = 2;").strip()
    if qty == "999":
        p3.ok("③ partial_columns 确实能更新指定列（只是**不带删除语义**，与 GL5 结论一致）")
    else:
        p3.bad("③ partial_columns 更新未生效", f"qty={qty}")

    print("\n==> 结论用于 GL5 立项评估（本次不实现功能）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
