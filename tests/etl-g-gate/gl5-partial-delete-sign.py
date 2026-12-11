#!/usr/bin/env python3
"""GL5 机制验证：**部分列更新 + 删除标记列**能否同时成立（决定修法选择）。

背景（已由 A/B 定位）：`partial_columns=true` 时 DELETE 静默失效。
原因是 Stream Load 的 `columns:` 头是**白名单**——Flink CDC 的 Doris sink 会把删除写进
`__DORIS_DELETE_SIGN__`，但该列不在 columns 列表里就被丢弃，于是"删"变成了"什么都没做"。

所以修法候选是：**把 `__DORIS_DELETE_SIGN__` 加进 columns 头**，让部分列更新也能带删除语义。
在写代码前，先用真机 Stream Load 把这个机制验证清楚（这是实验，不是实现）。

三组对照（每组独立表，`UNIQUE KEY(id)` + MoW）：

  ① 普通部分列更新（不带删除标记）→ 只改指定列、行数不变；
  ② 部分列更新 + `__DORIS_DELETE_SIGN__=1` → **该行消失**；
  ③ 删除后再插回同主键 → 行能回来（验证删除标记不会"永久封死"主键）。

另外验证：删除标记列在**建表时**怎么声明（Doris 要求 `hidden` 列还是普通列），
以及不带该列的老表上做同样操作会是什么表现（这决定改造是否需要 DDL）。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-partial-delete-sign.py
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = "gl5_sign"
DORIS_USER = "dataark"
SIGN = "__DORIS_DELETE_SIGN__"


def doris_sql(sql: str) -> str:
    quoted = "'" + sql.replace("'", "'\\''") + "'"
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c",
                   f"mysql -h127.0.0.1 -P9030 -uroot -N -e {quoted}"])


def stream_load(table: str, label: str, body: str, columns: str,
                partial: bool) -> str:
    headers = (f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
               f"-H 'columns: {columns}' -H 'expect: 100-continue' ")
    if partial:
        headers += "-H 'partial_columns: true' "
    escaped = body.replace("'", "'\\''")
    command = (f"printf '%s' '{escaped}' | curl -sS --location-trusted --max-redirs 4 "
               f"-X PUT {headers} -u {DORIS_USER}:{p3.SECRETS['DATAARK_LOOP_DORIS_PASSWORD']} "
               f"--data-binary @- 'http://127.0.0.1:8030/api/{DB}/{table}/_stream_load'")
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", command], timeout=180)


def count(table: str) -> int:
    raw = doris_sql(f"SELECT COUNT(*) FROM {DB}.{table};").strip()
    try:
        return int(raw.splitlines()[-1])
    except (ValueError, IndexError):
        return -1


def make_table(table: str, with_sign: bool) -> None:
    """建 MoW 唯一键表；with_sign=True 时带删除标记列（Doris 要求 hidden 列）。"""
    sign_col = f", {SIGN} BOOLEAN DEFAULT 'false'" if with_sign else ""
    doris_sql(f"""
        DROP TABLE IF EXISTS {DB}.{table};
        CREATE TABLE {DB}.{table} (
          id BIGINT, qty INT, note VARCHAR(32){sign_col}
        ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
        PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
        """)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.log("GL5 机制验证：部分列更新能否携带删除标记")
    doris_sql(f"CREATE DATABASE IF NOT EXISTS {DB};")
    p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c",
            "mysql -h127.0.0.1 -P9030 -uroot -e \"GRANT ALL ON internal.gl5_sign.* "
            "TO 'dataark'@'%';\""])

    seed = "1,10,alpha\n2,20,beta\n3,30,gamma\n"

    # ---------- 先看删除标记列怎么建 ----------
    print("\n    ① 建表：带隐藏删除标记列")
    try:
        make_table("t_sign", with_sign=True)
        cols = doris_sql(f"SHOW CREATE TABLE {DB}.t_sign;").replace("\\n", " ")
        p3.ok(f"建表成功，含 {SIGN}" if SIGN in cols else "建表成功但看不到标记列（可能被隐藏）")
    except Exception as e:  # noqa: BLE001
        p3.bad("带删除标记列建表失败", str(e)[:300])
        return 1

    # ---------- ② 普通部分列更新：只改列、不删行 ----------
    print("\n    ② 普通部分列更新（不带删除标记）")
    body = stream_load("t_sign", "sign_seed_1", seed, "id,qty,note", partial=False)
    if '"Success"' not in body:
        p3.bad("种子导入", body[:200]); return 1
    p3.check("种子 3 行", count("t_sign"), 3)
    body = stream_load("t_sign", "sign_upd_1", "2,999\n", "id,qty", partial=True)
    ok = '"Success"' in body
    code = doris_sql(f"SELECT qty FROM {DB}.t_sign WHERE id=2;").strip().splitlines()[-1]
    if ok and code == "999" and count("t_sign") == 3:
        p3.ok("部分列更新：qty 改为 999，行数仍 3（符合预期）")
    else:
        p3.bad("部分列更新", f"qty={code} 行数={count('t_sign')} 响应={body[:120]}")

    # ---------- ③ 关键：部分列更新 + 删除标记 ----------
    print(f"\n    ③ 部分列更新 + {SIGN}=1（应删掉该行）")
    body = stream_load("t_sign", "sign_del_1", "2,1\n", f"id,{SIGN}", partial=True)
    ok = '"Success"' in body
    rows = count("t_sign")
    if ok and rows == 2:
        p3.ok(f"**可行**：部分列更新携带删除标记即可删行（剩 {rows} 行）")
    else:
        p3.bad("部分列 + 删除标记", f"响应={body[:200]} 剩余={rows}（期望 2）")

    # ---------- ④ 删除后能否插回 ----------
    print("\n    ④ 删除后重新插入同主键（删除标记不应永久封死主键）")
    body = stream_load("t_sign", "sign_re_1", "2,222,beta2\n", "id,qty,note", partial=False)
    ok = '"Success"' in body
    rows = count("t_sign")
    back = doris_sql(f"SELECT qty FROM {DB}.t_sign WHERE id=2;").strip().splitlines()[-1] \
        if rows >= 3 else ""
    if ok and rows == 3 and back == "222":
        p3.ok("重新插入成功，主键可复用（删除标记不会永久封死）")
    else:
        p3.bad("删除后插回", f"行数={rows} qty={back} 响应={body[:160]}")

    # ---------- ⑤ 对照：不建标记列的老表 ----------
    print(f"\n    ⑤ 对照：表上没有 {SIGN} 列时，带该列导入会怎样")
    make_table("t_nosign", with_sign=False)
    body = stream_load("t_nosign", "nosign_seed", seed, "id,qty,note", partial=False)
    if '"Success"' not in body:
        p3.bad("对照表种子导入", body[:200]); return 1
    body = stream_load("t_nosign", "nosign_del", "2,1\n", f"id,{SIGN}", partial=True)
    rows = count("t_nosign")
    print(f"       响应：{'Success' if chr(34)+'Success'+chr(34) in body else body[:200]}")
    print(f"       结果行数：{rows}（期望仍是 3 —— 说明没有标记列时删除无处落）")
    if rows == 3:
        p3.ok("没有删除标记列时，删除标记不会生效（改造需要建列/改列）")
    else:
        p3.bad("对照表行数异常", f"{rows}（期望 3）")

    print("\n==> 结论用于决定 GL5 的修法与是否需要 DDL")
    return 0


if __name__ == "__main__":
    sys.exit(main())
