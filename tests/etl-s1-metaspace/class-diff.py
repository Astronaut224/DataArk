#!/usr/bin/env python3
"""S1 差分诊断：提交一次作业，对比提交前后的类直方图，看**到底哪些类在涨**。

为什么必须做：此前文档把 S1 归因为「每提交一次残留一个 ChildFirstClassLoader」。
但 2026-12-11 实测的 JM 堆直方图里**根本没有这个类**（只有 1 个 SubmoduleClassLoader、
8 个 PluginClassLoader、1 个 AppClassLoader），而 Metaspace 确实每次提交 +10.9 MiB、
Full GC 回收不掉、重启才回落。说明归因需要修正——先看清是哪些类在长。

方法：jcmd GC.class_histogram 取两次（提交前/提交后 + FullGC），按类名做差分，
输出「新增实例数」和「新增类」的前 N 名。类名就是证据，不需要再猜。

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/class-diff.py
"""
from __future__ import annotations

import os
import re
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

JM = "dataark-loop-flink-jm-1"
MB = 1024 * 1024
# 直方图行： "  123:      4567       890123  some.Class (module)"
LINE = re.compile(r"^\s*\d+:\s+(\d+)\s+(\d+)\s+(\S+)")


# 注意：本脚本用直方图 diff，适合看"哪些**类**在涨"；
# 但它**不适合**数"类加载器有几个"——2026-12-11 实测该方法会漏报（数出 0/1，实际 16 个）。
# 数加载器请用 loader-count.py（JFR jdk.ClassLoaderStatistics 口径）。
def histogram() -> dict[str, tuple[int, int]]:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "jcmd 1 GC.class_histogram 2>/dev/null"])
    result: dict[str, tuple[int, int]] = {}
    for line in raw.splitlines():
        m = LINE.match(line)
        if m:
            instances, byts, name = int(m.group(1)), int(m.group(2)), m.group(3)
            result[name] = (instances, byts)
    return result


def metaspace_mb() -> float:
    raw = p3.run(["docker", "exec", JM, "sh", "-c",
                  "curl -s 'http://127.0.0.1:8081/jobmanager/metrics?get="
                  "Status.JVM.Memory.Metaspace.Used'"])
    import json
    for item in json.loads(raw):
        if item["id"].endswith("Metaspace.Used"):
            return int(item["value"]) / MB
    return -1


def full_gc() -> None:
    p3.run(["docker", "exec", JM, "sh", "-c", "jcmd 1 GC.run >/dev/null 2>&1 || true"])
    time.sleep(2)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-s1diff-")

    p3.log("S1 差分：提交一次作业，看哪些类在增长")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    src, sink = p3.create_datasources("s1diff")
    table = {"sourceTable": f"{p3.DB}.p3_orders", "sinkTable": f"{p3.DB}.p3_orders",
             "columns": p3.columns_of("p3")}

    full_gc()
    before_meta = metaspace_mb()
    before = histogram()
    print(f"    提交前：Metaspace {before_meta:.1f} MiB，{len(before)} 个类，"
          f"合计 {sum(v[0] for v in before.values())} 实例")

    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "g-s1diff-1", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "23801-23804", "sharedTableWriteAcknowledged": True, "tables": [table]})
    if status != 201:
        p3.bad("建任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]
    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task)
    time.sleep(3)

    full_gc()
    after_meta = metaspace_mb()
    after = histogram()
    print(f"    提交后：Metaspace {after_meta:.1f} MiB，{len(after)} 个类，"
          f"合计 {sum(v[0] for v in after.values())} 实例")
    p3.note(f"Metaspace 变化 {after_meta - before_meta:+.1f} MiB；"
            f"类数量变化 {len(after) - len(before):+d}")

    # ① 全新出现的类（这是"每次提交都加载新类"的直接证据）
    new_classes = sorted(set(after) - set(before),
                         key=lambda name: after[name][1], reverse=True)
    print(f"\n    ① 新出现的类：{len(new_classes)} 个")
    for name in new_classes[:15]:
        print(f"       {after[name][0]:6d} 实例  {after[name][1]:9d} B  {name}")
    if new_classes:
        top = new_classes[:10]
        print(f"       仅前 10 个新类就占 {sum(after[n][1] for n in top) / MB:.2f} MiB")

    # ② 实例数增长最多的已有类
    grown = [(name, after[name][0] - before[name][0], after[name][1] - before[name][1])
             for name in (set(after) & set(before))
             if after[name][0] > before[name][0]]
    grown.sort(key=lambda item: item[2], reverse=True)
    print(f"\n    ② 实例数增长的已有类：{len(grown)} 个，前 12：")
    for name, inst, byts in grown[:12]:
        print(f"       +{inst:6d} 实例  +{byts:9d} B  {name}")

    # ③ 结论性判断
    print()
    if new_classes:
        p3.ok(f"每次提交都会加载**新的类**（{len(new_classes)} 个），"
              "这些类无法卸载 ⇒ Metaspace 只能随提交次数单增")
    else:
        p3.note("本次没有出现全新类名（可能类名相同但由新类加载器重复加载）")
    for name in new_classes[:15]:
        if "ClassLoader" in name:
            p3.note(f"新类中含类加载器相关类型：{name}")

    print("\n    —— 排查：堆里是否存在用户代码类加载器实例 ——")
    for name, (inst, byts) in sorted(after.items(), key=lambda kv: kv[1][1], reverse=True):
        if "ClassLoader" in name:
            print(f"       {inst:6d} 实例  {byts:9d} B  {name}")
    if not any("ChildFirst" in name for name in after):
        p3.note("堆里**没有** ChildFirstClassLoader 实例 —— 此前文档的归因需要更正")

    # ---------- ④ 决定性测试：**同一个任务**再提交一次 ----------
    # 这一轮能区分两种完全不同的机制：
    #   A. 每次提交都**生成新类**（Janino/Calcite/lambda）→ 类名集合还会再涨；
    #   B. 同一批类被**新的类加载器重复加载** → 类名集合不变，但 Metaspace 仍涨。
    # 两者的修法完全不同，所以值得多跑一轮。
    print("\n    —— ④ 同一任务再提交一次（区分「生成新类」与「重复加载同名类」）——")
    full_gc()
    mid_meta = metaspace_mb()
    mid = histogram()

    run2 = p3.submit_run(task)
    p3.wait_run_running(run2["id"])
    p3.api("POST", f"/api/v1/runs/{run2['id']}/cancel", None)
    p3.wait_run_gone(task)
    time.sleep(3)
    full_gc()
    after2_meta = metaspace_mb()
    after2 = histogram()

    new2 = sorted(set(after2) - set(mid), key=lambda n: after2[n][1], reverse=True)
    print(f"    Metaspace {mid_meta:.1f} → {after2_meta:.1f} MiB（{after2_meta - mid_meta:+.1f}）")
    print(f"    新增类名 {len(new2)} 个；类数 {len(mid)} → {len(after2)}")
    if new2:
        for name in new2[:8]:
            print(f"       {after2[name][0]:6d} 实例  {name}")
        p3.note("第二次提交仍产生**新类名** ⇒ 机制偏 A：每次提交都在生成新类")
    elif after2_meta - mid_meta > 1:
        p3.note(f"类名没涨但 Metaspace 涨了 {after2_meta - mid_meta:.1f} MiB "
                "⇒ 机制偏 B：同名类被新加载器重复加载（或类名相同但字节不同）")
    else:
        p3.note("第二次提交既没涨类名也没涨 Metaspace —— 与前面 10.9 MiB/次 的结论矛盾，需复核")

    print(f"\n==> 任务 {task} 保留供排查")
    return 0


if __name__ == "__main__":
    sys.exit(main())
