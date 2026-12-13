"""清理 s1life / mx / soak 残留任务与运行（测试收尾用）。

用法：PYTHONUTF8=1 python3 tests/etl-s1-cluster/cleanup-tasks.py [prefix ...]
默认前缀：s1life, mx-, soak-, pm-, pa-, pb-, pc-, pd-, pe-, pf-, gs-
"""
from __future__ import annotations

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DEFAULT_PREFIXES = ("s1life", "mx-", "soak-", "pm-", "pa-", "pb-", "pc-", "pd-",
                    "pe-", "pf-", "gs-", "gs", "dsp-")


def main() -> int:
    prefixes = tuple(sys.argv[1:]) or DEFAULT_PREFIXES
    p3.SECRETS = p3.load_secrets()
    p3.login()
    removed = 0
    for task in p3.api("GET", "/api/v1/tasks")[1]["data"]:
        name = task.get("name", "")
        if not name.startswith(prefixes):
            continue
        _status, runs = p3.api("GET", f"/api/v1/tasks/{task['id']}/runs")
        for run in runs.get("data", []):
            if run["status"] in ("RUNNING", "SUBMITTING", "QUEUED", "STOPPING"):
                p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
        p3.api("DELETE", f"/api/v1/tasks/{task['id']}")
        removed += 1
        print(f"已清理 {name}（{task['id']}）")
    print(f"共清理 {removed} 个任务")
    return 0


if __name__ == "__main__":
    sys.exit(main())
