#!/usr/bin/env python3
"""GL5 最小复现：只改一个变量——Stream Load 的 columns 白名单形状。

背景（ETL-G-GATE GL5 节）：
  * 参考场景（表 p3_orders，映射 5 列）修复后 DELETE 生效，7/7 通过；
  * 自建场景（表 gl5a_orders，映射 3 列）仍是"Success 但没删"。
  两表 DDL 逐项一致，差异只剩**任务映射列集合**。本脚本把"列集合"单独拎出来验证：
  同一张表、同一份数据、同一个删除行，只换 `columns` 头，看 Doris 的行为是否不同。

判定：
  * 若不同 columns 形状结果不同 ⇒ 根因在 Doris/连接器的**列裁剪**，与任务/表无关；
  * 若全部一致 ⇒ 根因不在列集合，必须去比平台真正发出的请求（下一步抓包）。

用法：PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-column-probe.py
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
T = "gl5probe"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def stream_load(label: str, columns: str, rows: str, extra_headers: str = "",
                sequence_col: str = "ver") -> str:
    """在 Doris FE 容器内发 Stream Load（宿主机到 BE 会被 307 拦，见 GL9 的坑）。"""
    pwd = p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]
    escaped = rows.replace("'", "'\\''")
    headers = f"-H 'columns: {columns}'"
    if sequence_col:
        headers += f" -H 'function_column.sequence_col: {sequence_col}'"
    if extra_headers:
        headers += " " + extra_headers
    cmd = (f"printf '%s' '{escaped}' | curl -sS --location-trusted --max-redirs 4 -X PUT "
           f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
           f"{headers} -H 'expect: 100-continue' "
           f"-u dataark:{pwd} --data-binary @- "
           f"'http://127.0.0.1:8030/api/{DB}/{T}/_stream_load'")
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", cmd])


def reset() -> None:
    """重建表并写入 3 行（ver 都带值，模拟快照后的正常行）。"""
    doris(f"DROP TABLE IF EXISTS {DB}.{T};")
    doris(f"""CREATE TABLE {DB}.{T} (
        id BIGINT, qty INT, note VARCHAR(32), ver BIGINT, shared_note VARCHAR(32)
      ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    out = stream_load(f"probe_seed_{uuid.uuid4().hex[:8]}", "id,qty,note,ver,shared_note",
                      "1,10,alpha,1,KEEP-1\n2,20,beta,1,KEEP-2\n3,30,gamma,1,KEEP-3\n")
    if '"Success"' not in out and '"Publish Timeout"' not in out:
        raise RuntimeError(f"播种失败: {out[:300]}")


def count(where: str) -> str:
    return doris(f"SELECT COUNT(*) FROM {DB}.{T} WHERE {where}").strip().splitlines()[-1]


def probe(name: str, columns: str, delete_row: str, sequence_col: str = "ver") -> None:
    reset()
    before = count("1=1")
    out = stream_load(f"probe_del_{uuid.uuid4().hex[:8]}", columns, delete_row,
                      sequence_col=sequence_col)
    time.sleep(1.5)
    after = count("id = 2")
    status = "Success" if '"Success"' in out else ("Publish Timeout" if "Publish Timeout" in out else "?")
    detail = ""
    for key in ("NumberLoadedRows", "NumberFilteredRows", "NumberDeleteRows", "Message", "ErrorURL"):
        i = out.find(key)
        if i >= 0:
            detail += out[i:out.find("\n", i)].strip() + " "
    print(f"  [{name}] columns={columns}")
    print(f"      delete_row={delete_row!r} status={status} 行数 {before}→{count('1=1')} "
          f"id=2 剩 {after}   {detail}")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    print(f"== GL5 列白名单探针（表 {DB}.{T}）==")
    cases = [
        ("A 3 列（gl5a 形状）+ ver 空", "id,qty,ver,__DORIS_DELETE_SIGN__", "2,,,1\n"),
        ("B 3 列 + ver 有值", "id,qty,ver,__DORIS_DELETE_SIGN__", "2,,1,1\n"),
        ("C 5 列（p3 形状）+ ver 空", "id,qty,note,ver,__DORIS_DELETE_SIGN__", "2,,,,1\n"),
        ("D 5 列 + ver 有值", "id,qty,note,ver,__DORIS_DELETE_SIGN__", "2,,,1,1\n"),
        ("E 只有主键 + 删除标记", "id,__DORIS_DELETE_SIGN__", "2,1\n"),
        ("F 5 列，ver=99（人工抬高）", "id,qty,note,ver,__DORIS_DELETE_SIGN__", "2,,,99,1\n"),
    ]
    for name, columns, row in cases:
        probe(name, columns, row)
    # 关掉 sequence_col 头（看是否"声明了序列列"才是静默失败的前提）
    probe("G 5 列，不给 sequence_col 头", "id,qty,note,ver,__DORIS_DELETE_SIGN__", "2,,,,1\n",
          sequence_col="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
