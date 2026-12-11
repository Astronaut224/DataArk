#!/usr/bin/env python3
"""类型语义实测：CHAR 尾空格 与 BOOLEAN 跨驱动，核对会不会报假差异。

为什么必须实测：这两类值的"同一条数据"在 MySQL 与 Doris 的 JDBC 表现可能不同——
- CHAR(n)：一边可能补空格、一边不补；
- BOOLEAN：MySQL 的 BOOLEAN 实际是 TINYINT(1)（JDBC 给整数），Doris 给 Boolean。
如果确实不同，核对会**长期报假差异**，用户很快就再也不信核对结论。

做法：建一张带这些类型的源表，同步到同构目标表，然后直接读两侧值并跑一次核对。

用法：
    PYTHONUTF8=1 python3 tests/etl-g-gate/types.py
"""
from __future__ import annotations

import os
import sys
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

# 数据源绑定在 p3_verify 库（create_datasources 固定），表必须建在该库里
DB = "p3_verify"
T = "t_types"


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    # 清掉上次残留（同名任务会占 serverId 区间，重跑直接 400）
    p3.cleanup_previous(prefix="g-types")

    p3.log("类型语义实测：CHAR 尾空格 / BOOLEAN / TIME / DATE")
    p3.mysql_root_script(f"""
        DROP TABLE IF EXISTS {DB}.{T};
        CREATE TABLE {DB}.{T} (
            id BIGINT PRIMARY KEY,
            c_char CHAR(10) NOT NULL,
            c_varchar VARCHAR(10) NOT NULL,
            c_bool BOOLEAN NOT NULL,
            c_date DATE NOT NULL,
            c_time TIME NOT NULL,
            c_dt DATETIME NOT NULL
        ) ENGINE=InnoDB;
        INSERT INTO {DB}.{T} VALUES
            (1, 'ab', 'ab', TRUE, '2026-01-02', '03:04:05', '2026-01-02 03:04:05'),
            (2, 'x  y', 'x  y', FALSE, '2026-01-03', '00:00:00', '2026-01-03 00:00:00');
        """)

    p3.doris_root_script(f"""
        DROP TABLE IF EXISTS {DB}.{T};
        CREATE TABLE {DB}.{T} (
            id BIGINT,
            c_char CHAR(10),
            c_varchar VARCHAR(10),
            c_bool BOOLEAN,
            c_date DATE,
            c_time VARCHAR(20),
            c_dt DATETIME
        ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
        PROPERTIES ("replication_num" = "1",
                    "enable_unique_key_merge_on_write" = "true");
        """)

    src, sink = p3.create_datasources("types")
    table = {"sourceTable": f"{DB}.t_types", "sinkTable": f"{DB}.t_types",
             "columns": [{"sourceColumn": c, "sinkColumn": c} for c in
                         ("id", "c_char", "c_varchar", "c_bool", "c_date", "c_time", "c_dt")]}
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-types-" + uuid.uuid4().hex[:8],
        "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "23301-23304", "sharedTableWriteAcknowledged": True,
        "tables": [table]})
    if status != 201:
        p3.bad("建任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])

    def synced():
        raw = p3.doris_root(f"SELECT COUNT(*) FROM {DB}.{T}").strip()
        return int(raw or 0) >= 2

    p3.wait_until(synced, 420, "同步完成（2 行）", interval=3.0)

    # 直接读两侧原始文本，先把"值本身差在哪"摆出来
    query = ("SELECT id, c_char, c_varchar, c_bool, c_date, c_time, c_dt"
             f" FROM {DB}.{T} ORDER BY id")
    src_raw = p3.mysql_root(query)
    sink_raw = p3.doris_root(query)
    print("\n    MySQL 侧：")
    for line in src_raw.strip().splitlines():
        print("      " + line.replace("\t", " | "))
    print("    Doris 侧：")
    for line in sink_raw.strip().splitlines():
        print("      " + line.replace("\t", " | "))

    # 再让平台的核对去判（它走 JDBC，能看到我们肉眼看不到的类型差异）
    body = {"tableName": T, "keyColumns": ["id"],
            "comparedColumns": ["id", "c_char", "c_varchar", "c_bool", "c_date", "c_time", "c_dt"],
            "maxKeys": 100, "sampleLimit": 20, "shards": 1, "allowWhileWriting": True}
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/reconciliations", body)
    if status != 201:
        p3.bad("建核对", f"{status} {created}")
        return 1
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/reconciliations/{job}/start", None)

    def done():
        _, view = p3.api("GET", f"/api/v1/reconciliations/{job}")
        st = view["data"]["status"]
        return view["data"] if st in ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED") else None

    view = p3.wait_until(done, 600, "核对进入终态", interval=3.0)

    # ① 值语义：CHAR（含内部双空格）/ BOOLEAN / DATE / TIME / DATETIME 两侧归一后必须一致。
    #    这是本脚本要证明的核心：MySQL 的 BOOLEAN 实际是 TINYINT(1)，Doris 给真布尔，
    #    平台必须把它们看成同一个值，否则核对会长期报假差异。
    p3.check("① 字段差异数（值语义归一后应为 0）", view["fieldDiffs"], 0)
    p3.check("① 缺失键", view["missingKeys"], 0)
    p3.check("① 多余键", view["extraKeys"], 0)

    # ② 结构语义：本表故意把 Doris 的 c_time 建成了 VARCHAR（Doris 无 TIME 类型），
    #    平台**必须**把它判成结构不兼容并降级结论，而不是"数据一致就通过"。
    _, schema = p3.api("GET", f"/api/v1/reconciliations/{job}/schema-diffs")
    errors = [item for item in schema["data"] if item.get("severity") == "ERROR"]
    if errors:
        p3.ok(f"② 结构不兼容被标为 ERROR（{len(errors)} 项）："
              + errors[0].get("message", "")[:60])
    else:
        p3.bad("② 结构不兼容应被标为 ERROR", f"实际 {len(schema['data'])} 项")
    p3.check("② 结构不兼容时结论必须降级（不能判 SUCCEEDED）", view["status"], "DIFF_FOUND")

    if view["fieldDiffs"]:
        _, diffs = p3.api("GET", f"/api/v1/reconciliations/{job}/diffs?limit=20")
        print("\n    差异明细（这些就是假差异，需要归一化规则覆盖）：")
        for item in diffs["data"]:
            print(f"      {item['keyValue']} {item['columnName']}: "
                  f"{item['sourceValue']!r} vs {item['sinkValue']!r}")

    print(f"\n==> 任务 {task} 保留供人工查看")
    return 0


if __name__ == "__main__":
    sys.exit(main())
