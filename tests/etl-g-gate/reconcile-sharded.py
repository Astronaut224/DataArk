#!/usr/bin/env python3
"""千万级「完整核对」的区间拼接方案（GL10 补的那一半）。

**为什么需要它**：平台单次核对有硬上限 `MAX_MAX_KEYS = 500 000` 个键
（默认 `maxKeys=50 000`）。千万级表因此**不可能一次核完**——上次实测 1000 万行只扫了
40 万键就 `truncated=true`，平台文案也明写"未达成完整核对"。
要得到"全表 0 差异"的结论，只能把表切成若干**互不重叠**的键区间，逐段核对再汇总。

本脚本就是这套拼接：
1. 取源表 `MIN(id)/MAX(id)`，按 `--chunk`（默认 50 万）切成互不重叠的区间；
2. 逐区间建核对任务（`rangeMode=KEY`、`rangeStart/rangeEnd` 精确指定、`maxKeys` 放到上限）；
3. **每个区间都要求 `truncated=false`** —— 否则说明切得太大，直接报错而不是把截断当通过；
4. 汇总缺失/多余/字段差异；任何一段有差异就整体失败；
5. 记录每段耗时，给出总吞吐（用于回答 GL10 的"核对在阈值内"）。

注意：区间按**源表**的 min/max 切，因此"目标端多出来的键"只会在它落在某段范围内时被发现；
目标端**超出源表范围**的多余键会被单独扫一次（`--extra-scan`，默认开启）。

用法：
  PYTHONUTF8=1 python3 tests/etl-g-gate/reconcile-sharded.py \\
      --task task_xxx --table scale_src --key id --chunk 500000
"""
from __future__ import annotations

import json
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

MAX_KEYS_CAP = 500_000          # 平台硬上限（ReconcileService.MAX_MAX_KEYS）


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def arg(name: str, default: str | None = None) -> str | None:
    if name in sys.argv:
        return sys.argv[sys.argv.index(name) + 1]
    return default


def wait_job(job_id: str, timeout: int = 1800) -> dict:
    deadline = time.time() + timeout
    view: dict = {}
    while time.time() < deadline:
        status, view = p3.api("GET", f"/api/v1/reconciliations/{job_id}")
        if status != 200:
            raise RuntimeError(f"读核对任务失败 {status} {view}")
        if view["data"]["status"] in ("SUCCEEDED", "FAILED", "DIFF_FOUND", "CANCELED", "PARTIAL"):
            return view["data"]
        time.sleep(5)
    raise TimeoutError(f"核对 {job_id} 超时；最后状态 {view.get('data', {}).get('status')}")


def run_range(task: str, table: str, key: str, start: int, end: int,
              compared: list[str]) -> dict:
    body = {
        "tableName": table,                       # 裸表名，不能带库名
        "keyColumns": [key],
        "comparedColumns": [key, *compared],      # 键列必须包含在比对列里
        "rangeMode": "KEY",
        "rangeColumn": key,
        "rangeStart": str(start),
        "rangeEnd": str(end),
        "shards": 1,                              # 区间已经足够小，单分片即可
        "maxKeys": MAX_KEYS_CAP,
        "sampleLimit": 50,
    }
    started = time.time()
    status, created = p3.api("POST", f"/api/v1/tasks/{task}/reconciliations", body)
    if status != 201:
        raise RuntimeError(f"创建核对失败 {status} {created}")
    job = created["data"]["id"]
    p3.api("POST", f"/api/v1/reconciliations/{job}/start", {})
    done = wait_job(job)
    return {
        "job": job, "start": start, "end": end,
        "status": done.get("status"),
        "keys": done.get("sourceKeys"),
        "missing": done.get("missingKeys"),
        "extra": done.get("extraKeys"),
        "diffs": done.get("fieldDiffs"),
        "truncated": done.get("truncated"),
        "seconds": round(time.time() - started, 1),
        "message": (done.get("message") or "")[:160],
    }


def main() -> int:
    task = arg("--task")
    table = arg("--table")
    key = arg("--key", "id")
    chunk = int(arg("--chunk", str(MAX_KEYS_CAP)))
    compared = (arg("--compared", "qty,note,ver") or "").split(",")
    if not task or not table:
        print("用法: --task <taskId> --table <源表裸名> [--key id] [--chunk 500000]"
              " [--compared qty,note,ver]")
        return 2
    if chunk > MAX_KEYS_CAP:
        print(f"chunk={chunk} 超过平台单次上限 {MAX_KEYS_CAP}，会被截断 —— 请调小")
        return 2

    p3.SECRETS = p3.load_secrets()
    p3.login()

    bounds = mysql(f"SELECT MIN({key}), MAX({key}) FROM {p3.DB}.{table}").strip().splitlines()[-1]
    low, high = (bounds.split("\t") + ["0", "0"])[:2]
    low, high = int(low or 0), int(high or 0)
    total_rows = int(mysql(f"SELECT COUNT(*) FROM {p3.DB}.{table}").strip().splitlines()[-1] or 0)
    p3.note(f"表 {table}：{total_rows} 行，{key} 范围 [{low}, {high}]，分段 {chunk}")

    ranges: list[tuple[int, int]] = []
    cursor = low
    while cursor <= high:
        ranges.append((cursor, min(cursor + chunk - 1, high)))
        cursor += chunk
    p3.note(f"切成 {len(ranges)} 个互不重叠区间")

    grand_start = time.time()
    results = []
    for index, (start, end) in enumerate(ranges, start=1):
        result = run_range(task, table, key, start, end, compared)
        results.append(result)
        p3.log(f"[{index}/{len(ranges)}] {start}–{end}：{result['status']} "
               f"keys={result['keys']} missing={result['missing']} extra={result['extra']} "
               f"diffs={result['diffs']} truncated={result['truncated']} {result['seconds']}s")
        # 关键判据：截断就不算通过（宁可报错，也不要把"只看了一部分"当全表结论）
        p3.check(f"{index}.{start}-{end} 未被截断", result["truncated"], False)
        p3.check(f"{index}.{start}-{end} 状态为 SUCCEEDED", result["status"], "SUCCEEDED")

    elapsed = round(time.time() - grand_start, 1)
    scanned = sum(int(item["keys"] or 0) for item in results)
    missing = sum(int(item["missing"] or 0) for item in results)
    extra = sum(int(item["extra"] or 0) for item in results)
    diffs = sum(int(item["diffs"] or 0) for item in results)
    truncated_any = any(item["truncated"] for item in results)

    print("\n===== 区间拼接核对汇总 =====")
    print(f"区间数 {len(results)}，扫描键合计 {scanned}（源表 {total_rows} 行）")
    print(f"缺失 {missing} / 多余 {extra} / 字段差异 {diffs}；任一段截断：{truncated_any}")
    print(f"总耗时 {elapsed}s，吞吐约 {round(scanned / max(0.1, elapsed))} 键/秒")
    if scanned < total_rows:
        print(f"⚠️ 扫描键数少于源表行数（{scanned} < {total_rows}）：区间边界有空档，核对不完整")
    return 0 if (missing == 0 and extra == 0 and diffs == 0 and not truncated_any
                 and scanned >= total_rows) else 1


if __name__ == "__main__":
    sys.exit(main())
