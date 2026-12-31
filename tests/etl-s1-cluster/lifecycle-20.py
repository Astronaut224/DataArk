"""S1 任务生命周期专项（20 轮，压缩版验收 · 第三部分）。

授权原文 §三 要求"不再用延长运行时间的方式验证 S1"，改为**既定 20 轮生命周期专项**，
并分别记录共享集群与独立集群（不得混用统计口径）。

每轮覆盖：创建 → 提交 → 停止(savepoint) → 恢复提交 → 取消 → 资源回收。
同时逐轮记录 **JM Metaspace / 已加载类 / 已卸载类**——这才是 S1 的观测量
（RSS 会被已提交堆填充误导，见 S2 与长稳报告的方法论）。

判读（分开两个口径）：
- 共享集群：Metaspace 随轮次增长是**预期**（类加载器不卸载，ADR-0062），
  这里记录**增长速率**（MiB/轮、类/轮），用于给出"多少次运行后触顶"的容量结论；
- 独立集群：每轮销毁后进程消失 ⇒ Metaspace **必须**回到基线（真正的修复验证）。

用法：
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/lifecycle-20.py --mode shared --rounds 20
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/lifecycle-20.py --mode dedicated --rounds 20
  PYTHONUTF8=1 python3 tests/etl-s1-cluster/lifecycle-20.py --mode restart-recovery
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

DB = p3.DB
FLINK = os.environ.get("P3_FLINK_REST", "http://127.0.0.1:18091")
PLATFORM = os.environ.get("P3_PLATFORM_CONTAINER", "dataark-loop-dataark-server-1")
OUT_DIR = os.path.join(ROOT, "tests", "s2-memory", "out")
TABLE = "s1life_src"
ROUND_ROWS = 200


def mysql(sql: str) -> str:
    return p3.mysql_root(sql)


def doris(sql: str) -> str:
    return p3.doris_root(sql)


def scalar(sql: str, fn=doris) -> str:
    out = fn(sql).strip()
    return out.splitlines()[-1].strip() if out else ""


def rest(path: str) -> dict:
    proc = subprocess.run(["curl", "-s", "-m", "8", FLINK + path],
                          capture_output=True, text=True, timeout=30)
    try:
        return json.loads(proc.stdout or "{}")
    except json.JSONDecodeError:
        return {}


def jm_metric(name: str) -> int | None:
    proc = subprocess.run(["curl", "-s", "-m", "8",
                           f"{FLINK}/jobmanager/metrics?get={name}"],
                          capture_output=True, text=True, timeout=30)
    try:
        data = json.loads(proc.stdout or "[]")
        return int(float(data[0]["value"])) if data else None
    except (json.JSONDecodeError, IndexError, KeyError, ValueError):
        return None


def s1_vitals() -> dict:
    """S1 的观测量：Metaspace + 类加载/卸载。"""
    return {
        "metaspace_mib": round((jm_metric("Status.JVM.Memory.Metaspace.Used") or 0) / 1048576, 2),
        "classes_loaded": jm_metric("Status.JVM.ClassLoader.ClassesLoaded"),
        "classes_unloaded": jm_metric("Status.JVM.ClassLoader.ClassesUnloaded"),
        "threads": jm_metric("Status.JVM.Threads.Count"),
    }


def platform_procs() -> int:
    """平台容器内的 java 进程数（独立集群会额外拉起 JM/TM 进程）。"""
    proc = subprocess.run(["docker", "exec", PLATFORM, "sh", "-c",
                           "ps -eo args 2>/dev/null | grep -c '[j]ava' || true"],
                          capture_output=True, text=True, timeout=60)
    try:
        return int((proc.stdout or "0").strip())
    except ValueError:
        return -1


def cluster_capacity() -> dict:
    """专属集群容量视图。

    注意：`instances` 里**包含已销毁（DESTROYED）的历史记录**，判断"当前有几套在跑"
    必须看 `clusters` 字段，不能数 `instances` 长度（2026-12-13 踩过：一度报出 40 个"集群"，
    实际是 40 条已销毁记录）。这个累积本身也是长期运行风险，单独计数。
    """
    status, payload = p3.api("GET", "/api/v1/engine/clusters")
    data = (payload.get("data") or {}) if status == 200 else {}
    instances = data.get("instances") or []
    data["_active"] = int(data.get("clusters") or 0)
    data["_destroyedRecords"] = sum(1 for item in instances if item.get("status") == "DESTROYED")
    data["_records"] = len(instances)
    return data


def prepare() -> tuple[str, str]:
    mysql(f"DROP TABLE IF EXISTS {DB}.{TABLE};")
    mysql(f"CREATE TABLE {DB}.{TABLE} (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT, "
          f"PRIMARY KEY(id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;")
    mysql(f"INSERT INTO {DB}.{TABLE} (id, qty, note, ver) "
          f"SELECT n, n % 50, CONCAT('n', n), 1 FROM ("
          f" SELECT a.i + b.i*10 + 1 AS n FROM"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) a,"
          f" (SELECT 0 i UNION SELECT 1 UNION SELECT 2 UNION SELECT 3 UNION SELECT 4 UNION SELECT 5"
          f"  UNION SELECT 6 UNION SELECT 7 UNION SELECT 8 UNION SELECT 9) b) t WHERE n <= {ROUND_ROWS};")
    doris(f"DROP TABLE IF EXISTS {DB}.s1life_dst;")
    doris(f"""CREATE TABLE {DB}.s1life_dst (id BIGINT, qty INT, note VARCHAR(32), ver BIGINT)
      UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
      PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true',
                 'function_column.sequence_type'='BIGINT');""")
    return p3.create_datasources("s1life")


def create_task(name: str, src_ds: str, sink_ds: str, server_id: str, dedicated: bool) -> str:
    body = {
        "name": name, "sourceDatasourceId": src_ds, "sinkDatasourceId": sink_ds,
        "serverId": server_id, "sequenceColumn": "ver", "parallelism": 1,
        # 20 轮都写同一张目标表（这是有意的：每轮任务上一个已停/已删），
        # 共享表重叠护栏会拦住——这里显式确认，避免把它当成测试失败。
        "sharedTableWriteAcknowledged": True,
        "tables": [{"sourceTable": f"{DB}.{TABLE}", "sinkTable": f"{DB}.s1life_dst",
                    "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                                {"sourceColumn": "qty", "sinkColumn": "qty"},
                                {"sourceColumn": "note", "sinkColumn": "note"},
                                {"sourceColumn": "ver", "sinkColumn": "ver"}]}],
    }
    if dedicated:
        body["executionMode"] = "DEDICATED"
    status, payload = p3.api("POST", "/api/v1/tasks", body)
    if status != 201:
        raise RuntimeError(f"建任务失败 {status} {payload}")
    return payload["data"]["id"]


def submit(task: str, savepoint: str | None = None) -> dict:
    body = {"savepointPath": savepoint} if savepoint else {}
    status, payload = p3.api("POST", f"/api/v1/tasks/{task}/submit", body)
    if status not in (200, 201):
        raise RuntimeError(f"提交失败 {status} {payload}")
    return payload.get("data") or {}


def wait_status(run: str, targets: set[str], timeout: int = 420) -> dict:
    started = time.time()
    view: dict = {}
    while time.time() - started < timeout:
        _s, payload = p3.api("GET", f"/api/v1/runs/{run}")
        view = payload.get("data") or {}
        if view.get("status") in targets:
            return view
        time.sleep(3)
    return view


def stop_run(run: str, graceful: bool, wait: int = 120) -> dict:
    """优雅停止走 /stop（会生成保存点），非优雅走 /cancel。

    注意（2026-12-13 踩过两件事）：
    1. 这两个是**不同端点**，`/cancel` 带 `{"graceful": true}` 不生效——服务端日志会显示
       `graceful=false savepoint=null`，于是"savepoint 恢复"这一步其实没测到保存点；
    2. 保存点可能长时间停在 STOPPING（Flink 侧保存点目录不可用/超时），因此这里**有界等待**：
       超时就再发一次非优雅 cancel 把它收掉，并如实记录"优雅停止超时"——
       否则一个卡住的轮次会把整个 20 轮专项拖死（实测踩过）。
    """
    endpoint = "stop" if graceful else "cancel"
    status, payload = p3.api("POST", f"/api/v1/runs/{run}/{endpoint}", {})
    if status not in (200, 202):
        p3.log(f"停止请求返回 HTTP {status}：{(payload.get('message') or '')[:120]}")
    view = wait_status(run, {"STOPPED", "FAILED", "CANCELED"}, timeout=wait)
    if view.get("status") not in ("STOPPED", "FAILED", "CANCELED"):
        p3.log(f"优雅停止超时（{wait}s，状态 {view.get('status')}），改发非优雅 cancel 收尾")
        p3.api("POST", f"/api/v1/runs/{run}/cancel", None)
        view = wait_status(run, {"STOPPED", "FAILED", "CANCELED"}, timeout=120)
        view["stopTimeout"] = True
    return view


def run_shared_rounds(rounds: int, src_ds: str, sink_ds: str, with_savepoint: bool = True) -> dict:
    """共享集群口径：类加载器不卸载 ⇒ Metaspace 增长是预期，记录速率。

    `with_savepoint=False` 时跳过"保存点恢复"步骤（本机保存点实测会卡在 STOPPING，
    单独测一次并把结论写进报告，而不是让它每轮拖 90s）。
    """
    before = s1_vitals()
    per_round = []
    for index in range(1, rounds + 1):
        name = f"s1life-{index}-{int(time.time()) % 100000}"
        task = create_task(name, src_ds, sink_ds, f"{27000 + index * 10}-{27000 + index * 10 + 9}", False)
        row: dict = {"round": index, "task": task, "steps": {}}
        try:
            run = submit(task)
            row["steps"]["submit"] = wait_status(run["id"], {"RUNNING", "FAILED"}, 180).get("status")
            if with_savepoint:
                stopped = stop_run(run["id"], graceful=True, wait=90)
                row["steps"]["stop_graceful"] = stopped.get("status")
                row["stop_timeout"] = bool(stopped.get("stopTimeout"))
                row["savepoint"] = bool(stopped.get("savepointPath"))
                row["savepoint_path"] = stopped.get("savepointPath")
                if row["savepoint"]:
                    resumed = submit(task, stopped.get("savepointPath"))
                    row["steps"]["resume"] = wait_status(resumed["id"], {"RUNNING", "FAILED"}, 180).get("status")
                    canceled = stop_run(resumed["id"], graceful=False, wait=90)
                    row["steps"]["cancel"] = canceled.get("status")
                    row["vitals"] = s1_vitals()
                    row["platform_procs"] = platform_procs()
                    per_round.append(row)
                    continue
            # 不走保存点（或保存点没生成）：直接非优雅取消 → 再提交一次 → 取消（覆盖"重新提交"）
            canceled = stop_run(run["id"], graceful=False, wait=90)
            row["steps"]["cancel"] = canceled.get("status")
            resubmitted = submit(task)
            row["steps"]["resubmit"] = wait_status(resubmitted["id"], {"RUNNING", "FAILED"}, 180).get("status")
            canceled2 = stop_run(resubmitted["id"], graceful=False, wait=90)
            row["steps"]["cancel_again"] = canceled2.get("status")
            row["vitals"] = s1_vitals()
            row["platform_procs"] = platform_procs()
        except Exception as exc:  # noqa: BLE001
            row["error"] = f"{type(exc).__name__}: {exc}"[:200]
        finally:
            try:
                p3.api("DELETE", f"/api/v1/tasks/{task}")
            except Exception:  # noqa: BLE001
                pass
        per_round.append(row)
        p3.log(f"[共享 {index}/{rounds}] {json.dumps(row.get('steps', {}), ensure_ascii=False)} "
               f"meta={row.get('vitals', {}).get('metaspace_mib')}MiB "
               f"loaded={row.get('vitals', {}).get('classes_loaded')}")
    after = s1_vitals()
    return {"mode": "shared", "rounds": rounds, "withSavepoint": with_savepoint,
            "before": before, "after": after, "perRound": per_round,
            "metaspace_growth_mib": round((after["metaspace_mib"] or 0) - (before["metaspace_mib"] or 0), 2),
            "per_round_mib": round(((after["metaspace_mib"] or 0) - (before["metaspace_mib"] or 0)) / max(1, rounds), 3),
            "classes_growth": (after["classes_loaded"] or 0) - (before["classes_loaded"] or 0)}


def run_dedicated_rounds(rounds: int, src_ds: str, sink_ds: str) -> dict:
    """独立集群口径：每轮销毁后进程消失 ⇒ Metaspace 必须回到基线。"""
    cap0 = cluster_capacity()
    if not cap0.get("enabled"):
        return {"mode": "dedicated", "skipped": True,
                "reason": "dataark.engine.dedicated.enabled=false（未开启专属集群）",
                "capacity": cap0}
    expected_rows = int(scalar(f"SELECT COUNT(*) FROM {DB}.{TABLE}", mysql))
    before = s1_vitals()
    per_round = []
    for index in range(1, rounds + 1):
        name = f"s1life-d{index}-{int(time.time()) % 100000}"
        task = create_task(name, src_ds, sink_ds, f"{28000 + index * 10}-{28000 + index * 10 + 9}", True)
        row: dict = {"round": index, "task": task, "steps": {}}
        try:
            # 平台在 CLI 返回成功时就把 run 标成 RUNNING，此时 Flink 任务可能还没真正
            # 全部调度起来；立即 stop-with-savepoint 会触发 Flink 的
            # "Not all required tasks are currently running"（2026-12-30 实测）。
            # 先清空目标表并等首轮快照的 200 行写入，确认任务真的在跑，再优雅停止。
            doris(f"TRUNCATE TABLE {DB}.s1life_dst;")
            p3.wait_until(lambda: scalar(f"SELECT COUNT(*) FROM {DB}.s1life_dst") == "0",
                          60, f"第 {index} 轮前清空目标表", interval=1.0)
            run = submit(task)
            row["steps"]["submit"] = wait_status(run["id"], {"RUNNING", "FAILED"}, 600).get("status")
            p3.wait_until(lambda: scalar(f"SELECT COUNT(*) FROM {DB}.s1life_dst") == str(expected_rows),
                          240, f"第 {index} 轮快照写入 {expected_rows} 行", interval=2.0)
            row["snapshot_rows"] = expected_rows
            time.sleep(2)
            clusters = cluster_capacity()
            row["clusters_after_submit"] = clusters.get("_active")
            row["destroyed_records"] = clusters.get("_destroyedRecords")
            row["cluster_row"] = (clusters.get("instances") or [{}])[0]
            row["procs_after_submit"] = platform_procs()
            stopped = stop_run(run["id"], graceful=True, wait=90)
            row["steps"]["stop_graceful"] = stopped.get("status")
            time.sleep(6)
            clusters_after = cluster_capacity()
            row["clusters_after_stop"] = clusters_after.get("_active")
            row["procs_after_stop"] = platform_procs()
            # 回收判据：活动集群数归零 **且** 进程数回落到基线（只剩平台自身）
            row["orphan_ok"] = (row["clusters_after_stop"] == 0
                                and (row["procs_after_stop"] or 0) <= 1)
        except Exception as exc:  # noqa: BLE001
            row["error"] = f"{type(exc).__name__}: {exc}"[:200]
        finally:
            try:
                for cluster in (cluster_capacity().get("instances") or []):
                    p3.api("POST", f"/api/v1/engine/clusters/{cluster['id']}/destroy", {})
                p3.api("DELETE", f"/api/v1/tasks/{task}")
            except Exception:  # noqa: BLE001
                pass
        per_round.append(row)
        p3.log(f"[专属 {index}/{rounds}] clusters={row.get('clusters_after_submit')}"
               f"->{row.get('clusters_after_stop')} procs={row.get('procs_after_submit')}"
               f"->{row.get('procs_after_stop')} orphan_ok={row.get('orphan_ok')}")
    after = s1_vitals()
    return {"mode": "dedicated", "rounds": rounds, "before": before, "after": after,
            "perRound": per_round,
            "metaspace_growth_mib": round((after["metaspace_mib"] or 0) - (before["metaspace_mib"] or 0), 2),
            "orphan_rounds": [r["round"] for r in per_round if r.get("orphan_ok") is False]}


def run_restart_recovery(src_ds: str, sink_ds: str) -> dict:
    """平台重启后的任务状态恢复 + 孤儿清理。"""
    task = create_task(f"s1life-restart-{int(time.time()) % 100000}", src_ds, sink_ds, "27900-27909", False)
    result: dict = {"task": task, "steps": {}}
    run = submit(task)
    result["steps"]["before_restart"] = wait_status(run["id"], {"RUNNING", "FAILED"}).get("status")
    result["jobId_before"] = run.get("jobId")
    p3.note("重启平台容器（docker restart），模拟进程异常退出")
    subprocess.run(["docker", "restart", PLATFORM], capture_output=True, text=True, timeout=300)
    time.sleep(10)
    for _ in range(40):
        proc = subprocess.run(["curl", "-s", "-m", "5", "-o", "NUL", "-w", "%{http_code}",
                               "http://127.0.0.1:8081/api/v1/health"],
                              capture_output=True, text=True, timeout=20)
        if (proc.stdout or "").strip() == "200":
            break
        time.sleep(5)
    p3.SECRETS = p3.load_secrets()
    p3.login()
    _s, payload = p3.api("GET", f"/api/v1/tasks/{task}/runs")
    runs = payload.get("data") or []
    result["steps"]["runs_after_restart"] = [(r["status"], r.get("jobId")) for r in runs[:3]]
    result["recovered"] = any(r["status"] in ("RUNNING", "FAILED", "STOPPED") for r in runs)
    result["flink_jobs_after"] = [(j["name"], j["state"]) for j in rest("/jobs/overview").get("jobs", [])]
    try:
        p3.api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
        p3.api("DELETE", f"/api/v1/tasks/{task}")
    except Exception:  # noqa: BLE001
        pass
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mode", choices=["shared", "dedicated", "restart-recovery"], default="shared")
    parser.add_argument("--rounds", type=int, default=20)
    parser.add_argument("--out", default="")
    parser.add_argument("--no-savepoint", action="store_true",
                        help="跳过保存点恢复步骤（保存点在本机会卡在 STOPPING，单独测一次即可）")
    args = parser.parse_args()

    p3.SECRETS = p3.load_secrets()
    p3.login()
    src_ds, sink_ds = prepare()
    if args.mode == "shared":
        report = run_shared_rounds(args.rounds, src_ds, sink_ds, with_savepoint=not args.no_savepoint)
    elif args.mode == "dedicated":
        report = run_dedicated_rounds(args.rounds, src_ds, sink_ds)
    else:
        report = run_restart_recovery(src_ds, sink_ds)

    report["pass"] = p3.PASS
    report["fail"] = p3.FAIL
    out = args.out or os.path.join(OUT_DIR, f"s1-lifecycle-{args.mode}-{time.strftime('%Y%m%d-%H%M%S')}.json")
    os.makedirs(os.path.dirname(out), exist_ok=True)
    with open(out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, ensure_ascii=False, indent=2)

    print("\n===== S1 生命周期专项 =====")
    print(f"模式：{report.get('mode')}")
    for key in ("before", "after", "metaspace_growth_mib", "per_round_mib", "classes_growth",
                "orphan_rounds", "skipped", "reason", "recovered"):
        if key in report:
            print(f"  {key}: {report[key]}")
    print(f"PASS={p3.PASS} FAIL={p3.FAIL}；报告 → {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
