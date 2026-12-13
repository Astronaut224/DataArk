"""读取专属集群启动日志（定位 JobManager 起不来的原因）。"""
from __future__ import annotations

import os
import subprocess
import sys

PLATFORM = "dataark-loop-dataark-server-1"
SCRIPT = r'''set -u
for d in $(ls -1t /data/clusters/logs 2>/dev/null | head -2); do
  echo "===== $d ====="
  tail -n 15 "/data/clusters/logs/$d/jobmanager.out" 2>/dev/null || echo "(no jobmanager.out)"
done
echo "===== env of dedicated ====="
env | grep -E "DEDICATED" | sort
'''


def main() -> int:
    proc = subprocess.run(["docker", "exec", "-i", PLATFORM, "sh", "-s"],
                          input=SCRIPT.encode("utf-8"), capture_output=True, timeout=120)
    out = (proc.stdout + proc.stderr).decode("utf-8", "replace")
    print(out)
    with open(os.path.join(os.path.dirname(os.path.dirname(os.path.dirname(
            os.path.abspath(__file__)))), "docs", "evidence", "v1.1-20261213",
            "dedicated-cluster-startup.txt"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
