#!/usr/bin/env python3
"""R3-R06 补充真机断言：治理、预览/提交一致性、checkpoint 保留、停止超时、失败收敛。

由 run.sh 在 t03 主断言之后以 E2E_R06_EXTRA=1 调用；复用同一隔离平台、源表和数据源。
只依赖 Python 标准库；口令只经环境参数传入，不写入仓库或输出。真实提交 SQL 仅用于
脱敏后逐字比对，不打印原文；比对后立即删除捕获文件。
"""

import argparse
import difflib
import hashlib
import json
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--api", required=True)
    parser.add_argument("--admin-user", required=True)
    parser.add_argument("--admin-password", required=True)
    parser.add_argument("--platform-container", required=True)
    parser.add_argument("--mysql-container", required=True)
    parser.add_argument("--doris-container", required=True)
    parser.add_argument("--mysql-db-user", required=True)
    parser.add_argument("--mysql-db-password", required=True)
    parser.add_argument("--doris-db-user", required=True)
    parser.add_argument("--doris-db-password", required=True)
    parser.add_argument("--mysql-host-for-platform", required=True)
    parser.add_argument("--mysql-port-for-platform", type=int, default=3306)
    parser.add_argument("--doris-host-for-platform", required=True)
    parser.add_argument("--doris-port-for-platform", type=int, default=9030)
    parser.add_argument("--doris-http-port-for-platform", type=int, default=8030)
    parser.add_argument("--database", default="t03_flink_sql")
    parser.add_argument("--orders-table", default="t03_orders")
    parser.add_argument("--customers-table", default="t03_customers")
    parser.add_argument("--sink-table", default="t03_order_wide")
    parser.add_argument("--wait-seconds", type=int, default=900)
    args = parser.parse_args()

    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except ValueError:
                pass

    db, orders, customers = args.database, args.orders_table, args.customers_table
    sql_text = (
        f"SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, "
        f"o.amount, o.status FROM {orders} o INNER JOIN {customers} c "
        f"ON o.customer_id = c.id"
    )
    state = {"token": None, "failures": []}

    def check(name, condition, detail=""):
        if condition:
            print(f"  PASS {name}", flush=True)
        else:
            print(f"  FAIL {name}  {detail}", flush=True)
            state["failures"].append(f"{name} {detail}")
        return condition

    def api(method, path, payload=None, timeout=600):
        data = json.dumps(payload).encode() if payload is not None else None
        headers = {"Accept": "application/json"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        if state["token"]:
            headers["Authorization"] = "Bearer " + state["token"]
        request = urllib.request.Request(args.api + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, json.loads(response.read() or b"{}")
        except urllib.error.HTTPError as error:
            return error.code, json.loads(error.read() or b"{}")

    def subprocess_sql(container, shell, statement):
        result = subprocess.run(
            ["docker", "exec", "-i", container, "sh", "-c", shell, "sh", statement],
            capture_output=True, text=True, encoding="utf-8", timeout=120)
        if result.returncode != 0:
            raise RuntimeError(result.stderr.strip()[:300])
        return result.stdout.strip()

    def mysql(statement):
        return subprocess_sql(
            args.mysql_container,
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=TCP -h127.0.0.1 -uroot -N -e "$1"',
            statement)

    def doris(statement):
        return subprocess_sql(
            args.doris_container,
            'exec mysql -h127.0.0.1 -P9030 -uroot -N -e "$1"',
            statement)

    def platform_sh(command, timeout=60):
        result = subprocess.run(
            ["docker", "exec", args.platform_container, "sh", "-c", command],
            capture_output=True, text=True, encoding="utf-8", timeout=timeout)
        if result.returncode != 0:
            raise RuntimeError((result.stderr or result.stdout).strip()[:300])
        return result.stdout.strip()

    def poll(fn, want, timeout=None, interval=3):
        deadline = time.time() + (timeout or args.wait_seconds)
        last = None
        while time.time() < deadline:
            try:
                last = fn()
            except Exception as error:  # noqa: BLE001
                last = f"err:{error}"
            if want(last):
                return last
            time.sleep(interval)
        return last

    def finish():
        if state["failures"]:
            print(f"FAILED（{len(state['failures'])} 项）", flush=True)
            for failure in state["failures"]:
                print(f"  - {failure}", flush=True)
            return 1
        print("ALL PASSED", flush=True)
        return 0

    def get_run(run_id):
        _, response = api("GET", f"/flink-sql/runs/{run_id}", timeout=60)
        return response.get("data") or {}

    def cluster_row(cluster_id):
        _, response = api("GET", "/engine/clusters", timeout=60)
        data = response.get("data") or {}
        for row in data.get("instances") or []:
            if row.get("id") == cluster_id:
                return row
        return None

    def get_task(task_id):
        _, response = api("GET", f"/flink-sql/tasks/{task_id}", timeout=60)
        return response.get("data") or {}

    def redact(sql):
        for secret in (args.mysql_db_password, args.doris_db_password):
            if secret:
                sql = sql.replace(secret, "******")
        return re.sub(r"('password'\s*=\s*')([^']*)(')", r"\1******\3", sql)

    def normalize_runtime(sql):
        normalized = redact(sql)
        normalized = re.sub(r"SET 'pipeline\.name' = '[^']*';",
                            "SET 'pipeline.name' = '<runtime>';", normalized)
        normalized = re.sub(r"('sink\.label-prefix'\s*=\s*')[^']*(')",
                            r"\1<runtime>\2", normalized)
        return normalized.strip()

    def create_flink_task(name, sink_table):
        return api("POST", "/flink-sql/tasks", {
            "name": name, "description": "R3-R06 补充真机",
            "sourceDatasourceId": source_ds, "leftTable": orders,
            "rightTable": customers, "sinkDatasourceId": sink_ds,
            "sinkTable": sink_table, "sqlText": sql_text})

    def start_run(task_id, label):
        code, body = api("POST", f"/flink-sql/tasks/{task_id}/runs", timeout=600)
        run = body.get("data") or {}
        run_id = run.get("id")
        if not check(f"{label}：启动运行（201）", code == 201 and bool(run_id),
                     f"{code} {str(body)[:500]}"):
            return None
        return run_id

    def wait_running(run_id, label):
        run = poll(lambda: get_run(run_id),
                   lambda value: isinstance(value, dict)
                   and value.get("status") in ("RUNNING", "FAILED", "CANCELED", "STOPPED", "FINISHED"),
                   timeout=300)
        if not check(f"{label}：运行进入 RUNNING", isinstance(run, dict)
                     and run.get("status") == "RUNNING" and bool(run.get("jobId")),
                     str(run)[:600]):
            return None
        cluster_id = run.get("clusterId")
        cluster = poll(lambda: cluster_row(cluster_id),
                       lambda value: isinstance(value, dict)
                       and value.get("status") == "RUNNING"
                       and isinstance(value.get("jmPid"), int) and value.get("jmPid") > 0,
                       timeout=120)
        if not check(f"{label}：专属集群 RUNNING", isinstance(cluster, dict)
                     and cluster.get("status") == "RUNNING", str(cluster)[:400]):
            return None
        return run

    def no_flink_jvm(label):
        output = platform_sh(
            "ps -eo args | grep -E 'org.apache.flink.(rpc|runtime|table.client.SqlClient)' "
            "| grep -v grep || true")
        check(f"{label}：无残留 Flink JM/TM/SQL Client 进程", not output.strip(), output[:300])

    print(f"== R3-R06 补充真机：治理 / 预览提交一致性 / checkpoint / 停止超时 / 失败收敛 ==", flush=True)
    print(f"   SQL: {sql_text}", flush=True)

    code, body = api("POST", "/auth/login",
                     {"username": args.admin_user, "password": args.admin_password})
    state["token"] = (body.get("data") or {}).get("token")
    if not check("登录隔离平台", code == 200 and bool(state["token"]),
                 f"{code} {str(body)[:200]}"):
        return finish()

    stamp = int(time.time())
    code, body = api("POST", "/datasources", {
        "name": f"r06-mysql-{stamp}", "type": "MYSQL",
        "host": args.mysql_host_for_platform, "port": args.mysql_port_for_platform,
        "database": db, "username": args.mysql_db_user, "password": args.mysql_db_password})
    source_ds = (body.get("data") or {}).get("id")
    if not check("建补充 MySQL 数据源", code == 201 and bool(source_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    code, body = api("POST", "/datasources", {
        "name": f"r06-doris-{stamp}", "type": "DORIS",
        "host": args.doris_host_for_platform, "port": args.doris_port_for_platform,
        "httpPort": args.doris_http_port_for_platform, "database": db,
        "username": args.doris_db_user, "password": args.doris_db_password})
    sink_ds = (body.get("data") or {}).get("id")
    if not check("建补充 Doris 数据源", code == 201 and bool(sink_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    print("  INFO 准备补充目标表（r06_sink / r06_alt / r06_cdc / r06_fail）", flush=True)
    for table in ("r06_sink", "r06_alt", "r06_cdc", "r06_fail"):
        doris(f"DROP TABLE IF EXISTS {db}.{table};")
        doris(
            f"CREATE TABLE {db}.{table} ("
            "order_id INT, customer_id INT, amount DECIMAL(12,2), "
            "customer_name VARCHAR(64), status VARCHAR(16)"
            ") UNIQUE KEY(order_id) DISTRIBUTED BY HASH(order_id) BUCKETS 1 "
            "PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');")

    task_a_name = f"r06-active-{stamp}"
    code, body = create_flink_task(task_a_name, "r06_sink")
    task_a_id = (body.get("data") or {}).get("id")
    if not check("创建主 Flink SQL 任务（r06_sink）", code == 201 and bool(task_a_id),
                 f"{code} {str(body)[:500]}"):
        return finish()

    run_id = start_run(task_a_id, "主运行")
    if not run_id:
        return finish()
    run = wait_running(run_id, "主运行")
    if not run:
        return finish()
    cluster_id = run.get("clusterId")
    job_id = run.get("jobId")

    print("  INFO 比对版本预览与真实提交 SQL（仅脱敏后逐字比较，不打印原文）", flush=True)
    code, body = api("GET", f"/flink-sql/tasks/{task_a_id}/versions/1")
    version = body.get("data") or {}
    preview = version.get("sqlPreviewMasked") or (version.get("spec") or {}).get("previewSql") or ""
    check("版本 1 预览可读且不含真实口令",
          code == 200 and bool(preview)
          and args.mysql_db_password not in preview and args.doris_db_password not in preview,
          f"{code} len={len(preview)}")
    check("执行计划不含无效的保留数 SET",
          "SET 'execution.checkpointing.num-retained'" not in preview)
    preview_job_match = re.search(r"SET 'pipeline\.name' = '([^']*)'", preview)
    preview_job_name = preview_job_match.group(1) if preview_job_match else None
    check("版本预览使用占位作业名（R3-R02 设计）",
          preview_job_name == "dataark-flink-sql-preview",
          f"previewJobName={preview_job_name}")
    run_job_name = run.get("jobName")
    captured_files = [line.strip() for line in platform_sh(
        "ls -1 /tmp/dataark-sql-capture 2>/dev/null || true").splitlines() if line.strip()]
    check("捕获到真实提交 SQL", bool(captured_files), f"files={len(captured_files)}")
    matched = False
    captured_for_task = None
    for filename in captured_files:
        raw = platform_sh(f"cat /tmp/dataark-sql-capture/{filename}")
        if run_job_name and f"SET 'pipeline.name' = '{run_job_name}'" not in raw:
            continue
        captured_for_task = raw
        if normalize_runtime(raw) == normalize_runtime(preview):
            matched = True
            break
    check("捕获到主任务真实提交 SQL", captured_for_task is not None,
          f"runJobName={run_job_name} files={len(captured_files)}")
    if captured_for_task is not None:
        spec = version.get("spec") or {}
        left = spec.get("leftServerId")
        right = spec.get("rightServerId")
        label = spec.get("labelPrefix")
        expected_label = f"{label}-r{run_id[-8:]}" if label else None
        check("版本预览使用版本快照 server-id",
              bool(left) and bool(right) and left in preview and right in preview,
              f"left={left} right={right}")
        check("版本预览使用版本快照 sink.label-prefix",
              bool(label) and f"'sink.label-prefix' = '{label}'" in preview,
              f"labelPrefix={label}")
        check("真实提交使用运行期作业名",
              bool(run_job_name)
              and f"SET 'pipeline.name' = '{run_job_name}'" in captured_for_task,
              f"runJobName={run_job_name}")
        check("真实提交使用版本快照 server-id",
              bool(left) and bool(right)
              and left in captured_for_task and right in captured_for_task,
              f"left={left} right={right}")
        check("真实提交使用运行期 sink.label-prefix（版本前缀 + -r + runId 后 8 位）",
              bool(expected_label)
              and f"'sink.label-prefix' = '{expected_label}'" in captured_for_task,
              f"expected={expected_label}")
    if not matched and captured_for_task is not None:
        preview_norm = normalize_runtime(preview).splitlines()
        actual_norm = normalize_runtime(captured_for_task).splitlines()
        for line in list(difflib.unified_diff(preview_norm, actual_norm,
                                              lineterm="", n=1))[:30]:
            print(f"  DIFF {line}", flush=True)
    check("版本预览与真实提交计划语义一致（仅运行期作业名/标签前缀不同，脱敏后逐字相同）", matched,
          f"runJobName={run_job_name} previewJobName={preview_job_name} files={len(captured_files)}")
    sanitized = redact(preview)
    print(f"  INFO 脱敏执行计划 sha256={hashlib.sha256(sanitized.encode()).hexdigest()} "
          f"bytes={len(sanitized.encode())}", flush=True)
    normalized_plan = normalize_runtime(preview)
    print(f"  INFO 归一化执行计划 sha256={hashlib.sha256(normalized_plan.encode()).hexdigest()} "
          f"bytes={len(normalized_plan.encode())}", flush=True)
    for line in sanitized.splitlines()[:6]:
        print(f"  SQL {line}", flush=True)
    platform_sh("rm -f /tmp/dataark-sql-capture/*.sql 2>/dev/null || true")

    print("  INFO 跨通道目标独占（CDC 保存 vs Flink SQL 声明；Flink SQL 保存 vs CDC 当前版本）", flush=True)
    cdc_columns = [
        {"sourceColumn": "id", "sinkColumn": "order_id"},
        {"sourceColumn": "customer_id", "sinkColumn": "customer_id"},
        {"sourceColumn": "amount", "sinkColumn": "amount"},
        {"sourceColumn": "status", "sinkColumn": "status"},
    ]

    def cdc_payload(name, sink_table):
        return {
            "name": name, "description": "R3-R06 跨通道目标独占",
            "sourceDatasourceId": source_ds, "sinkDatasourceId": sink_ds,
            "tables": [{
                "sourceTable": f"{db}.{orders}", "sinkTable": f"{db}.{sink_table}",
                "columns": cdc_columns}],
            "parallelism": 1, "schemaChangeBehavior": "lenient",
            "partialColumnUpdate": True, "partialColumnDeleteAccepted": True,
            "sharedTableWriteAcknowledged": False, "etlEnabled": False,
        }

    code, body = api("POST", "/tasks", cdc_payload(f"r06-cdc-blocked-{stamp}", "r06_sink"))
    message = str(body.get("message") or "")
    check("CDC 保存被 Flink SQL 声明拒绝（409 FLINK_SQL_TARGET_CONFLICT）",
          code == 409 and body.get("code") == "FLINK_SQL_TARGET_CONFLICT"
          and task_a_name in message, f"{code} {message[:400]}")

    cdc_name = f"r06-cdc-{stamp}"
    code, body = api("POST", "/tasks", cdc_payload(cdc_name, "r06_cdc"))
    cdc_task_id = (body.get("data") or {}).get("id")
    check("创建 CDC 当前版本占用 r06_cdc（201）", code == 201 and bool(cdc_task_id),
          f"{code} {str(body)[:400]}")

    code, body = create_flink_task(f"r06-flinksql-cdc-conflict-{stamp}", "r06_cdc")
    message = str(body.get("message") or "")
    check("Flink SQL 保存被 CDC 当前版本拒绝（409 FLINK_SQL_TARGET_CONFLICT）",
          code == 409 and body.get("code") == "FLINK_SQL_TARGET_CONFLICT"
          and cdc_name in message, f"{code} {message[:400]}")

    print("  INFO 活跃旧版本目标冲突（主任务 v1 运行中，当前版本更新到 r06_alt）", flush=True)
    code, body = api("PUT", f"/flink-sql/tasks/{task_a_id}", {
        "name": task_a_name, "description": "R3-R06 补充真机",
        "sourceDatasourceId": source_ds, "leftTable": orders,
        "rightTable": customers, "sinkDatasourceId": sink_ds,
        "sinkTable": "r06_alt", "sqlText": sql_text})
    current_version = (body.get("data") or {}).get("currentVersion")
    check("活跃运行期间更新任务到新目标（v2）",
          code == 200 and current_version == 2, f"{code} {str(body)[:400]}")
    still_running = poll(lambda: get_run(run_id),
                         lambda value: isinstance(value, dict) and value.get("status") == "RUNNING",
                         timeout=60, interval=2)
    check("更新后 v1 运行仍为 RUNNING", isinstance(still_running, dict)
          and still_running.get("status") == "RUNNING", str(still_running)[:400])

    code, body = create_flink_task(f"r06-old-version-conflict-{stamp}", "r06_sink")
    message = str(body.get("message") or "")
    check("活跃旧版本占用：新任务保存被拒绝（409，指出活跃运行 v1）",
          code == 409 and body.get("code") == "FLINK_SQL_TARGET_CONFLICT"
          and task_a_name in message and "活跃运行" in message and "v1" in message,
          f"{code} {message[:400]}")

    print("  INFO checkpoint 保留数（专属集群 conf + 实际保留目录）", flush=True)
    state_base = platform_sh("printenv DATAARK_ENGINE_DEDICATED_STATE_DIR || true").strip()
    if not state_base:
        state_base = "/data/clusters"
    clusters_base = f"{state_base.rstrip('/')}/clusters"
    cluster_dir = platform_sh(
        f"find {clusters_base} -maxdepth 2 -type d -name {cluster_id} 2>/dev/null | head -1").strip()
    if not cluster_dir:
        cluster_dir = f"{clusters_base}/{cluster_id}"
    conf = platform_sh(f"cat {cluster_dir}/conf/flink-conf.yaml 2>/dev/null || true")
    check("专属集群配置写入 execution.checkpointing.num-retained = 3",
          "execution.checkpointing.num-retained: 3" in conf,
          f"conf_len={len(conf)}")
    checkpoint_match = re.search(r"^state\.checkpoints\.dir:\s*file://(\S+)", conf, re.M)
    checkpoint_dir = checkpoint_match.group(1) if checkpoint_match else f"{cluster_dir}/checkpoints"

    def checkpoint_ids():
        output = platform_sh(
            f"ls -1 {checkpoint_dir}/{job_id} 2>/dev/null | grep -E '^chk-[0-9]+$' || true")
        ids = []
        for line in output.splitlines():
            found = re.match(r"chk-(\d+)$", line.strip())
            if found:
                ids.append(int(found.group(1)))
        return sorted(ids)

    ids = poll(checkpoint_ids, lambda value: isinstance(value, list) and value
               and max(value) >= 5, timeout=180, interval=5)
    if not isinstance(ids, list):
        ids = []
    check("作业已完成至少 6 次 checkpoint", bool(ids) and max(ids) >= 5,
          f"ids={ids[-6:]}")
    check("checkpoint 保留数生效（仅保留 3 个）", len(ids) == 3, f"ids={ids}")
    print(f"  INFO checkpoint retained ids={ids}", flush=True)

    print("  INFO 停止超时：停止请求受理后暂停 JM，等待 10 分钟超时收敛", flush=True)
    cluster = cluster_row(cluster_id) or {}
    jm_pid = cluster.get("jmPid")
    if not check("取得停止超时测试所需 JM PID",
                 isinstance(jm_pid, int) and jm_pid > 0,
                 f"jmPid={jm_pid}"):
        return finish()

    stop_result = {}

    def stop_and_pause_jm():
        try:
            code, body = api("POST", f"/flink-sql/runs/{run_id}/stop", timeout=30)
            stop_result["code"] = code
            stop_result["body"] = body
            if code == 200:
                platform_sh(f"kill -STOP {jm_pid}")
                stop_result["paused"] = True
        except Exception as error:  # noqa: BLE001
            stop_result["error"] = str(error)

    stop_thread = threading.Thread(target=stop_and_pause_jm, daemon=True)
    stop_thread.start()
    stop_thread.join(timeout=30)
    stopping = poll(lambda: get_run(run_id),
                    lambda value: isinstance(value, dict)
                    and value.get("status") in ("STOPPING", "CANCELED", "FAILED"),
                    timeout=30, interval=1)
    check("停止请求后运行保持 STOPPING（JM 已暂停，取消未完成）",
          isinstance(stopping, dict) and stopping.get("status") == "STOPPING"
          and stop_result.get("code") == 200,
          f"stop={stop_result.get('code')} run={str(stopping)[:300]}")
    if not isinstance(stopping, dict) or stopping.get("status") != "STOPPING":
        try:
            platform_sh(f"kill -CONT {jm_pid}")
        except Exception:  # noqa: BLE001
            pass
        return finish()

    print("  INFO 已暂停 JM；等待运行自身 stopRequestedAt 起算的 10 分钟停止超时（约 600s）", flush=True)
    timed_out = poll(lambda: get_run(run_id),
                     lambda value: isinstance(value, dict)
                     and value.get("status") == "FAILED"
                     and "停止超时" in str(value.get("message")),
                     timeout=args.wait_seconds, interval=5)
    check("停止超时后运行收敛为 FAILED 并标明停止超时",
          isinstance(timed_out, dict) and timed_out.get("status") == "FAILED"
          and "停止超时" in str(timed_out.get("message")), str(timed_out)[:500])
    destroyed = poll(lambda: cluster_row(cluster_id),
                     lambda value: isinstance(value, dict) and value.get("status") == "DESTROYED",
                     timeout=180, interval=3)
    check("停止超时后专属集群已回收（DESTROYED）",
          isinstance(destroyed, dict) and destroyed.get("status") == "DESTROYED",
          str(destroyed)[:400])
    no_flink_jvm("停止超时后")

    print("  INFO 失败收敛：作业 RUNNING 后删除目标表并写入新数据，等待 Flink 失败与集群回收", flush=True)
    task_f_name = f"r06-failure-{stamp}"
    code, body = create_flink_task(task_f_name, "r06_fail")
    task_f_id = (body.get("data") or {}).get("id")
    if not check("创建失败收敛任务（r06_fail）", code == 201 and bool(task_f_id),
                 f"{code} {str(body)[:500]}"):
        return finish()
    run_f_id = start_run(task_f_id, "失败收敛运行")
    if not run_f_id:
        return finish()
    run_f = wait_running(run_f_id, "失败收敛运行")
    if not run_f:
        return finish()
    cluster_f_id = run_f.get("clusterId")

    doris(f"DROP TABLE {db}.r06_fail;")
    mysql(f"DELETE FROM {db}.{orders} WHERE id IN (103, 104, 105);")
    mysql(f"INSERT INTO {db}.{orders} (id, customer_id, amount, status) VALUES "
          "(103, 1, 40.00, 'NEW'), (104, 2, 50.00, 'NEW'), (105, 3, 60.00, 'NEW');")
    failed = poll(lambda: get_run(run_f_id),
                  lambda value: isinstance(value, dict)
                  and value.get("status") in ("FAILED", "CANCELED", "STOPPED", "FINISHED"),
                  timeout=300, interval=5)
    check("无页面查看时失败收敛为 FAILED",
          isinstance(failed, dict) and failed.get("status") == "FAILED"
          and bool(failed.get("message")), str(failed)[:600])
    destroyed_f = poll(lambda: cluster_row(cluster_f_id),
                       lambda value: isinstance(value, dict)
                       and value.get("status") == "DESTROYED", timeout=180, interval=3)
    check("失败收敛后专属集群已回收（DESTROYED）",
          isinstance(destroyed_f, dict) and destroyed_f.get("status") == "DESTROYED",
          str(destroyed_f)[:400])
    no_flink_jvm("失败收敛后")

    return finish()


if __name__ == "__main__":
    sys.exit(main())
