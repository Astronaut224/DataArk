#!/usr/bin/env python3
"""S1 专属集群：Savepoint 的持久化与**跨集群恢复**验收。

为什么单独验：授权明确要求"Checkpoint、Savepoint 的持久化及跨集群恢复"。
专属集群的定位是"跟着作业活、停作业即销毁"，所以恢复时**必然是新的一套 JM+TM**——
这正是"跨集群"：保存点写在一个已销毁集群的目录里，新集群要能读它、从它的 binlog 位点续跑。

本脚本验证链路（每一步都有可观测断言）：

1. 专属任务跑起来 → 快照落盘；
2. 写入新行 → 追平（证明实时链路正常）；
3. **优雅停止**（stop）→ 生成保存点 + 集群 DESTROYED + 进程清零；
4. 停服期间继续改源库（这些变更只能靠恢复后的 binlog 回放追平）；
5. **从保存点恢复** → 起的是**新的集群实例**（id 不同、端口不同）；
6. 停服期间的变更被追平（证明保存点里的 binlog 位点有效，不是"从头再来"）；
7. 恢复后 DELETE 仍生效；
8. 顺带做 3 轮"起→跑→停→销毁"循环，记录启动/销毁耗时与残留进程（中等规模生命周期的可用数字）。

用法：PYTHONUTF8=1 python3 tests/etl-s1-cluster/savepoint-restore.py
前置：loop 栈带 DATAARK_LOOP_DEDICATED_ENABLED=true。
"""
from __future__ import annotations

import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
PLATFORM = "dataark-loop-dataark-server-1"
STATE_DIR = "/data/clusters"
SAVEPOINT_DIR = "/tmp/savepoints"
SRC, DST = "sp_orders", "sp_orders"


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def sh(cmd: str, timeout: int = 60) -> str:
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c", cmd],
                          capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


def clusters() -> dict:
    status, payload = p3.api("GET", "/api/v1/engine/clusters")
    if status != 200:
        raise RuntimeError(f"读专属集群失败 {status} {payload}")
    return payload["data"]


def wait_cluster(run_id: str, want: str, timeout: int = 240) -> dict:
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        for row in clusters()["instances"]:
            if row.get("runId") == run_id:
                last = row
                if row["status"] == want:
                    return row
        time.sleep(2)
    raise TimeoutError(f"等集群 {want}（run={run_id}）超时，最后看到 {last}")


def wait_dst_count(expected: int, desc: str, timeout: int = 300) -> None:
    def probe() -> bool:
        try:
            out = doris(f"SELECT COUNT(*) FROM {DB}.{DST}").strip().splitlines()[-1]
            return out == str(expected)
        except Exception:  # noqa: BLE001
            return False
    p3.wait_until(probe, timeout, desc, interval=3.0)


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
    return p3.create_datasources("sp")


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="sp-")
    src, sink = setup()

    if not clusters()["enabled"]:
        p3.bad("专属集群未开启", "DATAARK_LOOP_DEDICATED_ENABLED=true")
        return 1

    status, payload = p3.api("POST", "/api/v1/tasks", {
        "name": "sp-dedicated", "sourceDatasourceId": src, "sinkDatasourceId": sink,
        "serverId": "25000-25009", "sequenceColumn": "ver", "executionMode": "DEDICATED",
        "tables": [{"sourceTable": f"{DB}.{SRC}", "sinkTable": f"{DB}.{DST}",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}]})
    if status != 201:
        p3.bad("创建专属任务", f"{status} {payload}")
        return 1
    task = payload["data"]["id"]

    run = p3.submit_run(task)
    p3.wait_run_running(run["id"])
    first = wait_cluster(run["id"], "RUNNING")
    wait_dst_count(3, "1 首轮快照 3 行")
    p3.ok(f"专属集群 {first['id']} 上跑通（rest={first['restUrl']}）")

    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (4,40,1),(5,50,1);")
    wait_dst_count(5, "2 实时追平到 5 行")

    # ---- 3. 优雅停止 → 保存点 + 集群销毁
    p3.api("POST", f"/api/v1/runs/{run['id']}/stop", None)

    def savepoint_of() -> str | None:
        _, view = p3.api("GET", f"/api/v1/runs/{run['id']}")
        return view["data"].get("savepointPath")
    savepoint = p3.wait_until(savepoint_of, 300, "3a 保存点已生成", interval=3.0)
    p3.check("3a 保存点路径非空", bool(savepoint), True)
    p3.ok(f"保存点：{savepoint}")
    p3.wait_run_gone(task, timeout=300)
    destroyed = wait_cluster(run["id"], "DESTROYED")
    p3.check("3b 停止后集群被销毁", destroyed["status"], "DESTROYED")
    left = sh(f"ps -eo args | grep -F '{STATE_DIR}/clusters/{first['id']}' | grep -v grep | wc -l")
    p3.check("3c 销毁后进程清零", int(left.strip() or "0"), 0)

    # 保存点真的落盘（不是只把字符串记在库里）
    name = savepoint.rstrip("/").split("/")[-1]
    exists = sh(f"test -d {SAVEPOINT_DIR}/{name} && echo yes || echo no").strip()
    p3.check("3d 保存点目录在磁盘上存在", exists, "yes")

    # ---- 4. 停服期间继续改源库（只能靠恢复后的 binlog 回放追平）
    mysql(f"INSERT INTO {DB}.{SRC} (id, qty, ver) VALUES (6,60,1),(7,70,1);")
    mysql(f"UPDATE {DB}.{SRC} SET qty = 111, ver = 2 WHERE id = 1;")
    p3.note("停服期间：新增 id=6,7，更新 id=1 qty=111")

    # ---- 5. 从保存点恢复 → 新集群
    status, resumed = p3.api("POST", f"/api/v1/tasks/{task}/resume", {"savepointPath": savepoint})
    p3.check("5a 从保存点恢复被接受", status, 201)
    if status != 201:
        return 1
    run2 = resumed["data"]
    p3.wait_run_running(run2["id"])
    second = wait_cluster(run2["id"], "RUNNING")
    p3.check("5b 恢复起的是**新的**集群实例（跨集群恢复）", second["id"] != first["id"], True)
    # 注意：不要求端口"不同"——旧集群销毁后端口会被回收再分配，复用是正确行为。
    # 要守的是"同一端口没有同时被两个 RUNNING 实例占用"（那才是真的端口冲突）。
    conflicts = [row["id"] for row in clusters()["instances"]
                 if row["status"] in ("RUNNING", "PROVISIONING")
                 and row["restUrl"] == second["restUrl"] and row["id"] != second["id"]]
    p3.check("5c 新集群端口无冲突（同端口没有被两个活跃实例占用）", conflicts, [])
    p3.ok(f"新集群 {second['id']} rest={second['restUrl']}")

    # ---- 6. 停服期间的变更被追平
    wait_dst_count(7, "6a 停服期间新增的行被追平（binlog 回放有效）", timeout=420)
    def qty_ok() -> bool:
        out = doris(f"SELECT qty FROM {DB}.{DST} WHERE id = 1").strip().splitlines()
        return bool(out) and out[-1] == "111"
    p3.wait_until(qty_ok, 300, "6b 停服期间的 UPDATE 被追平", interval=3.0)

    # ---- 7. 恢复后删除仍生效
    mysql(f"DELETE FROM {DB}.{SRC} WHERE id = 3;")
    def gone() -> bool:
        out = doris(f"SELECT COUNT(*) FROM {DB}.{DST} WHERE id = 3").strip().splitlines()
        return bool(out) and out[-1] == "0"
    p3.wait_until(gone, 300, "7 恢复后 DELETE 仍生效", interval=3.0)
    p3.ok("跨集群恢复后删除语义保持")

    p3.api("POST", f"/api/v1/runs/{run2['id']}/cancel", None)
    p3.wait_run_gone(task, timeout=300)
    wait_cluster(run2["id"], "DESTROYED")

    # ---- 8. 3 轮起→停循环（中等规模生命周期的可用数字）
    p3.log("8 三轮生命周期（记录启动/销毁耗时与残留）")
    latencies: list[tuple[float, float]] = []
    for index in range(1, 4):
        started = time.time()
        # submit 是同步的：返回时集群已起来、作业已 RUNNING（这正是不停机扩容的代价所在），
        # 所以计时要包住整个请求，否则永远测出 0.0s（第一版就错在这里）。
        run_i = p3.submit_run(task)
        submit_ms = time.time() - started
        p3.wait_run_running(run_i["id"])
        row = wait_cluster(run_i["id"], "RUNNING")
        stop_at = time.time()
        p3.api("POST", f"/api/v1/runs/{run_i['id']}/cancel", None)
        p3.wait_run_gone(task, timeout=300)
        wait_cluster(run_i["id"], "DESTROYED")
        destroy_s = time.time() - stop_at
        leftover = sh(f"ps -eo args | grep -F '{STATE_DIR}/clusters/{row['id']}' | "
                      f"grep -v grep | wc -l").strip()
        p3.check(f"8.{index} 第 {index} 轮销毁无残留进程", int(leftover or "0"), 0)
        p3.check(f"8.{index} 第 {index} 轮集群状态 DESTROYED",
                 [r["status"] for r in clusters()["instances"] if r["id"] == row["id"]][0],
                 "DESTROYED")
        latencies.append((submit_ms, destroy_s))
        p3.note(f"第 {index} 轮：提交→RUNNING {submit_ms:.1f}s，取消→销毁 {destroy_s:.1f}s")
    p3.check("8.z 3 轮后容量归零", clusters()["clusters"], 0)
    avg_start = sum(item[0] for item in latencies) / len(latencies)
    avg_destroy = sum(item[1] for item in latencies) / len(latencies)
    p3.note(f"三轮均值：提交→RUNNING {avg_start:.1f}s，取消→销毁 {avg_destroy:.1f}s")

    print(f"\n==> Savepoint 跨集群恢复 + 生命周期完成：PASS={p3.PASS} FAIL={p3.FAIL}")
    return 0 if p3.FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
