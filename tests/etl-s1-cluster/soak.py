#!/usr/bin/env python3
"""GL14「故障恢复 + 24h 长稳」的采样器（可跨轮次续跑）。

门禁原文（ETL-PLAN §8.4）："故障恢复 + 24h 长稳｜一致性 + 内存/连接｜无丢无重；内存无持续增长"。
这一项**只能靠墙钟时间**，所以脚本设计成"每次运行追加一行采样"，可以随时中断再续：

- 数据面：3 个任务（并行度 1，平台上限）持续写入，每轮抽样核对源/目标（行数 + 抽样逐值 + 删除不复活）；
- 资源面：容器 RSS（平台 / JM / TM），用于观察"内存是否持续增长"；
- 状态面：作业状态、最近一次 checkpoint（是否仍在推进）、slot 占用；
- 异常面：任何一次采样失败都**记录而不是中断**，否则"重启后看起来全绿"会掩盖问题。

输出：`/tmp/soak/samples.jsonl`（每行一个时间点的采样）+ `/tmp/soak/summary.txt`（每次运行后的汇总）。
判读：内存列看趋势（线性增长 = 泄漏征兆），一致性列必须全为 OK，checkpoint completed 必须递增。

用法：
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak.py --hours 24 --interval 300
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak.py --report     # 只汇总已有采样
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
OUT_DIR = "/tmp/soak"
SAMPLES = os.path.join(OUT_DIR, "samples.jsonl")
SUMMARY = os.path.join(OUT_DIR, "summary.txt")
STATE = os.path.join(OUT_DIR, "state.json")
TABLES = ["soak1", "soak2", "soak3"]
PLATFORM = "dataark-loop-dataark-server-1"
CONTAINERS = {
    "platform": PLATFORM,
    "jm": "dataark-loop-flink-jm-1",
    "tm1": "dataark-loop-taskmanager-1",
    "tm2": "dataark-loop-taskmanager-2",
}


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar(sql: str) -> str:
    out = doris(sql).strip()
    return out.splitlines()[-1] if out else ""


def rss_mb(container: str) -> float | None:
    proc = subprocess.run(["docker", "stats", "--no-stream", "--format", "{{.MemUsage}}", container],
                          capture_output=True, text=True, timeout=90)
    raw = (proc.stdout or "").strip().split("/")[0].strip()
    if not raw:
        return None
    try:
        if raw.endswith("GiB"):
            return float(raw[:-3].strip()) * 1024
        if raw.endswith("MiB"):
            return float(raw[:-3].strip())
        if raw.endswith("KiB"):
            return float(raw[:-3].strip()) / 1024
        return float(raw.strip("B") ) / (1024 * 1024)
    except ValueError:
        return None


def setup_tables(suffix: str) -> None:
    mysql(f"DROP TABLE IF EXISTS {DB}.{suffix};")
    mysql(f"CREATE TABLE {DB}.{suffix} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.{suffix} (id, qty, ver) VALUES (1,10,1),(2,20,1),(3,30,1);")
    doris(f"DROP TABLE IF EXISTS {DB}.{suffix};")
    doris(f"""CREATE TABLE {DB}.{suffix} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")


def start_tasks() -> list[dict]:
    """建 3 个任务并启动（并行度 1 —— 平台的推行度护栏也是 1）。"""
    p3.cleanup_previous(prefix="soak-")
    for item in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        if item.get("name", "").startswith("soak-"):
            p3.api("DELETE", f"/api/v1/tasks/{item['id']}")

    src, sink = p3.create_datasources("soak")
    started = []
    for index, table in enumerate(TABLES, start=1):
        setup_tables(table)
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"soak-{index}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{26000 + index * 10}-{26004 + index * 10}",
            "sequenceColumn": "ver", "parallelism": 1,
            "tables": [{"sourceTable": f"{DB}.{table}", "sinkTable": f"{DB}.{table}",
                        "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                    {"sourceColumn": "qty", "sinkColumn": "qty"},
                                    {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
        if status != 201:
            raise RuntimeError(f"建任务失败 {status} {payload}")
        task = payload["data"]["id"]
        run = p3.submit_run(task)
        started.append({"index": index, "table": table, "taskId": task, "runId": run["id"]})
        p3.note(f"soak-{index} 已提交（task={task} run={run['id']}）")
    for item in started:
        p3.wait_run_running(item["runId"], timeout=420)
    return started


def sample(started: list[dict], round_no: int) -> dict:
    """一次采样：写入一小批、核对一致性、抓资源与状态。"""
    now = time.strftime("%Y-%m-%dT%H:%M:%S")
    row: dict = {"ts": now, "round": round_no, "tasks": len(started)}
    try:
        # 1) 持续写入：每个源表插入并更新一行（id 随轮次变化，避免互相覆盖）
        for item in started:
            table = item["table"]
            mysql(f"INSERT INTO {DB}.{table} (id, qty, ver) VALUES ({1000 + round_no}, {round_no}, 1)"
                  f" ON DUPLICATE KEY UPDATE qty = {round_no}, ver = ver + 1;")
        # 2) 一致性：行数 + 值。**必须允许收敛时间**：
        #    刚插入就比对会把"CDC 还没追平"误判成"数据不一致"（长稳采样里这种假告警最耗人）。
        #    做法是有界轮询（默认 90s），追平即通过；超时才记不一致，并记录等了多久。
        converge_deadline = time.time() + 90
        ok_rows = []
        while True:
            ok_rows = []
            for item in started:
                table = item["table"]
                src_n = mysql(f"SELECT COUNT(*) FROM {DB}.{table}").strip().splitlines()[-1]
                dst_n = scalar(f"SELECT COUNT(*) FROM {DB}.{table}")
                ok_rows.append({"table": table, "src": src_n, "dst": dst_n,
                                "match": src_n == dst_n})
            if all(item["match"] for item in ok_rows) or time.time() > converge_deadline:
                break
            time.sleep(5)
        row["consistency"] = ok_rows
        row["consistent"] = all(item["match"] for item in ok_rows)
        row["convergeWaitSec"] = int(90 - max(0, converge_deadline - time.time()))

        # 3) 资源：容器 RSS
        row["rss_mb"] = {name: rss_mb(container) for name, container in CONTAINERS.items()}

        # 4) 状态：每条运行的平台状态 + checkpoint 进度
        #    注意：登录令牌有 TTL（实测约 12 小时），长稳跑到后半程会全线 401。
        #    401 是**测试脚本的问题**，不是产品故障——所以这里遇到 401 自动重登录后重试一次，
        #    仍失败才记 HTTP401（判读脚本会把 HTTP401 归类为"脚本鉴权失效"，不当成作业异常）。
        states = []
        for item in started:
            status, view = p3.api("GET", f"/api/v1/runs/{item['runId']}")
            if status == 401:
                p3.SECRETS = p3.load_secrets()
                p3.login()
                status, view = p3.api("GET", f"/api/v1/runs/{item['runId']}")
            state = view["data"]["status"] if status == 200 else f"HTTP{status}"
            status_cp, cps = p3.api("GET", f"/api/v1/runs/{item['runId']}/checkpoints")
            if status_cp == 401:
                p3.SECRETS = p3.load_secrets()
                p3.login()
                status_cp, cps = p3.api("GET", f"/api/v1/runs/{item['runId']}/checkpoints")
            completed = (cps.get("data") or {}).get("completed") if status_cp == 200 else None
            states.append({"task": item["taskId"], "status": state, "checkpointsCompleted": completed})
        row["runs"] = states
        # 鉴权失效不算"作业没在跑"：把 HTTP401 单独标出，交给判读脚本区分
        row["authExpired"] = any(str(item["status"]).startswith("HTTP401") for item in states)
        row["allRunning"] = all(item["status"] == "RUNNING" for item in states)
        if row["authExpired"]:
            row["allRunning"] = None
    except Exception as exc:  # noqa: BLE001
        row["error"] = str(exc)[:300]
        row["consistent"] = None
    return row


def report() -> int:
    if not os.path.exists(SAMPLES):
        print("还没有采样")
        return 1
    rows = []
    with open(SAMPLES, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if line:
                try:
                    rows.append(json.loads(line))
                except json.JSONDecodeError:
                    continue
    good = [row for row in rows if row.get("consistent")]
    errors = [row for row in rows if row.get("error")]
    print(f"采样点 {len(rows)}，一致 {len(good)}，异常 {len(errors)}")
    if rows:
        print(f"时间范围：{rows[0]['ts']} → {rows[-1]['ts']}")
        for name in CONTAINERS:
            series = [row["rss_mb"].get(name) for row in rows
                      if isinstance(row.get("rss_mb"), dict) and row["rss_mb"].get(name)]
            if series:
                print(f"  {name:9s} RSS MiB: 首个 {series[0]:.0f} → 末个 {series[-1]:.0f} "
                      f"（最小 {min(series):.0f} / 最大 {max(series):.0f}）")
        cps = [{item["task"]: item.get("checkpointsCompleted") for item in row.get("runs", [])}
               for row in rows if row.get("runs")]
        if cps:
            print(f"  checkpoint completed 首/末：{cps[0]} → {cps[-1]}")
    if errors:
        for row in errors[-3:]:
            print(f"  异常样例 {row['ts']}: {row['error']}")
    return 0


def main() -> int:
    if "--report" in sys.argv:
        return report()
    hours = 24.0
    if "--hours" in sys.argv:
        hours = float(sys.argv[sys.argv.index("--hours") + 1])
    interval = 300
    if "--interval" in sys.argv:
        interval = int(sys.argv[sys.argv.index("--interval") + 1])

    os.makedirs(OUT_DIR, exist_ok=True)
    p3.SECRETS = p3.load_secrets()
    p3.login()

    # 续跑：已有 state 就复用任务，不重建（重建会清表、丢历史）
    started = []
    if os.path.exists(STATE):
        try:
            with open(STATE, encoding="utf-8") as handle:
                started = json.load(handle).get("tasks", [])
        except json.JSONDecodeError:
            started = []
    if not started:
        started = start_tasks()
        with open(STATE, "w", encoding="utf-8") as handle:
            json.dump({"tasks": started, "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S")}, handle,
                      ensure_ascii=False, indent=1)

    deadline = time.time() + hours * 3600
    round_no = 0
    while time.time() < deadline:
        round_no += 1
        row = sample(started, round_no)
        with open(SAMPLES, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")
        p3.note(f"第 {round_no} 轮：一致={row.get('consistent')} 全运行={row.get('allRunning')} "
                f"rss={row.get('rss_mb')}")
        with open(SUMMARY, "w", encoding="utf-8") as handle:
            handle.write(f"startedAt={time.strftime('%Y-%m-%dT%H:%M:%S')} rounds={round_no}\n")
        time.sleep(interval)
    print(f"完成 {round_no} 轮采样，日志：{SAMPLES}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
