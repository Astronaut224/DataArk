#!/usr/bin/env python3
"""S2 平台内存稳定性 · 有界重复测量器。

做什么：按指定规模反复创建/启动核对作业（可并发），同时按固定间隔采样平台容器的
RSS / cgroup anon / 线程数 / **GC 后堆存活集**，把每一轮的结果落成 JSONL 并打印对比表。

为什么这样测（对应 S2 的验收口径）：
- **RSS 单独不能定性**：堆扩张后不归还 OS（正常）与对象被长期持有（泄漏）在 RSS 上都表现为"不回落"。
  判据必须是"GC 之后的堆 used"，所以这里每次都从 GC 日志里取**最后一次暂停后**的 used/committed；
- **有界重复**：同一规模跑多轮，看存活集是否**阶梯上升**（泄漏）还是**回到基线**（扩张）；
- **峰值与稳定值分开记**：峰值 = 作业运行期间的 RSS 最大值；稳定值 = 全部结束并静默一段时间后的 RSS。

用法：
  PYTHONUTF8=1 python3 tests/s2-memory/measure.py --label r1 --rounds 3 --jobs 2 --keys 500000
  PYTHONUTF8=1 python3 tests/s2-memory/measure.py --label idle --jobs 0 --idle 600   # 只观察静默回落

产物：tests/s2-memory/out/<label>-<ts>.jsonl（每次采样一行）+ 同前缀 .summary.json
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

PROBE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "probe-jvm.sh")
CONTAINER = os.environ.get("S2_CONTAINER", "dataark-loop-dataark-server-1")
OUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "out")
TERMINAL = {"SUCCEEDED", "FAILED", "DIFF_FOUND", "CANCELED", "PARTIAL"}


def sample() -> dict:
    """读一次容器侧指标（probe-jvm.sh 通过 stdin 传入，避开宿主路径改写）。"""
    with open(PROBE, "rb") as handle:
        proc = subprocess.run(
            ["docker", "exec", "-i", CONTAINER, "sh", "-s"],
            stdin=handle, capture_output=True, text=True, timeout=60)
    out = (proc.stdout or "").strip().splitlines()
    if not out:
        return {"error": (proc.stderr or "no output").strip()[:200]}
    try:
        data = json.loads(out[-1])
    except json.JSONDecodeError:
        return {"error": out[-1][:200]}
    data["t"] = round(time.time(), 3)
    data["ts"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
    return data


def as_mib(value) -> float | None:
    """把 "345M"/"2G"/"512K" 这类 GC 日志里的量换成 MiB。"""
    if not value:
        return None
    text = str(value).strip()
    mult = {"K": 1 / 1024, "M": 1.0, "G": 1024.0}
    try:
        unit = text[-1].upper()
        return round(float(text[:-1]) * mult[unit], 1) if unit in mult else round(float(text), 1)
    except (ValueError, KeyError):
        return None


class Sampler(threading.Thread):
    """按固定间隔采样，直到 stop 事件被置位。"""

    def __init__(self, path: str, interval: float) -> None:
        super().__init__(daemon=True, name="s2-sampler")
        self.path = path
        self.interval = interval
        self.stop_event = threading.Event()
        self.samples: list[dict] = []

    def run(self) -> None:
        while not self.stop_event.is_set():
            try:
                item = sample()
            except Exception as exc:  # noqa: BLE001 —— 采样异常只记录，不打断测量
                item = {"error": f"{type(exc).__name__}: {exc}"[:200], "t": time.time()}
            item["phase"] = getattr(self, "phase", "run")
            self.samples.append(item)
            with open(self.path, "a", encoding="utf-8") as handle:
                handle.write(json.dumps(item, ensure_ascii=False) + "\n")
            self.stop_event.wait(self.interval)

    def set_phase(self, phase: str) -> None:
        self.phase = phase


def create_job(task: str, table: str, key: str, compared: list[str],
               start: int, end: int, max_keys: int) -> str:
    body = {
        "tableName": table,
        "keyColumns": [key],
        "comparedColumns": [key, *compared],
        "rangeMode": "KEY",
        "rangeColumn": key,
        "rangeStart": str(start),
        "rangeEnd": str(end),
        "shards": 1,
        "maxKeys": max_keys,
        "sampleLimit": 10,
    }
    status, payload = p3.api("POST", f"/api/v1/tasks/{task}/reconciliations", body)
    if status != 201:
        raise RuntimeError(f"创建核对失败 {status} {payload}")
    job_id = payload["data"]["id"]
    status, payload = p3.api("POST", f"/api/v1/reconciliations/{job_id}/start", {})
    if status not in (200, 202):
        raise RuntimeError(f"启动核对失败 {status} {payload}")
    return job_id


def wait_job(job_id: str, timeout: float) -> dict:
    deadline = time.time() + timeout
    view: dict = {}
    while time.time() < deadline:
        status, payload = p3.api("GET", f"/api/v1/reconciliations/{job_id}")
        if status == 200:
            view = payload["data"]
            if view.get("status") in TERMINAL:
                return view
        time.sleep(3)
    return view or {"status": "TIMEOUT"}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--label", default="s2")
    parser.add_argument("--task", default=os.environ.get("S2_TASK", "task_5b731ad47b6d4724"))
    parser.add_argument("--table", default="scale_src")
    parser.add_argument("--key", default="id")
    parser.add_argument("--compared", default="qty,note,ver")
    parser.add_argument("--jobs", type=int, default=2, help="每轮并发提交的核对作业数")
    parser.add_argument("--keys", type=int, default=500_000, help="每个作业的键区间宽度")
    parser.add_argument("--rounds", type=int, default=1)
    parser.add_argument("--offset", type=int, default=0, help="首轮区间起点前的留白（换段避免命中同一段）")
    parser.add_argument("--interval", type=float, default=2.0, help="采样间隔秒")
    parser.add_argument("--idle", type=float, default=120, help="全部结束后继续静默观察秒数")
    parser.add_argument("--job-timeout", type=float, default=1800)
    args = parser.parse_args()

    os.makedirs(OUT_DIR, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    path = os.path.join(OUT_DIR, f"{args.label}-{stamp}.jsonl")
    open(path, "w", encoding="utf-8").close()

    p3.SECRETS = p3.load_secrets()
    p3.login()

    sampler = Sampler(path, args.interval)
    sampler.start()
    print(f"[s2] 采样开始 → {path}", flush=True)

    rounds: list[dict] = []
    try:
        if args.jobs > 0:
            base = args.offset
            for round_index in range(1, args.rounds + 1):
                sampler.set_phase(f"round{round_index}")
                started = time.time()
                job_ids: list[tuple[str, int, int]] = []
                for slot in range(args.jobs):
                    start = base + slot * args.keys + 1
                    end = start + args.keys - 1
                    job_id = create_job(args.task, args.table, args.key,
                                        args.compared.split(","), start, end, args.keys)
                    job_ids.append((job_id, start, end))
                base += args.jobs * args.keys
                print(f"[s2] 第 {round_index} 轮：{args.jobs} 个作业已提交 "
                      f"（{job_ids[0][1]}–{job_ids[-1][2]}）", flush=True)

                views = []
                threads = []
                results: dict[str, dict] = {}

                def worker(jid: str) -> None:
                    results[jid] = wait_job(jid, args.job_timeout)

                for jid, _s, _e in job_ids:
                    thread = threading.Thread(target=worker, args=(jid,), daemon=True)
                    thread.start()
                    threads.append(thread)
                for thread in threads:
                    thread.join()

                for jid, start, end in job_ids:
                    view = results.get(jid) or {"status": "UNKNOWN"}
                    item = {
                        "job": jid, "start": start, "end": end,
                        "status": view.get("status"),
                        "sourceKeys": view.get("sourceKeys"),
                        "sinkKeys": view.get("sinkKeys"),
                        "missing": view.get("missingKeys"),
                        "extra": view.get("extraKeys"),
                        "fieldDiffs": view.get("fieldDiffs"),
                        "truncated": view.get("truncated"),
                        "message": (view.get("message") or "")[:200],
                    }
                    views.append(item)
                    print(f"      {jid} [{start}–{end}] {item['status']} "
                          f"keys={item['sourceKeys']} truncated={item['truncated']} "
                          f"missing={item['missing']} extra={item['extra']} diffs={item['fieldDiffs']}",
                          flush=True)
                rounds.append({"round": round_index, "seconds": round(time.time() - started, 1),
                               "jobs": views})

            sampler.set_phase("idle")
            print(f"[s2] 作业全部结束，静默观察 {args.idle}s", flush=True)
            time.sleep(args.idle)
    finally:
        sampler.stop_event.set()
        sampler.join(timeout=30)

    samples = sampler.samples
    valid = [s for s in samples if "rss_kb" in s]

    def peak(field: str) -> float | None:
        values = [as_mib(s.get(field)) for s in valid]
        values = [v for v in values if v is not None]
        return max(values) if values else None

    def rss_mib(item: dict) -> float | None:
        return round(item["rss_kb"] / 1024.0, 1) if item.get("rss_kb") else None

    run_samples = [s for s in valid if s.get("phase", "").startswith("round")]
    idle_samples = [s for s in valid if s.get("phase") == "idle"]
    summary = {
        "label": args.label,
        "stamp": stamp,
        "params": vars(args),
        "baseline": {"rss_mib": rss_mib(valid[0]) if valid else None,
                     "threads": valid[0].get("threads") if valid else None},
        "run_peak_rss_mib": max((rss_mib(s) for s in run_samples if rss_mib(s)), default=None),
        "run_max_heap_used_mib": max((as_mib(s.get("heap_used")) or 0) for s in run_samples) if run_samples else None,
        "idle_rss_mib": [rss_mib(s) for s in idle_samples][-1:] or None,
        "idle_heap_used_mib": [(as_mib(s.get("heap_used"))) for s in idle_samples][-1:] or None,
        "max_threads": max((s.get("threads") or 0) for s in valid) if valid else None,
        "rounds": rounds,
        "sample_count": len(valid),
    }
    summary_path = os.path.join(OUT_DIR, f"{args.label}-{stamp}.summary.json")
    with open(summary_path, "w", encoding="utf-8") as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)

    print("\n===== S2 测量汇总 =====")
    print(f"轮次 {len(rounds)}，作业 {sum(len(r['jobs']) for r in rounds)} 个，采样 {len(valid)} 次")
    print(f"基线 RSS {summary['baseline']['rss_mib']} MiB / 线程 {summary['baseline']['threads']}")
    print(f"运行期峰值 RSS {summary['run_peak_rss_mib']} MiB；运行期最大 GC 后堆 used "
          f"{summary['run_max_heap_used_mib']} MiB")
    print(f"静默末期 RSS {summary['idle_rss_mib']}；静默末期 GC 后堆 used {summary['idle_heap_used_mib']}")
    print(f"线程峰值 {summary['max_threads']}")
    print(f"汇总 → {summary_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
