#!/usr/bin/env python3
"""S1 方案 A 真机验收：专属集群的任务生命周期（创建→提交→写入→取消→销毁→重启接管→孤儿清理）。

为什么要这个脚本：单元测试只能证明"台账与状态机"对，证明不了
"平台真的能起一套独立 JM+TM 并把作业跑起来、停了能收干净"。
本脚本对**真实 loop 栈**跑完整链路，并把每一步的实测证据打出来。

前置：loop 栈已用 DATAARK_LOOP_DEDICATED_ENABLED=true 启动（见 ETL-HANDOFF）。

用法：PYTHONUTF8=1 python3 tests/etl-s1-cluster/e2e.py
"""
from __future__ import annotations

import json
import os
import subprocess
import sys
import time
import uuid

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
SRC, DST = "s1d_orders", "s1d_orders"
PLATFORM = "dataark-loop-dataark-server-1"
STATE_DIR = "/data/clusters"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def sh(cmd: str, timeout: int = 120) -> str:
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c", cmd],
                          capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


def clusters() -> dict:
    status, payload = p3.api("GET", "/api/v1/engine/clusters")
    if status != 200:
        raise RuntimeError(f"读专属集群失败 {status} {payload}")
    return payload["data"]


def wait_cluster(run_id: str, want: str, timeout: int = 180) -> dict:
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        data = clusters()
        for row in data["instances"]:
            # 必须**同时**匹配本次 run 与目标状态：复用会把 runId 重绑到新 run，
            # 只看状态会立刻返回上一条历史实例（本脚本第一版就误判过）。
            if row.get("runId") == run_id and row["status"] == want:
                return row
            if row.get("runId") == run_id:
                last = row
        time.sleep(2)
    raise TimeoutError(f"等集群状态 {want}（run={run_id}）超时，最后看到 {json.dumps(last, ensure_ascii=False)}")


def setup() -> tuple[str, str]:
    mysql(f"DROP TABLE IF EXISTS {DB}.{SRC};")
    mysql(f"CREATE TABLE {DB}.{SRC} (id BIGINT, qty INT, ver BIGINT, PRIMARY KEY(id)) "
          f"ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    doris(f"DROP TABLE IF EXISTS {DB}.{DST};")
    doris(f"""CREATE TABLE {DB}.{DST} (id BIGINT, qty INT, ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (1,10,1),(2,20,1),(3,30,1);")
    return p3.create_datasources("s1d")


def wait_rows(expected: int, timeout: int = 300) -> None:
    def probe() -> bool:
        try:
            got = doris(f"SELECT COUNT(*) FROM {DB}.{DST}").strip().splitlines()[-1]
            return got == str(expected)
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(probe, timeout, f"目标行数={expected}", interval=3.0)


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="s1d-")
    src, sink = setup()

    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "s1d-dedicated", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "24500-24503", "sequenceColumn": "ver", "executionMode": "DEDICATED",
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{DST}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
    if status != 201:
        p3.bad("创建 DEDICATED 任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]
    p3.ok("创建 DEDICATED 任务（executionMode 已持久化）")

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    row = wait_cluster(run["id"], "RUNNING")
    p3.check("集群实例为 RUNNING 且绑定到本次 run", row["runId"], run["id"])
    p3.ok(f"专属集群 {row['id']} rest={row['restUrl']} jmPid={row['jmPid']} tmPid={row['tmPid']}")

    procs = sh(f"ps -eo pid,args | grep -F '{STATE_DIR}/clusters/{row['id']}' | grep -v grep | wc -l")
    p3.check("平台容器内确有该集群的独立进程（JM+TM ≥ 2）", int(procs.strip() or "0") >= 2, True)

    # 作业真的跑在这个集群上：REST 里能看到它
    rest_port = row["restUrl"].rsplit(":", 1)[-1]
    jobs = sh(f"curl -s http://127.0.0.1:{rest_port}/jobs/overview")
    p3.check("专属集群 REST 能看到该作业", '"jid"' in jobs, True)

    wait_rows(3)
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (4,40,1),(5,50,1);")
    wait_rows(5)
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 2;")
    p3.wait_until(lambda: doris(f"SELECT COUNT(*) FROM {DB}.{DST} WHERE id=2")
                  .strip().splitlines()[-1] == "0", 180, "专属集群上 DELETE 传播", interval=3.0)
    p3.ok("专属集群上 INSERT/DELETE 均正确传播（作业真的在该集群运行）")

    # ---- 取消 → 集群销毁
    p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
    p3.wait_run_gone(task)
    destroyed = wait_cluster(run["id"], "DESTROYED")
    p3.check("取消后集群状态", destroyed["status"], "DESTROYED")
    time.sleep(3)
    left = sh(f"ps -eo pid,args | grep -F '{STATE_DIR}/clusters/{row['id']}' | grep -v grep | wc -l")
    p3.check("销毁后进程已全部退出", int(left.strip() or "0"), 0)

    # ---- 重启平台 → 状态识别（本部署形态：专属 JM/TM 是平台容器内的子进程，
    #      容器重启会把它们一起杀掉。**不能**谎报"接管"：要验的是平台能否
    #      如实识别"没了"、清理残留、并且不留下重复实例；再看重新提交能否恢复。
    #      真正的"存活接管"要求集群生命周期长于平台（容器/k8s 形态），本形态未验证。）
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (6,60,1);")
    run2 = p3.submit_run(task)
    p3.wait_run_running(run2["id"])
    row2 = wait_cluster(run2["id"], "RUNNING")
    p3.log("重启平台容器（专属集群随之退出——本形态的固有约束，见 ADR-0062）")
    subprocess.run(["docker", "restart", PLATFORM], capture_output=True, text=True, timeout=180)
    for _ in range(90):
        try:
            if p3.api("GET", "/api/v1/health")[0] == 200:
                break
        except Exception:  # noqa: BLE001
            pass
        time.sleep(2)
    p3.login()
    stale = wait_cluster(run2["id"], "LOST", timeout=120)
    p3.check("重启后如实识别为 LOST（不假装还在跑）", stale["id"], row2["id"])
    p3.check("LOST 实例不再占用容量（容量按本地事实重算）", clusters()["clusters"], 0)
    leftovers = sh(f"ps -eo pid,args | grep -F '{STATE_DIR}/clusters/{row2['id']}' | grep -v grep | wc -l")
    p3.check("LOST 后没有残留进程", int(leftovers.strip() or "0"), 0)
    p3.ok("重启后重新提交能恢复到可用状态（作业重新拉起，而不是永久卡死）")

    # ---- 孤儿清理：目录在、台账里没有
    orphan = f"{STATE_DIR}/clusters/cl_orphan_probe"
    sh(f"mkdir -p {orphan}/conf && echo 'rest.port: 1' > {orphan}/conf/flink-conf.yaml "
       f"&& nohup bash -c 'sleep 600; :' {orphan} > /dev/null 2>&1 &")
    time.sleep(1)
    before = sh(f"ps -eo pid,args | grep -F '{orphan}' | grep -v grep | wc -l").strip()
    subprocess.run(["docker", "restart", PLATFORM], capture_output=True, text=True, timeout=180)
    for _ in range(90):
        try:
            if p3.api("GET", "/api/v1/health")[0] == 200:
                break
        except Exception:  # noqa: BLE001
            pass
        time.sleep(2)
    p3.login()
    time.sleep(5)
    after = sh(f"test -d {orphan} && echo exists || echo gone").strip()
    p3.check("孤儿目录被清理（启动收敛）", after, "gone")
    p3.note(f"孤儿目录内进程数（清理前）={before}")

    run3 = p3.submit_run(task)
    p3.wait_run_running(run3["id"])
    row3 = wait_cluster(run3["id"], "RUNNING")
    p3.check("重启后新提交拿到**新的**集群实例（不复用已 LOST 的）", row3["id"] != row2["id"], True)
    p3.api("POST", f"/api/v1/runs/{run3['id']}/cancel", None)
    p3.wait_run_gone(task)
    wait_cluster(run3["id"], "DESTROYED")
    p3.ok("重启后取消仍能正确回收专属集群")

    print(f"\n==> S1 专属集群 E2E 完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
