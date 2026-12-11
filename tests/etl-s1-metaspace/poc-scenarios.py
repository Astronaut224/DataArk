#!/usr/bin/env python3
"""S1 方案 A 场景验证：异常、取消、重启、Checkpoint 恢复、并发。

为什么单独一个脚本：`poc-perjob-jm.py` 只证明"基线不累积"，
但方案 A 的成败还取决于**异常与恢复**——每作业一套集群意味着集群生命周期与作业强绑定，
一旦 TM 挂掉、取消慢、恢复丢状态，运维成本会吃掉收益。

覆盖（每个场景都用独立编号的集群，互不干扰）：

| # | 场景 | 判定 |
|---|---|---|
| 1 | TM 被 kill → 集群重启策略是否把作业拉回 RUNNING | 作业恢复 RUNNING |
| 2 | 作业取消 → 集群可销毁、Metaspace 随之释放 | 取消后容器可停，重起集群基线回到 ~44MiB |
| 3 | 从 savepoint 恢复 → 数据不丢、不重复 | 恢复后行数与源一致 |
| 4 | 并发 2 个作业（2 套集群） → 资源是否互相挤压 | 两套集群都能 RUNNING |

用法：
    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/poc-scenarios.py
"""
from __future__ import annotations

import json
import os
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-s1-metaspace"))

import driver as p3  # noqa: E402

# 文件名带连字符，不能直接 import；按路径加载复用其中的 Cluster 类
import importlib.util  # noqa: E402
_spec = importlib.util.spec_from_file_location(
    "poc_perjob", os.path.join(ROOT, "tests", "etl-s1-metaspace", "poc-perjob-jm.py"))
_mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_mod)  # type: ignore[union-attr]
Cluster = _mod.Cluster


def main() -> int:
    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-pocs-")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    p3.log("S1 方案 A 场景验证：异常 / 取消 / 恢复 / 并发")
    results: dict[str, str] = {}

    # ---------------- 场景 1：TM 被 kill ----------------
    cluster = Cluster(11)
    try:
        cluster.start()
        cluster.start_platform()
        api = cluster_api(cluster)
        task, run_id = submit_one(api, "g-pocs-kill", "24300-24303")
        p3.wait_until(lambda: state_of(api, run_id) == "RUNNING", 300, "作业 RUNNING", interval=3.0)
        p3.note("kill TM，观察重启策略是否生效")
        p3.run(["docker", "kill", cluster.tm])
        recovered = False
        for _ in range(60):
            time.sleep(5)
            if state_of(api, run_id) == "RUNNING":
                recovered = True
                break
        results["TM kill 后恢复"] = "恢复 RUNNING" if recovered else "未恢复"
        if recovered:
            p3.ok("1 TM 被 kill 后集群重启策略把作业拉回 RUNNING")
        else:
            p3.bad("1 TM kill 后未恢复", f"最终状态 {state_of(api, run_id)}")
        cancel(api, run_id, task)
    finally:
        cluster.destroy()

    # ---------------- 场景 2：取消后基线回到基线值 ----------------
    cluster2 = Cluster(12)
    try:
        cluster2.start()
        base_before = cluster2.metaspace()
        cluster2.start_platform()
        api = cluster_api(cluster2)
        task, run_id = submit_one(api, "g-pocs-cancel", "24304-24307")
        p3.wait_until(lambda: state_of(api, run_id) == "RUNNING", 300, "作业 RUNNING", interval=3.0)
        time.sleep(20)
        during = cluster2.metaspace()
        cancel(api, run_id, task)
        t = cluster2.destroy()
        # 重起同编号集群，基线应回到 ~44MiB
        cluster2.start()
        after = cluster2.metaspace()
        results["取消后重建基线"] = f"{base_before:.1f} → {during:.1f} → {after:.1f} MiB"
        if abs(after - base_before) < 10:
            p3.ok(f"2 取消并重建集群后基线回到 {after:.1f} MiB（销毁 {t:.1f}s），无残留")
        else:
            p3.bad("2 重建后基线未回落", f"{base_before:.1f} → {after:.1f} MiB")
    finally:
        cluster2.destroy()

    # ---------------- 场景 3：savepoint 恢复 ----------------
    cluster3 = Cluster(13)
    try:
        cluster3.start()
        cluster3.start_platform()
        api = cluster_api(cluster3)
        task, run_id = submit_one(api, "g-pocs-restore", "24308-24311")
        p3.wait_until(lambda: state_of(api, run_id) == "RUNNING", 300, "作业 RUNNING", interval=3.0)
        p3.wait_until(lambda: _sink_count() == _src_count(), 420, "首轮同步", interval=3.0)
        # 停止（生成 savepoint）
        api_call(api, "POST", f"/runs/{run_id}/stop")
        p3.wait_until(lambda: state_of(api, run_id) in ("STOPPED", "FINISHED"), 300,
                      "作业停止并生成 savepoint", interval=3.0)
        # 期间源端加行，然后从 savepoint 恢复
        p3.mysql_root(f"INSERT INTO {p3.DB}.p3_orders (id, qty, amount, s1, status, ver, updated_at) "
                      f"VALUES (9001, 5, 9.9, 's9001', 'NEW', 1, '2026-12-11 00:00:00');")
        run2 = api_call(api, "POST", f"/tasks/{task}/submit")["data"]["id"]
        p3.wait_until(lambda: state_of(api, run2) == "RUNNING", 300, "恢复后 RUNNING", interval=3.0)
        ok = False
        for _ in range(60):
            time.sleep(5)
            if _sink_count() == _src_count():
                ok = True
                break
        results["savepoint 恢复"] = "数据追平" if ok else f"未追平（{_sink_count()}/{_src_count()}）"
        if ok:
            p3.ok(f"3 从 savepoint 恢复后数据追平（{_sink_count()} 行）")
        else:
            p3.bad("3 savepoint 恢复未追平", f"{_sink_count()}/{_src_count()}")
        cancel(api, run2, task)
    finally:
        cluster3.destroy()

    # ---------------- 场景 4：并发 2 套集群 ----------------
    c1, c2 = Cluster(14), Cluster(15)
    try:
        t1 = c1.start()
        t2 = c2.start()
        c1.start_platform()
        c2.start_platform()
        api1, api2 = cluster_api(c1), cluster_api(c2)
        _, run_a = submit_one(api1, "g-pocs-c1", "24312-24315")
        _, run_b = submit_one(api2, "g-pocs-c2", "24316-24319")
        ok_a = ok_b = False
        for _ in range(60):
            time.sleep(3)
            ok_a = ok_a or state_of(api1, run_a) == "RUNNING"
            ok_b = ok_b or state_of(api2, run_b) == "RUNNING"
            if ok_a and ok_b:
                break
        ms1, ms2 = c1.metaspace(), c2.metaspace()
        results["并发 2 套集群"] = (f"都 RUNNING（启动 {t1:.1f}s/{t2:.1f}s，"
                                   f"Metaspace {ms1:.1f}/{ms2:.1f} MiB）"
                                   if ok_a and ok_b else f"失败 RUNNING={ok_a}/{ok_b}")
        if ok_a and ok_b:
            p3.ok(f"4 并发 2 套独立集群均可 RUNNING（JM Metaspace 各 {ms1:.0f}/{ms2:.0f} MiB，互不影响）")
        else:
            p3.bad("4 并发集群", f"{ok_a}/{ok_b}")
    finally:
        c1.destroy()
        c2.destroy()

    print("\n==> 场景汇总")
    for k, v in results.items():
        print(f"    {k}: {v}")
    with open(os.path.join(ROOT, "s1-poc-scenarios.json"), "w", encoding="utf-8") as fh:
        json.dump(results, fh, ensure_ascii=False, indent=2)
    return 0


# ---------------------------------------------------------------- 辅助
def _src_count() -> int:
    raw = p3.mysql_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders")
    return int(raw.strip().splitlines()[-1])


def _sink_count() -> int:
    raw = p3.doris_root(f"SELECT COUNT(*) FROM {p3.DB}.p3_orders")
    return int(raw.strip().splitlines()[-1])


def cluster_api(cluster: Cluster) -> dict:
    """登录隔离平台，返回调用上下文。"""
    import subprocess
    token = subprocess.run(
        ["curl", "-s", "-X", "POST",
         f"http://127.0.0.1:{cluster.api_port}/api/v1/auth/login",
         "-H", "Content-Type: application/json",
         "-d", json.dumps({"username": "admin", "password": "Poc#Admin#2026"})],
        capture_output=True, text=True, timeout=60).stdout
    return {"url": f"http://127.0.0.1:{cluster.api_port}/api/v1",
            "token": json.loads(token)["data"]["token"]}


def api_call(api: dict, method: str, path: str, body: dict | None = None) -> dict:
    import subprocess
    cmd = ["curl", "-s", "-X", method, f"{api['url']}{path}",
           "-H", f"Authorization: Bearer {api['token']}",
           "-H", "Content-Type: application/json"]
    if body is not None:
        cmd += ["-d", json.dumps(body)]
    return json.loads(subprocess.run(cmd, capture_output=True, text=True, timeout=120).stdout or "{}")


def state_of(api: dict, run_id: str) -> str:
    return api_call(api, "GET", f"/runs/{run_id}").get("data", {}).get("status", "")


def submit_one(api: dict, name: str, server_id: str) -> tuple[str, str]:
    src = api_call(api, "POST", "/datasources", {
        "name": f"{name}-src", "type": "MYSQL", "host": "mysql", "port": 3306,
        "database": p3.DB, "username": "dataark",
        "password": p3.SECRETS["DATAARK_LOOP_MYSQL_APP_PASSWORD"]})
    sink = api_call(api, "POST", "/datasources", {
        "name": f"{name}-sink", "type": "DORIS", "host": "doris-fe", "port": 9030,
        "httpPort": 8030, "database": p3.DB, "username": "dataark",
        "password": p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]})
    task = api_call(api, "POST", "/tasks", {
        "name": name, "sourceDatasourceId": src["data"]["id"],
        "sinkDatasourceId": sink["data"]["id"], "serverId": server_id,
        "sharedTableWriteAcknowledged": True, "etlEnabled": True,
        "tables": [{"sourceTable": f"{p3.DB}.p3_orders",
                    "sinkTable": f"{p3.DB}.p3_orders",
                    "columns": p3.columns_of("p3"), "etl": p3.etl_default()}]})
    task_id = task["data"]["id"]
    run = api_call(api, "POST", f"/tasks/{task_id}/submit")
    return task_id, run["data"]["id"]


def cancel(api: dict, run_id: str, task_id: str) -> None:
    api_call(api, "POST", f"/runs/{run_id}/cancel")
    for _ in range(60):
        time.sleep(3)
        if state_of(api, run_id) in ("STOPPED", "CANCELED", "FAILED"):
            return


if __name__ == "__main__":
    sys.exit(main())
