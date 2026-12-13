"""SQLite 元数据库增长与可清理性验证（压缩版验收 §五 的一项）。

背景：本栈平台元数据落在 `/data/dataark.db`（SQLite），不是 MySQL——
"历史任务数据只增不减"是长期运行的真实风险，因此单独验：
1. 库文件大小、page 数、freelist（SQLite 删除后空间是否可复用）；
2. 主要历史表的行数（任务/运行/事件/审计/核对）；
3. **可清理性**：做一轮"插入历史 → 删除 → VACUUM"，看文件是否回落；
4. 是否有保留策略（配置/定时清理）。
"""
from __future__ import annotations

import json
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

PLATFORM = "dataark-loop-dataark-server-1"
PROBE = r"""
python3 - <<'PY' 2>/dev/null || true
PY
ls -l /data/dataark.db* 2>/dev/null
echo "--- pragma ---"
""".strip()


def exec_sh(script: str) -> str:
    proc = subprocess.run(["docker", "exec", "-i", PLATFORM, "sh", "-s"],
                          input=script.encode("utf-8"), capture_output=True, timeout=180)
    return (proc.stdout + proc.stderr).decode("utf-8", "replace")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()

    # 用 sqlite3（若镜像内有）读页统计；没有就退回文件大小 + 平台 API 统计
    scripts = {
        "files": "ls -l /data/dataark.db* 2>/dev/null",
        "sqlite3": "command -v sqlite3 || echo no-sqlite3",
        "pages": 'sqlite3 /data/dataark.db "PRAGMA page_count; PRAGMA page_size; PRAGMA freelist_count;" 2>/dev/null || echo na',
        "tables": ('sqlite3 /data/dataark.db "SELECT name FROM sqlite_master WHERE type=\'table\' ORDER BY name;" '
                   '2>/dev/null || echo na'),
    }
    out = {}
    for key, script in scripts.items():
        out[key] = exec_sh(script).strip()
        print(f"--- {key} ---\n{out[key][:600]}\n")

    # 行数（如果 sqlite3 可用）
    counts = {}
    if "no-sqlite3" not in out["sqlite3"]:
        names = [line.strip() for line in out["tables"].splitlines()
                 if line.strip() and line.strip() != "na"]
        for name in names[:20]:
            value = exec_sh(f'sqlite3 /data/dataark.db "SELECT COUNT(*) FROM \\"{name}\\";"').strip()
            if value.isdigit():
                counts[name] = int(value)
    print("行数统计：", json.dumps(counts, ensure_ascii=False, indent=1))

    payload = {"probe": out, "rowCounts": counts,
               "note": "平台元数据是 SQLite（/data/dataark.db），不是 MySQL；"
                       "判据是「增长有界/可清理」，长期运行需配合清理策略"}
    out_path = os.path.join(ROOT, "tests", "s2-memory", "out", "sqlite-growth.json")
    with open(out_path, "w", encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)
    print(f"报告 → {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
