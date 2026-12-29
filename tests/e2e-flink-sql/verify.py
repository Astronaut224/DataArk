#!/usr/bin/env python3
"""R3-T03/T04：直通列双表 INNER JOIN → Doris 的独立真机断言（含 TM 丢失恢复）。

由 run.sh 启动隔离平台后调用；只依赖 Python 标准库。MySQL/Doris 查询通过
loop 容器内的客户端执行，口令只经环境参数传入，不写入仓库或输出。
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
    parser.add_argument("--database", default="t03_flink_sql")
    parser.add_argument("--orders-table", default="t03_orders")
    parser.add_argument("--customers-table", default="t03_customers")
    parser.add_argument("--sink-table", default="t03_order_wide")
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
        f"SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, "
        f"o.amount, o.status FROM {orders} o INNER JOIN {customers} c "
        f"ON o.customer_id = c.id"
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

    def target_row(order_id):
        line = doris(
            f"SELECT order_id, customer_id, amount, customer_name, status "
            f"FROM {db}.{sink} WHERE order_id={order_id};")
        if not line:
            return None
        parts = line.split("\t")
        return parts if len(parts) == 5 else None

    def target_ids():
        return doris(
            f"SELECT IFNULL(GROUP_CONCAT(CAST(order_id AS CHAR) ORDER BY order_id),'') "
            f"FROM {db}.{sink};")

    def check_row(order_id, customer_id, amount, name, status):
        row = target_row(order_id)
        if not check(f"目标 order_id={order_id} 存在", row is not None, "无此行"):
            return
        check(f"order_id={order_id} customer_id={customer_id}", row[1] == str(customer_id), row[1])
        check(f"order_id={order_id} amount={amount}", Decimal(row[2]) == Decimal(amount), row[2])
        check(f"order_id={order_id} customer_name={name}", row[3] == name, row[3])
        check(f"order_id={order_id} status={status}", row[4] == status, row[4])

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

    print(f"== R3-T03/T04 Flink SQL 直通列 INNER JOIN：{db}.{orders} + {db}.{customers} → {db}.{sink} ==",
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
    check("Flink SQL 功能已开启（服务端硬闸门）",
          code == 200 and (data.get("limits") or {}).get("parallelism") == 1,
          f"{code} {str(body)[:300]}")

    stamp = int(time.time())
    code, body = api("POST", "/datasources", {
        "name": f"t03-mysql-{stamp}", "type": "MYSQL",
        "host": args.mysql_host_for_platform, "port": args.mysql_port_for_platform,
        "database": db, "username": args.mysql_db_user, "password": args.mysql_db_password})
    source_ds = (body.get("data") or {}).get("id")
    if not check("建 MySQL 数据源", code == 201 and bool(source_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    code, body = api("POST", "/datasources", {
        "name": f"t03-doris-{stamp}", "type": "DORIS",
        "host": args.doris_host_for_platform, "port": args.doris_port_for_platform,
        "httpPort": args.doris_http_port_for_platform, "database": db,
        "username": args.doris_db_user, "password": args.doris_db_password})
    sink_ds = (body.get("data") or {}).get("id")
    if not check("建 Doris 数据源", code == 201 and bool(sink_ds),
                 f"{code} {str(body)[:300]}"):
        return finish()

    code, body = api("POST", "/flink-sql/tasks", {
        "name": f"t03-flinksql-{stamp}", "description": "R3-T03 真机 E2E",
        "sourceDatasourceId": source_ds, "leftTable": orders,
        "rightTable": customers, "sinkDatasourceId": sink_ds,
        "sinkTable": sink, "sqlText": sql_text})
    task_id = (body.get("data") or {}).get("id")
    state["task_id"] = task_id
    if not check("创建 Flink SQL 任务与不可变版本（201）",
                 code == 201 and bool(task_id), f"{code} {str(body)[:500]}"):
        return finish()
    check("任务创建响应不含真实口令",
          args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body))
    check("脱敏预览含固定口令掩码", "'password' = '******'" in str(body))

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
    check("版本分配真实 server-id 与查询模型",
          bool(spec.get("leftServerId")) and bool(spec.get("rightServerId"))
          and len((spec.get("queryModel") or {}).get("projections") or []) == 5)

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

    # R3-T04 治理：活跃运行存在时重复启动被服务端拒绝，且不新增运行
    code, body = api("POST", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    check("同一任务重复启动返回 409 活跃运行",
          code == 409 and body.get("code") == "FLINK_SQL_TASK_ACTIVE_RUN",
          f"{code} {str(body)[:400]}")
    code, runs_body = api("GET", f"/flink-sql/tasks/{task_id}/runs", timeout=60)
    runs = runs_body.get("data") or []
    check("重复启动未新增运行记录",
          code == 200 and len(runs) == 1 and runs[0].get("id") == state["run_id"],
          f"{code} {str(runs)[:400]}")
    code, body = api(
        "GET", f"/audit-logs?action=FLINK_SQL_RUN_REJECT&objectId={task_id}&size=50")
    items = (body.get("data") or {}).get("items") or []
    check("启动拒绝审计存在且不含口令/SQL 原文",
          code == 200 and len(items) >= 1
          and args.mysql_db_password not in json.dumps(body)
          and args.doris_db_password not in json.dumps(body)
          and "SELECT" not in json.dumps(body), f"{code} {len(items)}")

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

    ids = poll(target_ids, lambda value: value == "100,101,102", timeout=args.wait_seconds)
    check("快照写入 3 行", ids == "100,101,102", f"实际 {ids}")
    check_row(100, 1, "10.00", "alice", "NEW")
    check_row(101, 1, "20.00", "alice", "PAID")
    check_row(102, 2, "30.00", "bob", "NEW")

    mysql(f"INSERT INTO {db}.{orders} (id, customer_id, amount, status) "
          f"VALUES (103, 2, 40.00, 'NEW');")
    ids = poll(target_ids, lambda value: value == "100,101,102,103", timeout=180)
    check("增量 INSERT 到达目标（103）", ids == "100,101,102,103", f"实际 {ids}")
    check_row(103, 2, "40.00", "bob", "NEW")

    mysql(f"UPDATE {db}.{orders} SET amount=11.50, status='PAID' WHERE id=100;")
    updated = poll(lambda: target_row(100),
                   lambda value: value is not None and Decimal(value[2]) == Decimal("11.50"),
                   timeout=180)
    check("增量 UPDATE 修改目标（100 amount=11.50）", updated is not None, str(updated))
    check_row(100, 1, "11.50", "alice", "PAID")

    mysql(f"UPDATE {db}.{customers} SET name='alice-updated' WHERE id=1;")
    first = poll(lambda: target_row(100),
                 lambda value: value is not None and value[3] == "alice-updated", timeout=180)
    second = poll(lambda: target_row(101),
                  lambda value: value is not None and value[3] == "alice-updated", timeout=180)
    check("维表 UPDATE 传播到该客户的全部订单（100/101）",
          first is not None and second is not None, f"100={first} 101={second}")
    check_row(100, 1, "11.50", "alice-updated", "PAID")
    check_row(101, 1, "20.00", "alice-updated", "PAID")

    mysql(f"UPDATE {db}.{orders} SET customer_id=3 WHERE id=102;")
    changed = poll(lambda: target_row(102),
                   lambda value: value is not None and value[1] == "3"
                   and value[3] == "carol", timeout=180)
    check("JOIN 键变化：102 从 bob 切换到 carol", changed is not None, str(changed))
    check_row(102, 3, "30.00", "carol", "NEW")

    mysql(f"DELETE FROM {db}.{customers} WHERE id=2;")
    gone = poll(target_ids, lambda value: isinstance(value, str) and "103" not in value.split(","),
                timeout=180)
    check("维表 DELETE 传播：103 随客户 2 从目标删除", isinstance(gone, str)
          and gone == "100,101,102", f"实际 {gone}")

    mysql(f"INSERT INTO {db}.{orders} (id, customer_id, amount, status) "
          f"VALUES (104, 1, 50.00, 'NEW');")
    inserted = poll(lambda: target_row(104),
                    lambda value: value is not None and value[3] == "alice-updated",
                    timeout=180)
    check("维表更新后 INSERT 104 使用最新客户名", inserted is not None, str(inserted))
    check_row(104, 1, "50.00", "alice-updated", "NEW")

    mysql(f"UPDATE {db}.{orders} SET amount=55.00, status='PAID' WHERE id=104;")
    updated = poll(lambda: target_row(104),
                   lambda value: value is not None and Decimal(value[2]) == Decimal("55.00")
                   and value[4] == "PAID", timeout=180)
    check("增量 UPDATE 修改新增行（104 amount=55.00）", updated is not None, str(updated))
    check_row(104, 1, "55.00", "alice-updated", "PAID")

    mysql(f"DELETE FROM {db}.{orders} WHERE id=101;")
    gone = poll(target_ids, lambda value: value == "100,102,104", timeout=180)
    check("增量 DELETE 传播：101 从目标删除", gone == "100,102,104", f"实际 {gone}")
    check_row(100, 1, "11.50", "alice-updated", "PAID")
    check_row(102, 3, "30.00", "carol", "NEW")
    check_row(104, 1, "55.00", "alice-updated", "PAID")

    # R3-T04 故障恢复：TM 进程丢失后由专属集群巡检自动重启 TM，
    # 平台保持 RUNNING 并保留 Flink RESTARTING，作业从最近 checkpoint 恢复并继续追平。
    before_tm = poll(lambda: cluster_row(cluster_id),
                     lambda value: isinstance(value, dict)
                     and value.get("status") == "RUNNING"
                     and isinstance(value.get("tmPid"), int) and value.get("tmPid") > 0,
                     timeout=60, interval=1)
    tm_pid = before_tm.get("tmPid") if isinstance(before_tm, dict) else None
    if check("R3-T04 故障前取得 TM 进程号", isinstance(tm_pid, int) and tm_pid > 0,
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
        mysql(f"INSERT INTO {db}.{orders} (id, customer_id, amount, status) "
              f"VALUES (105, 1, 60.00, 'NEW');")
        row105 = poll(lambda: target_row(105),
                      lambda value: value is not None and value[3] == "alice-updated",
                      timeout=args.wait_seconds, interval=1)
        check("TM 恢复后继续追平新增数据（105）", row105 is not None, str(row105))
        check_row(105, 1, "60.00", "alice-updated", "NEW")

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

    return finish()


if __name__ == "__main__":
    sys.exit(main())
