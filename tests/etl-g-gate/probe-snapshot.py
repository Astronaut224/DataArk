"""最小复现：为什么 GL5 的 `wait_snapshot_done` 一直超时。

现象：`setup()` 清表后，`seeded_load` 往目标表写一行 `ver=0`，然后起 CDC 任务做首轮快照；
期望快照把 `ver=0` 覆盖成源端的 `ver=5`，但 180s 内 `SELECT COUNT(*) WHERE ver=0` 恒为 1。

这里用最小步骤逐步观察：
1. 目标表建好、播种 ver=0 → 打印目标表内容；
2. 起任务 → 每 10s 打印目标表内容与作业状态，最多 120s；
3. 打印源表内容、任务的 sink 配置（是否 sequence、是否部分列）。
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


def seed_dst(row: str, columns: str = "id,qty,note,ver", seq: str | None = "ver") -> str:
    """目标端播种必须走 Stream Load：带 sequence 列的表**不接受**普通 INSERT。

    实测报错：`Table probe_dst has sequence column, need to specify the sequence column`
    —— 这是 Doris 的约束，不是平台缺陷；GL5 的 seeded_load 一直用 Stream Load 是对的。
    """
    label = f"probe_seed_{int(time.time() * 1000) % 10_000_000}"
    pwd = p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]
    headers = f"-H 'columns: {columns}'"
    if seq:
        headers += f" -H 'function_column.sequence_col: {seq}'"
    cmd = (f"printf '%s' '{row}\\n' | curl -sS --location-trusted --max-redirs 4 -X PUT "
           f"-H 'label: {label}' -H 'format: csv' -H 'column_separator: ,' "
           f"{headers} -H 'expect: 100-continue' "
           f"-u dataark:{pwd} --data-binary @- "
           f"'http://127.0.0.1:8030/api/{DB}/probe_dst/_stream_load'")
    return p3.run(["docker", "exec", p3.DORIS_C, "sh", "-c", cmd])


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()

    mysql(f"DROP TABLE IF EXISTS {DB}.probe_src;")
    mysql(f"CREATE TABLE {DB}.probe_src (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT, "
          f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.probe_src (id, qty, note, ver) VALUES (1, 10, 'a', 5);")

    doris(f"DROP TABLE IF EXISTS {DB}.probe_dst;")
    doris(f"""CREATE TABLE {DB}.probe_dst (id BIGINT, qty INT, note VARCHAR(64), ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    print("播种：", seed_dst("1,10,a,0")[:160])
    print("目标表初始：", doris(f"SELECT id, qty, note, ver FROM {DB}.probe_dst").strip())

    src_ds, sink_ds = p3.create_datasources("probe")
    body = {
        "name": f"probe-{int(time.time()) % 100000}",
        "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
        "serverId": "24900-24909", "sequenceColumn": "ver", "parallelism": 1,
        "tables": [{"sourceTable": f"{DB}.probe_src", "sinkTable": f"{DB}.probe_dst",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "note", "sinkColumn": "note"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}],
    }
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    print("建任务：", status, str(payload.get("message") or "")[:200])
    if status != 201:
        return 1
    task = payload["data"]["id"]
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"], timeout=300)

    for tick in range(13):
        rows = doris(f"SELECT id, qty, note, ver FROM {DB}.probe_dst").strip()
        _s, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
        print(f"[{tick * 10:3d}s] run={view['data'].get('status')} dst={rows!r}")
        if "ver" in rows and "\t0" not in rows and rows.endswith("\t5"):
            print("=> 快照已覆盖 ver=0")
            break
        time.sleep(10)

    # 再写一条增量，看是否落盘
    mysql(f"UPDATE {DB}.probe_src SET qty = 99, ver = 6 WHERE id = 1;")
    time.sleep(15)
    print("增量后 dst：", doris(f"SELECT id, qty, note, ver FROM {DB}.probe_dst").strip())
    print("源端：", mysql(f"SELECT id, qty, note, ver FROM {DB}.probe_src").strip())

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.api("DELETE", f"/api/v1/tasks/{task}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
