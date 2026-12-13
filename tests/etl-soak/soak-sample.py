#!/usr/bin/env python3
"""长稳采样器（由 soak-ctl.sh 启动；也可单独运行）。

每一轮做四件事，全部写入 `<out-dir>/samples.jsonl`（一行一轮，追加）：

1. **数据一致性**：向 3 张源表各写一行，然后有界等待（默认 90s）目标端追平；
   —— 必须允许收敛时间，否则"CDC 还没追平"会被误判成不一致（这种假告警最耗人）。
2. **资源**：平台 / Flink JM / TaskManager 的 cgroup 内存。
3. **作业状态**：Flink REST 读（不经过平台令牌，避免 TTL 过期导致整列失效）。
4. **checkpoint**：每个作业的 completed/failed/restored。

另外每轮检查三个**资源保护**条件，命中就记 `alerts` 并按 `--max-alerts` 决定是否退出：
- 某容器内存超过其上限的 90%；
- 作业状态不是 RUNNING 且不是首次收敛窗口内；
- checkpoint failed 增长。
"""
from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
from datetime import datetime

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
FLINK = os.environ.get("P3_FLINK_REST", "http://127.0.0.1:18091")
CONTAINERS = {
    "platform": os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1"),
    "jm": os.environ.get("P3_JM_CONTAINER", "dataark-loop-flink-jm-1"),
    "tm": os.environ.get("P3_TM_CONTAINER", "dataark-loop-taskmanager-1"),
}
TABLES = ["soak1", "soak2", "soak3"]
STOP = False


def _handle_signal(signum, _frame):
    global STOP
    STOP = True
    print(f"[soak] 收到信号 {signum}，完成本轮后退出", flush=True)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def cgroup_mib(container: str) -> float | None:
    proc = subprocess.run(["docker", "exec", container, "sh", "-c",
                           "cat /sys/fs/cgroup/memory.current 2>/dev/null || echo 0"],
                          capture_output=True, text=True, timeout=60)
    try:
        return round(int((proc.stdout or "0").strip()) / 1048576, 1)
    except ValueError:
        return None


def cgroup_limit_mib(container: str) -> float | None:
    proc = subprocess.run(["docker", "inspect", container, "--format", "{{.HostConfig.Memory}}"],
                          capture_output=True, text=True, timeout=60)
    try:
        value = int((proc.stdout or "0").strip())
        return round(value / 1048576, 1) if value else None
    except ValueError:
        return None


def rest(path: str) -> dict:
    proc = subprocess.run(["curl", "-s", "-m", "8", FLINK + path],
                          capture_output=True, text=True, timeout=30)
    try:
        return json.loads(proc.stdout or "{}")
    except json.JSONDecodeError:
        return {}


def flink_state() -> list[dict]:
    view = rest("/jobs/overview")
    out = []
    for job in view.get("jobs", []):
        item = {"name": job.get("name"), "state": job.get("state")}
        if job.get("state") == "RUNNING":
            counts = rest(f"/jobs/{job['jid']}/checkpoints").get("counts", {})
            item["completed"] = counts.get("completed")
            item["failed"] = counts.get("failed")
            item["restored"] = counts.get("restored")
        out.append(item)
    return out


def seed_tables() -> None:
    for table in TABLES:
        mysql(f"CREATE TABLE IF NOT EXISTS {DB}.{table} (id BIGINT, qty INT, ver BIGINT, "
              f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
        doris(f"""CREATE TABLE IF NOT EXISTS {DB}.{table} (id BIGINT, qty INT, ver BIGINT)
          UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
          PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                     'function_column.sequence_type'='BIGINT');""")


def ensure_tasks() -> list[dict]:
    """复用同名任务；没有就建（幂等）。"""
    p3.SECRETS = p3.load_secrets()
    p3.login()
    src_ds, sink_ds = p3.create_datasources("soak")
    existing = {item["name"]: item for item in p3.api("GET", "/api/v1/tasks")[1]["data"]}
    started = []
    for index, table in enumerate(TABLES, start=1):
        name = f"soak-{index}"
        task = existing.get(name)
        if task is None:
            body = {
                "name": name, "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
                "serverId": f"{26000 + index * 10}-{26000 + index * 10 + 9}",
                "sequenceColumn": "ver", "parallelism": 1,
                "tables": [{"sourceTable": f"{DB}.{table}", "sinkTable": f"{DB}.{table}",
                            "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                        {"sourceColumn": "qty", "sinkColumn": "qty"},
                                        {"sourceColumn": "ver", "sinkColumn": "ver"}]}],
            }
            status, payload = p3.api("POST", "/api/v1/tasks", body)
            if status != 201:
                raise RuntimeError(f"建任务失败 {status} {payload}")
            task = payload["data"]
        _s, runs = p3.api("GET", f"/api/v1/tasks/{task['id']}/runs")
        active = [r for r in runs.get("data", [])
                  if r["status"] in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING")]
        if active:
            started.append({"table": table, "taskId": task["id"], "runId": active[0]["id"]})
        else:
            run = p3.submit_run(task["id"])
            p3.wait_run_running(run["id"], timeout=420)
            started.append({"table": table, "taskId": task["id"], "runId": run["id"]})
    return started


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--hours", type=float, default=24)
    parser.add_argument("--interval", type=int, default=300)
    parser.add_argument("--label", default="")
    parser.add_argument("--converge-seconds", type=int, default=90)
    parser.add_argument("--max-alerts", type=int, default=5,
                        help="连续告警达到该数量就退出（资源保护）")
    args = parser.parse_args()

    signal.signal(signal.SIGTERM, _handle_signal)
    signal.signal(signal.SIGINT, _handle_signal)
    os.makedirs(args.out_dir, exist_ok=True)
    samples = os.path.join(args.out_dir, "samples.jsonl")

    seed_tables()
    started = ensure_tasks()
    deadline = time.time() + args.hours * 3600
    round_no = 0
    alerts_streak = 0

    print(f"[soak] 启动 {args.label}：{len(started)} 个任务，计划 {args.hours}h，"
          f"间隔 {args.interval}s", flush=True)
    while time.time() < deadline and not STOP:
        round_no += 1
        row: dict = {"ts": datetime.now().strftime("%Y-%m-%dT%H:%M:%S"), "round": round_no}
        alerts: list[str] = []
        try:
            for item in started:
                mine = 1000 + round_no
                mysql(f"INSERT INTO {DB}.{item['table']} (id, qty, ver) VALUES ({mine}, {round_no}, 1) "
                      f"ON DUPLICATE KEY UPDATE qty = {round_no}, ver = ver + 1;")

            converge_deadline = time.time() + args.converge_seconds
            consistency = []
            while True:
                consistency = []
                for item in started:
                    src_n = mysql(f"SELECT COUNT(*) FROM {DB}.{item['table']}").strip().splitlines()[-1]
                    dst_n = scalar(f"SELECT COUNT(*) FROM {DB}.{item['table']}")
                    consistency.append({"table": item["table"], "src": src_n, "dst": dst_n,
                                        "match": src_n == dst_n})
                if all(c["match"] for c in consistency) or time.time() > converge_deadline:
                    break
                time.sleep(5)
            row["consistency"] = consistency
            row["consistent"] = all(c["match"] for c in consistency)
            if not row["consistent"]:
                alerts.append(f"数据不一致：{consistency}")

            row["rss_mb"] = {name: cgroup_mib(container) for name, container in CONTAINERS.items()}
            row["mem_limit_mb"] = {name: cgroup_limit_mib(container) for name, container in CONTAINERS.items()}
            for name, used in row["rss_mb"].items():
                limit = row["mem_limit_mb"].get(name)
                if used and limit and used > limit * 0.9:
                    alerts.append(f"{name} 内存 {used} MiB 超过上限 {limit} MiB 的 90%")

            jobs = flink_state()
            row["jobs"] = jobs
            row["allRunning"] = bool(jobs) and all(j["state"] == "RUNNING" for j in jobs)
            if jobs and not row["allRunning"]:
                alerts.append(f"作业未全部 RUNNING：{[(j['name'], j['state']) for j in jobs]}")
            for job in jobs:
                if (job.get("failed") or 0) > 0:
                    alerts.append(f"{job['name']} checkpoint 失败 {job['failed']} 次")
        except Exception as exc:  # noqa: BLE001
            row["error"] = f"{type(exc).__name__}: {exc}"[:300]
            alerts.append(f"采样异常：{row['error']}")

        if alerts:
            row["alerts"] = alerts
            alerts_streak += 1
        else:
            alerts_streak = 0
        with open(samples, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")
        print(f"[soak] 第 {round_no} 轮：一致={row.get('consistent')} "
              f"全运行={row.get('allRunning')} rss={row.get('rss_mb')} "
              f"{'告警=' + str(alerts) if alerts else ''}", flush=True)

        if alerts_streak >= args.max_alerts:
            print(f"[soak] 连续 {alerts_streak} 轮告警，按资源保护退出", flush=True)
            break
        if time.time() >= deadline or STOP:
            break
        # 可被信号打断的等待
        for _ in range(args.interval):
            if STOP:
                break
            time.sleep(1)

    print(f"[soak] 结束：共 {round_no} 轮", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
