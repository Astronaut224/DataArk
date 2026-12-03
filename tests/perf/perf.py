#!/usr/bin/env python3
"""压测驱动（T011）：补数吞吐、核对耗时、两任务并发。

只依赖标准库。所有数字都是**实测输出**，不做修饰；达不到目标规模就在报告里写清楚。
"""

import argparse
import json
import os
import subprocess
import tempfile
import sys
import time
import urllib.error
import urllib.request


def _utf8():
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except ValueError:
                pass


class Perf:
    def __init__(self, args):
        self.args = args
        self.results = {}

    # ---------------------------------------------------------------- 基础设施
    def api(self, method, path, payload=None):
        data = json.dumps(payload).encode() if payload is not None else None
        request = urllib.request.Request(
            self.args.api + path, data=data, method=method,
            headers={"Content-Type": "application/json"} if data else {})
        try:
            with urllib.request.urlopen(request, timeout=900) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as error:
            return error.code, json.loads(error.read())

    def sql_doris(self, statement):
        """在临时 mysql 容器里执行一条 Doris SQL。

        两个坑（都在同机压测时踩到）：
        1. 容器内的 127.0.0.1 是**容器自己**，不是宿主 → loopback 必须换成 host.docker.internal；
        2. 口令不能通过 `-e MYSQL_PWD=...` 传（会出现在 `ps` 里）→ 改用 600 权限的 env-file。
        """
        host, port = self.args.doris.split(":")
        extra = []
        if host in ("127.0.0.1", "localhost", "::1"):
            host = "host.docker.internal"
            extra = ["--add-host", "host.docker.internal:host-gateway"]
        env_file = tempfile.NamedTemporaryFile("w", delete=False, suffix=".env")
        try:
            os.chmod(env_file.name, 0o600)
            env_file.write(f"MYSQL_PWD={self.args.doris_pwd}\n")
            env_file.close()
            result = subprocess.run(
                ["docker", "run", "--rm", "-i", *extra, "--env-file", env_file.name, "mysql:8.0",
                 "mysql", "--protocol=TCP", "-h", host, "-P", port, "-u", self.args.doris_user,
                 "-N", "-e", statement],
                capture_output=True, text=True, encoding="utf-8")
        finally:
            try:
                os.unlink(env_file.name)
            except OSError:
                pass
        if result.returncode != 0:
            raise RuntimeError(f"Doris 查询失败：{result.stderr.strip()[:200]}")
        return result.stdout.strip()

    def wait_job(self, path, terminal=("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"), timeout=1800):
        started = time.time()
        while time.time() - started < timeout:
            _, body = self.api("GET", path)
            if body["data"]["status"] in terminal:
                return body["data"]
            time.sleep(1)
        raise RuntimeError(f"作业超时：{path}")

    # ---------------------------------------------------------------- 场景
    def setup(self):
        # 平台侧地址与本机侧可能不同：L1 时平台跑在 doris-net 里，
        # 它要用容器名（perf-mysql / doris-fe）访问，而本机用 127.0.0.1 的映射端口。
        host, port = self.args.platform_mysql.split(":")
        code, body = self.api("POST", "/datasources", {
            "name": "perf-mysql", "type": "MYSQL", "host": host, "port": int(port),
            "database": self.args.database, "username": "root", "password": self.args.mysql_pwd})
        assert code == 201, body
        self.source = body["data"]["id"]

        doris_host, doris_port = self.args.platform_doris.split(":")
        code, body = self.api("POST", "/datasources", {
            "name": "perf-doris", "type": "DORIS", "host": doris_host, "port": int(doris_port),
            "httpPort": self.args.doris_http_port, "database": self.args.doris_database,
            "username": self.args.doris_user, "password": self.args.doris_pwd})
        assert code == 201, body
        self.sink = body["data"]["id"]
        print(f"  数据源：{self.source} / {self.sink}"
              f"（平台侧 mysql={self.args.platform_mysql} doris={self.args.platform_doris}）")

    def create_task(self, name, table):
        code, body = self.api("POST", "/tasks", {
            "name": name, "sourceDatasourceId": self.source, "sinkDatasourceId": self.sink,
            "parallelism": 1,
            "tables": [{
                "sourceTable": f"{self.args.database}.{table}",
                "sinkTable": f"{self.args.doris_database}.{table}",
                "columns": [{"sourceColumn": c, "sinkColumn": c}
                            for c in ("id", "order_no", "amount", "created_at")],
            }]})
        assert code == 201, body
        return body["data"]["id"]

    def backfill(self, task_id, table, shards=None, batch=None):
        shards = shards or self.args.shards
        batch = batch or self.args.batch
        code, body = self.api("POST", f"/tasks/{task_id}/backfills", {
            "tableName": table, "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": str(self.args.rows + 1),
            "shardCount": shards, "batchSize": batch, "maxAttempts": 2})
        assert code == 201, body
        job = body["data"]["id"]
        self.api("POST", f"/backfills/{job}/start")
        return job

    def concurrency(self):
        """两个任务同时补数：验证容量/排队不会互相踩，并记录吞吐变化。"""
        print("\n[并发] 2 个任务同时补数")
        task_a = self.create_task("perf-a", "orders_a")
        task_b = self.create_task("perf-b", "orders_b")

        started = time.time()
        job_a = self.backfill(task_a, "orders_a")
        job_b = self.backfill(task_b, "orders_b")
        data_a = self.wait_job(f"/backfills/{job_a}")
        data_b = self.wait_job(f"/backfills/{job_b}")
        elapsed = time.time() - started
        total = data_a["rowsLoaded"] + data_b["rowsLoaded"]

        print(f"  A：{data_a['status']} {data_a['rowsLoaded']} 行")
        print(f"  B：{data_b['status']} {data_b['rowsLoaded']} 行")
        print(f"  合计 {total} 行 / {elapsed:.1f}s → {total / elapsed:,.0f} 行/秒（2 任务并行）")
        self.results["concurrent"] = {
            "elapsed_s": round(elapsed, 1),
            "rows": total,
            "rows_per_s": round(total / elapsed, 1),
            "a_status": data_a["status"],
            "b_status": data_b["status"],
        }
        assert data_a["status"] == "SUCCEEDED" and data_b["status"] == "SUCCEEDED", "并发补数未全部成功"
        return task_a

    def single_backfill(self, task_id, table):
        """单任务补数（清空目标表后重跑，用于测吞吐基线）。"""
        print("\n[补数] 单任务吞吐")
        self.sql_doris(f"TRUNCATE TABLE {self.args.doris_database}.{table};")
        started = time.time()
        job = self.backfill(task_id, table)
        data = self.wait_job(f"/backfills/{job}")
        elapsed = time.time() - started
        rate = data["rowsLoaded"] / elapsed if elapsed > 0 else 0
        print(f"  {data['status']} {data['rowsLoaded']} 行 / {elapsed:.1f}s → {rate:,.0f} 行/秒")
        check = self.sql_doris(f"SELECT COUNT(*) FROM {self.args.doris_database}.{table};")
        print(f"  目标表实际行数：{check}")
        self.results["single_backfill"] = {
            "elapsed_s": round(elapsed, 1), "rows": data["rowsLoaded"],
            "rows_per_s": round(rate, 1), "status": data["status"], "sink_rows": check,
        }
        return data

    def reconcile(self, task_id, table):
        print("\n[核对] 全量逐键核对")
        # 单片 maxKeys 上限是 500000（B21 的接口约束），超过必须分片：
        # 有效容量 = shards × maxKeys，且 shards>1 时**必须**给 rangeColumn。
        # 实测踩过：5M 行时直接传 maxKeys=rows*2 会被 400 拒掉（maxKeys 必须在 1-500000）。
        per_shard = 500_000
        shards = max(1, -(-self.args.rows // per_shard))
        payload = {
            "tableName": table, "keyColumns": ["id"],
            "comparedColumns": ["id", "order_no", "amount", "created_at"],
            "maxKeys": per_shard, "sampleLimit": 20, "shards": shards}
        if shards > 1:
            # 分片核对必须给范围列；rangeMode 不给会默认成 TIME，然后被
            # "时间范围分片必须同时提供 rangeStart/rangeEnd" 拒掉（实测踩过）。
            # KEY 模式 + 不给起止 = 服务端从**两侧**取 MIN/MAX 并集自动推导，
            # 这样目标端超出源端范围的行也能被检查到（否则会漏报"多余键"）。
            payload["rangeColumn"] = "id"
            payload["rangeMode"] = "KEY"
        print(f"  分片：{shards} × {per_shard} 键（容量 {shards * per_shard:,}）")
        code, body = self.api("POST", f"/tasks/{task_id}/reconciliations", payload)
        assert code == 201, body
        job = body["data"]["id"]
        started = time.time()
        self.api("POST", f"/reconciliations/{job}/start")
        data = self.wait_job(f"/reconciliations/{job}", ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED"))
        elapsed = time.time() - started
        rate = data["sourceKeys"] / elapsed if elapsed > 0 else 0
        print(f"  {data['status']} 键 {data['sourceKeys']}/{data['sinkKeys']} 差异 "
              f"{data['missingKeys']}/{data['extraKeys']}/{data['fieldDiffs']} / {elapsed:.1f}s "
              f"→ {rate:,.0f} 键/秒")
        self.results["reconcile"] = {
            "elapsed_s": round(elapsed, 1), "keys": data["sourceKeys"],
            "keys_per_s": round(rate, 1), "status": data["status"],
            "missing": data["missingKeys"], "extra": data["extraKeys"], "field": data["fieldDiffs"],
        }

    def run(self):
        print(f"== 压测（行数 {self.args.rows}）==")
        self.setup()
        if self.args.skip_concurrency:
            # L1 口径：只验平台侧能力（单任务补数 + 全量核对），不跑 2 任务并发。
            # 并发是 P10 的能力验证（20 万行已覆盖），L1 不必为它多写 5M 行。
            print("\n[并发] 已跳过（--skip-concurrency，L1 口径）")
            task_a = self.create_task("perf-a", "orders_a")
        else:
            task_a = self.concurrency()
        self.single_backfill(task_a, "orders_a")
        self.reconcile(task_a, "orders_a")

        print("\n== 汇总（JSON）==")
        print(json.dumps({"rows": self.args.rows, **self.results}, ensure_ascii=False, indent=2))
        return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--api", required=True)
    parser.add_argument("--mysql", required=True)
    parser.add_argument("--mysql-pwd", required=True)
    parser.add_argument("--mysql-container", required=True)
    parser.add_argument("--doris", required=True)
    # 平台侧看到的地址（默认与本机相同；平台跑在容器网络里时必须显式指定）
    parser.add_argument("--platform-doris", help="平台侧 Doris 地址 host:port，默认同 --doris")
    parser.add_argument("--platform-mysql", help="平台侧 MySQL 地址 host:port，默认同 --mysql")
    parser.add_argument("--skip-concurrency", action="store_true",
                        help="L1 口径：跳过 2 任务并发，只跑单任务补数 + 全量核对")
    parser.add_argument("--doris-http-port", type=int, default=8030)
    parser.add_argument("--doris-user", default="root")
    parser.add_argument("--doris-pwd", required=True)
    parser.add_argument("--database", required=True)
    parser.add_argument("--doris-database", required=True)
    parser.add_argument("--rows", type=int, default=200000)
    # 低影响档用：小批次 = 单次 Stream Load 更小（尖峰更低），多分片 = 写入更平滑。
    # 默认值保持历史口径，避免改变既有 20 万行基线。
    parser.add_argument("--batch", type=int, default=5000)
    parser.add_argument("--shards", type=int, default=8)
    args = parser.parse_args()
    if not args.platform_doris:
        args.platform_doris = args.doris
    if not args.platform_mysql:
        args.platform_mysql = args.mysql
    return Perf(args).run()


if __name__ == "__main__":
    _utf8()
    sys.exit(main())
