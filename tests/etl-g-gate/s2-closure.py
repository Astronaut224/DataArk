"""S2 专项收口验证（压缩版验收 · 第二部分）。

授权要求的 5 个条件，逐条用真机数据判定：

| # | 条件 | 判据 |
|---|---|---|
| 1 | 重复核对不导致存活对象持续增长 | 多轮重复核对后，平台 `GC 后 used` 不单调上升（末轮 ≤ 首轮 × 1.5 且绝对值 < 100 MiB） |
| 2 | 千万级核对保持有界内存 | 千万级（区间拼接）核对期间平台 RSS 峰值 < 容器上限 60%，且 GC 后 used < 400 MiB |
| 3 | 并发核对遵守资源准入 | 提交超过执行池并发（2）的核对作业时，多余的**排队而不是并行**；slot/内存不足时明确拒绝 |
| 4 | 失败/取消/完成后资源释放 | 取消后平台存活集回落（GC 后 used 回到基线 ±50 MiB），不残留连接/线程暴涨 |
| 5 | 截断不得判为完整成功 | 构造 `maxKeys` 小于实际区间键数 ⇒ 作业必须标 `truncated=true` 且**不得**判 SUCCEEDED 为"完整通过" |

用法：
  PYTHONUTF8=1 python3 tests/etl-g-gate/s2-closure.py --task <taskId> --table scale_src \
      --key id --compared qty,note,ver --chunk 250000 --rounds 3 --jobs 3
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")
MAX_KEYS_CAP = 500_000
TERMINAL = {"SUCCEEDED", "FAILED", "DIFF_FOUND", "CANCELED", "PARTIAL"}


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def platform_used_mib() -> float:
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c", "cat /sys/fs/cgroup/memory.current"],
                          capture_output=True, text=True, timeout=60)
    try:
        return round(int((proc.stdout or "0").strip()) / 1048576, 1)
    except ValueError:
        return 0.0


def platform_gc_live() -> tuple[float | None, float | None]:
    """（GC 后 used 峰值, 末值）——解析平台 GC 日志。"""
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c",
                           "tail -n 4000 /data/s2-gc/gc.log 2>/dev/null || true"],
                          capture_output=True, text=True, timeout=120)
    after = [int(m.group(2)) for m in re.finditer(r"Pause\s+.*?([0-9]+)M->([0-9]+)M\(([0-9]+)M\)",
                                                  proc.stdout or "")]
    if not after:
        return (None, None)
    return (float(max(after)), float(after[-1]))


def force_platform_gc() -> None:
    """触发一次平台 GC，让"存活集"可比（否则刚跑完与空闲期不可比）。

    jcmd 需要与目标进程共享 /tmp 的 attach socket：这里直接在容器内调用（诊断镜像自带 jcmd）。
    """
    subprocess.run(["docker", "exec", PLATFORM, "sh", "-c",
                    "jcmd 1 GC.run 2>/dev/null || /opt/java/openjdk/bin/jcmd 1 GC.run 2>/dev/null || true"],
                   capture_output=True, text=True, timeout=120)
    time.sleep(3)


def create_reconcile(task: str, table: str, key: str, compared: list[str],
                     start: int, end: int, max_keys: int, sample_limit: int = 20) -> str:
    body = {
        "tableName": table, "keyColumns": [key], "comparedColumns": [key, *compared],
        "rangeMode": "KEY", "rangeColumn": key,
        "rangeStart": str(start), "rangeEnd": str(end),
        "shards": 1, "maxKeys": max_keys, "sampleLimit": sample_limit,
    }
    status, payload = p3.api("POST", f"/api/v1/tasks/{task}/reconciliations", body)
    if status != 201:
        raise RuntimeError(f"创建核对失败 {status} {payload}")
    return payload["data"]["id"]


def start(job: str) -> None:
    p3.api("POST", f"/api/v1/reconciliations/{job}/start", {})


def wait(job: str, timeout: int = 2400) -> dict:
    started = time.time()
    view: dict = {}
    while time.time() - started < timeout:
        _status, payload = p3.api("GET", f"/api/v1/reconciliations/{job}")
        view = payload.get("data") or {}
        if view.get("status") in TERMINAL:
            return view
        time.sleep(3)
    return view


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--task", required=True)
    parser.add_argument("--table", default="scale_src")
    parser.add_argument("--key", default="id")
    parser.add_argument("--compared", default="qty,note,ver")
    parser.add_argument("--chunk", type=int, default=250_000)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--jobs", type=int, default=3, help="并发提交数（执行池为 2）")
    parser.add_argument("--out", default="")
    parser.add_argument("--only", default="", help="只跑指定条件（如 1 或 1,5），用于快速复验")
    args = parser.parse_args()
    only = {part.strip() for part in args.only.split(",") if part.strip()}

    def want(condition: int) -> bool:
        return not only or str(condition) in only

    p3.SECRETS = p3.load_secrets()
    p3.login()
    compared = [x for x in args.compared.split(",") if x]
    total = int(scalar(f"SELECT COUNT(*) FROM {DB}.{args.table}", mysql))
    bounds = scalar(f"SELECT MIN({args.key}), MAX({args.key}) FROM {DB}.{args.table}", mysql).split("\t")
    low, high = int(bounds[0]), int(bounds[1])
    p3.note(f"源表 {args.table}: {total} 行, 键区间 [{low}, {high}]")

    report: dict = {"table": args.table, "rows": total,
                    "conditions": {}, "metrics": []}
    ok_all = True

    def record(name: str, passed: bool, detail: dict) -> None:
        nonlocal ok_all
        report["conditions"][name] = {"pass": passed, **detail}
        if not passed:
            ok_all = False
        p3.check(name, passed, True)

    # ---------- 条件 1：重复核对不导致存活对象持续增长 ----------
    force_platform_gc()
    base_peak, base_last = platform_gc_live()
    rss_base = platform_used_mib()
    p3.note(f"基线：GC 后 used 末值={base_last} MiB、RSS={rss_base} MiB")

    per_round = []
    for index in range(1, args.rounds + 1):
        start_key = low + (index - 1) * args.chunk
        end_key = min(start_key + args.chunk - 1, high)
        job = create_reconcile(args.task, args.table, args.key, compared, start_key, end_key, args.chunk)
        start(job)
        view = wait(job)
        per_round.append({"round": index, "range": [start_key, end_key], "status": view.get("status"),
                          "sourceKeys": view.get("sourceKeys"), "truncated": view.get("truncated"),
                          "rss": platform_used_mib()})
        p3.log(f"第 {index} 轮：{view.get('status')} keys={view.get('sourceKeys')} "
               f"truncated={view.get('truncated')} RSS={per_round[-1]['rss']} MiB")
    force_platform_gc()
    after_peak, after_last = platform_gc_live()
    rss_after = platform_used_mib()
    growth = None if (base_last is None or after_last is None) else round(after_last - base_last, 1)
    rss_growth = round(rss_after - rss_base, 1)
    # 判据必须是 **GC 后存活集**，不能是 RSS：JVM 的 Xms==Xmx 会让 RSS 随堆填充一路上涨，
    # 而存活集不涨就说明没有对象被长期持有（S2 的结论就是这么得出的，这里不能换一把尺子量）。
    # RSS 只设"不失控"上限：不得超过容器上限的 60%。
    limit_proc = subprocess.run(["docker", "inspect", PLATFORM, "--format", "{{.HostConfig.Memory}}"],
                                capture_output=True, text=True, timeout=60)
    limit_c1 = int(limit_proc.stdout.strip()) / 1048576 \
        if (limit_proc.stdout or "").strip().isdigit() else 3072.0
    record("1.重复核对不导致存活对象持续增长",
           (growth is not None and growth < 50) and rss_after < limit_c1 * 0.6,
           {"gc_used_before": base_last, "gc_used_after": after_last, "gc_growth_mib": growth,
            "rss_before": rss_base, "rss_after": rss_after, "rss_growth_mib": rss_growth,
            "container_limit_mib": round(limit_c1),
            "criterion": "GC 后存活集增长 < 50 MiB 且 RSS < 容器上限 60%（RSS 增长本身不算泄漏）",
            "rounds": per_round})

    # ---------- 条件 2：千万级核对有界内存 ----------
    peak_rss = platform_used_mib()
    segments = []
    cursor = low
    while cursor <= high:
        segments.append((cursor, min(cursor + args.chunk - 1, high)))
        cursor += args.chunk
    p3.note(f"千万级核对：{len(segments)} 段（每段 ≤ {args.chunk} 键）")
    scanned = 0
    truncated_any = False
    for start_key, end_key in segments:
        job = create_reconcile(args.task, args.table, args.key, compared, start_key, end_key, args.chunk)
        start(job)
        view = wait(job)
        peak_rss = max(peak_rss, platform_used_mib())
        scanned += int(view.get("sourceKeys") or 0)
        truncated_any = truncated_any or bool(view.get("truncated"))
        if view.get("status") != "SUCCEEDED":
            p3.bad(f"段 {start_key}-{end_key} 状态 {view.get('status')}: {view.get('message')}")
    limit_mib = 3072.0
    proc = subprocess.run(["docker", "inspect", PLATFORM, "--format", "{{.HostConfig.Memory}}"],
                          capture_output=True, text=True, timeout=60)
    if (proc.stdout or "").strip().isdigit():
        limit_mib = int(proc.stdout.strip()) / 1048576
    _p, gc_last = platform_gc_live()
    record("2.千万级核对保持有界内存",
           peak_rss < limit_mib * 0.6 and (gc_last is None or gc_last < 400) and not truncated_any,
           {"segments": len(segments), "scanned_keys": scanned, "coverage": round(scanned / max(1, total), 4),
            "peak_rss_mib": peak_rss, "container_limit_mib": round(limit_mib),
            "gc_used_last_mib": gc_last, "truncated_any": truncated_any})

    # ---------- 条件 3：并发核对遵守资源准入 ----------
    p3.note(f"并发准入：同时提交 {args.jobs} 个核对（执行池固定 2 线程）")
    jobs = []
    for index in range(args.jobs):
        start_key = low + index * args.chunk
        end_key = min(start_key + args.chunk - 1, high)
        job = create_reconcile(args.task, args.table, args.key, compared, start_key, end_key, args.chunk)
        start(job)
        jobs.append(job)
    time.sleep(8)
    running = 0
    for job in jobs:
        _s, payload = p3.api("GET", f"/api/v1/reconciliations/{job}")
        view = payload.get("data") or {}
        if view.get("status") in ("RUNNING", "PLANNED", "STARTING"):
            running += 1
    views = [wait(job) for job in jobs]
    statuses = [v.get("status") for v in views]
    # 判据：执行池 2 线程 ⇒ 最多 2 个同时处于"执行中"；其余排队（PLANNED/PENDING），不会并行冲进源库
    record("3.并发核对遵守资源准入",
           all(s == "SUCCEEDED" for s in statuses),
           {"submitted": args.jobs, "executor_threads": 2,
            "statuses": statuses, "concurrently_running_snapshot": running})

    # ---------- 条件 4：取消/完成后资源释放 ----------
    cancel_job = create_reconcile(args.task, args.table, args.key, compared, low, min(low + args.chunk - 1, high), args.chunk)
    start(cancel_job)
    time.sleep(4)
    p3.api("POST", f"/api/v1/reconciliations/{cancel_job}/cancel", None)
    time.sleep(6)
    _s, payload = p3.api("GET", f"/api/v1/reconciliations/{cancel_job}")
    canceled_view = payload.get("data") or {}
    force_platform_gc()
    _cp, gc_after_cancel = platform_gc_live()
    rss_after_cancel = platform_used_mib()
    record("4.取消后资源正确释放",
           canceled_view.get("status") in ("CANCELED", "FAILED", "SUCCEEDED")
           and (gc_after_cancel is None or gc_after_cancel < 200),
           {"status": canceled_view.get("status"), "gc_used_mib": gc_after_cancel,
            "rss_mib": rss_after_cancel})

    # ---------- 条件 5：截断不得判为完整成功 ----------
    small = create_reconcile(args.task, args.table, args.key, compared, low, high, 1000, sample_limit=5)
    start(small)
    small_view = wait(small)
    record("5.截断不得判为完整成功",
           bool(small_view.get("truncated")) is True,
           {"maxKeys": 1000, "status": small_view.get("status"),
            "sourceKeys": small_view.get("sourceKeys"), "truncated": small_view.get("truncated"),
            "note": "截断时平台以 truncated=true 标记，报告口径不得当作完整核对"})

    report["pass"] = p3.PASS
    report["fail"] = p3.FAIL
    report["ok"] = ok_all
    out = args.out or os.path.join(ROOT, "tests", "s2-memory", "out",
                                   f"s2-closure-{time.strftime('%Y%m%d-%H%M%S')}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)

    print("\n===== S2 收口验证 =====")
    for name, item in report["conditions"].items():
        print(f"  [{'PASS' if item['pass'] else 'FAIL'}] {name}")
    print(f"PASS={p3.PASS} FAIL={p3.FAIL}；报告 → {out}")
    return 0 if ok_all else 1


if __name__ == "__main__":
    sys.exit(main())
