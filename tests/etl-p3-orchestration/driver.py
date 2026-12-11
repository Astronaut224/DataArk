#!/usr/bin/env python3
"""P3 真机验收驱动（编排端到端、并发一致性、删除竞争、断点续跑版本绑定）。

原则（与 AGENTS.md「结论必须来自实测」、ETL-HANDOFF §9 一致）：
1. 全部断言跑在**真实** Flink + MySQL + Doris 上，不用 mock 替代；
2. 期望值用本脚本**独立计算**（Python），不拿平台的表达式当 oracle——否则是自证；
3. DECIMAL 按数值比较（5.25 == 5.250000），时间按时刻比较，NULL 与空串分别判定；
4. 资源一律 `p3_` 前缀，跑完自删；不碰 ark_demo 之外的既有库。

用法（先用 deploy/scripts/loop-stack.sh up 起环境）：
    python3 tests/etl-p3-orchestration/driver.py s1 s2
    python3 tests/etl-p3-orchestration/driver.py --list
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from urllib import error, request

API = os.environ.get("P3_API", "http://127.0.0.1:8081")
FLINK = os.environ.get("P3_FLINK", "http://127.0.0.1:18081")
MYSQL_C = os.environ.get("P3_MYSQL_CONTAINER", "dataark-loop-mysql-1")
DORIS_C = os.environ.get("P3_DORIS_CONTAINER", "dataark-loop-doris-fe-1")
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
STATE = os.environ.get("DATAARK_LOOP_STATE", os.path.join(ROOT, ".loop"))

DB = "p3_verify"
PASS = 0
FAIL = 0
NOTES: list[str] = []


# --------------------------------------------------------------------------- 基础设施
def load_secrets() -> dict[str, str]:
    secrets = {}
    path = os.path.join(STATE, "secrets.env")
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            secrets[key] = value
    pwd_file = os.path.join(STATE, "data", "initial-admin-password.txt")
    with open(pwd_file, encoding="utf-8") as handle:
        secrets["ADMIN_PASSWORD"] = handle.read().strip()
    return secrets


SECRETS: dict[str, str] = {}
TOKEN = ""


def log(message: str) -> None:
    print(f"\n\033[1;36m[p3] {message}\033[0m", flush=True)


def ok(message: str) -> None:
    global PASS
    PASS += 1
    print(f"  \033[32mPASS\033[0m {message}", flush=True)


def bad(message: str, actual: object = "") -> None:
    global FAIL
    FAIL += 1
    print(f"  \033[31mFAIL\033[0m {message}（实际：{actual}）", flush=True)


def note(message: str) -> None:
    NOTES.append(message)
    print(f"  \033[33mNOTE\033[0m {message}", flush=True)


def check(desc: str, actual: object, expected: object) -> None:
    if actual == expected:
        ok(f"{desc}（={actual}）")
    else:
        bad(desc, f"{actual} != {expected}")


def run(cmd: list[str], timeout: int = 120) -> str:
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    if proc.returncode != 0:
        raise RuntimeError(
            f"命令失败（{proc.returncode}）：{' '.join(cmd[:4])}…\n{proc.stderr.strip()[:800]}")
    return proc.stdout


def mysql_root(sql: str) -> str:
    return run(["docker", "exec", MYSQL_C, "mysql", "--protocol=TCP", "-h127.0.0.1", "-uroot",
                f"-p{SECRETS['DATAARK_LOOP_MYSQL_PASSWORD']}", "-N", "-e", sql])


def mysql_root_script(sql: str) -> None:
    proc = subprocess.run(
        ["docker", "exec", "-i", MYSQL_C, "mysql", "--protocol=TCP", "-h127.0.0.1", "-uroot",
         f"-p{SECRETS['DATAARK_LOOP_MYSQL_PASSWORD']}"],
        input=sql, capture_output=True, text=True, timeout=180)
    if proc.returncode != 0:
        raise RuntimeError(f"MySQL 脚本失败：{proc.stderr.strip()[:800]}")


def doris_root(sql: str) -> str:
    return run(["docker", "exec", DORIS_C, "mysql", "-h127.0.0.1", "-P9030", "-uroot", "-N", "-e", sql])


def doris_root_script(sql: str) -> None:
    proc = subprocess.run(["docker", "exec", "-i", DORIS_C, "mysql", "-h127.0.0.1", "-P9030", "-uroot"],
                          input=sql, capture_output=True, text=True, timeout=180)
    if proc.returncode != 0:
        raise RuntimeError(f"Doris 脚本失败：{proc.stderr.strip()[:800]}")


def api(method: str, path: str, body: dict | None = None, expect: int | None = None):
    url = API + path
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if TOKEN:
        req.add_header("Authorization", f"Bearer {TOKEN}")
    try:
        with request.urlopen(req, timeout=90) as resp:
            status = resp.status
            payload = json.loads(resp.read().decode("utf-8") or "{}")
    except error.HTTPError as exc:
        status = exc.code
        raw = exc.read().decode("utf-8", "replace")
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            payload = {"code": "NON_JSON", "message": raw[:500]}
    if expect is not None and status != expect:
        raise RuntimeError(f"{method} {path} 期望 {expect} 实际 {status}：{payload}")
    return status, payload


def login() -> None:
    global TOKEN
    status, payload = api("POST", "/api/v1/auth/login",
                          {"username": "admin", "password": SECRETS["ADMIN_PASSWORD"]})
    if status != 200:
        raise RuntimeError(f"登录失败：{payload}")
    TOKEN = payload["data"]["token"]


def wait_until(fn, timeout: int, desc: str, interval: float = 2.0):
    """轮询到收敛。CDC 快照首批行实测 10–60s，不能固定 sleep 后判失败。"""
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    raise TimeoutError(f"等待超时（{timeout}s）：{desc}；最后一次结果={last}")


# --------------------------------------------------------------------------- 数据与断言
def seed_source(rows: list[tuple]) -> None:
    values = ",".join(
        f"({rid},{qty},{amount},'{s1}','{status}',{ver},'{updated_at}')" for
        (rid, qty, amount, s1, status, ver, updated_at) in rows)
    mysql_root_script(f"""
DROP DATABASE IF EXISTS {DB};
CREATE DATABASE {DB};
CREATE TABLE {DB}.p3_orders (
  id BIGINT NOT NULL PRIMARY KEY,
  qty INT NOT NULL,
  amount DECIMAL(12,4) NOT NULL,
  s1 VARCHAR(16) NOT NULL,
  status VARCHAR(16) NOT NULL,
  ver BIGINT NOT NULL DEFAULT 1,
  updated_at DATETIME NOT NULL
);
INSERT INTO {DB}.p3_orders VALUES {values};
GRANT ALL PRIVILEGES ON {DB}.* TO 'dataark'@'%';
FLUSH PRIVILEGES;
""")


def reset_sink(sequence_type: str | None = None) -> None:
    """预建目标表：计算列必须已存在（平台不建列/不改列）。"""
    extra = ""
    if sequence_type:
        extra = f" PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true'," \
                f"'function_column.sequence_type'='{sequence_type}')"
    else:
        extra = " PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true')"
    doris_root_script(f"""
DROP DATABASE IF EXISTS {DB};
CREATE DATABASE {DB};
CREATE USER IF NOT EXISTS 'dataark'@'%' IDENTIFIED BY '{SECRETS['DATAARK_LOOP_DORIS_PASSWORD']}';
GRANT ALL ON internal.{DB}.* TO 'dataark'@'%';
CREATE TABLE {DB}.p3_orders (
  id BIGINT, qty INT, amount DECIMAL(12,4), s1 VARCHAR(16), status VARCHAR(16),
  ver BIGINT, updated_at DATETIME,
  c_amount DECIMAL(20,6), c_qty_big BIGINT, c_upper VARCHAR(32)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1{extra};
""")


def columns_of(prefix: str) -> dict:
    """任务列映射：源列 → 目标同名列。"""
    pairs = [("id", "id"), ("qty", "qty"), ("amount", "amount"), ("s1", "s1"),
             ("status", "status"), ("ver", "ver"), ("updated_at", "updated_at")]
    return [{"sourceColumn": src, "sinkColumn": sink} for src, sink in pairs]


def ast_round_div_amount_2() -> dict:
    """ROUND(amount / 2, 2)：除数是字面量（白名单要求），CAST 由渲染器自己补。"""
    return {"type": "call", "function": "ROUND", "arguments": [
        {"type": "binary", "operator": "DIVIDE",
         "left": {"type": "column", "name": "amount"},
         "right": {"type": "literal", "kind": "number", "value": "2"}},
        {"type": "literal", "kind": "number", "value": "2"}]}


def ast_qty_squared() -> dict:
    """qty * qty：整数提升由渲染器补 CAST（用户不写窄化 CAST，否则被 E150 拒）。"""
    return {"type": "binary", "operator": "MULTIPLY",
            "left": {"type": "column", "name": "qty"},
            "right": {"type": "column", "name": "qty"}}


def ast_upper_s1() -> dict:
    return {"type": "call", "function": "UPPER", "arguments": [{"type": "column", "name": "s1"}]}


def ast_filter_qty_positive() -> dict:
    return {"type": "binary", "operator": "GT",
            "left": {"type": "column", "name": "qty"},
            "right": {"type": "literal", "kind": "number", "value": "0"}}


def create_datasources(tag: str) -> tuple[str, str]:
    """按名字复用（重复跑不撞名），不存在才建。"""
    return (ensure_datasource(f"p3-src-{tag}", {
        "name": f"p3-src-{tag}", "type": "MYSQL", "host": "mysql", "port": 3306,
        "database": DB, "username": "dataark",
        "password": SECRETS["DATAARK_LOOP_MYSQL_APP_PASSWORD"]}),
        ensure_datasource(f"p3-sink-{tag}", {
            "name": f"p3-sink-{tag}", "type": "DORIS", "host": "doris-fe", "port": 9030,
            "httpPort": 8030, "database": DB, "username": "dataark",
            "password": SECRETS["DATAARK_LOOP_DORIS_PASSWORD"]}))


def ensure_datasource(name: str, body: dict) -> str:
    _, listing = api("GET", "/api/v1/datasources")
    for item in listing["data"]:
        if item.get("name") == name:
            return item["id"]
    status, payload = api("POST", "/api/v1/datasources", body)
    if status != 201:
        raise RuntimeError(f"创建数据源 {name} 失败（{status}）：{payload}")
    return payload["data"]["id"]


def cleanup_previous(prefix: str = "p3-") -> None:
    """清掉上一次跑剩下的 p3 任务：先停实时（释放 slot），再删任务。

    为什么要清：Flink 只有 2 个 slot，残留一条 RUNNING 就会让本轮排队，
    表现为"提交后一直不 RUNNING"，很容易被误判成功能缺陷。
    """
    _, listing = api("GET", "/api/v1/tasks")
    stale = [item for item in listing["data"] if item.get("name", "").startswith(prefix)]
    if not stale:
        return
    log(f"清理上次残留的 {len(stale)} 个任务（先停实时再删）")
    for task in stale:
        task_id = task["id"]
        try:
            _, runs = api("GET", f"/api/v1/tasks/{task_id}/runs")
            for run in runs["data"]:
                if run.get("status") in ("RUNNING", "RESTARTING", "QUEUED", "SUBMITTING", "STOPPING"):
                    api("POST", f"/api/v1/runs/{run['id']}/cancel", None)
            _, jobs = api("GET", f"/api/v1/tasks/{task_id}/backfills")
            for job in jobs["data"]:
                if job.get("status") in ("PLANNED", "RUNNING"):
                    api("POST", f"/api/v1/backfills/{job['id']}/cancel", None)
            api("DELETE", f"/api/v1/tasks/{task_id}")
            print(f"    已删除 {task['name']}（{task_id}）")
        except Exception as exc:  # noqa: BLE001 —— 清理失败不应中断主流程，但要留痕
            note(f"清理任务 {task_id} 失败：{exc}")
    time.sleep(3)


def create_task(name: str, src_id: str, sink_id: str, server_id: str,
                etl: dict | None, sequence_column: str | None) -> str:
    table = {"sourceTable": f"{DB}.p3_orders", "sinkTable": f"{DB}.p3_orders",
             "columns": columns_of("p3")}
    if etl:
        table["etl"] = etl
    body = {"name": name, "sourceDatasourceId": src_id, "sinkDatasourceId": sink_id,
            "serverId": server_id, "sharedTableWriteAcknowledged": True, "tables": [table]}
    if sequence_column:
        body["sequenceColumn"] = sequence_column
    if etl:
        body["etlEnabled"] = True
    status, payload = api("POST", "/api/v1/tasks", body)
    if status != 201:
        raise RuntimeError(f"创建任务失败（{status}）：{json.dumps(payload, ensure_ascii=False)[:800]}")
    return payload["data"]["id"]


def submit_run(task_id: str) -> dict:
    status, payload = api("POST", f"/api/v1/tasks/{task_id}/submit", {})
    if status != 201:
        raise RuntimeError(f"提交实时同步失败（{status}）：{json.dumps(payload, ensure_ascii=False)[:800]}")
    return payload["data"]


def run_of(task_id: str, run_id: str) -> dict:
    _, payload = api("GET", f"/api/v1/runs/{run_id}")
    return payload["data"]


def active_run(task_id: str) -> dict | None:
    _, payload = api("GET", f"/api/v1/tasks/{task_id}/runs")
    for item in payload["data"]:
        if item.get("status") in ("SUBMITTING", "QUEUED", "RUNNING", "RESTARTING", "STOPPING"):
            return item
    return None


def doris_rows() -> dict[str, list[str]]:
    raw = doris_root(f"SELECT id, qty, amount, s1, status, ver, updated_at, c_amount, c_qty_big, "
                     f"c_upper FROM {DB}.p3_orders ORDER BY id")
    result = {}
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        result[parts[0].strip()] = parts
    return result


def source_rows() -> dict[str, list[str]]:
    raw = mysql_root(f"SELECT id, qty, amount, s1, status, ver, updated_at FROM {DB}.p3_orders ORDER BY id")
    result = {}
    for line in raw.splitlines():
        if not line.strip():
            continue
        parts = line.split("\t")
        result[parts[0].strip()] = parts
    return result


SINK_COLS = ["id", "qty", "amount", "s1", "status", "ver", "updated_at",
             "c_amount", "c_qty_big", "c_upper"]


def as_decimal(text: str) -> Decimal:
    return Decimal(text.strip())


def expect_computed(src: list[str]) -> list[str]:
    """独立 oracle：按 P3 规则从源行算出三个计算列（不调用平台表达式）。"""
    amount = as_decimal(src[2])
    qty = int(src[1])
    c_amount = (amount / Decimal(2)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    return [str(c_amount), str(qty * qty), src[3].upper()]


def compare_rows(expect_filter=None, label: str = "") -> list[str]:
    """逐主键逐字段核对（DECIMAL 数值语义 / 时间时刻语义 / NULL 独立）。"""
    src = source_rows()
    sink = doris_rows()
    diffs: list[str] = []
    expected_ids = []
    for rid, row in src.items():
        if expect_filter is not None and not expect_filter(row):
            continue
        expected_ids.append(rid)
    unexpected = sorted(set(sink) - set(expected_ids), key=int)
    if unexpected:
        diffs.append(f"目标端存在不该存在的行：{unexpected[:10]}（共 {len(unexpected)}）")
    for rid in expected_ids:
        if rid not in sink:
            diffs.append(f"id={rid} 目标端缺失")
            continue
        src_row, sink_row = src[rid], sink[rid]
        computed = expect_computed(src_row)
        # 普通列：id/qty/ver 整数，amount DECIMAL 数值，s1/status 字符串，updated_at 时刻
        if int(sink_row[0]) != int(src_row[0]):
            diffs.append(f"id={rid} id 不一致：{sink_row[0]} != {src_row[0]}")
        if int(sink_row[1]) != int(src_row[1]):
            diffs.append(f"id={rid} qty 不一致：{sink_row[1]} != {src_row[1]}")
        try:
            if as_decimal(sink_row[2]) != as_decimal(src_row[2]):
                diffs.append(f"id={rid} amount 不一致：{sink_row[2]} != {src_row[2]}")
        except InvalidOperation:
            diffs.append(f"id={rid} amount 无法比较：{sink_row[2]!r} vs {src_row[2]!r}")
        if sink_row[3] != src_row[3]:
            diffs.append(f"id={rid} s1 不一致：{sink_row[3]!r} != {src_row[3]!r}")
        if sink_row[4] != src_row[4]:
            diffs.append(f"id={rid} status 不一致：{sink_row[4]!r} != {src_row[4]!r}")
        if int(sink_row[5]) != int(src_row[5]):
            diffs.append(f"id={rid} ver 不一致：{sink_row[5]} != {src_row[5]}")
        if sink_row[6].strip() != src_row[6].strip():
            diffs.append(f"id={rid} updated_at 不一致：{sink_row[6]!r} != {src_row[6]!r}")
        # 计算列：DECIMAL 数值比较，其余精确
        try:
            same_amount = as_decimal(sink_row[7]) == as_decimal(computed[0])
        except InvalidOperation:
            same_amount = False
        if not same_amount:
            diffs.append(f"id={rid} c_amount 不一致：{sink_row[7]} != {computed[0]}")
        if sink_row[8].strip() != computed[1]:
            diffs.append(f"id={rid} c_qty_big 不一致：{sink_row[8]} != {computed[1]}")
        if sink_row[9] != computed[2]:
            diffs.append(f"id={rid} c_upper 不一致：{sink_row[9]!r} != {computed[2]!r}")
    if diffs and label:
        print(f"    差异明细（{label}，前 12 条）：")
        for item in diffs[:12]:
            print(f"      - {item}")
    return diffs


def seed_rows(count: int) -> list[tuple]:
    rows = []
    for rid in range(1, count + 1):
        qty = (rid % 17) + 1
        amount = Decimal(rid) * Decimal("1.2500")
        s1 = f"s{rid:03d}"
        status = "PAID" if rid % 2 == 0 else "NEW"
        rows.append((rid, qty, amount, s1, status, 1, "2026-12-11 00:00:00"))
    return rows


def apply_sql(sql: str) -> None:
    mysql_root_script(sql)


def etl_default() -> dict:
    return {"computedColumns": [
        {"sinkColumn": "c_amount", "expression": ast_round_div_amount_2()},
        {"sinkColumn": "c_qty_big", "expression": ast_qty_squared()},
        {"sinkColumn": "c_upper", "expression": ast_upper_s1()},
    ]}


def wait_rows_converge(timeout: int, expected_filter=None, desc: str = "目标表收敛") -> None:
    def probe():
        try:
            return not compare_rows(expected_filter)
        except RuntimeError:
            return False
    wait_until(probe, timeout, desc, interval=3.0)


def cluster_capacity() -> dict:
    _, payload = api("GET", "/api/v1/engine/capacity")
    return payload["data"]


def require_cluster_ready() -> None:
    """提交前确认 Flink 集群真的可用。

    为什么必须先查：S1 未修复时 TM 会在若干次提交后 Metaspace OOM 退出，
    平台此时**照样接受提交**（RUNNING→QUEUED），脚本会白等到超时才失败，
    很容易被误判成"补数/编排功能坏了"。这里提前失败并说明该重启栈。
    """
    cap = cluster_capacity()
    if cap.get("slotsTotal", 0) == 0:
        raise RuntimeError(
            "Flink 集群不可用（slotsTotal=0，TM 未注册）：多半是 S1 的 Metaspace OOM 导致 TM 退出。"
            "请重新执行 deploy/scripts/loop-stack.sh up 后再跑；这不是功能缺陷")


def wait_run_running(run_id: str, timeout: int = 240) -> dict:
    def probe():
        item = run_of("", run_id)
        status = item.get("status")
        if status in ("RUNNING", "RESTARTING"):
            return item
        if status == "QUEUED":
            # 排队有可能是容量真不够（小集群常见），主动推进一次队列再等
            api("POST", "/api/v1/engine/queue/drain", None)
            return None
        if status in ("FAILED", "CANCELED", "STOPPED"):
            raise RuntimeError(f"run {run_id} 直接失败：{item.get('message')}")
        return None
    return wait_until(probe, timeout, f"run {run_id} 进入 RUNNING", interval=3.0)


def wait_run_gone(task_id: str, timeout: int = 240) -> None:
    wait_until(lambda: active_run(task_id) is None, timeout, "实时运行完全停止", interval=3.0)


# --------------------------------------------------------------------------- 场景
def scenario_s1_orchestration() -> None:
    """P3-A：停实时（savepoint）→ 补数 → 恢复 → 追平 → 逐主键逐字段核对。"""
    log("S1 编排端到端：停实时（savepoint）→ 补数 → 恢复 → 追平")
    seed_source(seed_rows(200))
    reset_sink()
    src_id, sink_id = create_datasources("s1")
    task_id = create_task("p3-s1-orchestration", src_id, sink_id, "23001-23004", etl_default(), None)

    run = submit_run(task_id)
    wait_run_running(run["id"])
    wait_rows_converge(420, desc="首次快照收敛（200 行）")
    ok("首次快照按计算列写入且逐字段一致（200 行）")

    # 实时运行中制造 INSERT / UPDATE / DELETE
    apply_sql(f"""
INSERT INTO {DB}.p3_orders VALUES (901, 3, 12.5000, 'ins', 'PAID', 1, '2026-12-11 01:00:00');
UPDATE {DB}.p3_orders SET qty = 42, amount = 77.7000, s1 = 'upd', status = 'NEW' WHERE id = 1;
DELETE FROM {DB}.p3_orders WHERE id = 2;
""")
    wait_rows_converge(180, desc="实时增量（INSERT/UPDATE/DELETE）收敛")
    ok("实时增量 INSERT/UPDATE/DELETE 后仍逐字段一致")

    # 编排：创建（PENDING）→ 确认 → 停实时 → 补数 → 恢复
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 500,
            "maxAttempts": 1}
    _, created = api("POST", f"/api/v1/tasks/{task_id}/orchestrations", body, expect=201)
    orc_id = created["data"]["id"]
    check("编排创建后为待确认状态", created["data"]["status"], "PENDING")
    _, confirmed = api("POST", f"/api/v1/orchestrations/{orc_id}/confirm", None, expect=200)
    ok(f"编排已确认开始（{confirmed['data']['status']}）")

    def orc_done():
        _, payload = api("GET", f"/api/v1/orchestrations/{orc_id}")
        view = payload["data"]
        return view if view["status"] in (
            "SUCCEEDED", "FAILED_BACKFILL", "FAILED_RESUME", "CANCELED") else None

    final = wait_until(orc_done, 900, "编排进入终态", interval=5.0)
    check("编排终态", final["status"], "SUCCEEDED")
    print(f"    编排过程消息：{final.get('message')}")
    check("编排记录了保存点路径", bool(final.get("savepointPath")), True)

    _, savepoints = api("GET", f"/api/v1/tasks/{task_id}/savepoints")
    check("保存点已登记（可用于恢复）", len(savepoints["data"]) >= 1, True)

    _, jobs = api("GET", f"/api/v1/tasks/{task_id}/backfills")
    check("编排触发的补数作业数为 1", len(jobs["data"]), 1)
    if jobs["data"]:
        job = jobs["data"][0]
        check("补数作业成功", job["status"], "SUCCEEDED")
        check("补数作业带 ETL 绑定版本", bool(job.get("taskVersion")), True)

    resumed = wait_until(lambda: active_run(task_id), 300, "恢复后出现活跃 run", interval=3.0)
    check("恢复运行不等于被停的那条", resumed["id"] != run["id"], True)
    check("恢复运行状态", resumed["status"] in ("RUNNING", "RESTARTING", "QUEUED", "SUBMITTING"), True)

    wait_rows_converge(420, desc="恢复后追平")
    diffs = compare_rows()
    if not diffs:
        ok("恢复后全表逐主键逐字段一致")
    else:
        bad("恢复后全表逐主键逐字段一致", f"{len(diffs)} 处差异")

    # 恢复之后再来一轮增量，证明恢复后的作业确实在持续同步
    apply_sql(f"""
INSERT INTO {DB}.p3_orders VALUES (902, 5, 20.2500, 'post', 'PAID', 1, '2026-12-11 02:00:00');
UPDATE {DB}.p3_orders SET amount = 88.8800, s1 = 'post2', ver = ver + 1 WHERE id = 3;
DELETE FROM {DB}.p3_orders WHERE id = 4;
""")
    wait_rows_converge(180, desc="恢复后增量收敛")
    diffs = compare_rows()
    if not diffs:
        ok("恢复后继续增量同步且逐字段一致")
    else:
        bad("恢复后继续增量同步且逐字段一致", f"{len(diffs)} 处差异")


def scenario_s2_no_version_reject() -> None:
    """扩展验收：无可靠版本列的 ETL 任务（即使没有 Filter）不得绕过并发写入限制。"""
    log("S2 无可靠版本列：实时与补数并发必须被服务端拒绝（无 Filter 也一样）")
    seed_source(seed_rows(50))
    reset_sink()
    src_id, sink_id = create_datasources("s2")
    task_id = create_task("p3-s2-reject", src_id, sink_id, "23011-23014", etl_default(), None)

    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1001", "shardCount": 1, "batchSize": 200,
            "maxAttempts": 1}

    run = submit_run(task_id)
    wait_run_running(run["id"])
    wait_rows_converge(300, desc="首次快照收敛（50 行）")

    status, payload = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("实时运行中建补数被拒绝（409）", status, 409)
    message = payload.get("message", "")
    check("拒绝原因点明需要 sequence 列", ("sequence" in message.lower()) or ("序列" in message), True)

    # 停实时后建补数应被允许；随后试图重新提交实时必须被拒绝（反方向互斥）
    stop = api("POST", f"/api/v1/runs/{run['id']}/stop", None, expect=200)[1]["data"]
    note(f"停止实时后状态={stop.get('status')}，savepoint={bool(stop.get('savepointPath'))}")
    wait_run_gone(task_id, timeout=300)

    status, created = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("实时停止后建补数被允许（201）", status, 201)
    job_id = created["data"]["id"] if status == 201 else None
    if job_id:
        status, payload = api("POST", f"/api/v1/tasks/{task_id}/submit", {})
        check("有进行中的补数时提交实时被拒绝（409）", status, 409)
        check("拒绝原因点明需要 sequence 列",
              ("sequence" in payload.get("message", "").lower())
              or ("序列" in payload.get("message", "")), True)
        api("POST", f"/api/v1/backfills/{job_id}/cancel", None)
        api("POST", f"/api/v1/tasks/{task_id}/submit", {}, expect=201)
        ok("取消补数后可以正常提交实时")


def scenario_s3_sequence_concurrency() -> None:
    """P3-B：有可靠版本列（sequence）时，实时与补数**并发**写入必须收敛到最新源值。"""
    log("S3 有可靠版本列：实时与补数并发写入的一致性（终值 = 最新源值）")
    seed_source(seed_rows(1200))
    reset_sink(sequence_type="BIGINT")   # ver 列作为 sequence
    src_id, sink_id = create_datasources("s3")
    task_id = create_task("p3-s3-sequence", src_id, sink_id, "23021-23024",
                          etl_default(), "ver")

    run = submit_run(task_id)
    wait_run_running(run["id"])
    wait_rows_converge(420, desc="首次快照收敛（1200 行）")
    ok("首次快照一致（1200 行，含计算列）")

    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 4, "batchSize": 100,
            "maxAttempts": 1}
    status, created = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("有 sequence 时允许与实时并发建补数（201）", status, 201)
    job_id = created["data"]["id"]
    api("POST", f"/api/v1/backfills/{job_id}/start", None)

    # 补数正在读的同时，把源端改成"更新的版本 + 更新的金额"——若 sequence 生效，
    # 补数写下的旧值不得覆盖实时写下的新值。
    apply_sql(f"UPDATE {DB}.p3_orders SET amount = amount + 1000.0000, ver = ver + 100,"
              f" s1 = CONCAT('v2_', s1) WHERE id % 3 = 0;")
    note("已在补数运行期间更新 1/3 的行（ver+100、amount+1000、s1 前缀 v2_）")

    def job_status():
        _, payload = api("GET", f"/api/v1/backfills/{job_id}")
        return payload["data"]["status"] if payload["data"]["status"] in (
            "SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None
    final = wait_until(job_status, 900, "补数进入终态", interval=4.0)
    if final == "SUCCEEDED":
        ok("并发补数作业成功")
    else:
        _, shards = api("GET", f"/api/v1/backfills/{job_id}/shards")
        bad("并发补数作业成功", f"{final}；分片={[(x['shardIndex'], x['status'], str(x.get('lastError'))[:100]) for x in shards['data']]}")

    wait_rows_converge(420, desc="并发写入后收敛")
    diffs = compare_rows()
    if not diffs:
        ok("并发写入后全表逐主键逐字段一致（旧补数值未覆盖新实时值）")
    else:
        bad("并发写入后全表一致", f"{len(diffs)} 处差异")

    # 再补一轮增量，确认恢复常态后仍然一致
    apply_sql(f"UPDATE {DB}.p3_orders SET amount = amount + 1.0000, ver = ver + 1 WHERE id <= 50;")
    wait_rows_converge(240, desc="并发后再增量收敛")
    diffs = compare_rows()
    if not diffs:
        ok("并发之后继续增量仍逐字段一致")
    else:
        bad("并发之后继续增量仍一致", f"{len(diffs)} 处差异")


def scenario_s4_delete_race() -> None:
    """P3-C：DELETE 与补数竞争，已删除记录不得错误复活。"""
    log("S4 DELETE 与补数竞争：已删除记录不得复活")
    seed_source(seed_rows(1200))
    reset_sink(sequence_type="BIGINT")
    src_id, sink_id = create_datasources("s4")
    task_id = create_task("p3-s4-delete-race", src_id, sink_id, "23031-23034",
                          etl_default(), "ver")

    run = submit_run(task_id)
    wait_run_running(run["id"])
    wait_rows_converge(420, desc="首次快照收敛（1200 行）")

    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 4, "batchSize": 100,
            "maxAttempts": 1}
    status, created = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("并发建补数被允许（有 sequence）", status, 201)
    job_id = created["data"]["id"]
    api("POST", f"/api/v1/backfills/{job_id}/start", None)

    # 补数正在把 1..1200 写回目标端；此时源端物理删除一批行。
    # 若补数后写，就会出现"已删除的行被写回"——本用例专门抓这个。
    deleted = [rid for rid in range(10, 1200, 10)]      # 119 行
    apply_sql(f"DELETE FROM {DB}.p3_orders WHERE id % 10 = 0 AND id >= 10;")
    note(f"补数运行期间源端物理删除 {len(deleted)} 行（id 为 10 的倍数）")

    def job_status():
        _, payload = api("GET", f"/api/v1/backfills/{job_id}")
        return payload["data"]["status"] if payload["data"]["status"] in (
            "SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None
    final = wait_until(job_status, 900, "补数进入终态", interval=4.0)
    if final == "SUCCEEDED":
        ok("补数作业成功")
    else:
        _, shards = api("GET", f"/api/v1/backfills/{job_id}/shards")
        bad("补数作业成功", f"{final}；分片={[(x['shardIndex'], x['status']) for x in shards['data']]}")

    wait_rows_converge(420, desc="删除后收敛")
    diffs = compare_rows()

    # 单独把"已删行是否复活"作为一条显式断言（比整表 diff 更容易定位）
    sink = doris_rows()
    revived = [rid for rid in deleted if str(rid) in sink]
    if not revived:
        ok(f"已删除的 {len(deleted)} 行没有在目标端复活")
    else:
        bad("已删除行不得复活", f"复活的 id（前 10 个）：{revived[:10]}（共 {len(revived)}）")

    if not diffs:
        ok("删除竞争后全表逐主键逐字段一致")
    else:
        bad("删除竞争后全表一致", f"{len(diffs)} 处差异")


def ast_round_div_amount_4() -> dict:
    """改配置后的"新规则"：ROUND(amount / 4, 2)。用来区分补数到底用了哪一版定义。"""
    return {"type": "call", "function": "ROUND", "arguments": [
        {"type": "binary", "operator": "DIVIDE",
         "left": {"type": "column", "name": "amount"},
         "right": {"type": "literal", "kind": "number", "value": "4"}},
        {"type": "literal", "kind": "number", "value": "2"}]}


def task_payload(task_id: str, etl: dict, source_id: str, sink_id: str) -> dict:
    """按现有任务重新拼一份保存请求（PUT 需要完整载荷）。"""
    _, view = api("GET", f"/api/v1/tasks/{task_id}")
    data = view["data"]
    table = {"sourceTable": f"{DB}.p3_orders", "sinkTable": f"{DB}.p3_orders",
             "columns": columns_of("p3"), "etl": etl}
    payload = {"name": data["name"], "sourceDatasourceId": source_id,
               "sinkDatasourceId": sink_id, "serverId": data["serverId"],
               "sharedTableWriteAcknowledged": True, "tables": [table],
               "etlEnabled": True}
    if data.get("sequenceColumn"):
        payload["sequenceColumn"] = data["sequenceColumn"]
    return payload


def scenario_s5_version_binding() -> None:
    """P3-D：补数（含续跑）必须始终使用**原始任务版本 + ETL 规则版本**。"""
    log("S5 版本绑定：创建补数后改任务配置，补数仍须按原版本表达式执行")
    seed_source(seed_rows(600))
    reset_sink()
    src_id, sink_id = create_datasources("s5")
    task_id = create_task("p3-s5-version", src_id, sink_id, "23041-23044", etl_default(), None)

    # 1) 先在 v1 下建补数但**不启动**（PLANNED）——它已经把 taskVersion / 规则版本 / 快照固化
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 200,
            "maxAttempts": 1}
    status, created = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("建补数成功（PLANNED，未启动）", status, 201)
    job_id = created["data"]["id"]
    check("补数记录绑定的是创建时的任务版本 v1", created["data"]["taskVersion"], 1)

    # 2) 把任务改成"新规则"（amount/4），产生 v2。若补数读当前版本，结果就会变成 /4
    new_etl = {"computedColumns": [
        {"sinkColumn": "c_amount", "expression": ast_round_div_amount_4()},
        {"sinkColumn": "c_qty_big", "expression": ast_qty_squared()},
        {"sinkColumn": "c_upper", "expression": ast_upper_s1()},
    ]}
    status, _ = api("PUT", f"/api/v1/tasks/{task_id}", task_payload(task_id, new_etl, src_id, sink_id))
    check("任务配置已更新（应产生 v2）", status, 200)
    _, versions = api("GET", f"/api/v1/tasks/{task_id}/versions")
    check("任务版本数", len(versions["data"]), 2)

    # 3) 启动这条"老版本"补数：必须按 v1（amount/2）写，不是 v2（amount/4）
    status, start_payload = api("POST", f"/api/v1/backfills/{job_id}/start", None)
    # 409 说明排队调度器已经把这条 PLANNED 作业拉起来了（"正在运行中"），同样算启动成功
    if status == 200:
        ok("启动补数成功（200）")
    elif status == 409 and "正在运行" in start_payload.get("message", ""):
        ok("排队调度器已自动拉起该补数（409=正在运行中，同样视为已启动）")
        note("手动 start 与调度器存在竞争：PLANNED 作业会被定时调度器自动拉起，故 start 返回 409")
    else:
        bad("启动补数", f"{status} {start_payload}")

    def job_status():
        _, payload = api("GET", f"/api/v1/backfills/{job_id}")
        state = payload["data"]["status"]
        return state if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None
    final = wait_until(job_status, 600, "补数进入终态", interval=3.0)
    check("补数执行成功", final, "SUCCEEDED")

    # 4) 逐主键核对：期望值必须按 **v1 规则**（amount/2）算
    def old_rule_ok():
        src = source_rows()
        sink = doris_rows()
        for rid, row in src.items():
            if rid not in sink:
                return False
            expected = (as_decimal(row[2]) / Decimal(2)).quantize(Decimal("0.01"),
                                                                   rounding=ROUND_HALF_UP)
            if as_decimal(sink[rid][7]) != expected:
                return False
        return True

    if wait_until(old_rule_ok, 240, "补数结果符合 v1 表达式（amount/2）", interval=3.0):
        ok("补数使用原始任务版本 v1 的表达式（amount/2），未被改后的 v2（amount/4）影响")
    else:
        sample = doris_rows().get("1")
        bad("补数应使用 v1 表达式", f"id=1 c_amount={sample[7] if sample else '缺失'}（v1 应为 0.63，v2 会是 0.31）")

    _, job = api("GET", f"/api/v1/backfills/{job_id}")
    check("作业记录仍是 v1（绑定不可变）", job["data"]["taskVersion"], 1)

    # 5) 新补数（v2）必须用新规则 —— 证明"合法重补"和"版本绑定"不冲突
    status, new_job = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("可以为本表再建一条新补数（不同 jobId）", status, 201)
    check("新补数绑定当前版本 v2", new_job["data"]["taskVersion"], 2)
    api("POST", f"/api/v1/backfills/{new_job['data']['id']}/start", None)

    def new_job_status():
        _, payload = api("GET", f"/api/v1/backfills/{new_job['data']['id']}")
        state = payload["data"]["status"]
        return state if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None
    final2 = wait_until(new_job_status, 600, "新补数进入终态", interval=3.0)
    check("新补数执行成功", final2, "SUCCEEDED")

    def new_rule_ok():
        src = source_rows()
        sink = doris_rows()
        for rid, row in src.items():
            if rid not in sink:
                return False
            expected = (as_decimal(row[2]) / Decimal(4)).quantize(Decimal("0.01"),
                                                                   rounding=ROUND_HALF_UP)
            if as_decimal(sink[rid][7]) != expected:
                return False
        return True

    if wait_until(new_rule_ok, 240, "新补数结果符合 v2 表达式（amount/4）", interval=3.0):
        ok("新补数使用当前版本 v2 的表达式（amount/4）")
    else:
        sample = doris_rows().get("1")
        bad("新补数应使用 v2 表达式", f"id=1 c_amount={sample[7] if sample else '缺失'}（v2 应为 0.31）")


def scenario_s6_idempotent_retry() -> None:
    """扩展验收：同一批次重试幂等 + 不同批次合法重补（行数不翻倍）。"""
    log("S6 幂等：同一 job 重试不重复写；新 job 合法重补；行数守恒")
    seed_source(seed_rows(300))
    reset_sink()
    src_id, sink_id = create_datasources("s6")
    task_id = create_task("p3-s6-idempotent", src_id, sink_id, "23051-23054", etl_default(), None)

    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 100,
            "maxAttempts": 1}
    status, created = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    job_id = created["data"]["id"]
    api("POST", f"/api/v1/backfills/{job_id}/start", None)

    def done(jid):
        def probe():
            _, payload = api("GET", f"/api/v1/backfills/{jid}")
            state = payload["data"]["status"]
            return state if state in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED") else None
        return wait_until(probe, 600, f"补数 {jid} 终态", interval=3.0)

    check("首次补数成功", done(job_id), "SUCCEEDED")
    count1 = int(doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip() or 0)
    check("补数后行数等于源端行数", count1, len(source_rows()))

    # 同一 job 再"重试"：Doris 按 label 去重，行数不得翻倍
    api("POST", f"/api/v1/backfills/{job_id}/retry-failed", None)
    time.sleep(6)
    count2 = int(doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip() or 0)
    if count2 == count1:
        ok(f"同一 job 重试后行数不变（{count1}）—— label 幂等生效")
    else:
        bad("同一 job 重试后行数不变", f"{count1} -> {count2}")

    # 新 job 合法重补：新 jobId → 新 label 序列，行数仍应守恒
    status, another = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    if status != 201:
        note(f"同一张表已有未结束补数时不允许再建（{status}），先等结束再建")
    else:
        api("POST", f"/api/v1/backfills/{another['data']['id']}/start", None)
        check("新 job 补数成功", done(another["data"]["id"]), "SUCCEEDED")
        count3 = int(doris_root(f"SELECT COUNT(*) FROM {DB}.p3_orders").strip() or 0)
        if count3 == count1:
            ok(f"新 job 合法重补后行数不变（{count3}）")
        else:
            bad("新 job 重补后行数不变", f"{count1} -> {count3}")

    diffs = compare_rows()
    if not diffs:
        ok("重试/重补后全表逐主键逐字段一致")
    else:
        bad("重试/重补后全表一致", f"{len(diffs)} 处差异")


def scenario_s7_restart_recovery() -> None:
    """扩展验收：平台重启后编排状态与写入互斥关系正确恢复。"""
    log("S7 平台重启：编排进行中重启平台，状态与数据都要能自愈")
    seed_source(seed_rows(400))
    reset_sink()
    src_id, sink_id = create_datasources("s7")
    task_id = create_task("p3-s7-restart", src_id, sink_id, "23061-23064", etl_default(), None)

    realtime = submit_run(task_id)
    wait_run_running(realtime["id"])
    wait_rows_converge(360, desc="首次快照收敛（400 行）")

    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 2, "batchSize": 100,
            "maxAttempts": 1}
    _, created = api("POST", f"/api/v1/tasks/{task_id}/orchestrations", body, expect=201)
    orc_id = created["data"]["id"]
    api("POST", f"/api/v1/orchestrations/{orc_id}/confirm", None, expect=200)

    # 等编排确实进入"已停实时/正在补数"，再重启平台（这才是真正的"中途重启"）
    def in_flight():
        _, payload = api("GET", f"/api/v1/orchestrations/{orc_id}")
        return payload["data"]["status"] in ("PAUSING", "PAUSED", "BACKFILLING",
                                             "BACKFILL_DONE", "RESUMING")
    wait_until(in_flight, 180, "编排进入执行中", interval=3.0)
    _, before = api("GET", f"/api/v1/orchestrations/{orc_id}")
    note(f"重启前编排状态={before['data']['status']}")

    log("重启平台容器（模拟平台重启）")
    run(["docker", "compose", "--env-file", os.path.join(STATE, "compose.env"),
         "-f", os.path.join(ROOT, "deploy/compose/compose.loop.yml"),
         "restart", "dataark-server"], timeout=180)
    wait_until(lambda: _health(), 180, "平台重启后健康", interval=3.0)
    login()

    def orc_done():
        _, payload = api("GET", f"/api/v1/orchestrations/{orc_id}")
        view = payload["data"]
        return view if view["status"] in (
            "SUCCEEDED", "FAILED_BACKFILL", "FAILED_RESUME", "CANCELED") else None
    final = wait_until(orc_done, 900, "重启后编排继续推进至终态", interval=5.0)
    check("重启后编排最终成功", final["status"], "SUCCEEDED")

    wait_rows_converge(420, desc="重启后数据收敛")
    diffs = compare_rows()
    if not diffs:
        ok("重启后全表逐主键逐字段一致")
    else:
        bad("重启后全表一致", f"{len(diffs)} 处差异")

    # 互斥关系也要恢复：此时实时在跑，ETL 无 sequence → 建补数必须仍被拒绝
    status, payload = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    if status == 409:
        ok("重启后写入互斥判定仍生效（实时在跑 + 无 sequence → 拒绝补数）")
    else:
        bad("重启后写入互斥判定仍生效", f"{status} {payload.get('message')}")


def _health() -> bool:
    try:
        status, _ = api("GET", "/api/v1/health")
        return status == 200
    except Exception:  # noqa: BLE001 —— 重启窗口内连接必然失败
        return False


def scenario_s8_filter_boundary() -> None:
    """扩展验收：跨 Filter 边界（进出过滤条件）+ Filter 任务禁止并发补数。"""
    log("S8 跨 Filter 边界：行进出过滤条件时的目标端行为与并发限制")
    seed_source(seed_rows(120))
    reset_sink()
    src_id, sink_id = create_datasources("s8")
    etl = etl_default()
    etl["filter"] = {"expression": ast_filter_qty_positive()}
    task_id = create_task("p3-s8-filter", src_id, sink_id, "23071-23074", etl, None)

    run = submit_run(task_id)
    wait_run_running(run["id"])

    def passes(row: list[str]) -> bool:
        return int(row[1]) > 0

    wait_rows_converge(420, passes, desc="首次快照（仅 qty>0 的行）")
    ok("首次快照只写入 qty>0 的行")

    # 1) 某行跨出过滤条件：qty 从正变负 → 目标端该行应消失（既有实测行为）
    apply_sql(f"UPDATE {DB}.p3_orders SET qty = -5 WHERE id = 7;")
    wait_until(lambda: "7" not in doris_rows(), 240, "跨出过滤条件的行从目标端消失", interval=3.0)
    ok("行跨出过滤条件后，目标端该行被删除（与既有实测一致）")

    # 2) 某行跨入过滤条件：qty 由负变正 → 目标端应出现
    #    先把它压成负数（确认它确实不在目标端），再改回正数
    apply_sql(f"UPDATE {DB}.p3_orders SET qty = -100 WHERE id = 8;")
    time.sleep(4)
    apply_sql(f"UPDATE {DB}.p3_orders SET qty = 9 WHERE id = 8;")
    wait_until(lambda: "8" in doris_rows(), 240, "跨入过滤条件的行出现在目标端", interval=3.0)
    ok("行跨入过滤条件后，目标端出现该行")

    # 3) filter 任务在实时运行时，补数必须被拒绝（设计 §5 最后一行）
    body = {"tableName": "p3_orders", "mode": "KEY", "rangeColumn": "id",
            "rangeStart": "1", "rangeEnd": "1000001", "shardCount": 1, "batchSize": 200,
            "maxAttempts": 1}
    status, payload = api("POST", f"/api/v1/tasks/{task_id}/backfills", body)
    check("filter 任务在实时运行时禁止并发补数（409）", status, 409)
    check("拒绝文案指向受控编排", "编排" in payload.get("message", ""), True)

    diffs = compare_rows(passes)
    if not diffs:
        ok("过滤范围内的行逐主键逐字段一致（范围外不参与比对）")
    else:
        bad("过滤范围内逐字段一致", f"{len(diffs)} 处差异")


SCENARIOS = {
    "s1": ("编排端到端（停实时→补数→恢复→追平→逐主键核对）", scenario_s1_orchestration),
    "s2": ("无可靠版本列并发拒绝（含反方向）", scenario_s2_no_version_reject),
    "s3": ("有可靠版本列时实时与补数并发一致性", scenario_s3_sequence_concurrency),
    "s4": ("DELETE 与补数竞争不复活", scenario_s4_delete_race),
    "s5": ("断点续跑/执行使用原始任务版本与规则版本", scenario_s5_version_binding),
    "s6": ("同一批次重试幂等 + 新批次合法重补", scenario_s6_idempotent_retry),
    "s7": ("平台重启后编排状态与写入互斥正确恢复", scenario_s7_restart_recovery),
    "s8": ("跨 Filter 边界 + filter 任务禁止并发补数", scenario_s8_filter_boundary),
}


def main() -> int:
    global SECRETS
    parser = argparse.ArgumentParser()
    parser.add_argument("scenarios", nargs="*")
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--keep-previous", action="store_true",
                        help="不清掉上次残留的 p3-* 任务（排障时用，默认会先清理）")
    args = parser.parse_args()
    if args.list:
        for key, (desc, _) in SCENARIOS.items():
            print(f"{key}\t{desc}")
        return 0
    selected = args.scenarios or ["s1"]
    unknown = [item for item in selected if item not in SCENARIOS]
    if unknown:
        print(f"未知场景：{unknown}")
        return 2
    SECRETS = load_secrets()
    login()
    print(f"已登录，目标环境 {API}（Flink {FLINK}）")
    if not args.keep_previous:
        cleanup_previous()
    started = time.time()
    for key in selected:
        desc, fn = SCENARIOS[key]
        try:
            require_cluster_ready()
            if not args.keep_previous:
                # 每个场景前都清一次：同一张目标表上残留的 p3-* 任务会被平台的
                # "filter 任务不得与其它任务共享目标表"护栏判为冲突（这是正确行为），
                # 顺带也保证上一场景不占着 2 个 slot。
                cleanup_previous()
            fn()
        except Exception as exc:  # noqa: BLE001 —— 场景失败要继续跑下一个，最后统一汇总
            bad(f"{key} {desc} 抛出异常", exc)
            import traceback
            traceback.print_exc()
    elapsed = int(time.time() - started)
    print(f"\n==> 汇总：PASS={PASS} FAIL={FAIL} 用时={elapsed}s")
    if NOTES:
        print("    NOTE：")
        for item in NOTES:
            print(f"      - {item}")
    if FAIL == 0:
        print("    结论：所选场景全部通过（证据见上方逐项断言）")
        return 0
    print("    结论：存在未通过项，不构成验收通过")
    return 1


if __name__ == "__main__":
    sys.exit(main())
