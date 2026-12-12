#!/usr/bin/env python3
"""GL10 千万级验收：历史补数 + 完整核对（含资源观测与失败留证）。

为什么单独一个脚本：GL10 的判定是三件事，缺一不可——
① 千万级**实时**链路（已由 `scale.py` 覆盖）；
② 千万级**历史补数**（本脚本 step 2）；
③ 千万级**完整核对**（本脚本 step 4，且必须 `truncated=false`、覆盖全部键空间）。

本脚本刻意做成"可以失败并留下证据"：
- 某个核对分片失败时**不重试掩盖**，而是把 `message`（如 Doris `MEM_ALLOC_FAILED`）、
  当时 Doris BE 内存、BE 日志尾部一起记进报告，整体判为未通过；
- 任何一个分片 `truncated=true`（达扫描上限）⇒ 立即判失败，**不允许**把截断当完整核对；
- 覆盖率 = 各分片扫描键数之和 ÷ 源表行数，< 1 即不通过。

用法：
  # 完整跑（先清空目标，再补数，再全量核对）
  PYTHONUTF8=1 python3 tests/etl-g-gate/gl10-scale.py \\
      --task task_xxx --table scale_src --key id --compared qty,note,ver \\
      --shards 20 --chunk 500000 --batch 20000

  # 只跑其中一半
  PYTHONUTF8=1 python3 tests/etl-g-gate/gl10-scale.py ... --skip-backfill
  PYTHONUTF8=1 python3 tests/etl-g-gate/gl10-scale.py ... --skip-reconcile
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time
import traceback

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
BE_CONTAINER = os.environ.get("P3_BE_CONTAINER", "dataark-loop-doris-be-1")
PLATFORM_CONTAINER = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")
MAX_KEYS_CAP = 500_000          # 平台单次核对硬上限（ReconcileService.MAX_MAX_KEYS）
TERMINAL = {"SUCCEEDED", "FAILED", "DIFF_FOUND", "CANCELED", "PARTIAL"}


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def slow_scalar(sql: str, fn=mysql, timeout: int = 900) -> str:
    """慢聚合（千万级 SUM/MIN/MAX 是全表扫描）。

    为什么单独一条路径：`p3.mysql_root` 走的是 120s 超时的 docker exec，
    千万行 SUM 会直接超时（报错文案还是 `退出码 4294967295`，很难看出是超时）。
    这里显式放宽到 15 分钟，并保留 stderr 便于排障。
    这条同时是一条经验：**聚合校验在千万级必须按"分钟级"设超时**。
    """
    password = p3.SECRETS["DATAARK_LOOP_MYSQL_PASSWORD"]
    if fn is doris:
        container = p3.DORIS_C
        args = ["docker", "exec", container, "mysql", "--protocol=TCP", "-h127.0.0.1", "-P9030",
                "-uroot", f"-p{password}", "-N", "-B", "-e", sql]
    else:
        container = p3.MYSQL_C
        args = ["docker", "exec", container, "mysql", "--protocol=TCP", "-h127.0.0.1", "-P3306",
                "-uroot", f"-p{password}", "-N", "-B", "-e", sql]
    proc = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    if proc.returncode != 0:
        raise RuntimeError(f"慢聚合失败（退出码 {proc.returncode}）：{(proc.stderr or '')[:300]}")
    out = (proc.stdout or "").strip()
    return out.splitlines()[-1].strip() if out else ""


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def container_bytes(container: str, path: str) -> int:
    proc = subprocess.run(["docker", "exec", container, "cat", path],
                          capture_output=True, text=True, timeout=60)
    try:
        return int((proc.stdout or "0").strip())
    except ValueError:
        return 0


class ResourceSampler(threading.Thread):
    """采样 Doris BE 与平台容器内存（cgroup current），记录峰值。"""

    def __init__(self, interval: float = 3.0) -> None:
        super().__init__(daemon=True)
        self.interval = interval
        self.stop_event = threading.Event()
        self.be_peak = 0
        self.platform_peak = 0
        self.samples: list[dict] = []

    def run(self) -> None:
        while not self.stop_event.is_set():
            be = container_bytes(BE_CONTAINER, "/sys/fs/cgroup/memory.current")
            platform = container_bytes(PLATFORM_CONTAINER, "/sys/fs/cgroup/memory.current")
            self.be_peak = max(self.be_peak, be)
            self.platform_peak = max(self.platform_peak, platform)
            self.samples.append({"t": round(time.time(), 1), "be_mib": round(be / 1048576, 1),
                                 "platform_mib": round(platform / 1048576, 1)})
            self.stop_event.wait(self.interval)

    def stop(self) -> None:
        self.stop_event.set()
        self.join(timeout=30)


def be_log_tail(lines: int = 20) -> str:
    proc = subprocess.run(
        ["docker", "exec", BE_CONTAINER, "sh", "-c",
         f"ls -t /opt/apache-doris/be/log/be.*.log 2>/dev/null | head -1 | xargs -r tail -n {lines}"],
        capture_output=True, text=True, timeout=120)
    return (proc.stdout or "").strip()[-2000:]


# --------------------------------------------------------------------------- 补数

def run_backfill(task: str, table: str, key: str, low: int, high: int,
                 shards: int, batch: int, timeout: int) -> dict:
    p3.log(f"创建补数作业：{table} 区间 [{low}, {high}]、{shards} 片、batch={batch}")
    body = {
        "tableName": table, "mode": "KEY", "rangeColumn": key,
        "rangeStart": str(low), "rangeEnd": str(high),
        "shardCount": shards, "batchSize": batch,
    }
    status, payload = p3.api("POST", f"/api/v1/tasks/{task}/backfills", body)
    if status != 201:
        raise RuntimeError(f"创建补数失败 {status} {payload}")
    job = payload["data"]["id"]
    status, payload = p3.api("POST", f"/api/v1/backfills/{job}/start", {})
    if status not in (200, 201, 202):
        raise RuntimeError(f"启动补数失败 {status} {payload}")

    started = time.time()
    view: dict = {}
    while time.time() - started < timeout:
        status, payload = p3.api("GET", f"/api/v1/backfills/{job}")
        view = payload.get("data") or {}
        if view.get("status") in TERMINAL:
            break
        time.sleep(5)
    elapsed = round(time.time() - started, 1)

    shards_view = p3.api("GET", f"/api/v1/backfills/{job}/shards")[1].get("data") or []
    rows_read = sum(int(item.get("rowsRead") or 0) for item in shards_view)
    rows_loaded = sum(int(item.get("rowsLoaded") or 0) for item in shards_view)
    failed = [item for item in shards_view if item.get("status") not in ("SUCCEEDED", "SKIPPED")]
    return {
        "job": job, "status": view.get("status"), "seconds": elapsed,
        "rowsRead": rows_read, "rowsLoaded": rows_loaded,
        "shards": len(shards_view), "failedShards": len(failed),
        "rowsPerSec": round(rows_loaded / max(0.1, elapsed)),
        "message": (view.get("message") or "")[:300],
        "failedDetail": [{"shard": item.get("shardIndex"), "status": item.get("status"),
                          "error": (item.get("lastError") or "")[:200]} for item in failed[:5]],
    }


# --------------------------------------------------------------------------- 核对

def run_reconcile_segment(task: str, table: str, key: str, start: int, end: int,
                          compared: list[str], sample_limit: int) -> dict:
    body = {
        "tableName": table,
        "keyColumns": [key],
        "comparedColumns": [key, *compared],
        "rangeMode": "KEY", "rangeColumn": key,
        "rangeStart": str(start), "rangeEnd": str(end),
        "shards": 1, "maxKeys": MAX_KEYS_CAP, "sampleLimit": sample_limit,
    }
    started = time.time()
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/reconciliations", body)
    if status != 201:
        raise RuntimeError(f"创建核对失败 {status} {created}")
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/reconciliations/{job}/start", {})

    view: dict = {}
    while time.time() - started < 2400:
        status, payload = p3.api("GET", f"/api/v1/reconciliations/{job}")
        view = payload.get("data") or {}
        if view.get("status") in TERMINAL:
            break
        time.sleep(3)
    return {
        "job": job, "start": start, "end": end,
        "status": view.get("status"),
        "sourceKeys": view.get("sourceKeys"), "sinkKeys": view.get("sinkKeys"),
        "missing": view.get("missingKeys"), "extra": view.get("extraKeys"),
        "fieldDiffs": view.get("fieldDiffs"), "truncated": view.get("truncated"),
        "seconds": round(time.time() - started, 1),
        "message": (view.get("message") or "")[:300],
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--task", required=True)
    parser.add_argument("--table", default="scale_src")
    parser.add_argument("--sink-table", default="scale_dst")
    parser.add_argument("--key", default="id")
    parser.add_argument("--compared", default="qty,note,ver")
    parser.add_argument("--shards", type=int, default=20)
    parser.add_argument("--chunk", type=int, default=MAX_KEYS_CAP)
    parser.add_argument("--batch", type=int, default=20_000)
    parser.add_argument("--sample-limit", type=int, default=20)
    parser.add_argument("--skip-backfill", action="store_true")
    parser.add_argument("--skip-reconcile", action="store_true")
    parser.add_argument("--truncate-sink", action="store_true",
                        help="补数前清空目标表（证明补数确实写全，而不是复用了旧数据）")
    parser.add_argument("--reconcile-timeout", type=int, default=2400)
    parser.add_argument("--backfill-timeout", type=int, default=7200)
    parser.add_argument("--out", default="")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    compared = [item for item in args.compared.split(",") if item]

    bounds = scalar(f"SELECT MIN({args.key}), MAX({args.key}) FROM {DB}.{args.table}", mysql).split("\t")
    low, high = int(bounds[0]), int(bounds[1])
    source_rows = int(slow_scalar(f"SELECT COUNT(*) FROM {DB}.{args.table}", mysql))
    p3.note(f"源表 {args.table}：{source_rows} 行，{args.key} 范围 [{low}, {high}]")

    report: dict = {
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "table": args.table, "sinkTable": args.sink_table,
        "sourceRows": source_rows, "keyRange": [low, high],
        "config": {"shards": args.shards, "chunk": args.chunk, "batch": args.batch},
        "dorisBefore": {
            "exec_mem_limit": scalar("SELECT @@exec_mem_limit"),
            "beMemLimitMiB": round(container_bytes(BE_CONTAINER, "/sys/fs/cgroup/memory.current") / 1048576, 1),
        },
    }
    ok = True

    sampler = ResourceSampler()
    sampler.start()
    try:
        # 1) 补数
        if not args.skip_backfill:
            if args.truncate_sink:
                p3.log(f"清空目标表 {DB}.{args.sink_table}（证明补数写全）")
                doris(f"TRUNCATE TABLE {DB}.{args.sink_table};")
            report["backfill"] = run_backfill(args.task, args.table, args.key, low, high,
                                              args.shards, args.batch, args.backfill_timeout)
            bf = report["backfill"]
            p3.note(f"补数：{bf['status']} {bf['seconds']}s 读 {bf['rowsRead']} 写 {bf['rowsLoaded']} "
                    f"（{bf['rowsPerSec']} 行/秒）失败分片 {bf['failedShards']}")
            if bf["status"] != "SUCCEEDED" or bf["failedShards"] > 0:
                ok = False
                report["backfillBeLogTail"] = be_log_tail()

        # 2) 补数后一致性（行数 / SUM / 键界，两侧各查一次）
        target_rows = int(slow_scalar(f"SELECT COUNT(*) FROM {DB}.{args.sink_table}", doris))
        report["targetRows"] = target_rows
        src_sum = slow_scalar(f"SELECT SUM(qty), MIN({args.key}), MAX({args.key}) FROM {DB}.{args.table}", mysql)
        dst_sum = slow_scalar(f"SELECT SUM(qty), MIN({args.key}), MAX({args.key}) FROM {DB}.{args.sink_table}", doris)
        report["sourceAgg"] = src_sum
        report["targetAgg"] = dst_sum
        p3.check("目标行数 = 源表行数", target_rows, source_rows)
        p3.check("目标端聚合/键界 = 源端", dst_sum, src_sum)
        if target_rows != source_rows:
            ok = False

        # 3) 千万级完整核对（区间拼接，每段 ≤ 平台单次上限）
        if not args.skip_reconcile:
            segments: list[tuple[int, int]] = []
            cursor = low
            while cursor <= high:
                segments.append((cursor, min(cursor + args.chunk - 1, high)))
                cursor += args.chunk
            p3.note(f"核对切成 {len(segments)} 段（每段 ≤ {args.chunk} 键）")

            results = []
            grand_started = time.time()
            for index, (start, end) in enumerate(segments, start=1):
                result = run_reconcile_segment(args.task, args.table, args.key, start, end,
                                               compared, args.sample_limit)
                results.append(result)
                p3.log(f"[{index}/{len(segments)}] {start}–{end}：{result['status']} "
                       f"keys={result['sourceKeys']} missing={result['missing']} "
                       f"extra={result['extra']} diffs={result['fieldDiffs']} "
                       f"truncated={result['truncated']} {result['seconds']}s")
                if result["truncated"]:
                    p3.bad(f"{index}.{start}-{end} 被截断（truncated=true）——不得判为完整核对")
                    ok = False
                if result["status"] != "SUCCEEDED":
                    ok = False
            elapsed = round(time.time() - grand_started, 1)
            scanned = sum(int(item.get("sourceKeys") or 0) for item in results)
            report["reconcile"] = {
                "segments": len(segments), "seconds": elapsed, "scannedKeys": scanned,
                "coverage": round(scanned / max(1, source_rows), 4),
                "keysPerSec": round(scanned / max(0.1, elapsed)),
                "truncatedAny": any(item["truncated"] for item in results),
                "failures": [{"range": [item["start"], item["end"]], "status": item["status"],
                              "message": item["message"]}
                             for item in results if item["status"] != "SUCCEEDED"],
                "detail": results,
            }
            rep = report["reconcile"]
            p3.check("覆盖率 = 1（覆盖全部键空间）", rep["coverage"], 1.0)
            p3.check("无截断", rep["truncatedAny"], False)
            p3.check("无缺失键", sum(int(item.get("missing") or 0) for item in results), 0)
            p3.check("无多余键", sum(int(item.get("extra") or 0) for item in results), 0)
            p3.check("无字段差异", sum(int(item.get("fieldDiffs") or 0) for item in results), 0)
            if rep["failures"]:
                ok = False
                report["reconcileBeLogTail"] = be_log_tail(40)
    except Exception as exc:  # noqa: BLE001
        ok = False
        report["error"] = f"{type(exc).__name__}: {exc}"
        report["traceback"] = traceback.format_exc()[-1500:]
    finally:
        sampler.stop()

    report["resources"] = {
        "bePeakMiB": round(sampler.be_peak / 1048576, 1),
        "platformPeakMiB": round(sampler.platform_peak / 1048576, 1),
        "samples": len(sampler.samples),
    }
    report["ok"] = ok
    report["pass"] = p3.PASS
    report["fail"] = p3.FAIL

    out = args.out or os.path.join(ROOT, "tests", "s2-memory", "out",
                                   f"gl10-{time.strftime('%Y%m%d-%H%M%S')}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)

    print("\n===== GL10 千万级验收汇总 =====")
    print(f"源表 {report['sourceRows']} 行；目标 {report.get('targetRows')} 行")
    if "backfill" in report:
        bf = report["backfill"]
        print(f"补数：{bf['status']} {bf['seconds']}s、写 {bf['rowsLoaded']} 行 "
              f"({bf['rowsPerSec']} 行/秒)、失败分片 {bf['failedShards']}")
    if "reconcile" in report:
        rep = report["reconcile"]
        print(f"核对：{rep['segments']} 段 {rep['seconds']}s、扫描 {rep['scannedKeys']} 键 "
              f"覆盖率 {rep['coverage']}、吞吐 {rep['keysPerSec']} 键/秒、"
              f"截断={rep['truncatedAny']}、失败段={len(rep['failures'])}")
    res = report["resources"]
    print(f"资源峰值：Doris BE {res['bePeakMiB']} MiB、平台 {res['platformPeakMiB']} MiB")
    print(f"PASS={p3.PASS} FAIL={p3.FAIL}；报告 → {out}")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
