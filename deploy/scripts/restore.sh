#!/usr/bin/env bash
# 载数方舟：SQLite 元数据库恢复（T011）
#
# 用法：
#   bash deploy/scripts/restore.sh <备份文件.db> [--db <目标 sqlite 文件>] [--force]
#
# 恢复前必须做的三件事（脚本会检查/提示）：
#   1. **停止平台服务**：SQLite 被进程持有连接时覆盖文件会损坏数据；
#      脚本检测到目标库仍被占用会直接退出（除非显式 --force，且那等于自担风险）；
#   2. 确认主密钥与备份时一致（DATAARK_MASTER_KEY）：
#      备份不含密钥，用错密钥只会得到「能启动但所有数据源密码都解不开」的假恢复；
#   3. 磁盘空间足够（恢复会保留当前库的副本，最少需要 2 倍库大小）。
#
# 恢复动作：
#   校验 sha256 → 备份当前库（*.bak.<时间戳>）→ 写入备份文件 → 自检（表/版本/行数）→ 打印主密钥比对提示。
set -euo pipefail
# Windows/MSYS 控制台默认 GBK：python 打印中文会 OSError，强制 UTF-8
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DB_PATH="${DATAARK_STORAGE_PATH:-$ROOT_DIR/data/dataark.db}"
SOURCE=""
FORCE="no"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --db) DB_PATH="$2"; shift 2 ;;
    --force) FORCE="yes"; shift ;;
    -h|--help) sed -n '2,20p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) SOURCE="$1"; shift ;;
  esac
done

[[ -n "$SOURCE" ]] || { echo "用法：restore.sh <备份文件.db> [--db <目标>] [--force]" >&2; exit 2; }
[[ -f "$SOURCE" ]] || { echo "备份文件不存在：$SOURCE" >&2; exit 1; }

PY="$(command -v python3 || command -v python)"
[[ -n "$PY" ]] || { echo "需要 python3" >&2; exit 1; }

MANIFEST="$SOURCE.manifest.json"
echo "[restore] 备份：$SOURCE"
echo "[restore] 目标：$DB_PATH"

# ---- 1. 校验和
if [[ -f "$MANIFEST" ]]; then
  SOURCE="$SOURCE" MANIFEST="$MANIFEST" "$PY" - <<'PY'
import hashlib, json, os, sys
manifest = json.load(open(os.environ["MANIFEST"], encoding="utf-8"))
digest = hashlib.sha256()
with open(os.environ["SOURCE"], "rb") as handle:
    for chunk in iter(lambda: handle.read(1024 * 1024), b""):
        digest.update(chunk)
if digest.hexdigest() != manifest["sha256"]:
    print("[restore] 失败：备份文件校验和不匹配，文件可能被改动或损坏", file=sys.stderr)
    sys.exit(1)
print(f"[restore] 校验通过：schema={manifest.get('schema_version')}，"
      f"主密钥标识={manifest.get('master_key_id')}")
PY
else
  echo "[restore] 警告：缺少 manifest，跳过校验和（不推荐）" >&2
fi

# ---- 2. 占用检查
if [[ -f "$DB_PATH" ]]; then
  if DB_PATH="$DB_PATH" "$PY" - <<'PY'
import os, sqlite3, sys
path = os.environ["DB_PATH"]
try:
    # 写事务探测：被其它进程长期持有时会超时/报锁错误
    con = sqlite3.connect(path, timeout=2)
    con.execute("BEGIN IMMEDIATE")
    con.execute("ROLLBACK")
    con.close()
    sys.exit(0)
except Exception:
    sys.exit(1)
PY
  then
    :
  else
    if [[ "$FORCE" != "yes" ]]; then
      echo "[restore] 失败：目标库仍被占用（平台服务在运行？）。请先停止服务后重试" >&2
      exit 1
    fi
    echo "[restore] 警告：库被占用但已指定 --force，继续（可能损坏数据）" >&2
  fi
fi

# ---- 3. 保留当前库副本
if [[ -f "$DB_PATH" ]]; then
  BAK="$DB_PATH.bak.$(date +%Y%m%d-%H%M%S)"
  cp "$DB_PATH" "$BAK"
  echo "[restore] 当前库已备份：$BAK"
fi

mkdir -p "$(dirname "$DB_PATH")"
cp "$SOURCE" "$DB_PATH"
# WAL/SHM 属于旧库，必须清掉，否则会用旧 WAL 覆盖新库
rm -f "$DB_PATH-wal" "$DB_PATH-shm"

# ---- 4. 自检
DB_PATH="$DB_PATH" "$PY" - <<'PY'
import os, sqlite3
path = os.environ["DB_PATH"]
con = sqlite3.connect(path)
tables = [row[0] for row in con.execute(
    "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")]
version = None
if "sync_schema_history" in tables:
    row = con.execute("SELECT MAX(version) FROM sync_schema_history").fetchone()
    version = row[0] if row else None
counts = {}
for table in ("sync_datasource", "sync_task", "sync_task_version", "sync_task_run",
              "sync_backfill_job", "sync_reconcile_job", "sync_migration"):
    if table in tables:
        counts[table] = con.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
con.close()
print(f"[restore] 完成：表 {len(tables)} 个，schema={version}，"
      f"数据源 {counts.get('sync_datasource', 0)} / 任务 {counts.get('sync_task', 0)}")
PY

echo "[restore] 下一步：确认 DATAARK_MASTER_KEY 与备份时一致，再启动服务"
echo "[restore] 校验方法：启动后对任一数据源执行『连接测试』，通过即说明密文可解密"
