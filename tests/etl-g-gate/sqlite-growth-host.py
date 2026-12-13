"""SQLite 元数据库增长与清理可行性（宿主机侧只读分析）。

为什么在宿主机做：平台镜像里没有 sqlite3 CLI；而 `.loop/data/dataark.db` 直接挂载在
宿主目录，用 Python 的 sqlite3 以**只读**方式打开即可，不需要往镜像里装东西。

关注三件事（对应「长期运行风险」）：
1. 库与 WAL 的大小——WAL 不做 checkpoint 会一直长（本项目实测 WAL 比主库还大）；
2. 历史表的行数（任务/运行/事件/审计/核对）；
3. **可清理性**：是否存在保留策略；给出清理 SQL 与 VACUUM 的影响面（只读分析，不执行写操作）。
"""
from __future__ import annotations

import json
import os
import sqlite3
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DB_PATH = os.path.join(ROOT, ".loop", "data", "dataark.db")


def size_mb(path: str) -> float:
    return round(os.path.getsize(path) / 1048576, 2) if os.path.exists(path) else 0.0


def main() -> int:
    if not os.path.exists(DB_PATH):
        print(f"找不到 {DB_PATH}")
        return 2
    uri = f"file:{DB_PATH.replace(os.sep, '/')}?mode=ro"
    conn = sqlite3.connect(uri, uri=True, timeout=10)
    try:
        cur = conn.cursor()
        pragmas = {}
        for name in ("page_count", "page_size", "freelist_count", "journal_mode", "auto_vacuum"):
            try:
                pragmas[name] = cur.execute(f"PRAGMA {name}").fetchone()[0]
            except sqlite3.Error as exc:
                pragmas[name] = f"error: {exc}"

        tables = [row[0] for row in cur.execute(
            "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")]
        counts = {}
        for table in tables:
            try:
                counts[table] = cur.execute(f'SELECT COUNT(*) FROM "{table}"').fetchone()[0]
            except sqlite3.Error:
                counts[table] = None
        history = {k: v for k, v in counts.items()
                   if any(key in k for key in ("task_run", "task", "audit", "reconcil", "backfill", "event"))}
    finally:
        conn.close()

    payload = {
        "path": DB_PATH,
        "sizesMb": {
            "db": size_mb(DB_PATH),
            "wal": size_mb(DB_PATH + "-wal"),
            "shm": size_mb(DB_PATH + "-shm"),
        },
        "pragmas": pragmas,
        "tables": counts,
        "historyTables": history,
        "dbBytes": pragmas.get("page_count", 0) * pragmas.get("page_size", 1) if isinstance(
            pragmas.get("page_count"), int) else None,
        "freelistMb": round((pragmas.get("freelist_count") or 0) * (pragmas.get("page_size") or 1) / 1048576, 2)
        if isinstance(pragmas.get("freelist_count"), int) else None,
        "note": "只读分析；未执行任何写操作（不做 VACUUM/清理）。",
    }
    out = os.path.join(ROOT, "tests", "s2-memory", "out", "sqlite-growth.json")
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)

    print("=== 文件大小（MiB） ===")
    print(json.dumps(payload["sizesMb"], ensure_ascii=False))
    print("=== 关键 pragma ===")
    print(json.dumps(payload["pragmas"], ensure_ascii=False))
    print("=== 历史表行数 ===")
    print(json.dumps(history, ensure_ascii=False, indent=1))
    print(f"可回收空间（freelist）：{payload['freelistMb']} MiB")
    print(f"报告 → {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
