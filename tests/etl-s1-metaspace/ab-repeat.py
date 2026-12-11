#!/usr/bin/env python3
"""S1 对照实验：**同一任务重复提交** vs **不同任务各提交一次**，看哪个才让 Metaspace 涨。

为什么必须做这个对照：两轮实测出现了矛盾——
- 用 5 个**不同任务**（内容相同、仅名字不同）各提交一次：Metaspace 77.7 → 132.0 MiB（约 +10.9 MiB/次）；
- 拿**同一个任务**再提交一次：Metaspace 82.2 → 82.2 MiB（**+0.0**）。

如果"每次提交都涨"不成立，容量模型（方案 C 的输入）就会算错——所以先把这个前提钉死。
两组各 3 轮，交替测量，全程有界（共 6 次提交）。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/ab-repeat.py
"""
from __future__ import annotations

import json
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

JM = "dataark-loop-flink-jm-1"
MB = 1024 * 1024


def metaspace_mb() -> float:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get="
                  "Status.JVM.Memory.Metaspace.Used'"])
    for item in json.loads(raw):
        if item["id"].endswith("Metaspace.Used"):
            return int(item["value"]) / MB
    return -1


def class_count() -> int:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "jcmd 1 GC.class_histogram 2>/dev/null | wc -l"])
    return int(raw.strip() or 0)


def full_gc() -> None:
    p3.run(["docker", "exec", JM, "sh", "-c", "jcmd 1 GC.run >/dev/null 2>&1 || true"])
    time.sleep(2)


def measure(label: str) -> dict:
    full_gc()
    used = metaspace_mb()
    classes = class_count()
    print(f"    {label:<34} metaspace={used:7.1f} MiB  直方图行数={classes}")
    return {"label": label, "mb": used, "classes": classes}


def run_once(task: str) -> None:
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task)
    time.sleep(3)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-s1ab-")

    p3.log("S1 对照：同一任务重复 vs 不同任务各一次")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    src, sink = p3.create_datasources("s1ab")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}

    def new_task(index: int) -> str:
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"g-s1ab-{index}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{23900 + index * 4}-{23903 + index * 4}",
            "sharedTableWriteAcknowledged": True, "tables": [table]})
        assert status == 201, (status, payload)
        return payload["data"]["id"]

    first = new_task(1)
    base = measure("基线（已建任务，未提交）")

    print("\n    【A 组】同一任务连续提交 3 次")
    same_rows = [base]
    for index in range(1, 4):
        run_once(first)
        same_rows.append(measure(f"A{index}: 同一任务第 {index} 次"))

    print("\n    【B 组】3 个不同任务各提交 1 次")
    diff_rows = [same_rows[-1]]
    for index in range(2, 5):
        task = new_task(index)
        run_once(task)
        diff_rows.append(measure(f"B{index - 1}: 不同任务 {index}"))

    print()
    same_growth = same_rows[-1]["mb"] - same_rows[0]["mb"]
    diff_growth = diff_rows[-1]["mb"] - diff_rows[0]["mb"]
    p3.note(f"A 组（同一任务 3 次）增长 {same_growth:+.1f} MiB ⇒ 每次 {same_growth / 3:+.1f} MiB")
    p3.note(f"B 组（不同任务 3 次）增长 {diff_growth:+.1f} MiB ⇒ 每次 {diff_growth / 3:+.1f} MiB")

    if abs(diff_growth) > 3 and abs(same_growth) < 3:
        p3.ok("结论：**不同任务**才涨，同一任务重复提交基本不涨 "
              "⇒ 泄漏与「提交次数」无关，与「不同任务/配置」有关")
    elif abs(same_growth) > 3 and abs(diff_growth) > 3:
        p3.ok("结论：两种都涨 ⇒ 泄漏与提交次数相关（此前 10.9 MiB/次 的结论成立）")
    elif abs(same_growth) < 3 and abs(diff_growth) < 3:
        p3.note("两组都不明显增长 —— 说明此前 10.9 MiB/次 可能是测量噪声或一次性初始化，需复核")
    else:
        p3.note("两组差异不明显，样本太小，建议加大轮次再判")

    return 0


if __name__ == "__main__":
    sys.exit(main())
