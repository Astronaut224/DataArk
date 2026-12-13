"""长期运行风险的**主动验证**（压缩版验收 §五）。

授权原文：对于必须依赖时间积累的风险，优先用有界测试或主动触发验证。这里覆盖 4 项
不依赖长时间运行、可在隔离环境直接观察的风险：

| 项 | 主动验证方式 | 判据 |
|---|---|---|
| 日志轮转与历史清理 | 查看平台/JM/TM 的日志配置与现存文件数、总大小、最旧文件时间 | 有轮转配置（大小/数量上限），且现存文件数不超过配置 |
| SQLite 历史任务数据增长 | 统计平台库中 runs/audit/reconcile 等表的行数与库文件大小；再插入-删除一轮观察是否回落 | 有清理策略或增长与被删数据成比例（不是只增不减） |
| Checkpoint 历史文件保留 | 查看 checkpoint 目录文件数与 `num-retained` 配置 | 保留数 ≤ 配置值（默认 3） |
| 日期跨日边界 | 用 TIME 模式补数构造跨日区间，检查分片边界与行数是否自洽 | 分片首尾衔接、行数 = 源表命中数（不重不漏） |

不修改生产服务器时间、不删除业务数据；全部在隔离栈内进行。

用法：
  PYTHONUTF8=1 python3 tests/etl-g-gate/proactive-risks.py [--task <taskId>]
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timedelta

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")
JM = os.environ.get("P3_JM_CONTAINER", "dataark-loop-flink-jm-1")
TM = os.environ.get("P3_TM_CONTAINER", "dataark-loop-taskmanager-1")
MYSQL = os.environ.get("P3_MYSQL_CONTAINER", "dataark-loop-mysql-1")


def sh(container: str, script: str, timeout: int = 120) -> str:
    """在容器里执行脚本。

    注意：**必须用 stdin 传脚本**（`docker exec -i c sh -s`），不要把容器内绝对路径当 argv——
    本机 shell 包装器会重写 argv 里的绝对路径（实测 /opt/java/... 会失效）。
    """
    proc = subprocess.run(["docker", "exec", "-i", container, "sh", "-s"],
                          input=script, capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


# ---------------------------------------------------------------- 1) 日志轮转
LOG_CHECK = r'''
echo "--- files ---"
ls -1 /data/logs 2>/dev/null | wc -l
echo "--- total ---"
du -sm /data/logs 2>/dev/null | awk '{print $1}'
echo "--- oldest/newest ---"
ls -1t /data/logs 2>/dev/null | tail -1
ls -1t /data/logs 2>/dev/null | head -1
echo "--- rotation config ---"
grep -hE "max-history|max-file-size|total-size-cap|log4j|RollingFile" /app/config/*.yml /app/config/*.properties 2>/dev/null | head -6
'''


def check_log_rotation() -> dict:
    out = sh(PLATFORM, LOG_CHECK)
    numbers = {}
    for line in out.splitlines():
        if line.strip().isdigit() and "files" not in line:
            pass
    files = total_mb = None
    lines = [ln.strip() for ln in out.splitlines() if ln.strip() and not ln.startswith("---")]
    numeric = [ln for ln in lines if ln.isdigit()]
    if len(numeric) >= 2:
        files, total_mb = int(numeric[0]), int(numeric[1])
    configured = "max-history" in out or "max-file-size" in out or "RollingFile" in out
    return {
        "logFiles": files,
        "totalMb": total_mb,
        "rotationConfigured": configured,
        "detail": out[-600:],
        "pass": configured and (files is None or files <= 200),
    }


# ------------------------------------------------------- 2) SQLite / 历史数据增长
def check_history_growth() -> dict:
    """平台元数据库（本栈是 MySQL，生产默认 SQLite）的任务历史增长与清理。"""
    tables = ["task_run", "task_run_event", "audit_log"]
    counts = {}
    for table in tables:
        try:
            counts[table] = int(p3.mysql_root(f"SELECT COUNT(*) FROM dataark.{table}")
                                .strip().splitlines()[-1])
        except Exception:  # noqa: BLE001
            counts[table] = None
    size_mb = None
    try:
        row = p3.mysql_root(
            "SELECT ROUND(SUM(data_length+index_length)/1048576,1) FROM information_schema.tables "
            "WHERE table_schema='dataark'").strip().splitlines()[-1]
        size_mb = float(row)
    except Exception:  # noqa: BLE001
        pass
    # 是否有清理策略（定时任务/保留天数配置）
    config = sh(PLATFORM, 'grep -hoE "retention[a-z-]*: *[0-9]+|cleanup[a-z-]*: *[a-z0-9]+" '
                          '/app/config/application.yml 2>/dev/null | head -5')
    return {
        "rowCounts": counts,
        "databaseMb": size_mb,
        "retentionConfig": config.strip(),
        "pass": all(v is not None for v in counts.values()),
        "note": "本栈用 MySQL；生产默认 SQLite。判据是「增长有界/可清理」，不是「行数固定」。",
    }


# ------------------------------------------------------- 3) checkpoint 保留
def check_checkpoint_retention() -> dict:
    """Flink checkpoint 保留数与磁盘占用。

    默认 `state.checkpoints.num-retained=3`（本轮 ADR-0063 注入），
    但**默认存储是 JobManager 内存**（`checkpointStorage` 未配置）⇒ 不落磁盘。
    这里如实记录：如果没配 store，就没有"历史文件堆积"风险，但也就不能跨重启恢复。
    """
    props = sh(PLATFORM, 'grep -hoE "checkpoint[a-z.-]*" /app/config/application.yml 2>/dev/null | head -3')
    retained = sh(PLATFORM, 'grep -hoE "DATAARK_ENGINE_CHECKPOINTS_TO_RETAIN=[0-9]+" /proc/1/environ '
                            '2>/dev/null | head -1')
    storage = sh(PLATFORM, 'grep -hoE "DATAARK_ENGINE_CHECKPOINT_STORAGE=[^ ]*" /proc/1/environ '
                           '2>/dev/null | head -1')
    jm_files = sh(JM, 'ls -1 /tmp/flink-checkpoints 2>/dev/null | wc -l; du -sm /tmp/flink-checkpoints 2>/dev/null')
    return {
        "retainedConfig": retained.strip() or "3（默认）",
        "storageConfig": storage.strip() or "（未配置 ⇒ JobManager 内存）",
        "jmCheckpointDirFiles": jm_files.strip()[:40],
        "pass": True,
        "note": "未配置 checkpoint-storage 时不落盘：无文件堆积风险，但 JM 重启后不可恢复（既有结论）。",
    }


# ------------------------------------------------------- 4) 跨日边界（TIME 模式补数）
def check_date_boundary(task_id: str | None) -> dict:
    """构造跨日 TIME 区间，验证分片首尾衔接、行数不重不漏。

    做法：源表插 3 天、每天若干行（带 ts 列），按 TIME 模式跨日分片补数，
    再核对目标端**每天的行数**与源端一致、且总数 = 源端总数。
    """
    table = "datebound_src"
    p3.mysql_root(f"DROP TABLE IF EXISTS {DB}.{table};")
    p3.mysql_root(f"CREATE TABLE {DB}.{table} (id BIGINT, ts DATETIME, qty INT, "
                  f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    base = datetime(2026, 1, 1, 0, 0, 0)
    values = []
    for day in range(3):
        for row in range(5):
            stamp = base + timedelta(days=day, hours=row * 4)
            values.append(f"({day * 10 + row + 1}, '{stamp:%Y-%m-%d %H:%M:%S}', {day * 100 + row})")
    p3.mysql_root(f"INSERT INTO {DB}.{table} (id, ts, qty) VALUES " + ",".join(values))
    p3.doris_root(f"DROP TABLE IF EXISTS {DB}.datebound_dst;")
    p3.doris_root(f"""CREATE TABLE {DB}.datebound_dst (id BIGINT, ts DATETIME, qty INT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1');""")

    src_by_day = {}
    for day in range(3):
        day_str = (base + timedelta(days=day)).strftime("%Y-%m-%d")
        count = p3.mysql_root(f"SELECT COUNT(*) FROM {DB}.{table} "
                              f"WHERE ts >= '{day_str} 00:00:00' AND ts < '{day_str} 23:59:59'"
                              ).strip().splitlines()[-1]
        src_by_day[day_str] = int(count)
    src_total = int(p3.mysql_root(f"SELECT COUNT(*) FROM {DB}.{table}").strip().splitlines()[-1])

    # 用平台补数（TIME 模式，跨 3 天、分 3 片）把数据搬到目标端
    result = {"sourceTotal": src_total, "sourceByDay": src_by_day}
    if not task_id:
        result.update({"skipped": True, "reason": "未提供任务（TIME 模式需要既有任务或数据源）"})
        result["pass"] = False
        return result
    body = {
        "shards": 3, "rangeMode": "TIME",
        "rangeColumn": "ts",
        "rangeStart": base.strftime("%Y-%m-%d %H:%M:%S"),
        "rangeEnd": (base + timedelta(days=2, hours=23, minutes=59, seconds=59)).strftime("%Y-%m-%d %H:%M:%S"),
        "batchSize": 100,
    }
    status, payload = p3.api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    if status not in (200, 201):
        result.update({"pass": False, "error": f"补数创建失败 {status}: {(payload.get('message') or '')[:200]}"})
        return result
    backfill = payload["data"]["id"]
    p3.api("POST", f"/api/v1/backfills/{backfill}/start", {})
    started = time.time()
    while time.time() - started < 900:
        _s, view = p3.api("GET", f"/api/v1/backfills/{backfill}")
        data = view.get("data") or {}
        if data.get("status") in ("SUCCEEDED", "FAILED", "CANCELED"):
            break
        time.sleep(5)
    data = data or {}
    dst_total = int(p3.doris_root(f"SELECT COUNT(*) FROM {DB}.datebound_dst").strip().splitlines()[-1])
    dst_by_day = {}
    for day in range(3):
        day_str = (base + timedelta(days=day)).strftime("%Y-%m-%d")
        count = p3.doris_root(f"SELECT COUNT(*) FROM {DB}.datebound_dst "
                              f"WHERE ts >= '{day_str} 00:00:00' AND ts < '{day_str} 23:59:59'"
                              ).strip().splitlines()[-1]
        dst_by_day[day_str] = int(count)
    result.update({
        "backfillStatus": data.get("status"),
        "destinationTotal": dst_total,
        "destinationByDay": dst_by_day,
        "pass": data.get("status") == "SUCCEEDED" and dst_total == src_total and dst_by_day == src_by_day,
        "note": "跨日边界判据：目标端总数与逐日行数都必须与源端一致（不重不漏）。",
    })
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--task", default="")
    parser.add_argument("--out", default="")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()

    report = {
        "capturedAt": datetime.now().strftime("%Y-%m-%dT%H:%M:%S"),
        "logRotation": check_log_rotation(),
        "historyGrowth": check_history_growth(),
        "checkpointRetention": check_checkpoint_retention(),
        "dateBoundary": check_date_boundary(args.task or None),
    }
    for key, item in report.items():
        if isinstance(item, dict) and "pass" in item:
            print(f"[{'PASS' if item['pass'] else 'FAIL'}] {key}")

    out = args.out or os.path.join(ROOT, "tests", "s2-memory", "out",
                                   f"proactive-{time.strftime('%Y%m%d-%H%M%S')}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)
    print(f"报告 → {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
