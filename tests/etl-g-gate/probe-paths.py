"""探查：日志位置、dataark 库表规模、checkpoint 保留配置。

（一次性排障脚本；结论写入 docs/evidence 或直接进报告）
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
JM = "dataark-loop-flink-jm-1"


def exec_sh(container: str, script: str) -> str:
    proc = subprocess.run(["docker", "exec", "-i", container, "sh", "-s"],
                          input=script.encode("utf-8"), capture_output=True, timeout=120)
    return (proc.stdout + proc.stderr).decode("utf-8", "replace")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()

    print("=== 1) 平台日志位置与轮转 ===")
    out = exec_sh(PLATFORM, """
for d in /data/logs /app/logs /tmp/logs; do
  if [ -d "$d" ]; then echo "DIR $d"; ls -1 "$d" | head -5; du -sm "$d"; fi
done
echo "--- logback/log4j ---"
ls -1 /app/ 2>/dev/null | head -10
find / -maxdepth 4 -name "logback*.xml" 2>/dev/null | head -3
""")
    print(out[:1500])

    print("=== 2) dataark 库表规模 ===")
    rows = p3.mysql_root(
        "SELECT table_name, table_rows, ROUND((data_length+index_length)/1048576,1) mb "
        "FROM information_schema.tables WHERE table_schema='dataark' "
        "ORDER BY (data_length+index_length) DESC LIMIT 12")
    print(rows)
    total = p3.mysql_root(
        "SELECT ROUND(SUM(data_length+index_length)/1048576,1) FROM information_schema.tables "
        "WHERE table_schema='dataark'")
    print("库总大小 MiB:", total.strip().splitlines()[-1])

    print("=== 3) checkpoint 配置 ===")
    env = exec_sh(PLATFORM, 'cat /proc/1/environ | tr "\\0" "\\n" | grep -E "CHECKPOINT|SAVEPOINT"')
    print(env)
    print("--- JM checkpoint 目录 ---")
    print(exec_sh(JM, 'ls -la /tmp/flink-checkpoints 2>/dev/null | head -5; du -sm /tmp/flink-checkpoints 2>/dev/null; echo done'))

    print("=== 4) 平台 GC/日志文件占用 ===")
    print(exec_sh(PLATFORM, 'du -sm /data 2>/dev/null; ls -1 /data 2>/dev/null | head -8'))

    payload = {
        "logProbe": out[:1500],
        "dbTables": rows,
        "dbTotalMb": total.strip().splitlines()[-1],
        "checkpointEnv": env,
    }
    with open(os.path.join(ROOT, "tests", "s2-memory", "out", "probe-paths.json"), "w",
              encoding="utf-8") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)
    return 0


if __name__ == "__main__":
    sys.exit(main())
