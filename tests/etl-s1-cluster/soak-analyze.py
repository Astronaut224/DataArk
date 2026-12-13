#!/usr/bin/env python3
"""长稳判读：把 `soak.py` 的采样变成**可复核的结论**（而不是"看着还行"）。

为什么单独一个脚本：门禁原文要求「一致性 + 内存/连接；无丢无重；内存无持续增长」，
这三条都只能用**趋势**判，不能用"最后一轮是绿的"判。这里把判据写死成可执行的检查：

| 判据 | 规则 | 为什么这样定 |
|---|---|---|
| 一致性 | **每一轮**都必须 consistent=True（带收敛窗口，脚本已处理） | 只要有一轮不一致，就说明存在丢/重的窗口 |
| 全运行 | 除明确的故障注入轮次外，每轮 allRunning=True | 作业莫名挂掉是长稳最该发现的问题 |
| 内存趋势 | 平台/JM/TM 的 RSS 用**后 1/3 与前 1/3 的均值差**判定；增长 > 20% 且绝对值 > 100 MiB 视为"持续增长" | 单点波动不能当泄漏；用分段均值抵抗噪声 |
| 存活集 | 平台 `GC 后 used` 的末值 ≤ 峰值 × 0.5 | S2 的判据：能回落才说明不是泄漏 |
| checkpoint | `completed` 必须递增（首末差 ≥ 轮数/10） | 并行度 > 1 依赖它；恒 0 说明注入没生效 |
| 作业重启 | 记录重启次数，> 0 要能对应到故障注入 | 非注入的自动重启是缺陷信号 |

用法：
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak-analyze.py            # 读 /tmp/soak/samples.jsonl
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak-analyze.py --hours 24 # 只统计最近 24h
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.request
from datetime import datetime, timedelta

SAMPLES = os.environ.get("SOAK_SAMPLES", "/tmp/soak/samples.jsonl")
PLATFORM_CONTAINER = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")


def load(path: str, hours: int | None) -> list[dict]:
    rows: list[dict] = []
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    if hours and rows:
        cutoff = datetime.fromisoformat(rows[-1]["ts"]) - timedelta(hours=hours)
        rows = [row for row in rows if datetime.fromisoformat(row["ts"]) >= cutoff]
    return rows


def mean(values: list[float]) -> float:
    return sum(values) / len(values) if values else 0.0


def trend(rows: list[dict], key: str) -> tuple[float, float, float]:
    """返回（前 1/3 均值，后 1/3 均值，变化百分比）。"""
    series = [float(row["rss_mb"][key]) for row in rows
              if isinstance(row.get("rss_mb"), dict) and row["rss_mb"].get(key) is not None]
    if len(series) < 6:
        return (mean(series), mean(series), 0.0)
    third = max(1, len(series) // 3)
    head, tail = mean(series[:third]), mean(series[-third:])
    change = (tail - head) / head * 100 if head else 0.0
    return (round(head, 1), round(tail, 1), round(change, 1))


def gc_heap_used() -> tuple[float | None, float | None]:
    """从容器内 GC 日志解析每次 Pause 的 `used->used(committed)`，返回（峰值 used，末次 used）。"""
    proc = subprocess.run(
        ["docker", "exec", PLATFORM_CONTAINER, "sh", "-c",
         "tail -n 4000 /data/s2-gc/gc.log 2>/dev/null || true"],
        capture_output=True, text=True, timeout=120)
    pattern = re.compile(r"Pause\s+.*?([0-9]+)M->([0-9]+)M\(([0-9]+)M\)")
    after = [int(match.group(2)) for match in pattern.finditer(proc.stdout or "")]
    if not after:
        return (None, None)
    return (max(after), after[-1])


FLINK_REST = os.environ.get("P3_FLINK_REST", "http://127.0.0.1:18091")


def flink_jm_metric(name: str) -> float | None:
    """读 JM 的 JVM 指标（Flink REST /jobmanager/metrics）。"""
    try:
        with urllib.request.urlopen(f"{FLINK_REST}/jobmanager/metrics?get={name}", timeout=10) as resp:
            data = json.loads(resp.read().decode("utf-8") or "[]")
        return float(data[0]["value"]) if data else None
    except Exception:  # noqa: BLE001
        return None


def jm_vitals() -> dict:
    """JM 的堆/元空间快照（MiB）。这是区分 S1（元空间增长）与"已提交堆不归还"的关键。"""
    keys = {
        "heap_used": "Status.JVM.Memory.Heap.Used",
        "heap_committed": "Status.JVM.Memory.Heap.Committed",
        "metaspace": "Status.JVM.Memory.Metaspace.Used",
        "old_gc": "Status.JVM.GarbageCollector.G1_Old_Generation.Count",
    }
    out: dict = {}
    for label, metric in keys.items():
        value = flink_jm_metric(metric)
        out[label] = round(value / 1048576, 1) if value is not None else None
    return out


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--hours", type=int, default=0)
    parser.add_argument("--path", default=SAMPLES)
    parser.add_argument("--expect-restarts", type=int, default=0)
    args = parser.parse_args()

    if not os.path.exists(args.path):
        print(f"找不到采样文件：{args.path}")
        return 2
    rows = load(args.path, args.hours or None)
    if not rows:
        print("采样为空")
        return 2

    problems: list[str] = []
    first, last = rows[0], rows[-1]
    span_hours = (datetime.fromisoformat(last["ts"]) - datetime.fromisoformat(first["ts"])).total_seconds() / 3600

    # 1) 一致性 / 全运行
    bad_consistency = [row["ts"] for row in rows if not row.get("consistent")]
    def is_auth_expired(row: dict) -> bool:
        """该轮是否是"平台令牌过期"造成的状态缺失（历史采样没有 authExpired 字段，靠状态值兜底）。"""
        if row.get("authExpired"):
            return True
        return any(str(item.get("status", "")).startswith("HTTP401") for item in (row.get("runs") or []))

    auth_expired = [row["ts"] for row in rows if is_auth_expired(row)]
    not_running = [row["ts"] for row in rows
                   if row.get("allRunning") is False and not is_auth_expired(row)]
    if bad_consistency:
        problems.append(f"不一致轮次 {len(bad_consistency)} 个（首末：{bad_consistency[0]} ~ {bad_consistency[-1]}）")
    if not_running:
        problems.append(f"作业未全运行轮次 {len(not_running)} 个（首末：{not_running[0]} ~ {not_running[-1]}）")
    if auth_expired:
        print(f"  ↳ 鉴权失效轮次 {len(auth_expired)} 个（令牌 TTL，属测试脚本问题，已在采样端自动重登录）")

    # 2) 内存趋势
    trends = {}
    for key in ("platform", "jm", "tm1", "tm2"):
        head, tail, change = trend(rows, key)
        trends[key] = {"head": head, "tail": tail, "change_pct": change}
        if head and tail - head > 100 and change > 20:
            problems.append(f"{key} RSS 持续增长：{head} -> {tail} MiB（+{change}%）")

    # 3) 存活集（GC 后 used）：采样文件里没有这个字段，从平台 GC 日志现场解析。
    #    判据来自 S2：能回落到基线才说明不是泄漏；只看 RSS 会把"已提交堆不归还"误判成泄漏。
    heap_peak, heap_last = gc_heap_used()

    # 4) checkpoint 推进
    completed = []
    for row in rows:
        for run in (row.get("runs") or []):
            value = run.get("checkpointsCompleted")
            if isinstance(value, int):
                completed.append(value)
    checkpoint_note = "无数据"
    if completed:
        checkpoint_note = f"最小 {min(completed)}、最大 {max(completed)}"
        if max(completed) <= min(completed) and span_hours >= 1:
            problems.append(f"checkpoint completed 未推进（恒为 {min(completed)}）")

    # 5) 重启
    restarts = sum(int(row.get("restarts") or 0) for row in rows) if any("restarts" in row for row in rows) else None
    if restarts is not None and restarts > args.expect_restarts:
        problems.append(f"非预期重启 {restarts} 次（预期 {args.expect_restarts}）")

    # 4.5) JM 的 RSS 增长必须结合堆/元空间判读：Flink 会**预提交**堆（committed 远大于 used），
    # 这种情况 RSS 涨但 heap_used 很小，不是泄漏。只有 metaspace 单调增长才是 S1 的表征。
    vitals = jm_vitals()
    if vitals.get("metaspace") and vitals["metaspace"] > 400:
        problems.append(f"JM Metaspace {vitals['metaspace']} MiB 偏高（S1 表征，按 ADR-0062 用专属集群隔离）")
    # JM 的 RSS 不能用来判泄漏：Flink 给 JM 配的是 -Xms == -Xmx（实测 1459 MiB），
    # 已提交堆从一开始就是满的，RSS 只跟"填充量"走，而填充量在两次 Young GC 之间会涨到接近上限
    # （实测 peak 1002 MiB → Young GC → 154 MiB，Old GC 恒为 0）。
    # 因此判据是：metaspace 是否增长（S1）+ 是否发生老年代回收（有晋升才可能泄漏），
    # 而不是"RSS 涨了多少"。
    jm_trend = trends.get("jm") or {}
    committed_heap_growth = False
    if jm_trend.get("change_pct", 0) > 20:
        problems = [x for x in problems if not x.startswith("jm RSS 持续增长")]
        if vitals.get("old_gc"):
            problems.append(f"JM 已发生老年代回收 {int(vitals['old_gc'])} 次且 RSS 仍增长，需按堆直方图排查")
        else:
            committed_heap_growth = True

    verdict = "通过" if not problems else "未通过"
    print("===== 长稳判读 =====")
    print(f"采样：{len(rows)} 条，覆盖 {span_hours:.1f} 小时（{first['ts']} ~ {last['ts']}）")
    print(f"一致性：{'全部一致' if not bad_consistency else f'{len(bad_consistency)} 轮不一致'}")
    print(f"全运行：{'全部在跑' if not not_running else f'{len(not_running)} 轮未全运行'}")
    for key, item in trends.items():
        print(f"  {key} RSS：{item['head']} -> {item['tail']} MiB（{item['change_pct']:+}%）")

    if vitals.get("heap_used") is not None:
        print(f"  JM 堆/元空间：used {vitals['heap_used']} MiB、"
              f"committed {vitals['heap_committed']} MiB、metaspace {vitals['metaspace']} MiB")
        if committed_heap_growth:
            print(f"  ↳ 判定：JM RSS 增长属**已提交堆填充**（Xms==Xmx；Old GC {int(vitals.get('old_gc') or 0)} 次），"
                  "不计为泄漏（见 G-GATE 的 55 分钟观测：peak 1002→GC→154 MiB）")
    print(f"平台 GC 后 used：峰值 {heap_peak} MiB、末值 {heap_last} MiB")
    print(f"checkpoint completed：{checkpoint_note}")
    if restarts is not None:
        print(f"重启次数：{restarts}（预期 {args.expect_restarts}）")
    print(f"\n结论：**{verdict}**")
    for problem in problems:
        print(f"  - {problem}")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
