#!/usr/bin/env python3
"""S1：读 ClassesLoaded / ClassesUnloaded / Metaspace 三个指标，判断"类到底有没有被卸载"。

为什么这一步决定归因：
- 若 ClassesUnloaded 跟着 ClassesLoaded 一起涨 ⇒ 类加载器被回收、类被卸载，
  Metaspace 增长就必须来自**另一条不卸载的路径**（长命加载器）；
- 若 ClassesUnloaded 基本不动 ⇒ 类确实从没被卸载，问题就是"加载到了长命加载器上"。

配合"取消后类加载器实例数回到 0/1"一起看，就能把 §10 的推断变成结论（或推翻它）。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/unload-check.py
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
METRICS = ("Status.JVM.Memory.Metaspace.Used,Status.JVM.ClassLoader.ClassesLoaded,"
           "Status.JVM.ClassLoader.ClassesUnloaded")


def metrics() -> dict[str, float]:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  f"curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get={METRICS}'"])
    out: dict[str, float] = {}
    for item in json.loads(raw):
        full = item["id"]
        if full.endswith("Metaspace.Used"):
            out["Metaspace"] = float(item["value"])
        elif full.endswith("ClassesLoaded"):
            out["ClassesLoaded"] = float(item["value"])
        elif full.endswith("ClassesUnloaded"):
            out["ClassesUnloaded"] = float(item["value"])
    return out


def loader_instances() -> int:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "jcmd 1 GC.class_histogram 2>/dev/null | grep -i ChildFirstClassLoader || true"])
    total = 0
    for line in raw.strip().splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0].isdigit():
            total += int(parts[0])
    return total


def gc() -> None:
    p3.run(["docker", "exec", JM, "sh", "-c", "jcmd 1 GC.run >/dev/null 2>&1 || true"])
    time.sleep(2)


def sample(label: str) -> dict:
    gc()
    m = metrics()
    row = {"label": label, "mb": m.get("Metaspace", -1) / MB,
           "loaded": int(m.get("ClassesLoaded", -1)),
           "unloaded": int(m.get("ClassesUnloaded", -1)),
           "loaders": loader_instances()}
    print(f"    {label:<28} meta={row['mb']:7.1f}MiB  已加载={row['loaded']:6d}  "
          f"已卸载={row['unloaded']:5d}  加载器实例={row['loaders']}")
    return row


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-s1unl-")

    p3.log("S1：类到底有没有被卸载（ClassesLoaded vs ClassesUnloaded）")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    src, sink = p3.create_datasources("s1unl")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-s1unl-1", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "23960-23963", "sharedTableWriteAcknowledged": True, "tables": [table]})
    assert status == 201, (status, payload)
    task = payload["data"]["id"]

    base = sample("① 提交前")

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    time.sleep(25)  # 让作业把类都初始化出来
    running = sample("② 运行 25s")

    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task)
    time.sleep(5)
    after = sample("③ 取消后 + FullGC")

    print()
    p3.note(f"运行期：类 +{running['loaded'] - base['loaded']}，"
            f"卸载 +{running['unloaded'] - base['unloaded']}，"
            f"Metaspace {running['mb'] - base['mb']:+.1f} MiB")
    p3.note(f"取消后：类 +{after['loaded'] - running['loaded']}，"
            f"卸载 +{after['unloaded'] - running['unloaded']}，"
            f"Metaspace {after['mb'] - running['mb']:+.1f} MiB")
    p3.note(f"全程：加载器实例 {base['loaders']} → {running['loaders']} → {after['loaders']}")

    grew = after["mb"] - base["mb"]
    unloaded = after["unloaded"] - base["unloaded"]
    loaded = after["loaded"] - base["loaded"]
    if unloaded < loaded * 0.2 and grew > 5:
        p3.ok(f"类几乎没被卸载（加载 {loaded} / 卸载 {unloaded}），Metaspace 净增 {grew:.1f} MiB "
              "⇒ 归因成立：类加载到了**不卸载的长命加载器**上")
    elif unloaded > loaded * 0.8:
        p3.ok(f"类基本都被卸载了（加载 {loaded} / 卸载 {unloaded}），但 Metaspace 仍净增 {grew:.1f} MiB "
              "⇒ 增长来自**非类元数据**（或 Metaspace 未归还给 OS），归因需修正")
    else:
        p3.note(f"部分卸载（加载 {loaded} / 卸载 {unloaded}），净增 {grew:.1f} MiB，需更大样本")

    if after["loaders"] <= 1 and grew > 5:
        p3.note("取消后加载器实例已回落但 Metaspace 未回落 ⇒ 类确实驻留在进程级加载器上")

    return 0


if __name__ == "__main__":
    sys.exit(main())
