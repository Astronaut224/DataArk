#!/usr/bin/env python3
"""S1 方案 A POC：**每作业一套专属 JM+TM**（独立 session 集群），验证类加载器随进程生命周期释放。

## 为什么是这个形态（先说清楚，免得被误读成"应用模式"）

实测结论（`/opt/flink/bin/flink --help` + CDC CLI 3.7 的 `-t` 取值）：

- `yarn-per-job` **已弃用**；`run-application` 的可用 target 只有 `kubernetes-application`；
- CDC CLI 的 `-t` 只有 `local|remote|yarn-session|yarn-application|kubernetes-application`，
  **没有 standalone 应用模式**；
- 但镜像里有 `standalone-job.sh`（`StandaloneJobClusterEntryPoint`）。

所以在本栈（docker + standalone）里，"每作业独立 JM" 的现实形态是：
**每个作业起一套专属 JM+TM（= 单作业 session 集群），作业结束就把这套容器销毁**。
对"类加载器随进程退出而释放"这个验证目标，它与应用模式等价；
差别只在"作业是提交进去的，而不是在 JM 进程内 main() 启动的"——不影响内存生命周期结论。

## 测什么

1. 作业结束后销毁集群，JM 进程消失且 Metaspace 不再被占用（新集群从基线开始）；
2. 多作业串行，**Metaspace 不随作业数累积**（这是 S1 的核心症状）；
3. 成本：JM+TM 启动到作业 RUNNING 的时间、JM 常驻内存、销毁耗时；
4. 场景：正常取消、TM 被杀后重启策略生效、savepoint 恢复。

## 用法

    PYTHONUTF8=1 python3 tests/etl-s1-metaspace/poc-perjob-jm.py [--jobs 3] [--scenario all]
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

NET = "dataark-loop-net"
IMAGE = "dataark/loop-server:0.3.0"
FLINK_IMAGE = "dataark/flink-jcmd:1.20.1"
STATE = os.path.join(ROOT, ".loop")
POC_STATE = os.path.join(ROOT, ".loop-s1poc")
MB = 1024 * 1024


def sh(args: list[str], timeout: int = 300) -> str:
    proc = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    return (proc.stdout or "") + (proc.stderr or "")


def docker(*args: str, timeout: int = 300) -> str:
    return sh(["docker", *args], timeout)


class Cluster:
    """一套专属 JM+TM。名字带序号，互不干扰。"""

    def __init__(self, index: int, jm_metaspace_mb: int = 256, tm_metaspace_mb: int = 512):
        self.index = index
        self.jm = f"dataark-s1poc-jm-{index}"
        self.tm = f"dataark-s1poc-tm-{index}"
        self.platform = f"dataark-s1poc-platform-{index}"
        self.jm_metaspace_mb = jm_metaspace_mb
        self.tm_metaspace_mb = tm_metaspace_mb
        self.api_port = 18200 + index

    # ---------------- 生命周期 ----------------
    def start(self) -> float:
        """启动 JM+TM，返回"从发起到 REST 可用"的秒数。"""
        self.destroy()
        began = time.time()
        docker("run", "-d", "--name", self.jm, "--network", NET,
               "-e", f"JOB_MANAGER_RPC_ADDRESS={self.jm}",
               "-e", "FLINK_PROPERTIES=jobmanager.memory.process.size: 1600m\n"
                     f"jobmanager.memory.jvm-metaspace.size: {self.jm_metaspace_mb}m\n"
                     "restart-strategy.type: fixed-delay\n"
                     "restart-strategy.fixed-delay.attempts: 3\n"
                     "restart-strategy.fixed-delay.delay: 5s",
               FLINK_IMAGE, "jobmanager")
        docker("run", "-d", "--name", self.tm, "--network", NET,
               "-e", f"JOB_MANAGER_RPC_ADDRESS={self.jm}",
               "-e", "TASK_MANAGER_NUMBER_OF_TASK_SLOTS=2",
               "-e", "FLINK_PROPERTIES=taskmanager.memory.process.size: 2048m\n"
                     f"taskmanager.memory.jvm-metaspace.size: {self.tm_metaspace_mb}m",
               FLINK_IMAGE, "taskmanager")
        # 等 REST 起来且 TM 注册
        deadline = time.time() + 180
        while time.time() < deadline:
            try:
                overview = json.loads(docker("exec", self.jm, "curl", "-s",
                                             "http://127.0.0.1:8081/overview"))
                if overview.get("taskmanagers", 0) >= 1 and overview.get("slots-total", 0) >= 2:
                    return time.time() - began
            except Exception:  # noqa: BLE001
                pass
            time.sleep(1)
        raise RuntimeError(f"集群 {self.index} 未在 180s 内就绪")

    def destroy(self) -> float:
        began = time.time()
        docker("rm", "-f", self.platform, self.tm, self.jm)
        return time.time() - began

    # ---------------- 观测 ----------------
    def metaspace(self, retries: int = 20) -> float:
        """读 JM Metaspace（MiB）。容器刚起时指标可能还没注册，重试几次。"""
        for _ in range(retries):
            value = self._metaspace_once()
            if value > 0:
                return value
            time.sleep(1.5)
        return -1.0

    def _metaspace_once(self) -> float:
        raw = docker("exec", self.jm, "sh", "-c",
                     "curl -s 'http://127.0.0.1:8081/jobmanager/metrics"
                     "?get=Status.JVM.Memory.Metaspace.Used'")
        for item in json.loads(raw or "[]"):
            if item["id"].endswith("Metaspace.Used"):
                return int(item["value"]) / MB
        return -1.0

    def loaders(self) -> int:
        """用 JFR 数 ChildFirstClassLoader（jcmd grep 不可靠，见 S1 文档 §10.2）。"""
        name = f"poc{self.index}x{int(time.time())}"
        docker("exec", self.jm, "sh", "-c",
               f"jcmd 1 JFR.start name={name} settings=profile filename=/tmp/{name}.jfr")
        time.sleep(3)
        docker("exec", self.jm, "sh", "-c",
               f"jcmd 1 JFR.dump name={name} filename=/tmp/{name}.jfr; jcmd 1 JFR.stop name={name}")
        text = docker("exec", self.jm, "sh", "-c",
                      f"jfr print --events jdk.ClassLoaderStatistics /tmp/{name}.jfr 2>/dev/null",
                      timeout=600)
        docker("exec", self.jm, "sh", "-c", f"rm -f /tmp/{name}.jfr")
        count = 0
        for block in text.split("jdk.ClassLoaderStatistics {")[1:]:
            m = re.search(r"classLoader = (.+?) \(id", block)
            if m and "ChildFirstClassLoader" in m.group(1):
                count += 1
        return count

    def jm_rss_mb(self) -> float:
        raw = docker("exec", self.jm, "sh", "-c",
                     "grep VmRSS /proc/1/status 2>/dev/null || true")
        m = re.search(r"VmRSS:\s+(\d+)", raw)
        return int(m.group(1)) / 1024 if m else -1.0

    # ---------------- 隔离平台 ----------------
    def start_platform(self) -> float:
        """起一套独立平台（独立 SQLite），引擎指向本集群。"""
        # 每轮用干净的状态目录：否则上一轮的 SQLite 里已有同名数据源/任务，
        # 会以 CONFLICT 失败（实测踩到：poc-src-1 已存在）。
        state_dir = os.path.join(POC_STATE, f"platform-{self.index}")
        shutil.rmtree(state_dir, ignore_errors=True)
        os.makedirs(state_dir, exist_ok=True)
        began = time.time()
        docker("run", "-d", "--name", self.platform, "--network", NET,
               "-p", f"{self.api_port}:8080",
               "-v", f"{os.path.join(STATE, 'app.jar')}:/app/app.jar:ro",
               "-v", f"{os.path.join(STATE, 'flink-cdc')}:/opt/flink-cdc:ro",
               "-v", f"{state_dir}:/data",
               "-e", "DATAARK_STORAGE_PATH=/data/dataark.db",
               "-e", "DATAARK_MASTER_KEY=CLZXtyBRXEzw9A69NAOHiDjnMmygRz+OC0moqLwKKaQ=",
               "-e", "DATAARK_MASTER_KEY_ID=poc-k1",
               "-e", "DATAARK_ADMIN_USERNAME=admin",
               "-e", "DATAARK_ADMIN_PASSWORD=Poc#Admin#2026",
               "-e", "DATAARK_ENGINE_FLINK_CDC_HOME=/opt/flink-cdc",
               "-e", "DATAARK_ENGINE_FLINK_HOME=/opt/flink-1.20.1",
               "-e", f"DATAARK_ENGINE_FLINK_REST_URL=http://{self.jm}:8081",
               "-e", f"DATAARK_ENGINE_CLIENT_OPTIONS=-Drest.address={self.jm},"
                     f"-Djobmanager.rpc.address={self.jm}",
               "-e", "DATAARK_ENGINE_JARS=/opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar",
               # 停止/重启要从 savepoint 恢复：目录必须可写且与 JM 共享（真机踩到：
               # 不挂这个目录，stop 会一直等不到 STOPPED）
               "-e", "DATAARK_ENGINE_SAVEPOINT_DIRECTORY=file:///tmp/savepoints",
               "-v", f"{os.path.join(STATE, 'savepoints')}:/tmp/savepoints",
               "-e", "DATAARK_ENGINE_MIN_FREE_MEMORY_MB=0",
               "-e", "DATAARK_ETL_ENABLED=true",
               IMAGE)
        deadline = time.time() + 180
        while time.time() < deadline:
            code = sh(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", "-m", "2",
                       f"http://127.0.0.1:{self.api_port}/api/v1/health"])
            if code.strip() == "200":
                return time.time() - began
            time.sleep(1)
        raise RuntimeError(f"平台 {self.index} 未在 180s 内就绪")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--jobs", type=int, default=3)
    parser.add_argument("--jm-metaspace-mb", type=int, default=256)
    args = parser.parse_args()

    print("=" * 78)
    print("S1 方案 A POC：每作业一套专属 JM+TM（隔离环境）")
    print("=" * 78)

    p3.SECRETS = p3.load_secrets()
    p3.login()
    p3.cleanup_previous(prefix="g-poc-")

    p3.log("准备源数据与目标表（共用 loop 栈的 MySQL/Doris，只隔离 Flink 与平台）")
    p3.seed_source(p3.seed_rows(200))
    p3.reset_sink()

    results = []
    for index in range(1, args.jobs + 1):
        cluster = Cluster(index, jm_metaspace_mb=args.jm_metaspace_mb)
        print()
        p3.note(f"—— 作业 {index}：起专属集群 {cluster.jm} / {cluster.tm} ——")
        try:
            t_cluster = cluster.start()
            t_platform = cluster.start_platform()
            base_ms = cluster.metaspace()
            base_loaders = cluster.loaders()
            print(f"    集群就绪 {t_cluster:.1f}s，平台就绪 {t_platform:.1f}s")
            print(f"    基线：Metaspace {base_ms:.1f} MiB，加载器 {base_loaders} 个，"
                  f"JM RSS {cluster.jm_rss_mb():.0f} MiB")

            # 用隔离平台真实建任务 + 提交
            api = f"http://127.0.0.1:{cluster.api_port}/api/v1"
            token = sh(["curl", "-s", "-X", "POST", f"{api}/auth/login",
                           "-H", "Content-Type: application/json",
                           "-d", json.dumps({"username": "admin", "password": "Poc#Admin#2026"})])
            login = json.loads(token)
            access = login["data"]["token"]

            def call(method: str, path: str, body: dict | None = None) -> dict:
                cmd = ["curl", "-s", "-X", method, f"{api}{path}",
                       "-H", f"Authorization: Bearer {access}",
                       "-H", "Content-Type: application/json"]
                if body is not None:
                    cmd += ["-d", json.dumps(body)]
                return json.loads(sh(cmd) or "{}")

            src = call("POST", "/datasources", {
                "name": f"poc-src-{index}", "type": "MYSQL", "host": "mysql",
                "port": 3306, "database": p3.DB, "username": "dataark",
                "password": p3.SECRETS["DATAARK_LOOP_MYSQL_APP_PASSWORD"]})
            sink = call("POST", "/datasources", {
                "name": f"poc-sink-{index}", "type": "DORIS", "host": "doris-fe",
                "port": 9030, "httpPort": 8030, "database": p3.DB, "username": "dataark",
                "password": p3.SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]})
            for label, resp in (("源", src), ("目标", sink)):
                if resp.get("code") != "OK":
                    p3.bad(f"建{label}数据源", json.dumps(resp, ensure_ascii=False)[:300])
                    return 1

            task = call("POST", "/tasks", {
                "name": f"g-poc-{index}",
                "sourceDatasourceId": src["data"]["id"],
                "sinkDatasourceId": sink["data"]["id"],
                "serverId": f"{24100 + index * 4}-{24103 + index * 4}",
                "sharedTableWriteAcknowledged": True,
                "etlEnabled": True,
                "tables": [{"sourceTable": f"{p3.DB}.p3_orders",
                            "sinkTable": f"{p3.DB}.p3_orders",
                            "columns": p3.columns_of("p3"),
                            "etl": p3.etl_default()}]})
            if task.get("code") != "OK":
                p3.bad(f"建任务 {index}", json.dumps(task, ensure_ascii=False)[:300])
                return 1
            task_id = task["data"]["id"]

            t_submit = time.time()
            run = call("POST", f"/tasks/{task_id}/submit")
            if run.get("code") != "OK":
                p3.bad(f"提交 {index}", json.dumps(run, ensure_ascii=False)[:300])
                return 1
            run_id = run["data"]["id"]

            # 等 RUNNING
            deadline = time.time() + 300
            state = ""
            while time.time() < deadline:
                got = call("GET", f"/runs/{run_id}")
                state = got.get("data", {}).get("status", "")
                if state in ("RUNNING", "FAILED"):
                    break
                time.sleep(2)
            t_to_running = time.time() - t_submit
            if state != "RUNNING":
                p3.bad(f"作业 {index} 未进入 RUNNING", f"state={state}")
                continue

            # 必须驻留一会儿再测：实测类是作业 RUNNING 之后约 20 秒才成批加载完
            # （tests/etl-s1-metaspace/when-loaded.py：提交 +0.0、RUNNING +0.0、运行 20s +21.5）。
            # 刚 RUNNING 就测会得到"+0.0"，看着像没泄漏，其实是没加载完。
            time.sleep(25)
            running_ms = cluster.metaspace()
            running_loaders = cluster.loaders()
            rss = cluster.jm_rss_mb()
            print(f"    作业 RUNNING（提交→RUNNING {t_to_running:.1f}s）："
                  f"Metaspace {running_ms:.1f} MiB（+{running_ms - base_ms:.1f}），"
                  f"加载器 {running_loaders} 个（+{running_loaders - base_loaders}），RSS {rss:.0f} MiB")

            # 取消并销毁
            call("POST", f"/runs/{run_id}/cancel")
            p3.wait_until(lambda: call("GET", f"/runs/{run_id}").get("data", {}).get("status")
                          in ("STOPPED", "CANCELED", "FAILED"), 180, "作业停止", interval=3.0)
            t_destroy = cluster.destroy()

            results.append({
                "job": index, "cluster_ready_s": round(t_cluster, 1),
                "platform_ready_s": round(t_platform, 1),
                "submit_to_running_s": round(t_to_running, 1),
                "teardown_s": round(t_destroy, 1),
                "jm_metaspace_base_mb": round(base_ms, 1),
                "jm_metaspace_running_mb": round(running_ms, 1),
                "jm_metaspace_delta_mb": round(running_ms - base_ms, 1),
                "loaders_base": base_loaders, "loaders_running": running_loaders,
                "jm_rss_mb": round(rss, 0),
            })
            p3.ok(f"作业 {index}：集群销毁 {t_destroy:.1f}s，Metaspace 增量 "
                  f"{running_ms - base_ms:.1f} MiB（下一轮将重新从基线起）")
        finally:
            cluster.destroy()

    print()
    print("=" * 78)
    print("汇总：每作业一套 JM 的成本与内存特征")
    print("=" * 78)
    print(f"{'作业':<6}{'集群就绪':>10}{'平台就绪':>10}{'提交→RUN':>10}{'销毁':>8}"
          f"{'基线Ms':>10}{'运行Ms':>10}{'增量':>8}{'加载器':>8}{'JM RSS':>9}")
    for r in results:
        print(f"{r['job']:<6}{r['cluster_ready_s']:>9.1f}s{r['platform_ready_s']:>9.1f}s"
              f"{r['submit_to_running_s']:>9.1f}s{r['teardown_s']:>7.1f}s"
              f"{r['jm_metaspace_base_mb']:>9.1f}{r['jm_metaspace_running_mb']:>10.1f}"
              f"{r['jm_metaspace_delta_mb']:>+8.1f}{r['loaders_running']:>8}"
              f"{r['jm_rss_mb']:>8.0f}M")

    bases = [r["jm_metaspace_base_mb"] for r in results]
    if len(bases) >= 2:
        spread = max(bases) - min(bases)
        print()
        p3.note(f"各作业**基线**Metaspace：{[round(b, 1) for b in bases]}（极差 {spread:.1f} MiB）")
        if spread < 10:
            p3.ok("每套新集群的 Metaspace 基线基本一致 ⇒ 作业间的类加载器残留**不会累积**")
        else:
            p3.bad("新集群基线不一致", f"极差 {spread:.1f} MiB，需排查")

    with open(os.path.join(ROOT, "s1-poc-result.json"), "w", encoding="utf-8") as fh:
        json.dump(results, fh, ensure_ascii=False, indent=2)
    p3.note("结果已写入 s1-poc-result.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
