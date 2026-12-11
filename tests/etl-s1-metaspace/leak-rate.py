#!/usr/bin/env python3
"""S1 定量：逐次提交测量 JM Metaspace 增长，算出「每次提交泄漏多少 / 还能提交几次」。

为什么需要这张表：S1 的三条候选方案都依赖同一个数——**每次提交到底涨多少、能不能回收**。
没有这个数，"应用模式 / 升级 Flink / 容量模型"只能靠猜；有了它，
容量模型可以直接给出阈值（配合 dataark.engine.min-jm-metaspace-headroom-mb）。

做法（全程有界，最多 6 次提交，不做长跑）：
1. 记录基线（JM 刚起、无作业）；
2. 每次提交 → 等 RUNNING → 取消 → 等 STOPPED → 记录 Metaspace 与类加载器数；
3. 中间做一次 full GC（jcmd GC.run），确认是否真的回收不掉；
4. 汇总线性增长速率与「在当前上限下还能提交几次」。
5. 最后重启 JM，确认基线回落（证明是进程内驻留，不是集群永久损失）。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/leak-rate.py [--rounds 6]
"""
from __future__ import annotations

import argparse
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

JM = "dataark-loop-flink-jm-1"
MB = 1024 * 1024


def jm_metaspace() -> tuple[int, int, int]:
    """(used, max, classesLoaded)，字节。"""
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get="
                  "Status.JVM.Memory.Metaspace.Used,Status.JVM.Memory.Metaspace.Max,"
                  "Status.JVM.ClassLoader.ClassesLoaded'"])
    import json
    used = max_bytes = classes = 0
    for item in json.loads(raw):
        if item["id"].endswith("Metaspace.Used"):
            used = int(item["value"])
        elif item["id"].endswith("Metaspace.Max"):
            max_bytes = int(item["value"])
        elif item["id"].endswith("ClassesLoaded"):
            classes = int(item["value"])
    return used, max_bytes, classes


def classloader_count() -> int:
    """JM 堆里 ChildFirstClassLoader 的实例数（jcmd 直方图）。"""
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "jcmd 1 GC.class_histogram 2>/dev/null | grep -i ChildFirstClassLoader || true"])
    total = 0
    for line in raw.strip().splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[0].isdigit():
            total += int(parts[0])
    return total


def full_gc() -> None:
    p3.run(["docker", "exec", JM, "sh", "-c", "jcmd 1 GC.run >/dev/null 2>&1 || true"])
    time.sleep(2)


def snapshot(label: str) -> dict:
    used, cap, classes = jm_metaspace()
    loaders = classloader_count()
    row = {"label": label, "used_mb": used / MB, "max_mb": cap / MB,
           "classes": classes, "loaders": loaders}
    print(f"    {label:<26} metaspace={row['used_mb']:7.1f}/{row['max_mb']:.0f} MiB  "
          f"classes={classes:6d}  类加载器={loaders}")
    return row


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--rounds", type=int, default=6)
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-s1-")

    p3.log(f"S1 定量：逐次提交测 Metaspace 增长（{args.rounds} 轮，全程有界）")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    rows = [snapshot("基线（无作业）")]

    src, sink = p3.create_datasources("s1rate")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}

    for index in range(1, args.rounds + 1):
        status, payload = p3.api("POST", "/api/v1/tasks", {
            "name": f"g-s1-rate-{index}", "sourceDatasourceId": src,
            "sinkDatasourceId": sink, "serverId": f"{23600 + index * 4}-{23603 + index * 4}",
            "sharedTableWriteAcknowledged": True, "tables": [table]})
        if status != 201:
            p3.bad(f"第 {index} 次建任务", f"{status} {payload}")
            break
        task = payload["data"]["id"]

        run = p3.submit_run(task)
        try:
            p3.wait_run_running(run["id"])
        except Exception as e:  # noqa: BLE001
            p3.bad(f"第 {index} 次提交未进入 RUNNING", str(e)[:120])
            break

        # 取消并等它真正停下来（否则测量会把"还在跑"算进增长）
        p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
        p3.wait_run_gone(task)
        time.sleep(3)
        full_gc()
        rows.append(snapshot(f"第 {index} 次提交 + 取消 + FullGC"))

    # ---------- 速率与上限 ----------
    print()
    baseline = rows[0]
    last = rows[-1]
    grown = last["used_mb"] - baseline["used_mb"]
    n = len(rows) - 1
    if n > 0:
        per = grown / n
        headroom = last["max_mb"] - last["used_mb"]
        capacity = int(headroom / per) if per > 0 else 999
        p3.note(f"总计增长 {grown:.1f} MiB / {n} 次提交 ⇒ **约 {per:.1f} MiB per 提交**")
        p3.note(f"类加载器实例：{baseline['loaders']} → {last['loaders']}"
                f"（+{last['loaders'] - baseline['loaders']}）")
        p3.note(f"当前余量 {headroom:.1f} MiB ⇒ 按此速率**还能提交约 {capacity} 次**")

        if last["loaders"] > baseline["loaders"]:
            p3.ok("每次提交都残留类加载器（与 S1 描述一致）")
        else:
            p3.bad("类加载器未随提交增长", "与 S1 描述不符，需重新审视结论")
        if per > 5:
            p3.ok(f"增长不可忽略（{per:.1f} MiB/次），容量模型必须计入")
        else:
            p3.note(f"单次增长 {per:.1f} MiB 较小，注意测量噪声")

    print("\n    —— 重启 JM，确认基线回落（证明是进程内驻留，不是集群永久损失）——")
    p3.run(["docker", "restart", JM])

    def jm_back():
        try:
            used, _, _ = jm_metaspace()
            return used > 0
        except Exception:  # noqa: BLE001
            return False

    p3.wait_until(jm_back, 300, "JM 重新可用", interval=5.0)
    time.sleep(8)
    after = snapshot("JM 重启后")
    if after["used_mb"] < last["used_mb"] - 20:
        p3.ok(f"重启后回落 {last['used_mb'] - after['used_mb']:.0f} MiB（驻留在进程内，重启可回收）")
    else:
        p3.bad("重启后未明显回落", f"{last['used_mb']:.0f} → {after['used_mb']:.0f} MiB")

    print(f"\n==> 任务 {src}/{sink} 保留；如需清理：cleanup_previous('g-s1-')")
    return 0


if __name__ == "__main__":
    sys.exit(main())
