#!/usr/bin/env python3
"""R3-T06：复合主键/UNIQUE KEY + 安全治理的独立真机断言。

由 run.sh 以 E2E_SCENARIO=t06 启动隔离平台后调用；只依赖 Python 标准库。
覆盖：复合主键/唯一键与复合 JOIN ON、表达式/WHERE/BIGINT、维表更新/删除、
JOIN key 变化、TM 丢失后 checkpoint 恢复、目标表独占、无自动 DDL、结构漂移拒绝、
重复启动拒绝、凭据不出现在版本/API/审计/平台日志与临时目录。
"""

import argparse
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from decimal import Decimal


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
    parser.add_argument("--database", default="t06_flink_sql")
    parser.add_argument("--orders-table", default="t06_orders")
    parser.add_argument("--customers-table", default="t06_customers")
    parser.add_argument("--sink-table", default="t06_order_wide")
    parser.add_argument("--wait-seconds", type=int, default=420)
    args = parser.parse_args()

    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except ValueError:
                pass

    db, orders, customers, sink = (
        args.database, args.orders_table, args.customers_table, args.sink_table)
    sql_text = (
        f"SELECT o.tenant_id AS tenant_id, o.id AS order_id, "
        f"CAST(o.amount * 2 AS DECIMAL(14,2)) AS total_amount, "
        f"o.big_amount AS big_amount, "
        f"CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64)) AS customer_name, "
        f"CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16)) AS status_label "
        f"FROM {orders} o INNER JOIN {customers} c "
        f"ON o.tenant_id = c.tenant_id AND o.customer_id = c.id "
        f"WHERE o.status <> 'VOID' AND (o.note IS NULL OR o.status = 'PAID')"
    )
    state = {"token": None, "failures": [], "task_id": None, "run_id": None}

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

    def platform_logs():
        result = subprocess.run(
            ["docker", "logs", args.platform_container],
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        return (result.stdout or "") + "\n" + (result.stderr or "")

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

    def target_row(tenant_id, order_id):
        line = doris(
            f"SELECT tenant_id, order_id, total_amount, big_amount, customer_name, status_label "
            f"FROM {db}.{sink} WHERE tenant_id={tenant_id} AND order_id={order_id};")
        if not line:
            return None
        parts = line.split("\t")
        return parts if len(parts) == 6 else None

    def target_ids():
        return doris(
            f"SELECT IFNULL(GROUP_CONCAT(CONCAT(CAST(tenant_id AS CHAR), ':', "
            f"CAST(order_id AS CHAR)) ORDER BY tenant_id, order_id),'') "
            f"FROM {db}.{sink};")

    def check_row(tenant_id, order_id, total, big, name, label):
        row = target_row(tenant_id, order_id)
        if not check(f"目标 tenant_id={tenant_id},order_id={order_id} 存在",
                     row is not None, "无此行"):
            return
        check(f"tenant_id={tenant_id},order_id={order_id} 复合键匹配",
              row[0] == str(tenant_id) and row[1] == str(order_id), f"{row[0]}:{row[1]}")
        check(f"tenant_id={tenant_id},order_id={order_id} total_amount={total}",
              Decimal(row[2]) == Decimal(total), row[2])
        check(f"tenant_id={tenant_id},order_id={order_id} big_amount={big}",
              row[3] == str(big), row[3])
        check(f"tenant_id={tenant_id},order_id={order_id} customer_name={name}",
              row[4] == name, row[4])
        check(f"tenant_id={tenant_id},order_id={order_id} status_label={label}",
              row[5] == label, row[5])

    def get_run():
        _, response = api("GET", f"/flink-sql/runs/{state['run_id']}", timeout=60)
        return response.get("data") or {}

    def cluster_row(cluster_id):
        _, response = api("GET", "/engine/clusters", timeout=60)
        data = response.get("data") or {}
        for row in data.get("instances") or []:
            if row.get("id") == cluster_id:
                return row
        return None

    def finish():
        if state["failures"]:
            print(f"FAILED（{len(state['failures'])} 项）", flush=True)
            for failure in state["failures"]:
                print(f"  - {failure}", flush=True)
            return 1
        print("ALL PASSED", flush=True)
        return 0

    print(f"== R3-T06 Flink SQL 复合主键/唯一键 + 治理：{db}.{orders} + {db}.{customers} → {db}.{sink} ==",
          flush=True)
    print(f"   SQL: {sql_text}", flush=True)

    code, body = api("POST", "/auth/login",
                     {"username": args.admin_user, "password": args.admin_password})
    state["token"] = (body.get("data") or {}).get("token")
    if not check("登录隔离平台", code == 200 and bool(state["token"]),
                 f"{code} {str(body)[:200]}"):
        return finish()

    code, body = api("GET", "/flink-sql/capabilities")
    data = body.get("data") or {}
    check("能力清单暴露表达式/WHERE/BIGINT，函数白名单为空",
          code == 200
          and "BIGINT" in (data.get("types") or [])
          and not (data.get("functions") or [])
          and data.get("expressionsSupported") is True
          and data.get("whereSupported") is True,
          f"{code} phase={data.get('phase')} {str(body)[:400]}")

    stamp = int(time.time())
    code, body = api("POST", "/datasources", {
        "name": f"t06-mysql-{stamp}", "type": "MYSQL",
        "host": args.mysql_host_for_platform, "port": args.mysql_port_for_platform,
        "database": db, "username": args.mysql_db_user, "password": args.mysql_db_password})
    source_ds = (body.get("data") or {}).get("id")
    if not check("建 MySQL 数据源", code == 201 and bool(source_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    code, body = api("POST", "/datasources", {
        "name": f"t06-doris-{stamp}", "type": "DORIS",
        "host": args.doris_host_for_platform, "port": args.doris_port_for_platform,
        "httpPort": args.doris_http_port_for_platform, "database": db,
        "username": args.doris_db_user, "password": args.doris_db_password})
    sink_ds = (body.get("data") or {}).get("id")
    if not check("建 Doris 数据源", code == 201 and bool(sink_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    code, body = api("POST", "/flink-sql/tasks", {
        "name": f"t06-flinksql-{stamp}", "description": "R3-T06 真机 E2E",
        "sourceDatasourceId": source_ds, "leftTable": orders,
        "rightTable": customers, "sinkDatasourceId": sink_ds,
        "sinkTable": sink, "sqlText": sql_text})
    task_id = (body.get("data") or {}).get("id")
    state["task_id"] = task_id
    if not check("创建含复合键/表达式/WHERE 的任务版本（201）",
                 code == 201 and bool(task_id), f"{code} {str(body)[:500]}"):
        return finish()
    check("任务创建响应不含真实口令",
          args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body))
    check("脱敏预览含固定口令掩码", "'password' = '******'" in str(body))

    code, body = api("POST", "/flink-sql/tasks", {
        "name": f"t06-conflict-{stamp}", "description": "R3-T06 目标表独占",
        "sourceDatasourceId": source_ds, "leftTable": orders,
        "rightTable": customers, "sinkDatasourceId": sink_ds,
        "sinkTable": sink, "sqlText": sql_text})
    check("目标表独占：第二个任务写同一目标表返回 409",
          code == 409 and body.get("code") == "FLINK_SQL_TARGET_CONFLICT",
          f"{code} {str(body)[:400]}")

    code, body = api("POST", "/flink-sql/validate", {
        "sourceDatasourceId": source_ds, "leftTable": orders,
        "rightTable": customers, "sinkDatasourceId": sink_ds,
        "sinkTable": "t06_missing_target", "sqlText": sql_text})
    missing = body.get("data") or {}
    check("无自动 DDL：缺失目标表的校验不通过",
          code == 200 and missing.get("status") != "PASSED",
          f"{code} status={missing.get('status')} {str(body)[:400]}")
    missing_table = doris(f"SHOW TABLES FROM {db} LIKE 't06_missing_target';")
    check("无自动 DDL：缺失目标表未被创建", missing_table == "", missing_table)

    code, body = api("POST", f"/flink-sql/tasks/{task_id}/validate", timeout=600)
    data = body.get("data") or {}
    l4 = data.get("l4") or {}
    check("已保存版本复验通过（PASSED）", code == 200 and data.get("status") == "PASSED",
          f"{code} status={data.get('status')} problems={str(data.get('problems'))[:500]}")
    check("真实 L4 可用且编译通过", l4.get("available") is True and l4.get("compiled") is True,
          str(l4)[:300])

    code, body = api("GET", f"/flink-sql/tasks/{task_id}/versions/1")
    version = body.get("data") or {}
    check("版本快照可读且不含真实口令",
          code == 200
          and args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body)
          and "'password' = '******'" in str(version.get("spec", {}).get("previewSql", "")))
    spec = version.get("spec") or {}
    model = spec.get("queryModel") or {}
    projections = model.get("projections") or []
    preview = str(spec.get("previewSql", ""))
    check("版本保存复合键 JOIN、WHERE 与表达式投影 AST（6 列，含 CAST/CASE）",
          len(projections) == 6
          and len(model.get("joinConditions") or []) == 2
          and isinstance(projections[0].get("expression"), type(None))
          and projections[0].get("sourceAlias") == "o"
          and (projections[2].get("expression") or {}).get("kind") == "CAST"
          and (projections[4].get("expression") or {}).get("kind") == "CAST"
          and (model.get("where") or {}).get("kind") == "BINARY",
          f"projections={str(projections)[:500]} where={str(model.get('where'))[:200]}")
    check("脱敏预览含复合键、CASE WHEN 与 WHERE",
          "CASE WHEN" in preview and "WHERE" in preview and "AS DECIMAL(14,2)" in preview
          and "PRIMARY KEY (`tenant_id`, `order_id`) NOT ENFORCED" in preview,
          preview[:500])

    code, body = api("POST", f"/flink-sql/tasks/{task_id}/runs", timeout=600)
    run = body.get("data") or {}
    state["run_id"] = run.get("id")
    if not check("启动运行返回运行记录（201）",
                 code == 201 and bool(state["run_id"]),
                 f"{code} {str(body)[:600]}"):
        return finish()
    check("启动响应不含真实口令",
          args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body))
    if run.get("status") == "FAILED":
        check("提交成功（不是 FAILED）", False, str(run.get("message"))[:600])
        return finish()

    run = poll(get_run,
               lambda value: isinstance(value, dict)
               and value.get("status") in ("RUNNING", "FAILED", "CANCELED", "STOPPED", "FINISHED"),
               timeout=300)
    if not check("运行进入 RUNNING", isinstance(run, dict) and run.get("status") == "RUNNING",
                 str(run)[:600]):
        return finish()
    check("运行记录有 jobId", bool(run.get("jobId")))
    check("运行记录不含 SQL/真实口令",
          "SELECT" not in json.dumps(run)
          and args.mysql_db_password not in json.dumps(run)
          and args.doris_db_password not in json.dumps(run))

    code, body = api("POST", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    check("活跃运行存在时重复启动返回 409（T04 治理回归）",
          code == 409 and body.get("code") == "FLINK_SQL_TASK_ACTIVE_RUN",
          f"{code} {str(body)[:400]}")

    cluster_id = run.get("clusterId")
    check("运行绑定专属集群实例", bool(cluster_id))
    if not cluster_id or not re.fullmatch(r"[A-Za-z0-9_]+", cluster_id):
        return finish()

    row = poll(lambda: cluster_row(cluster_id),
               lambda value: isinstance(value, dict) and value.get("status") == "RUNNING",
               timeout=120)
    check("专属集群 RUNNING 且绑定本次运行",
          isinstance(row, dict) and row.get("runId") == state["run_id"]
          and row.get("status") == "RUNNING", str(row)[:400])

    leftover = platform_sh("ls -d /tmp/dataark-flinksql-* 2>/dev/null | wc -l")
    check("含口令 SQL 的临时目录已在提交后删除", leftover.strip() == "0", leftover)

    def checkpoint_count():
        value = platform_sh(
            f"find /data/clusters/checkpoints/{cluster_id} -name _metadata "
            f"2>/dev/null | wc -l")
        return int(value.strip() or 0)

    checkpoints = poll(checkpoint_count, lambda value: isinstance(value, int) and value > 0,
                       timeout=180)
    check("checkpoint 已实际落盘（启用）", isinstance(checkpoints, int) and checkpoints > 0,
          f"_metadata={checkpoints}")

    ids = poll(target_ids, lambda value: value == "1:100,1:101,2:100",
               timeout=args.wait_seconds)
    check("复合键快照写入 3 行（相同 order_id 跨 tenant 并存）",
          ids == "1:100,1:101,2:100", f"实际 {ids}")
    check_row(1, 100, "20.00", 1000, "alice", "OTHER")
    check_row(1, 101, "40.00", 2000, "alice", "PAID")
    check_row(2, 100, "60.00", 3000, "carol", "OTHER")

    mysql(f"INSERT INTO {db}.{orders} (tenant_id, id, customer_id, amount, big_amount, status, note) "
          f"VALUES (1, 102, 2, 40.00, 4000, 'NEW', NULL);")
    ids = poll(target_ids, lambda value: value == "1:100,1:101,1:102,2:100", timeout=180)
    check("增量 INSERT 到达目标（1:102）", ids == "1:100,1:101,1:102,2:100", f"实际 {ids}")
    check_row(1, 102, "80.00", 4000, "standard", "OTHER")

    mysql(f"UPDATE {db}.{orders} SET amount=11.50, status='PAID' "
          f"WHERE tenant_id=1 AND id=100;")
    updated = poll(lambda: target_row(1, 100),
                   lambda value: value is not None
                   and Decimal(value[2]) == Decimal("23.00") and value[5] == "PAID",
                   timeout=180)
    check("表达式随 UPDATE 重算（1:100 total=23.00 且 CASE 变 PAID）",
          updated is not None, str(updated))
    check_row(1, 100, "23.00", 1000, "alice", "PAID")

    mysql(f"UPDATE {db}.{customers} SET name='alice-updated' "
          f"WHERE tenant_id=1 AND id=1;")
    first = poll(lambda: target_row(1, 100),
                 lambda value: value is not None and value[4] == "alice-updated", timeout=180)
    second = poll(lambda: target_row(1, 101),
                  lambda value: value is not None and value[4] == "alice-updated", timeout=180)
    check("维表 UPDATE 传播到该租户该客户的全部订单（1:100/1:101）",
          first is not None and second is not None, f"1:100={first} 1:101={second}")
    check_row(1, 100, "23.00", 1000, "alice-updated", "PAID")
    check_row(1, 101, "40.00", 2000, "alice-updated", "PAID")
    check_row(2, 100, "60.00", 3000, "carol", "OTHER")

    mysql(f"UPDATE {db}.{orders} SET customer_id=1 WHERE tenant_id=2 AND id=100;")
    changed = poll(lambda: target_row(2, 100),
                   lambda value: value is not None and value[4] == "alice-two", timeout=180)
    check("复合 JOIN 键变化：2:100 切换到 tenant 2 的 alice-two 且 CASE 重算",
          changed is not None, str(changed))
    check_row(2, 100, "60.00", 3000, "alice-two", "OTHER")

    mysql(f"DELETE FROM {db}.{customers} WHERE tenant_id=1 AND id=2;")
    gone = poll(target_ids, lambda value: value == "1:100,1:101,2:100", timeout=180)
    check("维表 DELETE 传播：1:102 随客户(1,2)从目标删除",
          gone == "1:100,1:101,2:100", f"实际 {gone}")
    check("被维表删除影响的 1:102 不在目标", target_row(1, 102) is None)

    mysql(f"INSERT INTO {db}.{orders} (tenant_id, id, customer_id, amount, big_amount, status, note) "
          f"VALUES (1, 103, 1, 50.00, 5000, 'NEW', NULL);")
    ids = poll(target_ids, lambda value: value == "1:100,1:101,1:103,2:100", timeout=180)
    check("维表更新后 INSERT 1:103 使用最新客户名",
          ids == "1:100,1:101,1:103,2:100", f"实际 {ids}")
    check_row(1, 103, "100.00", 5000, "alice-updated", "OTHER")

    mysql(f"UPDATE {db}.{orders} SET status='VOID' WHERE tenant_id=1 AND id=103;")
    gone = poll(target_ids, lambda value: value == "1:100,1:101,2:100", timeout=180)
    check("WHERE 跨边界：UPDATE 1:103 为 VOID 后从目标删除",
          gone == "1:100,1:101,2:100", f"实际 {gone}")
    check("被 WHERE 过滤的 1:103 不在目标", target_row(1, 103) is None)

    mysql(f"INSERT INTO {db}.{orders} (tenant_id, id, customer_id, amount, big_amount, status, note) "
          f"VALUES (2, 101, 2, 60.00, 6000, 'NEW', 'archived');")
    mysql(f"INSERT INTO {db}.{orders} (tenant_id, id, customer_id, amount, big_amount, status, note) "
          f"VALUES (2, 102, 2, 70.00, 7000, 'NEW', NULL);")
    ids = poll(target_ids, lambda value: value == "1:100,1:101,2:100,2:102", timeout=180)
    check("WHERE 跨边界：INSERT 2:101 因 note 非空被过滤，2:102 正常写入",
          ids == "1:100,1:101,2:100,2:102", f"实际 {ids}")
    check("被 WHERE 过滤的新增 2:101 不在目标", target_row(2, 101) is None)
    check_row(2, 102, "140.00", 7000, "carol", "OTHER")

    log_text = platform_logs()
    check("平台容器日志不含真实源/目标口令",
          args.mysql_db_password not in log_text and args.doris_db_password not in log_text,
          "日志中发现口令")

    before_tm = poll(lambda: cluster_row(cluster_id),
                     lambda value: isinstance(value, dict)
                     and value.get("status") == "RUNNING"
                     and isinstance(value.get("tmPid"), int) and value.get("tmPid") > 0,
                     timeout=60, interval=1)
    tm_pid = before_tm.get("tmPid") if isinstance(before_tm, dict) else None
    if check("R3-T06 故障前取得 TM 进程号", isinstance(tm_pid, int) and tm_pid > 0,
             str(before_tm)[:300]):
        platform_sh(f"kill -9 {tm_pid}")
        restarting = poll(get_run,
                          lambda value: isinstance(value, dict)
                          and value.get("status") == "RUNNING"
                          and value.get("flinkState") == "RESTARTING",
                          timeout=120, interval=1)
        check("TM 丢失后平台仍为 RUNNING 并保留 Flink RESTARTING",
              isinstance(restarting, dict) and restarting.get("status") == "RUNNING"
              and restarting.get("flinkState") == "RESTARTING"
              and "集群侧重启中" in str(restarting.get("message")),
              str(restarting)[:500])
        new_tm = poll(lambda: cluster_row(cluster_id),
                      lambda value: isinstance(value, dict)
                      and value.get("status") == "RUNNING"
                      and isinstance(value.get("tmPid"), int)
                      and value.get("tmPid") != tm_pid and value.get("tmPid") > 0,
                      timeout=180, interval=1)
        check("平台自动拉起新 TM 并更新台账 PID",
              isinstance(new_tm, dict) and new_tm.get("tmPid") not in (None, tm_pid),
              f"old={tm_pid} new={str(new_tm)[:300]}")
        recovered = poll(get_run,
                         lambda value: isinstance(value, dict)
                         and value.get("status") == "RUNNING"
                         and value.get("flinkState") == "RUNNING",
                         timeout=300, interval=1)
        check("作业从 checkpoint 自动恢复为 RUNNING",
              isinstance(recovered, dict) and recovered.get("status") == "RUNNING"
              and recovered.get("flinkState") == "RUNNING", str(recovered)[:500])
        check("恢复后消息标明作业已恢复运行",
              isinstance(recovered, dict) and "作业已恢复运行" in str(recovered.get("message")),
              str((recovered or {}).get("message"))[:300])
        mysql(f"INSERT INTO {db}.{orders} (tenant_id, id, customer_id, amount, big_amount, status, note) "
              f"VALUES (2, 103, 1, 80.00, 8000, 'NEW', NULL);")
        ids = poll(target_ids, lambda value: value == "1:100,1:101,2:100,2:102,2:103",
                   timeout=args.wait_seconds, interval=1)
        check("TM 恢复后继续追平复合键新增数据（2:103）",
              ids == "1:100,1:101,2:100,2:102,2:103", f"实际 {ids}")
        check_row(2, 103, "160.00", 8000, "alice-two", "OTHER")

    code, body = api(
        "GET", f"/audit-logs?action=FLINK_SQL_RUN_START&objectId={state['run_id']}&size=50")
    items = (body.get("data") or {}).get("items") or []
    check("启动审计存在且不含口令/SQL 原文",
          code == 200 and len(items) >= 1
          and args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body)
          and "SELECT" not in json.dumps(body), f"{code} {len(items)}")

    code, body = api("POST", f"/flink-sql/runs/{state['run_id']}/stop", timeout=60)
    stopped = body.get("data") or {}
    check("停止请求已受理（200）", code == 200 and stopped.get("id") == state["run_id"],
          f"{code} {str(body)[:400]}")
    terminal = poll(get_run,
                    lambda value: isinstance(value, dict)
                    and value.get("status") in ("CANCELED", "STOPPED", "FINISHED", "FAILED"),
                    timeout=180)
    check("停止后运行收敛为已取消/已停止",
          isinstance(terminal, dict) and terminal.get("status") in ("CANCELED", "STOPPED"),
          str(terminal)[:500])

    code, body = api("POST", f"/flink-sql/runs/{state['run_id']}/stop", timeout=60)
    check("终态再次停止幂等（200，状态不变）",
          code == 200 and isinstance(terminal, dict)
          and (body.get("data") or {}).get("status") == terminal.get("status"),
          f"{code} {str(body)[:300]}")

    code, body = api(
        "GET", f"/audit-logs?action=FLINK_SQL_RUN_STOP&objectId={state['run_id']}&size=50")
    items = (body.get("data") or {}).get("items") or []
    check("停止审计存在且不含口令/SQL 原文",
          code == 200 and len(items) >= 1
          and args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body)
          and "SELECT" not in json.dumps(body), f"{code} {len(items)}")

    destroyed = poll(lambda: cluster_row(cluster_id),
                     lambda value: isinstance(value, dict) and value.get("status") == "DESTROYED",
                     timeout=180)
    check("专属集群已回收（DESTROYED）",
          isinstance(destroyed, dict) and destroyed.get("status") == "DESTROYED",
          str(destroyed)[:400])

    processes = platform_sh(
        "ps -eo args | grep -E 'org.apache.flink.runtime|sql-client' "
        "| grep -v grep | wc -l")
    check("平台容器内无残留 Flink JM/TM/SQL Client 进程", processes.strip() == "0", processes)
    libs = platform_sh("find /data/clusters -type d -name lib 2>/dev/null | wc -l")
    check("专属集群 lib 目录已清理", libs.strip() == "0", libs)

    mysql(f"ALTER TABLE {db}.{customers} ADD COLUMN t06_drift_marker VARCHAR(8) NULL;")
    _, body = api("GET", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    runs_before = len(body.get("data") or [])
    code, body = api("POST", f"/flink-sql/tasks/{task_id}/validate", timeout=600)
    drift = body.get("data") or {}
    drift_codes = [problem.get("code") for problem in (drift.get("problems") or [])]
    check("结构漂移：已保存版本复验返回 FAILED + F180",
          code == 200 and drift.get("status") == "FAILED" and "F180" in drift_codes,
          f"{code} status={drift.get('status')} codes={drift_codes[:10]}")
    code, body = api("POST", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    check("结构漂移：启动返回 409 FLINK_SQL_STRUCTURE_CHANGED",
          code == 409 and body.get("code") == "FLINK_SQL_STRUCTURE_CHANGED",
          f"{code} {str(body)[:400]}")
    _, body = api("GET", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    runs_after = len(body.get("data") or [])
    check("结构漂移：未新增运行记录", runs_before == runs_after,
          f"before={runs_before} after={runs_after}")

    return finish()


if __name__ == "__main__":
    sys.exit(main())
