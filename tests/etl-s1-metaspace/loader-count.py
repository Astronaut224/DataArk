#!/usr/bin/env python3
"""S1 定论：`ChildFirstClassLoader` 实例数是否随提交次数线性增长（用 JFR 数，不用 jcmd grep）。

## 为什么换测量方法

此前用 `jcmd 1 GC.class_histogram | grep ChildFirstClassLoader` 数加载器实例，
得到 0/1，据此推断"每作业加载器已被回收、类在长命加载器上"——**这个推断是错的**。
JFR 的 `jdk.ClassLoaderStatistics` 事件显示：同一时刻有 **16 个 `ChildFirstClassLoader`**、
合计持有 55 072 个类。说明 jcmd 直方图那次根本没数到（方法不可靠），
而"每作业残留一个用户代码加载器"的**原始诊断是对的**。

教训：数"某类实例有几个"这种问题，直方图的 grep 靠不住（类名匹配、时机、采样都可能坑），
`jdk.ClassLoaderStatistics` 是按加载器逐条报的，才是可靠口径。

## 做法（有界：重启 JM + 3 次提交）

1. 重启 JM（清零），确认基线加载器数；
2. 每次提交→运行→取消，用 JFR 抓一次 ClassLoaderStatistics，统计
   `ChildFirstClassLoader` 的**实例数**与**其持有的类数**；
3. 判断实例数是否等于提交次数（线性），以及 Metaspace 增量。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/loader-count.py [--rounds 3]
"""
from __future__ import annotations

import argparse
import collections
import json
import os
import re
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

JM = "dataark-loop-flink-jm-1"
MB = 1024 * 1024
WORK = os.path.join(ROOT, ".loop-s1")


def sh(cmd: str, timeout: int = 120) -> str:
    proc = subprocess.run(["docker", "exec", JM, "sh", "-c", cmd],
                          capture_output=True, text=True, timeout=timeout)
    return proc.stdout


def metaspace_mb() -> float:
    raw = sh("curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get="
             "Status.JVM.Memory.Metaspace.Used'")
    for item in json.loads(raw or "[]"):
        if item["id"].endswith("Metaspace.Used"):
            return int(item["value"]) / MB
    return -1.0


def loader_stats(label: str) -> dict:
    """用 JFR 抓一次 ClassLoaderStatistics 并聚合（可靠口径）。"""
    name = f"s1{int(time.time())}"
    sh(f"jcmd 1 JFR.start name={name} settings=profile filename=/tmp/{name}.jfr >/dev/null 2>&1")
    time.sleep(3)
    sh(f"jcmd 1 JFR.dump name={name} filename=/tmp/{name}.jfr >/dev/null 2>&1; "
       f"jcmd 1 JFR.stop name={name} >/dev/null 2>&1")
    text = sh(f"jfr print --events jdk.ClassLoaderStatistics /tmp/{name}.jfr 2>/dev/null", 300)
    sh(f"rm -f /tmp/{name}.jfr")

    blocks = text.split("jdk.ClassLoaderStatistics {")[1:]
    per_type: dict[str, dict[str, int]] = collections.defaultdict(
        lambda: {"events": 0, "classes": 0})
    for b in blocks:
        m_loader = re.search(r"classLoader = (.+?) \(id", b)
        m_count = re.search(r"classCount = (\d+)", b)
        if not m_loader or not m_count:
            continue
        key = m_loader.group(1).strip()
        per_type[key]["events"] += 1
        per_type[key]["classes"] += int(m_count.group(1))

    child = per_type.get("org.apache.flink.util.ChildFirstClassLoader",
                         {"events": 0, "classes": 0})
    row = {"label": label, "mb": metaspace_mb(),
           "childfirst_instances": child["events"], "childfirst_classes": child["classes"]}
    print(f"    {label:<26} metaspace={row['mb']:7.1f}MiB  "
          f"ChildFirstClassLoader={row['childfirst_instances']:3d} 个  "
          f"持有类 {row['childfirst_classes']:6d}")
    return row


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--no-restart", action="store_true")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-lc-")

    p3.log(f"S1 定论：加载器实例数 vs 提交次数（{args.rounds} 轮，JFR 口径）")
    if not args.no_restart:
        p3.note("重启 JM 以取得干净基线")
        p3.run(["docker", "restart", JM])

        def up() -> bool:
            try:
                return metaspace_mb() > 0
            except Exception:  # noqa: BLE001
                return False

        p3.wait_until(up, 300, "JM 重新可用", interval=5.0)
        time.sleep(10)

    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()
    src, sink = p3.create_datasources("lcount")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}

    rows = [loader_stats("基线（无作业）")]

    for index in range(1, args.rounds + 1):
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"g-lc-{index}", "sourceDatasourceId": src, "sinkDatasourceId": sink,
            "serverId": f"{23980 + index * 4}-{23983 + index * 4}",
            "sharedTableWriteAcknowledged": True, "tables": [table]})
        assert status == 201, (status, payload)
        task = payload["data"]["id"]
        run = p3.submit_run(task)
        p3.wait_run_running(run["id"])
        time.sleep(15)
        p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
        p3.wait_run_gone(task)
        time.sleep(3)
        rows.append(loader_stats(f"第 {index} 次提交后"))

    print()
    base, last = rows[0], rows[-1]
    n = len(rows) - 1
    delta_inst = last["childfirst_instances"] - base["childfirst_instances"]
    delta_mb = last["mb"] - base["mb"]
    p3.note(f"提交 {n} 次：加载器实例 {base['childfirst_instances']} → "
            f"{last['childfirst_instances']}（+{delta_inst}），Metaspace {delta_mb:+.1f} MiB")

    if delta_inst >= n:
        p3.ok(f"实例数与提交次数同步增长（+{delta_inst} 次提交 {n}）⇒ "
              "**每个作业的确残留一个用户代码类加载器**，原始诊断成立、此前的「更正」不成立")
    elif delta_inst == 0:
        p3.note("实例数未增长 ⇒ 加载器被回收，类应由别的路径驻留（与 JFR 历史观测矛盾，需复核）")
    else:
        p3.note(f"实例数增长 {delta_inst} 少于提交次数 {n}，可能部分被回收，需更大样本")

    return 0


if __name__ == "__main__":
    sys.exit(main())
