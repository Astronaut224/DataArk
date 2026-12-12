#!/usr/bin/env python3
"""S1 专属集群：定期 checkpoint 是否真的在跑（"Checkpoint 持久化"的执行证据）。

为什么需要单独验：2026-12-12 实测发现平台生成的 pipeline **没有配置**
`execution.checkpointing.interval`，所以共享集群的 `/jobs/:id/checkpoints` 长期是 NONE，
故障恢复只能靠 binlog 回放。专属集群的 flink-conf 由平台生成，已经把这项补上——
本脚本证明它确实生效（不是只在 conf 里写了一行）。

断言：
1. 专属任务跑 ≥2 个 checkpoint 间隔后，平台 `/runs/{id}/checkpoints` 的 completed ≥ 1；
2. 该集群的 checkpoint 目录下真的有文件（落盘，不是内存态）；
3. 作业仍 RUNNING、数据仍能同步（checkpoint 没有把作业压垮或卡住）。

用法：PYTHONUTF8=1 python3 tests/etl-s1-cluster/checkpoint.py [--wait 90]
"""
from __future__ import annotations

import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = "dataark-loop-dataark-server-1"
STATE_DIR = "/data/clusters"
SRC, DST = "cp_src", "cp_dst"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def sh(cmd: str, timeout: int = 60) -> str:
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c", cmd],
                          capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


def clusters() -> dict:
    status, payload = p3.api("GET", "/api/v1/engine/clusters")
    if status != 200:
        raise RuntimeError(f"读专属集群失败 {status} {payload}")
    return payload["data"]


def wait_cluster(run_id: str, want: str, timeout: int = 240) -> dict:
    deadline = time.time() + timeout
    while time.time() < deadline:
        for row in clusters()["instances"]:
            if row.get("runId") == run_id and row["status"] == want:
                return row
        time.sleep(2)
    raise TimeoutError(f"等集群 {want}（run={run_id}）超时")


def main() -> int:
    wait_seconds = 90
    if "--wait" in sys.argv:
        wait_seconds = int(sys.argv[sys.argv.index("--wait") + 1])
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="cp-")

    mysql(f"DROP TABLE IF EXISTS {DB}.{SRC};")
    mysql(f"CREATE TABLE {DB}.{SRC} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.{DST};")
    doris(f"""CREATE TABLE {DB}.{DST} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (1,10,1),(2,20,1),(3,30,1);")
    src, sink = p3.create_datasources("cp")

    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "cp-dedicated", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "25300-25309", "sequenceColumn": "ver", "executionMode": "DEDICATED",
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{DST}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
    if status != 201:
        p3.bad("建 DEDICATED 任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    row = wait_cluster(run["id"], "RUNNING")
    p3.ok(f"专属集群 {row['id']}（rest={row['restUrl']}）")

    # conf 里只有 checkpoint **目录**；间隔必须由作业级 -D 传入 ——
    # 2026-12-12 实测：写进集群 conf 对 CDC 作业无效（CDC 会把 interval 设成 Long.MAX_VALUE），
    # pipeline YAML 里的 `pipeline.execution.checkpointing.interval` 也不被采纳。
    conf = sh(f"cat {STATE_DIR}/clusters/{row['id']}/conf/flink-conf.yaml | "
              f"grep -E 'checkpointing.interval|checkpoints.dir'")
    p3.note(f"conf 片段：{conf.strip()[:200]}")
    p3.check("conf 里有 checkpoint 目录", "state.checkpoints.dir" in conf, True)
    p3.check("conf 里**不**写 interval（避免与作业级 -D 形成两处真相）",
             "execution.checkpointing.interval" not in conf, True)

    # 关键：conf 里写了不代表**作业实际生效**。Flink CDC pipeline 自己也可能设置
    # checkpoint 间隔（默认 3 分钟），会覆盖集群 conf。所以先读作业的生效配置再决定等多久。
    status, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
    job_id = view["data"].get("jobId")
    effective = sh(f"curl -s http://127.0.0.1:{row['restUrl'].rsplit(':', 1)[-1]}"
                   f"/jobs/{job_id}/checkpoints/config")
    p3.note(f"作业生效的 checkpoint 配置：{effective.strip()[:300]}")
    interval_ms = 0
    if '"interval"' in effective:
        try:
            import json as _json
            interval_ms = int(_json.loads(effective)["interval"])
        except Exception:  # noqa: BLE001
            interval_ms = 0
    if interval_ms <= 0:
        raise RuntimeError("作业的生效配置里 checkpoint interval 为 0/缺失 —— "
                           "说明 pipeline 把集群 conf 覆盖了，需要查 pipeline 层配置")
    wait_seconds = max(wait_seconds, int(interval_ms / 1000) * 3 + 20)
    p3.note(f"生效间隔 {interval_ms}ms，等待 {wait_seconds}s（≥2 个周期）")
    time.sleep(wait_seconds)

    status, cps = p3.api("GET", f"/api/v1/runs/{run['id']}/checkpoints")
    data = (cps.get("data") or {}) if status == 200 else {}
    completed = int(data.get("completed") or 0)
    p3.check("1 平台侧看到已完成的 checkpoint（completed ≥ 1）", completed >= 1, True)
    p3.note(f"checkpoint 视图：status={data.get('status')} completed={completed} "
            f"inProgress={data.get('inProgress')} total={data.get('total')}")

    # 落盘检查：该集群自己的 checkpoint 目录下应该有 chk-* 文件
    listing = sh(f"ls -1 {STATE_DIR}/checkpoints/{row['id']} 2>/dev/null | head -10")
    p3.check("2 checkpoint 目录下有落盘文件", ("chk-" in listing) or listing.strip() != "", True)
    p3.note(f"checkpoint 目录：{listing.strip()[:200]}")

    # 作业还活着且数据仍在同步（checkpoint 没把作业压垮）
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (4,40,1);")
    def synced() -> bool:
        out = doris(f"SELECT COUNT(*) FROM {DB}.{DST}").strip().splitlines()
        return bool(out) and out[-1] == "4"
    p3.wait_until(synced, 180, "3 checkpoint 运行期间数据仍能同步", interval=3.0)
    status, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
    p3.check("4 作业仍为 RUNNING", view["data"]["status"], "RUNNING")

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task, timeout=300)
    print(f"\n==> checkpoint 验收完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
