#!/usr/bin/env python3
"""载数方舟 E2E 断言（B23）。

断言的每一条都对应 ADR-0016 里真实踩到过的缺陷，避免回归：

| 断言 | 对应的历史缺陷 |
|---|---|
| 补数每片 read == loaded，总数 == 源端 | Stream Load label 按分片复用 → 第 2 批起被静默丢弃 |
| 源端与 Doris 的 created_at 逐字节相同 | 补数 JDBC URL 硬编码 serverTimezone=UTC → +8 小时 |
| 核对能连上两侧并跑通 | 核对 JDBC URL 给库名加反引号 → Unknown database |
| 截断时差异计数不虚高 | 截断扫描未排序 → 报 50/50 假差异 |
| 注入 3 类差异后精确计数 | 核对是否真的能发现差异（否则 0 差异毫无意义） |

只依赖 Python 标准库；Doris 侧查询复用容器内的 mysql 客户端。
"""

import argparse
import json
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.request


def _enable_utf8_output():
    """Windows 控制台默认 GBK，直接打印中文/符号会 UnicodeEncodeError。"""
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except ValueError:
                pass


class E2E:
    def __init__(self, args):
        self.args = args
        self.failures = []
        self.task_id = None
        # B12 起平台默认要求登录：不带 token 的请求一律 401。
        # E2E 因此必须真实登录一次，再让所有请求带上同一个 token ——
        # 这样 E2E 顺带证明「鉴权开启时整条数据链路仍然可用」。
        self.token = None

    # ------------------------------------------------------------ 基础设施
    def login(self):
        status, body = self.api("POST", "/auth/login",
                                {"username": self.args.admin_user,
                                 "password": self.args.admin_password})
        if status != 200:
            raise SystemExit(f"登录失败（{status}）：{body}")
        self.token = (body.get("data") or {}).get("token")
        if not self.token:
            raise SystemExit(f"登录响应缺少 token：{body}")
        print(f"  已登录 {self.args.admin_user}（token 长度 {len(self.token)}）")

    def api(self, method, path, payload=None):
        data = json.dumps(payload).encode() if payload is not None else None
        headers = {}
        if data:
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        request = urllib.request.Request(
            self.args.api + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=600) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as error:
            return error.code, json.loads(error.read())

    def sql_meta(self, statement):
        """查元数据库（SQLite）：只读打开，验证落到磁盘的审计行。"""
        with sqlite3.connect(f"file:{self.args.sqlite}?mode=ro", uri=True) as connection:
            return connection.execute(statement).fetchall()

    def sql_mysql(self, statement, container_sql=True):
        """源端查询：直接走容器内客户端（避免宿主机装驱动）。"""
        result = subprocess.run(
            ["docker", "exec", "-i", self.args.mysql_container, "mysql",
             "-h127.0.0.1", "-uroot", f"-p{self.args.mysql_pwd}", "-N", self.args.database, "-e", statement],
            capture_output=True, text=True, encoding="utf-8")
        if result.returncode != 0:
            raise RuntimeError(f"源端查询失败：{result.stderr.strip()[:200]}")
        return result.stdout.strip()

    def sql_doris(self, statement):
        """目标端查询：临时 mysql 客户端容器连 Doris（MySQL 协议）。"""
        host, port = self.args.doris.split(":")
        result = subprocess.run(
            ["docker", "run", "--rm", "-i", "-e", f"MYSQL_PWD={self.args.doris_pwd}", "mysql:8.0",
             "mysql", "--protocol=TCP", "-h", host, "-P", port, "-u", self.args.doris_user, "-N", "-e", statement],
            capture_output=True, text=True, encoding="utf-8")
        if result.returncode != 0:
            raise RuntimeError(f"Doris 查询失败：{result.stderr.strip()[:200]}")
        return result.stdout.strip()

    def check(self, name, condition, detail=""):
        if condition:
            print(f"  \033[32mPASS\033[0m {name}")
        else:
            print(f"  \033[31mFAIL\033[0m {name}  {detail}")
            self.failures.append(f"{name} {detail}")

    def wait_job(self, path, terminal):
        # 轮询次数 = 等待秒数；百万级数据要放宽（命令行 --wait-seconds）
        for _ in range(self.args.wait_seconds):
            _, body = self.api("GET", path)
            if body["data"]["status"] in terminal:
                return body["data"]
            time.sleep(1)
        raise RuntimeError(f"任务未在预期时间内结束：{path}")

    # ------------------------------------------------------------ 步骤
    def setup_task(self):
        host, port = self.args.mysql.split(":")
        code, body = self.api("POST", "/datasources", {
            "name": "e2e-mysql-src", "type": "MYSQL", "host": host, "port": int(port),
            "database": self.args.database, "username": "root", "password": self.args.mysql_pwd})
        assert code == 201, body
        source = body["data"]["id"]

        doris_host, doris_port = self.args.doris.split(":")
        code, body = self.api("POST", "/datasources", {
            "name": "e2e-doris-sink", "type": "DORIS", "host": doris_host, "port": int(doris_port),
            "httpPort": self.args.doris_http_port, "database": self.args.database,
            "username": self.args.doris_user, "password": self.args.doris_pwd})
        assert code == 201, body
        sink = body["data"]["id"]

        columns = [{"sourceColumn": c, "sinkColumn": c}
                   for c in ("id", "order_no", "amount", "created_at")]
        code, body = self.api("POST", "/tasks", {
            "name": "e2e-orders-sync", "sourceDatasourceId": source, "sinkDatasourceId": sink,
            "parallelism": 1,
            "tables": [{"sourceTable": f"{self.args.database}.orders",
                        "sinkTable": f"{self.args.database}.orders", "columns": columns}]})
        assert code == 201, body
        self.task_id = body["data"]["id"]
        self.source_ds = source
        self.sink_ds = sink
        print(f"  任务：{self.task_id}")

    def backfill_batch_size(self):
        """按数据量选批次大小（平台上限 1 万）。

        5000 行 → 1000（保持旧行为，仍然覆盖"多批次"路径）；
        100 万行 → 10000（1000 次 Stream Load 只会把时间耗在往返上，不反映真实吞吐）。
        """
        return min(10_000, max(1_000, self.args.expected_rows // 100))

    def backfill(self):
        batch = self.backfill_batch_size()
        print(f"\n[G14] 补数：KEY 模式 4 片，每批 {batch} 行")
        code, body = self.api("POST", f"/tasks/{self.task_id}/backfills", {
            "tableName": "orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": str(self.args.expected_rows + 1),
            "shardCount": 4, "batchSize": batch, "maxAttempts": 3})
        assert code == 201, body
        job = body["data"]["id"]
        started = time.time()
        self.api("POST", f"/backfills/{job}/start")
        data = self.wait_job(f"/backfills/{job}", ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"))
        elapsed = time.time() - started

        self.check("补数全部成功", data["status"] == "SUCCEEDED",
                   f"status={data['status']} msg={data.get('message')}")
        self.check(f"写入行数 == {self.args.expected_rows}", data["rowsLoaded"] == self.args.expected_rows,
                   f"实际 {data['rowsLoaded']}")

        _, shards = self.api("GET", f"/backfills/{job}/shards")
        bad = [(s["shardIndex"], s["rowsRead"], s["rowsLoaded"]) for s in shards["data"]
               if s["rowsRead"] != s["rowsLoaded"]]
        # 这条是 label 复用丢数据缺陷的护栏：丢了批次就会出现 read > loaded
        self.check("每片 rowsRead == rowsLoaded（label 每批唯一）", not bad, f"不一致：{bad}")

        print(f"  耗时 {elapsed:.1f}s，分片 " + ", ".join(
            f"#{s['shardIndex']}:{s['rowsRead']}" for s in shards["data"]))

    def rename_scenario(self):
        """表级映射（ADR-0060）：源表 t_busiform 写到**改了名**的目标表 t_order_master。

        这条用例只在真实环境有意义：配置层「能不能存」有单测，但
        「补数真的写进改名后的表、核对也去那张表比对、Doris 里没有同名表」
        只有连真库才能证明。重点看最后两条：
        - Doris 里**没有** t_busiform → 数据不是写到同名表里；
        - 核对任务按 route.sinkTable 找表 → 若它错用了源表名，Doris 查不到表会直接失败。
        """
        db = self.args.database
        rows = self.args.rename_rows
        source_table = "t_busiform"
        sink_table = "t_order_master"
        print(f"\n[表级映射] {db}.{source_table} → {db}.{sink_table}（表名与列名都不同）")

        columns = [
            {"sourceColumn": "id", "sinkColumn": "id"},
            {"sourceColumn": "busi_name", "sinkColumn": "order_name"},
            {"sourceColumn": "amount", "sinkColumn": "amount"},
            {"sourceColumn": "created_at", "sinkColumn": "created_at"},
        ]
        code, body = self.api("POST", "/tasks", {
            "name": "e2e-rename-busiform",
            "sourceDatasourceId": self.source_ds,
            "sinkDatasourceId": self.sink_ds,
            "parallelism": 1,
            "tables": [{"sourceTable": f"{db}.{source_table}",
                        "sinkTable": f"{db}.{sink_table}",
                        "columns": columns}]})
        self.check("建任务：目标表名可以和源表不同（201）", code == 201, f"{code} {body}")
        if code != 201:
            return
        task_id = body["data"]["id"]

        _, detail = self.api("GET", f"/tasks/{task_id}")
        actual_sink = detail["data"]["tables"][0]["sinkTable"]
        self.check("任务快照保存的是改名后的目标表", actual_sink == f"{db}.{sink_table}", actual_sink)

        # 引擎产出的 YAML 才是真正提交给 Flink 的东西，route 段必须指向改名后的表
        _, version = self.api("GET", f"/tasks/{task_id}/versions/1")
        yaml = (version["data"].get("yamlPreview") or "")
        self.check("YAML route.sink-table 指向改名后的表",
                   f'sink-table: "{db}.{sink_table}"' in yaml, yaml[:300])
        self.check("YAML 没有回落到源表名",
                   f'sink-table: "{db}.{source_table}"' not in yaml, yaml[:300])

        # 补数：唯一能证明「写到哪张表」的路径（不需要 Flink）
        code, body = self.api("POST", f"/tasks/{task_id}/backfills", {
            "tableName": source_table, "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": str(rows + 1), "shardCount": 2,
            "batchSize": 100, "maxAttempts": 3})
        assert code == 201, body
        job = body["data"]["id"]
        self.api("POST", f"/backfills/{job}/start")
        data = self.wait_job(f"/backfills/{job}", ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"))
        self.check("补数成功", data["status"] == "SUCCEEDED",
                   f"{data['status']} msg={data.get('message')}")
        self.check(f"补数写入 {rows} 行", data["rowsLoaded"] == rows, f"实际 {data['rowsLoaded']}")

        count = self.sql_doris(f"SELECT COUNT(*) FROM {db}.{sink_table};")
        self.check(f"{sink_table} 有 {rows} 行（数据落到了改名后的表）",
                   count == str(rows), f"实际 [{count}]")

        # 关键反证：Doris 里不允许存在同名表，否则上面那条计数说明不了问题
        same_name = self.sql_doris(f"SHOW TABLES FROM {db} LIKE '{source_table}';")
        self.check("Doris 里没有同名 t_busiform 表", same_name == "", f"实际 [{same_name}]")

        # 列改名（busi_name → order_name）也要生效
        src_name = self.sql_mysql(f"SELECT busi_name FROM {source_table} WHERE id = 1;")
        dst_name = self.sql_doris(f"SELECT order_name FROM {db}.{sink_table} WHERE id = 1;")
        self.check("列改名后数据落对列（busi_name → order_name）",
                   src_name == dst_name and src_name != "", f"源=[{src_name}] 目标=[{dst_name}]")

        # 核对：只能靠 route.sinkTable 找到目标表；用源表名会直接查不到表
        code, body = self.api("POST", f"/tasks/{task_id}/reconciliations", {
            "tableName": source_table, "keyColumns": ["id"],
            "comparedColumns": ["id", "amount", "created_at"],
            "maxKeys": rows + 10, "shards": 1})
        assert code == 201, body
        rec = body["data"]["id"]
        self.api("POST", f"/reconciliations/{rec}/start")
        rec_data = self.wait_job(f"/reconciliations/{rec}",
                                 ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED"))
        self.check("核对成功（按改名后的目标表比对）", rec_data["status"] == "SUCCEEDED",
                   f"{rec_data['status']} msg={rec_data.get('message')}")
        self.check(f"核对两侧各 {rows} 行",
                   rec_data["sourceRows"] == rec_data["sinkRows"] == rows,
                   f"{rec_data['sourceRows']}/{rec_data['sinkRows']}")
        self.check("核对 0 差异",
                   rec_data["missingKeys"] == rec_data["extraKeys"] == rec_data["fieldDiffs"] == 0,
                   f"{rec_data['missingKeys']}/{rec_data['extraKeys']}/{rec_data['fieldDiffs']}")

    def timezone_check(self):
        print("\n[时区] 源端与 Doris 的时间字段必须逐字节相同")
        for key in (1, 2, self.args.expected_rows):
            source = self.sql_mysql(f"SELECT created_at FROM orders WHERE id = {key};")
            sink = self.sql_doris(
                f"SELECT created_at FROM {self.args.database}.orders WHERE id = {key};")
            self.check(f"id={key} 时间一致", source == sink, f"源=[{source}] 目标=[{sink}]")

    # 每片的键数目标（平台硬顶 50 万；这里用 15 万，内存与耗时都留出余量）
    SHARD_KEY_TARGET = 150_000
    # 单片上限要比"每片实际键数"更大，否则会因边界取整而触发 truncated
    SHARD_KEY_HEADROOM = 60_000

    def reconcile_capacity(self):
        """按数据量算出 (maxKeys, shards)。

        5000 行 → (5010, 1)，与旧行为完全一致；
        100 万行 → 7 片、每片上限 21 万。

        **为什么不能用 rows/shards 直接当 maxKeys**：分片是按**区间**切的，
        区间宽度还包含注入的幽灵键、以及整数取整，所以每片实际键数可能略多于均值；
        等于均值时会被判 truncated（B24 踩到：20 万上限 + 5 片 = 20.18 万/片 → 截断，
        连带拒绝"差异→补数"联动）。
        """
        rows = self.args.expected_rows
        if rows <= self.SHARD_KEY_TARGET:
            return rows + 10, 1
        shards = (rows + self.SHARD_KEY_TARGET - 1) // self.SHARD_KEY_TARGET
        per_shard = (rows + 10_000 + shards - 1) // shards
        return min(490_000, per_shard + self.SHARD_KEY_HEADROOM), shards

    def reconcile(self, label, expect_status, **overrides):
        max_keys, shards = self.reconcile_capacity()
        payload = {"tableName": "orders", "keyColumns": ["id"],
                   "comparedColumns": ["id", "order_no", "amount", "created_at"],
                   "maxKeys": max_keys, "shards": shards}
        if shards > 1:
            # 分片必须给范围列；不给起止值 → 平台自动向两侧取 MIN/MAX 推导（B21）
            payload.setdefault("rangeMode", "KEY")
            payload.setdefault("rangeColumn", "id")
        payload.update(overrides)
        code, body = self.api("POST", f"/tasks/{self.task_id}/reconciliations", payload)
        assert code == 201, body
        job = body["data"]["id"]
        started = time.time()
        self.api("POST", f"/reconciliations/{job}/start")
        data = self.wait_job(f"/reconciliations/{job}",
                             ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED"))
        elapsed = time.time() - started
        self.check(f"{label} 状态 {expect_status}", data["status"] == expect_status,
                   f"实际 {data['status']} msg={data.get('message')}")
        return job, data, elapsed

    def reconcile_clean(self):
        print("\n[L12] 全量核对：应 0 差异（数量与内容都一致）")
        job, data, elapsed = self.reconcile("全量核对", "SUCCEEDED")
        self.check(f"行数 == {self.args.expected_rows}",
                   data["sourceRows"] == data["sinkRows"] == self.args.expected_rows,
                   f"{data['sourceRows']}/{data['sinkRows']}")
        self.check(f"键数 == {self.args.expected_rows}",
                   data["sourceKeys"] == data["sinkKeys"] == self.args.expected_rows,
                   f"{data['sourceKeys']}/{data['sinkKeys']}")
        self.check("四类差异均为 0",
                   data["missingKeys"] == data["extraKeys"] == data["fieldDiffs"] == 0,
                   f"{data['missingKeys']}/{data['extraKeys']}/{data['fieldDiffs']}")
        self.check("未被截断", data["truncated"] is False)
        print(f"  耗时 {elapsed:.1f}s")

    def reconcile_truncated(self):
        print("\n[截断] maxKeys=100：必须标记未完整核对，且不虚报差异")
        _, data, _ = self.reconcile("截断核对", "SUCCEEDED", maxKeys=100, sampleLimit=5)
        self.check("truncated=true", data["truncated"] is True)
        self.check("消息明确写「未完整核对」", "未完整核对" in (data.get("message") or ""),
                   data.get("message", "")[:80])
        # 排序修复的护栏：干净数据下截断不应报出大量假差异
        self.check("截断下无假差异",
                   data["missingKeys"] == 0 and data["extraKeys"] == 0,
                   f"{data['missingKeys']}/{data['extraKeys']}")

    def reconcile_range(self):
        print("\n[范围] 单日核对（2026-11-02）")
        _, data, _ = self.reconcile(
            "单日核对", "SUCCEEDED", rangeMode="TIME", rangeColumn="created_at",
            rangeStart="2026-11-02T00:00:00", rangeEnd="2026-11-03T00:00:00")
        self.check("范围行数两侧一致且 > 0",
                   data["sourceRows"] == data["sinkRows"] and data["sourceRows"] > 0,
                   f"{data['sourceRows']}/{data['sinkRows']}")

    def reconcile_sharded(self):
        # 至少 2 片：这条用例专门验证「按范围切分 + 自动推导边界」，
        # 单片会退化成一整段（平台对单片要求显式起止值），就测不到切分了
        _, shards = self.reconcile_capacity()
        shards = max(2, shards)
        expected_shards = shards
        print(f"\n[B21] 分片核对：{shards} 片 + 自动推导边界（KEY 模式）")
        job, data, elapsed = self.reconcile(
            "分片核对", "SUCCEEDED", shards=shards, rangeMode="KEY", rangeColumn="id")
        self.check(f"shardCount == {expected_shards}",
                   data["shardCount"] == expected_shards, str(data.get("shardCount")))
        # 分片后各片之和必须等于全表：证明「按片切分」没有漏行或重复
        self.check(f"各片键数之和 == {self.args.expected_rows}",
                   data["sourceKeys"] == data["sinkKeys"] == self.args.expected_rows,
                   f"{data['sourceKeys']}/{data['sinkKeys']}")
        self.check("分片核对仍 0 差异",
                   data["missingKeys"] == data["extraKeys"] == data["fieldDiffs"] == 0,
                   f"{data['missingKeys']}/{data['extraKeys']}/{data['fieldDiffs']}")
        self.check("分片核对未截断", data["truncated"] is False)

        code, body = self.api("GET", f"/reconciliations/{job}/shards")
        assert code == 200, body
        shards = body["data"]
        self.check(f"片级接口返回 {expected_shards} 片",
                   len(shards) == expected_shards, str(len(shards)))
        self.check("全部片成功", all(s["status"] == "SUCCEEDED" for s in shards),
                   str([s["status"] for s in shards]))
        # 谓词必须互不重叠：按分片序号排序后，每片的起止应连续
        predicates = [s["predicate"] for s in shards]
        self.check("每片都有范围谓词", all(p and "id >=" in p for p in predicates),
                   str(predicates[:3]))
        self.check("片谓词互不相同", len(set(predicates)) == expected_shards, str(predicates))
        print(f"  耗时 {elapsed:.1f}s，片谓词示例：{predicates[0]}")

    def ghost_key(self):
        """构造"目标端多出来"的键。

        必须落在源数据范围**之外**：早期写死 9001，在 5000 行数据下是多余键，
        但数据量提到百万行后 9001 本身就存在 —— 于是它变成了字段差异，
        测试假失败。规模相关的常量不该写死（B24 踩到）。
        """
        return self.args.expected_rows + 9001

    def reconcile_detects_diffs(self):
        ghost = self.ghost_key()
        print(f"\n[检出能力] 注入 3 类差异：删键 10 / 加键 {ghost} / 改键 20 的字段")
        self.sql_doris(f"DELETE FROM {self.args.database}.orders WHERE id = 10;")
        self.sql_doris(f"INSERT INTO {self.args.database}.orders (id, order_no, amount, created_at) "
                       f"VALUES ({ghost}, 'GHOST-{ghost}', 1.00, '2026-11-10 00:00:00');")
        self.sql_doris(f"UPDATE {self.args.database}.orders SET amount = 999.99 WHERE id = 20;")

        job, data, _ = self.reconcile("差异核对", "DIFF_FOUND")
        # 行数仍然 5000/5000（删一个加一个），只有内容差异可见 —— 这正是「数量一致 ≠ 内容一致」
        self.check("检出 1 个缺失键", data["missingKeys"] == 1, f"实际 {data['missingKeys']}")
        self.check("检出 1 个多余键", data["extraKeys"] == 1, f"实际 {data['extraKeys']}")
        self.check("检出 1 个字段差异", data["fieldDiffs"] == 1, f"实际 {data['fieldDiffs']}")

        _, diffs = self.api("GET", f"/reconciliations/{job}/diffs?kind=FIELD&limit=5")
        sample = diffs["data"][0] if diffs["data"] else {}
        self.check("字段差异样本可复现（键+列+两侧值）",
                   sample.get("keyValue") == "1=20" and sample.get("columnName") == "amount"
                   and sample.get("sourceValue") == "30" and sample.get("sinkValue") == "999.99",
                   str(sample))

        _, missing = self.api("GET", f"/reconciliations/{job}/diffs?kind=MISSING&limit=5")
        self.check("缺失键样本含键", bool(missing["data"]) and missing["data"][0].get("keyValue") == "1=10",
                   str(missing["data"][:1]))
        return job


    def reconcile_link_backfill(self, reconcile_job_id):
        """N11：差异 → 按差异键补数 → 重新核对（真实闭环）。

        期望结果是「部分修复 + 一条仍存在」，而不是全部归零：
        补数只能复制源端数据，删不掉目标端多出来的行（B29）。
        如果这里全都归零，反而说明「多余键」那一步没被真正验证。
        """
        print("\n[B20] 按差异键补数（只补缺失键与字段差异）")
        code, body = self.api("POST", f"/tasks/{self.task_id}/backfills/from-reconcile",
                              {"reconcileJobId": reconcile_job_id})
        assert code == 201, body
        # 该接口是「创建 + 启动」，返回时作业处于 RUNNING：必须轮询到终态再复核，
        # 否则复核的是补数执行到一半的中间态（真实踩过：会误报「修复失败」）。
        job_id = body["data"]["id"]
        job = self.wait_job(f"/backfills/{job_id}",
                            ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"))
        # 说明在 notes（不被执行状态覆盖）；message 只表达执行状态
        message = job.get("notes") or ""
        print(f"  补数 {job['id']} mode={job['mode']} status={job['status']}")
        print(f"  说明：{message[:120]}")

        self.check("补数走 KEYS 模式", job["mode"] == "KEYS", str(job["mode"]))
        self.check("补数执行成功", job["status"] == "SUCCEEDED", str(job["status"]))
        # 只补了 id=10（缺失）与 id=20（字段差异），幽灵键是多余键（补数删不掉）
        self.check("覆盖 2 个差异键", "覆盖 2 个键" in message, message[:80])
        self.check("明确说明多余键补不了", "多余键" in message, message[:80])

        print("\n[N11] 补数后重新核对：应只剩多余键")
        _, after, elapsed = self.reconcile("补数后复核", "DIFF_FOUND")
        self.check("缺失键已修复为 0", after["missingKeys"] == 0, str(after["missingKeys"]))
        self.check("字段差异已修复为 0", after["fieldDiffs"] == 0, str(after["fieldDiffs"]))
        self.check("多余键仍在（补数删不掉，符合 B29 限制）", after["extraKeys"] == 1,
                   str(after["extraKeys"]))
        print(f"  复核耗时 {elapsed:.1f}s；剩余：缺失 {after['missingKeys']}，"
              f"多余 {after['extraKeys']}，字段 {after['fieldDiffs']}")

        # 验证被修复的键确实回到源端的值（不只看计数）
        restored = self.sql_doris(
            f"SELECT amount FROM {self.args.database}.orders WHERE id = 20;")
        # Doris DECIMAL(10,2) 会渲染成 30.00；源端值归一后是 30，两者语义相同
        self.check("id=20 的 amount 已回到源端值", restored in ("30", "30.00"), f"实际 [{restored}]")
        back = self.sql_doris(f"SELECT COUNT(*) FROM {self.args.database}.orders WHERE id = 10;")
        self.check("id=10 已补回目标端", back == "1", f"实际 [{back}]")

        print("\n[N11] 人工处理多余键后再核对：应归零")
        self.sql_doris(f"DELETE FROM {self.args.database}.orders WHERE id = {self.ghost_key()};")
        _, final, _ = self.reconcile("人工清理后复核", "SUCCEEDED")
        self.check("闭环归零",
                   final["missingKeys"] == 0 and final["extraKeys"] == 0 and final["fieldDiffs"] == 0,
                   f"{final['missingKeys']}/{final['extraKeys']}/{final['fieldDiffs']}")


    # ------------------------------------------------------------ 断点续跑（T007 能力实证）

    def resume_partial_backfill(self):
        """断点续跑真实演练：制造单分片失败 → 只重试失败分片。

        失败是**真实的数据质量问题**，不是关服务或改代码：
        源表 note 是 VARCHAR(64)，目标表 note 故意建成 VARCHAR(8)；
        某一片的区间里放一条超长 note，strict_mode 会把它当 filtered 行让该批导入失败，
        其余分片正常成功 —— 正好构造出 PARTIAL。

        要证明的三件事：
          1. 失败只影响那一片（其余分片 SUCCEEDED）；
          2. 重试只重跑失败分片（成功分片的 attempts 与 rowsLoaded 都不变）；
          3. 最终数据完整（目标表行数 == 源表行数），不重复不漏。
        """
        print("\n[断点续跑] 构造单分片失败（目标表 note 比源表窄）")
        self.sql_mysql("CREATE TABLE IF NOT EXISTS resume_src (id BIGINT PRIMARY KEY, note VARCHAR(64) NOT NULL);")
        self.sql_mysql("TRUNCATE TABLE resume_src;")
        # digits 无主键：必须每次 TRUNCATE，否则重复插入会让笛卡尔积出现重复 seq → 主键冲突
        self.sql_mysql(
            "CREATE TABLE IF NOT EXISTS digits (n INT);"
            "TRUNCATE TABLE digits;"
            "INSERT INTO digits (n) VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);")
        self.sql_mysql(
            "INSERT INTO resume_src (id, note) "
            "SELECT seq, CONCAT('N', LPAD(seq, 6, '0')) FROM ("
            "  SELECT 1 + d1.n + d2.n*10 + d3.n*100 + d4.n*1000 AS seq"
            "  FROM digits d1, digits d2, digits d3, digits d4) t WHERE seq <= 4000 ORDER BY seq;")
        # id=1300 落在第二片（1251..2501），note 长度 24 > 目标 VARCHAR(8) → 该片失败
        self.sql_mysql("UPDATE resume_src SET note = 'THIS-NOTE-IS-WAY-TOO-LONG' WHERE id = 1300;")

        self.sql_doris(
            f"DROP TABLE IF EXISTS {self.args.database}.resume_sink;"
            f"CREATE TABLE {self.args.database}.resume_sink (id BIGINT, note VARCHAR(8)) "
            f"UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2 "
            f"PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');")

        # 为该表对建一个独立任务
        code, body = self.api("POST", "/tasks", {
            "name": "e2e-resume-task",
            "sourceDatasourceId": self.source_ds,
            "sinkDatasourceId": self.sink_ds,
            "parallelism": 1,
            "tables": [{
                "sourceTable": f"{self.args.database}.resume_src",
                "sinkTable": f"{self.args.database}.resume_sink",
                "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                            {"sourceColumn": "note", "sinkColumn": "note"}],
            }],
        })
        assert code == 201, body
        task_id = body["data"]["id"]

        def create_and_start(shards=4, batch=1000, attempts=1):
            code, body = self.api("POST", f"/tasks/{task_id}/backfills", {
                "tableName": "resume_src", "mode": "KEY", "rangeColumn": "id",
                "rangeStart": "1", "rangeEnd": "4001", "shardCount": shards,
                "batchSize": batch, "maxAttempts": attempts})
            assert code == 201, body
            job = body["data"]["id"]
            self.api("POST", f"/backfills/{job}/start")
            return job, self.wait_job(f"/backfills/{job}",
                                      ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"))

        job, data = create_and_start()
        print(f"  首次：status={data['status']} 成功 {data['succeededShards']} 失败 {data['failedShards']}")
        self.check("首次补数为 PARTIAL（有分片失败）", data["status"] == "PARTIAL", str(data["status"]))
        self.check("只有 1 个分片失败", data["failedShards"] == 1, str(data["failedShards"]))

        _, shards = self.api("GET", f"/backfills/{job}/shards")
        first = {shard["shardIndex"]: shard for shard in shards["data"]}
        failed = [index for index, shard in first.items() if shard["status"] == "FAILED"]
        self.check("失败分片是第 2 片（含超长 note 的区间）", failed == [1], str(failed))
        self.check("其余分片均成功",
                   all(first[i]["status"] == "SUCCEEDED" for i in first if i != 1),
                   str({i: s["status"] for i, s in first.items()}))

        loaded_before = {i: first[i]["rowsLoaded"] for i in first if i != 1}
        attempts_before = {i: first[i]["attempts"] for i in first if i != 1}

        print("  修复数据后重试（只应重跑失败分片）")
        self.sql_mysql("UPDATE resume_src SET note = 'N-001300' WHERE id = 1300;")
        code, body = self.api("POST", f"/backfills/{job}/retry-failed")
        assert code == 200, body
        data = self.wait_job(f"/backfills/{job}",
                             ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"))
        print(f"  重试后：status={data['status']} 成功 {data['succeededShards']} 失败 {data['failedShards']}")
        self.check("重试后全部成功", data["status"] == "SUCCEEDED", str(data["status"]))
        self.check("失败分片已归零", data["failedShards"] == 0, str(data["failedShards"]))

        _, shards2 = self.api("GET", f"/backfills/{job}/shards")
        second = {shard["shardIndex"]: shard for shard in shards2["data"]}
        # 核心断言：成功分片没有被重跑（attempts 与 rowsLoaded 都不变）
        self.check("成功分片未被重跑（attempts 仍为 1）",
                   all(second[i]["attempts"] == attempts_before[i] for i in loaded_before),
                   str({i: second[i]["attempts"] for i in loaded_before}))
        self.check("成功分片的 rowsLoaded 未变（没有重复写）",
                   all(second[i]["rowsLoaded"] == loaded_before[i] for i in loaded_before),
                   str({i: (loaded_before[i], second[i]["rowsLoaded"]) for i in loaded_before}))
        # 注意 attempts 语义：resetFailedShards 会把 attempts 归零（否则 maxAttempts 已用尽、
        # 重试根本不会执行——T007 修过的 bug），所以它表示「本轮尝试次数」而非累计次数。
        # 因此这里断言**可观测效果**而不是那个计数器（累计次数可见性登记 B31）。
        self.check("失败分片已重跑并成功", second[1]["status"] == "SUCCEEDED", str(second[1]["status"]))
        # 1..4001 共 4000 行切 4 片 → 每片 1000 行（5000 行的那套场景才是 1250）
        self.check("失败分片的数据已写入（1000 行）",
                   second[1]["rowsLoaded"] == 1000, str(second[1]["rowsLoaded"]))

        sink_rows = self.sql_doris(f"SELECT COUNT(*) FROM {self.args.database}.resume_sink;")
        self.check("目标表行数完整（4000）", sink_rows == "4000", f"实际 {sink_rows}")
        source_rows = self.sql_mysql("SELECT COUNT(*) FROM resume_src;")
        self.check("源与目标行数一致", source_rows == sink_rows, f"{source_rows} vs {sink_rows}")

    # ------------------------------------------------------------ 审计归属（B41）
    def reconcile_schema_check(self):
        """B22：核对前置的 schema 对比（真实 MySQL / Doris 元数据）。

        刻意把两张表都建成**空表**：数据差异为 0，这样状态变化只可能来自结构判断，
        不会与数据比对互相干扰。
        """
        print("\n[B22] 表结构对比：容量收窄（WARNING）与缺列（ERROR）")
        self.sql_mysql("CREATE TABLE IF NOT EXISTS sch_src (id BIGINT PRIMARY KEY, note VARCHAR(64));")
        self.sql_mysql("TRUNCATE TABLE sch_src;")
        db = self.args.database

        # 场景一：同族但更窄 → WARNING，不阻断（数据一致时仍判 SUCCEEDED）
        self.sql_doris(
            f"DROP TABLE IF EXISTS {db}.sch_narrow;"
            f"CREATE TABLE {db}.sch_narrow (id BIGINT, note VARCHAR(8)) "
            f"UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 "
            f"PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');")
        narrow_task = self.create_schema_task("e2e-sch-narrow", "sch_narrow")
        job, data, _ = self.reconcile_on(narrow_task, "sch_src",
                                         columns=["id", "note"], expect="SUCCEEDED")
        self.check("空表数据一致（两道防线不互相干扰）",
                   data["missingKeys"] == data["extraKeys"] == data["fieldDiffs"] == 0,
                   f"{data['missingKeys']}/{data['extraKeys']}/{data['fieldDiffs']}")
        self.check("schemaChecked=true（真的读了两侧元数据）", data["schemaChecked"] is True,
                   str(data.get("schemaChecked")))
        self.check("容量收窄记为 WARNING（errors=0）", data["schemaErrors"] == 0,
                   str(data.get("schemaErrors")))
        self.check("检出 1 项容量收窄", data["schemaWarnings"] == 1, str(data.get("schemaWarnings")))
        self.check("收窄不阻断结论（status 仍 SUCCEEDED，但消息里说明）",
                   data["status"] == "SUCCEEDED" and "容量收窄" in (data.get("message") or ""),
                   data.get("message", "")[:100])
        code, body = self.api("GET", f"/reconciliations/{job}/schema-diffs")
        self.check("schema 差异明细可查", code == 200 and len(body["data"]) == 1, str(code))
        item = body["data"][0]
        self.check("差异定位到列与两侧类型",
                   item["columnName"] == "note" and item["severity"] == "WARNING"
                   and item["reason"] == "PRECISION_LOSS"
                   and "64" in (item["sourceType"] or "") and "8" in (item["sinkType"] or ""),
                   str(item))
        self.check("说明写明长度收窄", "长度 64 → 8" in item["message"], item["message"])

        # 场景二：目标表根本没有这一列 → ERROR，结论判"发现差异"
        self.sql_doris(
            f"DROP TABLE IF EXISTS {db}.sch_missing;"
            f"CREATE TABLE {db}.sch_missing (id BIGINT) "
            f"UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1 "
            f"PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');")
        missing_task = self.create_schema_task("e2e-sch-missing", "sch_missing")
        # 真实行为：目标表没有这一列时，连数据扫描都做不了（Doris 报 Unknown column），
        # 所以结论是 FAILED —— 这比 DIFF_FOUND 更诚实：没扫到就不能声称"数据差多少"。
        job, data, _ = self.reconcile_on(missing_task, "sch_src",
                                         columns=["id", "note"], expect="FAILED")
        self.check("缺列记为 ERROR（结构性不兼容）", data["schemaErrors"] == 1,
                   str(data.get("schemaErrors")))
        self.check("结论不能是 SUCCEEDED（扫描失败不能当成一致）",
                   data["status"] != "SUCCEEDED", data["status"])
        self.check("消息说明结构存在差异", "表结构存在差异" in (data.get("message") or ""),
                   data.get("message", "")[:100])
        # 根因必须前置：否则用户要读完整段"读取数据失败"才知道该改表结构
        self.check("失败消息把结构不兼容作为根因前置提示",
                   (data.get("message") or "").startswith("表结构不兼容"),
                   (data.get("message") or "")[:60])
        code, body = self.api("GET", f"/reconciliations/{job}/schema-diffs")
        self.check("ERROR 明细原因为 MISSING_IN_SINK",
                   code == 200 and body["data"][0]["reason"] == "MISSING_IN_SINK",
                   str(body["data"])[:120])

    def create_schema_task(self, name, sink_table):
        db = self.args.database
        code, body = self.api("POST", "/tasks", {
            "name": name, "sourceDatasourceId": self.source_ds,
            "sinkDatasourceId": self.sink_ds, "parallelism": 1,
            "tables": [{
                "sourceTable": f"{db}.sch_src",
                "sinkTable": f"{db}.{sink_table}",
                "columns": [{"sourceColumn": "id", "sinkColumn": "id"},
                            {"sourceColumn": "note", "sinkColumn": "note"}],
            }]})
        assert code == 201, body
        return body["data"]["id"]

    def reconcile_on(self, task_id, table, columns, expect):
        code, body = self.api("POST", f"/tasks/{task_id}/reconciliations", {
            "tableName": table, "keyColumns": ["id"], "comparedColumns": columns,
            "maxKeys": 1000})
        assert code == 201, body
        job = body["data"]["id"]
        started = time.time()
        self.api("POST", f"/reconciliations/{job}/start")
        data = self.wait_job(f"/reconciliations/{job}",
                             ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED"))
        self.check(f"schema 场景结论 {expect}", data["status"] == expect,
                   f"实际 {data['status']} msg={data.get('message')}")
        return job, data, time.time() - started

    def audit_attribution(self):
        print("\n-- 审计归属：请求动作记真实用户，后台动作记 system")
        admin = self.args.admin_user

        def actor(action, order="DESC"):
            rows = self.sql_meta(
                "SELECT actor, result FROM sync_audit_log"
                f" WHERE action = '{action}' ORDER BY id {order} LIMIT 1")
            return rows[0] if rows else (None, None)

        def count(action, who):
            return self.sql_meta(
                "SELECT COUNT(*) FROM sync_audit_log"
                f" WHERE action = '{action}' AND actor = '{who}'")[0][0]

        # 登录：公开接口没有会话，必须由登录流程显式归属
        login_actor, _ = actor("LOGIN_SUCCESS")
        self.check("登录成功审计归属真实用户", login_actor == admin, f"actor={login_actor}")

        # 请求线程动作：补数创建、核对创建由用户发起
        for action in ("BACKFILL_CREATE", "RECONCILE_CREATE", "DATASOURCE_CREATE", "TASK_CREATE"):
            who, _ = actor(action, "ASC")
            self.check(f"{action} 归属真实用户", who == admin, f"actor={who}")

        # 后台线程动作：补数收尾、核对收尾在调度/工作线程完成，没有可信身份
        for action in ("BACKFILL_FINISH", "RECONCILE_DONE"):
            who, _ = actor(action)
            self.check(f"{action} 记 system（不伪造发起人）", who == "system", f"actor={who}")

        # 反向断言：请求驱动的动作一个都不该落到 system
        for action in ("DATASOURCE_CREATE", "TASK_CREATE", "BACKFILL_CREATE", "RECONCILE_CREATE"):
            self.check(f"{action} 未被误记为 system", count(action, "system") == 0)

        # 归属可追溯：后台动作与创建动作共享 object_id，能还原「谁发起 → 何时完成」
        linked = self.sql_meta(
            "SELECT COUNT(*) FROM sync_audit_log done"
            " WHERE done.action = 'BACKFILL_FINISH' AND EXISTS ("
            "   SELECT 1 FROM sync_audit_log created"
            "    WHERE created.action = 'BACKFILL_CREATE'"
            "      AND created.object_id = done.object_id"
            f"     AND created.actor = '{admin}')")[0][0]
        self.check("后台完成记录可按 object_id 追到发起人", linked > 0, f"可追溯 {linked} 条")

    # ------------------------------------------------------------ 主流程
    def run(self):
        print("== 载数方舟 E2E（MySQL → Doris 补数 + 逐键核对）==")
        self.login()
        self.setup_task()
        self.backfill()
        self.timezone_check()
        self.rename_scenario()
        self.reconcile_clean()
        self.reconcile_sharded()
        self.reconcile_truncated()
        self.reconcile_range()
        reconcile_job = self.reconcile_detects_diffs()
        self.reconcile_link_backfill(reconcile_job)
        self.resume_partial_backfill()
        self.reconcile_schema_check()
        self.audit_attribution()

        print("\n== 汇总 ==")
        if self.failures:
            print(f"\033[31m{len(self.failures)} 项断言失败：\033[0m")
            for failure in self.failures:
                print("  - " + failure)
            return 1
        print("\033[32m全部断言通过\033[0m")
        return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--api", required=True)
    parser.add_argument("--mysql", required=True)
    parser.add_argument("--mysql-pwd", required=True)
    parser.add_argument("--mysql-container", required=True)
    parser.add_argument("--doris", required=True)
    parser.add_argument("--doris-http-port", type=int, default=8030)
    parser.add_argument("--doris-user", default="root")
    parser.add_argument("--doris-pwd", required=True)
    parser.add_argument("--database", required=True)
    parser.add_argument("--expected-rows", type=int, default=5000)
    parser.add_argument("--rename-rows", type=int, default=200,
                        help="表级映射场景的行数（t_busiform → t_order_master）")
    parser.add_argument("--wait-seconds", type=int, default=600,
                        help="单个作业的等待上限（秒）；百万级建议 1800")
    parser.add_argument("--admin-user", required=True)
    parser.add_argument("--admin-password", required=True)
    parser.add_argument("--sqlite", required=True)
    args = parser.parse_args()
    return E2E(args).run()


if __name__ == "__main__":
    _enable_utf8_output()
    sys.exit(main())
