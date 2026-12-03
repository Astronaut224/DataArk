#!/usr/bin/env bash
# 载数方舟：SQLite 元数据库备份（T011）
#
# 用法：
#   bash deploy/scripts/backup.sh [--db <sqlite 文件>] [--out <输出目录>]
#
# 为什么不是「直接 cp 一下 .db 文件」：
#   1. 数据库跑在 WAL 模式，最近提交可能还在 -wal 里，单拷 .db 会丢数据；
#   2. 平台运行中直接拷贝可能拿到撕裂快照。
#   因此统一用 SQLite 的**在线备份 API**（Python 标准库 sqlite3 的 backup()），
#   它会拿到一致快照且包含 WAL 里已提交的内容，无需停机。
#
# 重要（必须让使用者知道）：
#   **备份里不包含主密钥。** 主密钥来自环境变量 DATAARK_MASTER_KEY，数据源密码是它的密文。
#   恢复到另一套环境时必须用**同一把主密钥**，否则所有数据源密码都无法解密
#   （表现为连接测试失败、补数/核对报凭据错误）。manifest 里记录的是 key-id，不是密钥本身。
set -euo pipefail
# Windows/MSYS 控制台默认 GBK：python 打印中文会 OSError，强制 UTF-8
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DB_PATH="${DATAARK_STORAGE_PATH:-$ROOT_DIR/data/dataark.db}"
OUT_DIR="${DATAARK_BACKUP_DIR:-$ROOT_DIR/backups}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --db) DB_PATH="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    -h|--help) sed -n '2,20p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

PY="$(command -v python3 || command -v python)"
[[ -n "$PY" ]] || { echo "需要 python3（用其标准库 sqlite3 做在线备份）" >&2; exit 1; }
[[ -f "$DB_PATH" ]] || { echo "数据库不存在：$DB_PATH" >&2; exit 1; }

mkdir -p "$OUT_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
TARGET="$OUT_DIR/dataark-$STAMP.db"

echo "[backup] 源：$DB_PATH"
echo "[backup] 目标：$TARGET"

DB_PATH="$DB_PATH" TARGET="$TARGET" STAMP="$STAMP" \
DATAARK_MASTER_KEY_ID="${DATAARK_MASTER_KEY_ID:-unknown}" "$PY" - <<'PY'
import hashlib
import json
import os
import sqlite3
import sys

source = os.environ["DB_PATH"]
target = os.environ["TARGET"]

# 在线备份：一致快照 + 包含 WAL 中已提交的数据
with sqlite3.connect(source) as src, sqlite3.connect(target) as dst:
    src.backup(dst)

with sqlite3.connect(target) as con:
    tables = [row[0] for row in con.execute(
        "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")]
    schema_version = None
    if "sync_schema_history" in tables:
        row = con.execute("SELECT MAX(version) FROM sync_schema_history").fetchone()
        schema_version = row[0] if row else None
    counts = {}
    for table in ("sync_datasource", "sync_task", "sync_task_version", "sync_task_run",
                  "sync_backfill_job", "sync_reconcile_job", "sync_migration"):
        if table in tables:
            counts[table] = con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]

digest = hashlib.sha256()
size = 0
with open(target, "rb") as handle:
    for chunk in iter(lambda: handle.read(1024 * 1024), b""):
        digest.update(chunk)
        size += len(chunk)

manifest = {
    "file": os.path.basename(target),
    "sha256": digest.hexdigest(),
    "bytes": size,
    "schema_version": schema_version,
    "master_key_id": os.environ.get("DATAARK_MASTER_KEY_ID") or "unknown",
    "table_counts": counts,
    "note": "备份不含主密钥；恢复必须使用同一把 DATAARK_MASTER_KEY，否则数据源密文无法解密",
}
manifest_path = target + ".manifest.json"
with open(manifest_path, "w", encoding="utf-8") as handle:
    json.dump(manifest, handle, ensure_ascii=False, indent=2)

print(f"[backup] 完成：{size} 字节，schema={schema_version}，"
      f"数据源 {counts.get('sync_datasource', 0)} / 任务 {counts.get('sync_task', 0)}")
print(f"[backup] 校验：{digest.hexdigest()[:16]}…  manifest={manifest_path}")
if manifest["master_key_id"] == "unknown":
    print("[backup] 警告：未设置 DATAARK_MASTER_KEY_ID，manifest 无法记录密钥标识；"
          "恢复前请自行确认主密钥一致", file=sys.stderr)
PY

echo "[backup] 提醒：请把主密钥（DATAARK_MASTER_KEY）**单独**安全保存，不要与备份放在一起"
