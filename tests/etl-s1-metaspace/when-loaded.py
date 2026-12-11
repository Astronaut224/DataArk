#!/usr/bin/env python3
"""S1：类到底在**提交时**加载，还是**运行时**加载？——决定方案 A 是否有效。

为什么这一步对决策关键：
- 若类在**提交阶段**（解析 YAML / 构建作业图 / 配置类初始化）就加载完，
  那么"每作业一个 JM"（应用模式，方案 A）**能解决**——每次提交都是新进程；
- 若类是在**作业运行期间**逐步加载的，那么长期运行的单 JM 仍会涨，
  但"每作业一个 JM"同样能解决（进程随作业结束退出）；
- 真正的区别在于：**能不能靠"重启 JM"之外的更小动作回收**，以及**增长是否与运行时长相关**。

做法（1 次提交，4 个采样点）：
    提交前 → 刚提交（未 RUNNING）→ RUNNING 稳定后 → 取消后(+FullGC)
每个采样点记录 Metaspace 与类直方图行数。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/when-loaded.py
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


def snapshot() -> tuple[float, int, int]:
    """(Metaspace MB, 直方图行数≈已加载类数, 实例总数)。"""
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get="
                  "Status.JVM.Memory.Metaspace.Used,Status.JVM.ClassLoader.ClassesLoaded'"])
    used = classes_loaded = 0
    for item in json.loads(raw):
        if item["id"].endswith("Metaspace.Used"):
            used = int(item["value"])
        elif item["id"].endswith("ClassesLoaded"):
            classes_loaded = int(item["value"])
    return used / MB, classes_loaded, 0


def full_gc() -> None:
    p3.run(["docker", "exec", JM, "sh", "-c", "jcmd 1 GC.run >/dev/null 2>&1 || true"])
    time.sleep(2)


def show(label: str, prev: float | None) -> float:
    full_gc()
    used, loaded, _ = snapshot()
    delta = "" if prev is None else f"  (Δ {used - prev:+.1f} MiB)"
    print(f"    {label:<30} metaspace={used:7.1f} MiB  已加载类={loaded:6d}{delta}")
    return used


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-s1when-")

    p3.log("S1：类在提交时加载，还是运行时加载？")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    src, sink = p3.create_datasources("s1when")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}
    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-s1when-1", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "23950-23953", "sharedTableWriteAcknowledged": True, "tables": [table]})
    assert status == 201, (status, payload)
    task = payload["data"]["id"]

    before = show("① 提交前", None)

    # 发起提交后**立刻**采样（此时 JM 正在解析/构建作业图）
    run_id_holder: dict[str, str] = {}

    import threading
    def submit_thread() -> None:
        run = p3.submit_run(task)
        run_id_holder["id"] = run["id"]

    thread = threading.Thread(target=submit_thread)
    thread.start()
    time.sleep(2)
    during = show("② 提交中（+2s）", before)
    thread.join()
    run_id = run_id_holder.get("id", "")

    p3.wait_run_running(run_id)
    running = show("③ 已 RUNNING 稳定", during)

    # 让作业跑一会儿，看运行期是否继续加载类
    time.sleep(20)
    later = show("④ 运行 20s 后", running)

    p3.api("POST", f"/api/v1/runs/{run_id}/cancel", None)
    p3.wait_run_gone(task)
    time.sleep(3)
    after = show("⑤ 取消后（+FullGC）", later)

    print()
    p3.note(f"提交阶段增长 {during - before:+.1f} MiB")
    p3.note(f"进入 RUNNING 增长 {running - during:+.1f} MiB")
    p3.note(f"运行 20s 增长 {later - running:+.1f} MiB")
    p3.note(f"取消后相对运行中 {after - later:+.1f} MiB")

    submit_cost = during - before
    run_cost = running - during
    if submit_cost > run_cost * 2 and submit_cost > 3:
        p3.ok("类主要在**提交阶段**加载 ⇒ 每作业一个 JM（方案 A）能根治这类增长")
    elif run_cost > submit_cost:
        p3.note("类主要在**运行阶段**加载 ⇒ 与运行时长相关；方案 A 仍能解决（进程随作业退出）")
    else:
        p3.note("两个阶段都有增长，量级接近")

    if after >= later - 2:
        p3.note("取消后未回收（与 S1 一致：必须重启 JM 才能回落）")
    else:
        p3.ok(f"取消后回收了 {later - after:.1f} MiB（说明部分类是可卸载的）")

    return 0


if __name__ == "__main__":
    sys.exit(main())
