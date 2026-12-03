#!/usr/bin/env bash
# 载数方舟：审计日志保留期清理（B11）
#
# 用法：
#   bash deploy/scripts/audit-retention.sh                      # 默认 dry-run，只报数不删
#   bash deploy/scripts/audit-retention.sh --days 90            # 看「按 90 天保留会删多少」
#   bash deploy/scripts/audit-retention.sh --days 90 --apply    # 真的删除
#
# 为什么清理要做成**带外脚本**而不是平台接口/定时任务：
#   1. 审计是事后追责的唯一依据，删除必须是「有人明确决定并留下操作记录」的动作，
#      不能藏在某个定时任务里悄悄发生；
#   2. 平台不提供任何修改/删除审计的接口 —— 可改的审计等于没有审计。
#   调度与否是运维的决定（cron/系统定时器），脚本本身只负责一次可审计的清理。
#
# 安全默认：
#   - **默认 dry-run**，不加 --apply 绝不删除；
#   - `--days` 下限 30：防止 `--days 0` 这类手误把审计史一次抹光；
#   - 删除前建议先跑 deploy/scripts/backup.sh（脚本会提示，但不强制阻断）。
set -euo pipefail
# Windows/MSYS 控制台默认 GBK：python 打印中文会 OSError，强制 UTF-8
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DB_PATH="${DATAARK_STORAGE_PATH:-$ROOT_DIR/data/dataark.db}"
DAYS=180
APPLY=0
MIN_DAYS=30

while [[ $# -gt 0 ]]; do
  case "$1" in
    --db) DB_PATH="$2"; shift 2 ;;
    --days) DAYS="$2"; shift 2 ;;
    --apply) APPLY=1; shift ;;
    -h|--help) sed -n '2,22p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

if ! [[ "$DAYS" =~ ^[0-9]+$ ]]; then
  echo "--days 需要正整数（当前：$DAYS）" >&2
  exit 2
fi
if (( DAYS < MIN_DAYS )); then
  echo "拒绝执行：--days 不能小于 $MIN_DAYS（当前 $DAYS）。" >&2
  echo "审计保留期过短会让追责链断裂；确需清理更短周期请先与合规确认并修改脚本下限。" >&2
  exit 2
fi

PY="$(command -v python3 || command -v python)"
[[ -n "$PY" ]] || { echo "需要 python3（用其标准库 sqlite3 操作元数据库）" >&2; exit 1; }
[[ -f "$DB_PATH" ]] || { echo "数据库不存在：$DB_PATH" >&2; exit 1; }

echo "[audit-retention] 数据库：$DB_PATH"
echo "[audit-retention] 保留期：最近 $DAYS 天"
if (( APPLY == 0 )); then
  echo "[audit-retention] 模式：dry-run（不删除；加 --apply 才真的删）"
  echo "[audit-retention] 提示：正式清理前建议先执行 deploy/scripts/backup.sh"
else
  echo "[audit-retention] 模式：**APPLY（将真的删除）**"
fi

DB_PATH="$DB_PATH" DAYS="$DAYS" APPLY="$APPLY" "$PY" - <<'PY'
import os
import sqlite3
import sys
from datetime import datetime, timedelta, timezone

db_path = os.environ["DB_PATH"]
days = int(os.environ["DAYS"])
apply_changes = os.environ["APPLY"] == "1"

# 与后端 AuditTimestamps 一致：固定 9 位小数的 UTC，长度 30，字典序 == 时间序
def fmt(dt):
    return dt.strftime("%Y-%m-%dT%H:%M:%S") + ".000000000Z"

cutoff = fmt(datetime.now(timezone.utc) - timedelta(days=days))

con = sqlite3.connect(db_path)
try:
    total_before = con.execute("SELECT COUNT(1) FROM sync_audit_log").fetchone()[0]
    # 审计表里可能还留着历史变宽格式（早期 Instant.toString 产物）；
    # 本脚本只清理严格早于截止点的行，格式不标准的行会被保留而不是误删。
    victims = con.execute(
        "SELECT COUNT(1) FROM sync_audit_log WHERE created_at < ?", (cutoff,)
    ).fetchone()[0]
    oldest = con.execute("SELECT MIN(created_at) FROM sync_audit_log").fetchone()[0]
    newest = con.execute("SELECT MAX(created_at) FROM sync_audit_log").fetchone()[0]

    print(f"[audit-retention] 截止点（早于此将被删除）：{cutoff}")
    print(f"[audit-retention] 现有记录：{total_before} 条（最早 {oldest or '-'}，最新 {newest or '-'}）")
    print(f"[audit-retention] 命中清理条件：{victims} 条")

    if victims == 0:
        print("[audit-retention] 无需清理")
        sys.exit(0)

    if not apply_changes:
        print("[audit-retention] dry-run 结束：未删除任何数据")
        sys.exit(0)

    with con:
        deleted = con.execute(
            "DELETE FROM sync_audit_log WHERE created_at < ?", (cutoff,)
        ).rowcount
    remaining = con.execute("SELECT COUNT(1) FROM sync_audit_log").fetchone()[0]
    left_oldest = con.execute("SELECT MIN(created_at) FROM sync_audit_log").fetchone()[0]

    print(f"[audit-retention] 已删除：{deleted} 条")
    print(f"[audit-retention] 剩余：{remaining} 条（最早 {left_oldest or '-'}）")
    # 清理本身也是需要留痕的动作，但它已经不在这张表里了（删的就是这张表），
    # 因此把结果打到标准输出，由调用方（cron/发布记录）留存。
    print("[audit-retention] 请把以上输出记入运维变更记录")
finally:
    con.close()
PY
