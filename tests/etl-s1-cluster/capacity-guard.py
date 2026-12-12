#!/usr/bin/env python3
"""C 方案容量保护（共享集群 JM Metaspace 余量守卫）的真机验收。

背景：S1 的根因是每提交一次作业，共享 JobManager 就残留约 18MB 用户代码类加载器且不回收。
在混合部署（A 方案）落地之前/之外，平台靠两件事兜底：
  1. **A 方案**：每作业专属 JM/TM（换进程，不再往同一个 JM 里堆）；
  2. **C 方案**：共享路径上的**容量保护**——JM Metaspace 余量低于下限就拒绝新提交，
     并给出"剩余/下限/已用/上限"的具体数字与处置建议（不是静默 OOM）。

本脚本验证 C 方案**真的在服务端生效**，并且只作用于共享路径：

| 场景 | 期望 |
|---|---|
| 共享模式提交，余量低于下限 | 409，文案含"余量不足"与真实数字 |
| 专属模式提交 | 201（有自己的 JM，不受共享 JM 守卫影响） |

跑法（需要把下限调到"一定触发"的值再启动栈）：
  DATAARK_ENGINE_MIN_JM_METASPACE_HEADROOM_MB=100000 \\
  DATAARK_LOOP_DEDICATED_ENABLED=true bash deploy/scripts/loop-stack.sh up
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/capacity-guard.py

脚本自己会读回当前生效的下限，下限没开就直接判失败（避免"跑了但什么都没验"）。
"""
from __future__ import annotations

import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = "dataark-loop-dataark-server-1"


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def threshold() -> int:
    proc = subprocess.run(
        ["docker", "exec", PLATFORM, "printenv", "DATAARK_ENGINE_MIN_JM_METASPACE_HEADROOM_MB"],
        capture_output=True, text=True, timeout=60)
    raw = (proc.stdout or "").strip()
    return int(raw) if raw.isdigit() else 0


def setup() -> tuple[str, str]:
    mysql(f"DROP TABLE IF EXISTS {DB}.cg_src;")
    mysql(f"CREATE TABLE {DB}.cg_src (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.cg_src (id, qty, ver) VALUES (1,10,1);")
    doris(f"DROP TABLE IF EXISTS {DB}.cg_dst;")
    doris(f"""CREATE TABLE {DB}.cg_dst (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    return p3.create_datasources("cg")


def table_spec() -> list[dict]:
    return [{"sourceTable": f"{DB}.cg_src", "sinkTable": f"{DB}.cg_dst",
             "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                         {"sourceColumn": "qty", "sinkColumn": "qty"},
                         {"sourceColumn": "ver", "sinkColumn": "ver"}]}]


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="cg-")

    limit = threshold()
    p3.note(f"当前 JM Metaspace 余量下限：{limit} MiB")
    if limit <= 0:
        p3.bad("下限未开启", "DATAARK_ENGINE_MIN_JM_METASPACE_HEADROOM_MB=0，本例无法验证容量保护")
        return 1

    src, sink = setup()

    status, created = p3.api("POST", "/api/v1/tasks", {
        "name": "cg-shared", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "25500-25509", "sequenceColumn": "ver", "tables": table_spec()})
    if status != 201:
        p3.bad("建共享任务", f"{status} {created}")
        return 1
    shared = created["data"]["id"]

    status, payload = p3.api("POST", f"/api/v1/tasks/{shared}/submit", {})
    message = payload.get("message") or ""
    p3.check("1 共享模式被容量守卫拦下（409，不是静默 OOM）", status, 409)
    p3.check("2 拒绝文案含真实数字（剩余/下限）",
             ("余量不足" in message) and ("MiB" in message), True)
    p3.check("3 文案说明这是安全网并给出处置建议",
             ("安全网" in message) and ("处置" in message or "可选" in message), True)
    p3.note(f"拒绝文案：{message.splitlines()[0] if message else '(空)'}")

    # 专属模式：有自己的 JM，不该被共享 JM 的余量拦住
    status, created = p3.api("POST", "/api/v1/tasks", {
        "name": "cg-dedicated", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "25510-25519", "sequenceColumn": "ver", "executionMode": "DEDICATED",
        # 与上面的共享任务写同一张表：平台会要求显式确认（这是设计中的护栏，
        # 不是缺陷）——本用例是刻意这么配的（验证两条路径并存），所以确认接受。
        "sharedTableWriteAcknowledged": True,
        "tables": table_spec()})
    if status != 201:
        p3.bad("建专属任务", f"{status} {created}")
        return 1
    dedicated = created["data"]["id"]
    status, payload = p3.api("POST", f"/api/v1/tasks/{dedicated}/submit", {})
    p3.check("4 专属模式不受共享 JM 守卫影响（201）", status, 201)
    if status == 201:
        p3.wait_run_running(payload["data"]["id"], timeout=300)
        p3.ok("专属集群已起来：容量保护只作用于共享路径，混合部署的两条路各自成立")
        p3.api("POST", f"/api/v1/runs/{payload['data']['id']}/cancel", None)
        p3.wait_run_gone(dedicated, timeout=300)

    for task in (shared, dedicated):
        p3.api("DELETE", f"/api/v1/tasks/{task}")
    print(f"\n==> C 方案容量保护验收完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
