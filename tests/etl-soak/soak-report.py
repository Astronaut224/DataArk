#!/usr/bin/env python3
"""长稳报告生成器（由 soak-ctl.sh report 调用）。

输入：`<dir>/samples.jsonl`、`<dir>/meta.json`、可选 `<dir>/stopped-at.txt`
输出：`<dir>/report.md` + `<dir>/report.json`

判据与 `soak-analyze.py` 保持一致（那是长稳判读的唯一口径），并额外计算：
- **有效连续时长**：把采样按"间隔是否连续"切段，取最长一段——中断后重跑不会被累加成连续运行；
- 中断次数：间隔明显大于采样间隔的点数。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from datetime import datetime


def load(path: str) -> list[dict]:
    rows = []
    if not os.path.exists(path):
        return rows
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    return rows


def mean(values: list[float]) -> float:
    return sum(values) / len(values) if values else 0.0


def trend(rows: list[dict], key: str) -> dict:
    series = [float(r["rss_mb"][key]) for r in rows
              if isinstance(r.get("rss_mb"), dict) and r["rss_mb"].get(key) is not None]
    if not series:
        return {"n": 0}
    third = max(1, len(series) // 3)
    head, tail = mean(series[:third]), mean(series[-third:])
    return {"n": len(series), "min": round(min(series), 1), "max": round(max(series), 1),
            "head": round(head, 1), "tail": round(tail, 1),
            "change_pct": round((tail - head) / head * 100, 1) if head else 0.0}


def continuous_segments(rows: list[dict], interval: int) -> list[tuple[str, str, float]]:
    """按采样间隔切分连续段，返回 [(起, 止, 小时)]。"""
    if not rows:
        return []
    segments = []
    start = rows[0]["ts"]
    prev = datetime.fromisoformat(rows[0]["ts"])
    for row in rows[1:]:
        current = datetime.fromisoformat(row["ts"])
        gap = (current - prev).total_seconds()
        if gap > interval * 2.5:
            segments.append((start, prev.isoformat(), (prev - datetime.fromisoformat(start)).total_seconds() / 3600))
            start = row["ts"]
        prev = current
    segments.append((start, prev.isoformat(), (prev - datetime.fromisoformat(start)).total_seconds() / 3600))
    return segments


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", required=True)
    args = parser.parse_args()

    meta_path = os.path.join(args.dir, "meta.json")
    meta = json.load(open(meta_path, encoding="utf-8")) if os.path.exists(meta_path) else {}
    interval = int(meta.get("intervalSeconds") or 300)
    rows = load(os.path.join(args.dir, "samples.jsonl"))
    stopped_at = ""
    stop_path = os.path.join(args.dir, "stopped-at.txt")
    if os.path.exists(stop_path):
        stopped_at = open(stop_path, encoding="utf-8").read().strip()

    if not rows:
        print(f"没有采样：{args.dir}")
        return 2

    inconsistent = [r["ts"] for r in rows if r.get("consistent") is False]
    not_running = [r["ts"] for r in rows
                   if r.get("allRunning") is False and not any(
                       str(j.get("state", "")).startswith("HTTP401") for j in (r.get("jobs") or []))]
    errors = [{"ts": r["ts"], "error": r["error"]} for r in rows if r.get("error")]
    alerts = [{"ts": r["ts"], "alerts": r["alerts"]} for r in rows if r.get("alerts")]

    ckpt_completed, ckpt_failed = [], []
    for row in rows:
        for job in (row.get("jobs") or []):
            if isinstance(job.get("completed"), int):
                ckpt_completed.append(job["completed"])
            if isinstance(job.get("failed"), int):
                ckpt_failed.append(job["failed"])

    segments = continuous_segments(rows, interval)
    longest = max(segments, key=lambda item: item[2]) if segments else ("", "", 0.0)
    report = {
        "runId": meta.get("runId"),
        "label": meta.get("label"),
        "startedAt": rows[0]["ts"],
        "lastSampleAt": rows[-1]["ts"],
        "stoppedAt": stopped_at,
        "plannedHours": meta.get("plannedHours"),
        "samples": len(rows),
        "intervalSeconds": interval,
        "continuousSegments": [{"from": a, "to": b, "hours": round(h, 2)} for a, b, h in segments],
        "effectiveContinuousHours": round(longest[2], 2),
        "interruptions": max(0, len(segments) - 1),
        "consistentRounds": len(rows) - len(inconsistent),
        "inconsistentRounds": inconsistent,
        "notRunningRounds": not_running,
        "errors": errors[:10],
        "alerts": alerts[:10],
        "rss": {key: trend(rows, key) for key in ("platform", "jm", "tm")},
        "checkpoints": {
            "min": min(ckpt_completed) if ckpt_completed else None,
            "max": max(ckpt_completed) if ckpt_completed else None,
            "failedSum": sum(ckpt_failed) if ckpt_failed else 0,
        },
        "verdict": "",
    }
    passed = (not inconsistent and not not_running and not errors
              and longest[2] >= (meta.get("plannedHours") or 24) * 0.98)
    report["verdict"] = "通过" if passed else "未通过或未完成"

    lines = [
        f"# 长稳报告：{report['runId']}",
        "",
        f"- 起始采样：{report['startedAt']}",
        f"- 末次采样：{report['lastSampleAt']}",
        f"- 停止时间：{report['stoppedAt'] or '（未记录）'}",
        f"- 计划时长：{report['plannedHours']} 小时；采样间隔 {interval}s；共 {len(rows)} 条",
        f"- **最长连续段：{report['effectiveContinuousHours']} 小时**"
        f"（中断 {report['interruptions']} 次；时长不累加，只认最长连续段）",
        "",
        "## 判据",
        "",
        f"- 数据一致性：{report['consistentRounds']}/{len(rows)} 轮一致"
        f"{'（无不一致）' if not inconsistent else '；不一致轮次：' + str(inconsistent[:5])}",
        f"- 作业状态：{'全部 RUNNING' if not not_running else '异常轮次：' + str(not_running[:5])}",
        f"- 采样异常：{len(errors)} 次",
        f"- 告警：{len(alerts)} 次",
        f"- checkpoint：completed {report['checkpoints']['min']} → {report['checkpoints']['max']}、"
        f"失败累计 {report['checkpoints']['failedSum']}",
        "",
        "## 资源趋势（RSS，MiB）",
        "",
        "| 组件 | 采样数 | 最小 | 最大 | 前 1/3 均值 | 后 1/3 均值 | 变化 |",
        "|---|---|---|---|---|---|---|",
    ]
    for key, label in (("platform", "平台"), ("jm", "Flink JM"), ("tm", "TaskManager")):
        item = report["rss"][key]
        if item.get("n"):
            lines.append(f"| {label} | {item['n']} | {item['min']} | {item['max']} | "
                         f"{item['head']} | {item['tail']} | {item['change_pct']:+}% |")
    lines += [
        "",
        "> 判读提醒：RSS 上涨本身不等于泄漏（JVM 的 Xms==Xmx 会让 RSS 随堆填充上涨）。
> 泄漏判据是 **GC 后存活集**是否单调上升，见 `soak-analyze.py` 与 S2 文档。",
        "",
        f"## 结论：**{report['verdict']}**",
        "",
    ]
    if not passed:
        lines.append("未通过/未完成的原因见上方判据明细。")
        lines.append("")
    if report["continuousSegments"]:
        lines.append("### 连续段明细")
        lines.append("")
        lines.append("| 起 | 止 | 小时 |")
        lines.append("|---|---|---|")
        for seg in report["continuousSegments"]:
            lines.append(f"| {seg['from']} | {seg['to']} | {seg['hours']} |")
        lines.append("")

    md_path = os.path.join(args.dir, "report.md")
    with open(md_path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("\n".join(lines) + "\n")
    with open(os.path.join(args.dir, "report.json"), "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)

    print("\n".join(lines[:16]))
    print(f"\n报告 → {md_path}")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
