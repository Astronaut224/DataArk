#!/usr/bin/env python3
"""T09：受限 SQL 表输入的真实三路一致性断言。

由 run.sh 启动隔离平台实例后调用；只依赖 Python 标准库。MySQL/Doris 查询通过
现有 loop 容器内的客户端执行，不在仓库或命令行保存口令。
"""

import argparse
import json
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
    parser.add_argument("--database", default="t09_sql")
    parser.add_argument("--source-table", default="t09_orders")
    parser.add_argument("--sink-table", default="t09_orders_out")
    parser.add_argument("--wait-seconds", type=int, default=300)
    args = parser.parse_args()

    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except ValueError:
                pass

    db, src, sink = args.database, args.source_table, args.sink_table
    sql_text = (
        "SELECT id, ROUND(amount / 2, 2) AS c_half, qty, "
        "UPPER(name) AS name_upper, status, amount "
        f"FROM {db}.{src} WHERE qty > 0"
    )
    state = {"token": None, "failures": [], "task_id": None}

    def check(name, condition, detail=""):
        if condition:
            print(f"  PASS {name}", flush=True)
        else:
            print(f"  FAIL {name}  {detail}", flush=True)
            state["failures"].append(f"{name} {detail}")
        return condition

    def api(method, path, payload=None, timeout=600):
        data = json.dumps(payload).encode() if payload is not None else None
        headers = {}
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

    def container_sql(container, shell, statement):
        result = subprocess.run(
            ["docker", "exec", "-i", container, "sh", "-c", shell, "sh", statement],
            capture_output=True, text=True, encoding="utf-8", timeout=120)
        if result.returncode != 0:
            raise RuntimeError(result.stderr.strip()[:300])
        return result.stdout.strip()

    def mysql(statement):
        return container_sql(
            args.mysql_container,
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=TCP -h127.0.0.1 -uroot -N -e "$1"',
            statement)

    def doris(statement):
        return container_sql(
            args.doris_container,
            'exec mysql -h127.0.0.1 -P9030 -uroot -N -e "$1"',
            statement)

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

    def target_row(row_id):
        line = doris(
            f"SELECT id, c_half, qty, name_upper, status, amount "
            f"FROM {db}.{sink} WHERE id={row_id};")
        if not line:
            return None
        parts = line.split("\t")
        return parts if len(parts) == 6 else None

    def check_row(row_id, c_half, qty, name_upper, status, amount):
        row = target_row(row_id)
        if not row:
            check(f"目标 id={row_id} 存在", False, "无此行")
            return
        check(f"目标 id={row_id} 的 id", row[0] == str(row_id), row[0])
        check(f"目标 id={row_id} 计算列 c_half={c_half}",
              Decimal(row[1]) == Decimal(c_half), f"实际 {row[1]}")
        check(f"目标 id={row_id} qty={qty}", row[2] == str(qty), row[2])
        check(f"目标 id={row_id} UPPER(name)={name_upper}",
              row[3] == name_upper, row[3])
        check(f"目标 id={row_id} status={status}", row[4] == status, row[4])
        check(f"目标 id={row_id} amount={amount}",
              Decimal(row[5]) == Decimal(amount), row[5])

    def target_ids():
        return doris(
            f"SELECT IFNULL(GROUP_CONCAT(CAST(id AS CHAR) ORDER BY id),'') "
            f"FROM {db}.{sink};")

    def run_status(run_id):
        _, body = api("POST", f"/runs/{run_id}/refresh")
        return (body.get("data") or {}).get("status")

    print(f"== T09 受限 SQL 表输入：{db}.{src} → {db}.{sink} ==", flush=True)
    print(f"   SQL: {sql_text}", flush=True)

    code, body = api("POST", "/auth/login",
                     {"username": args.admin_user, "password": args.admin_password})
    state["token"] = (body.get("data") or {}).get("token")
    if not check("登录隔离平台", code == 200 and bool(state["token"]), f"{code} {str(body)[:200]}"):
        return finish(state)

    code, body = api("GET", "/etl/capabilities")
    data = body.get("data") or {}
    cap_ok = code == 200 and data.get("enabled") is True and (data.get("sql") or {}).get("enabled") is True
    if not check("ETL 能力与 SQL 模式已开启（服务端硬闸门）", cap_ok, f"{code} {str(body)[:300]}"):
        return finish(state)

    stamp = int(time.time())
    code, body = api("POST", "/datasources", {
        "name": f"t09-mysql-{stamp}", "type": "MYSQL",
        "host": args.mysql_host_for_platform, "port": args.mysql_port_for_platform,
        "database": db, "username": args.mysql_db_user, "password": args.mysql_db_password})
    source_ds = (body.get("data") or {}).get("id")
    if not check("建 MySQL 数据源", code == 201 and bool(source_ds), f"{code} {str(body)[:300]}"):
        return finish(state)

    code, body = api("POST", "/datasources", {
        "name": f"t09-doris-{stamp}", "type": "DORIS",
        "host": args.doris_host_for_platform, "port": args.doris_port_for_platform,
        "httpPort": args.doris_http_port_for_platform, "database": db,
        "username": args.doris_db_user, "password": args.doris_db_password})
    sink_ds = (body.get("data") or {}).get("id")
    if not check("建 Doris 数据源", code == 201 and bool(sink_ds), f"{code} {str(body)[:300]}"):
        return finish(state)

    for path, label in ((f"/datasources/{source_ds}/test", "MySQL 探测"),
                        (f"/datasources/{sink_ds}/test", "Doris 探测")):
        code, body = api("POST", path, {})
        detail = (body.get("data") or {}).get("detail", "")
        check(label, code == 200 and "FAIL" not in detail.upper(), f"{code} {detail[:200]}")

    validate_payload = {
        "sourceDatasourceId": source_ds, "sinkDatasourceId": sink_ds,
        "sourceTable": f"{db}.{src}", "sinkTable": f"{db}.{sink}",
        "inputMode": "SQL", "sqlText": sql_text,
        "expressionAstVersion": 1, "sampleTrial": True, "sampleLimit": 5,
    }
    code, body = api("POST", "/etl/validate", validate_payload)
    data = body.get("data") or {}
    if not check("SQL 模式校验返回 200", code == 200, f"{code} {str(body)[:500]}"):
        return finish(state)
    check("SQL 静态校验 + 真实 L4 通过", data.get("status") == "PASSED",
          f"status={data.get('status')} problems={str(data.get('problems'))[:500]}")
    l4 = data.get("l4") or {}
    check("L4 可用且编译通过（未提交 Flink 作业）",
          l4.get("available") is True and l4.get("compiled") is True, str(l4)[:300])
    sql_view = data.get("sql") or {}
    outputs = sql_view.get("outputs") or []
    check("SQL 输出列 6 个且保留 SELECT 交错顺序",
          [o.get("sinkColumn") for o in outputs]
          == ["id", "c_half", "qty", "name_upper", "status", "amount"],
          str([o.get("sinkColumn") for o in outputs]))
    trial = data.get("trial")
    check("样本试算真实执行并返回行", bool(trial and trial.get("rows")),
          str(trial)[:300])

    code, body = api("POST", "/tasks", {
        "name": f"t09-sql-{stamp}", "sourceDatasourceId": source_ds,
        "sinkDatasourceId": sink_ds, "parallelism": 1, "etlEnabled": True,
        "sharedTableWriteAcknowledged": True,
        "tables": [{
            "sourceTable": f"{db}.{src}", "sinkTable": f"{db}.{sink}", "columns": [],
            "etl": {"inputMode": "SQL", "sqlText": sql_text},
        }],
    })
    task_id = (body.get("data") or {}).get("id")
    state["task_id"] = task_id
    if not check("创建 SQL 模式任务（201）", code == 201 and bool(task_id),
                 f"{code} {str(body)[:800]}"):
        return finish(state)
    table = body["data"]["tables"][0]
    etl = table.get("etl") or {}
    check("任务快照保留 SQL 原文", etl.get("sqlText") == sql_text)
    check("任务快照输入模式=SQL", etl.get("inputMode") == "SQL")
    mappings = {c.get("sourceColumn") for c in (table.get("columns") or [])}
    check("服务端派生映射列 id/qty/status/amount",
          mappings == {"id", "qty", "status", "amount"}, str(mappings))
    computed = [c.get("sinkColumn") for c in (etl.get("computedColumns") or [])]
    check("服务端派生计算列 c_half/name_upper",
          computed == ["c_half", "name_upper"], str(computed))
    check("服务端派生过滤 AST", bool((etl.get("filter") or {}).get("expression")))

    _, version = api("GET", f"/tasks/{task_id}/versions/1")
    yaml = (version.get("data") or {}).get("yamlPreview") or ""
    check("YAML 指向目标表且含 projection/filter/表达式",
          f'sink-table: "{db}.{sink}"' in yaml and "projection:" in yaml
          and "ROUND(" in yaml and "UPPER(" in yaml and "filter:" in yaml,
          yaml[:500])

    code, body = api("POST", f"/tasks/{task_id}/submit")
    run_id = (body.get("data") or {}).get("id")
    if not check("提交真实 Flink CDC 作业", code in (200, 201, 202) and bool(run_id),
                 f"{code} {str(body)[:500]}"):
        return finish(state)
    status = poll(lambda: run_status(run_id),
                  lambda s: s in ("RUNNING", "FAILED", "CANCELED", "STOPPED"),
                  timeout=300)
    check("CDC 作业 RUNNING", status == "RUNNING", f"status={status}")
    if status != "RUNNING":
        return finish(state)

    count = poll(lambda: int(doris(f"SELECT COUNT(*) FROM {db}.{sink};") or -1),
                 lambda v: v == 8, timeout=300)
    check("快照写入 8 行（qty>0，qty=0 的 9/10 被过滤）", count == 8, f"实际 {count}")
    check("快照目标 id 集合=1..8", target_ids() == "1,2,3,4,5,6,7,8", target_ids())
    check_row(1, "5.00", 2, "ITEM-1", "PAID", "10.00")
    check_row(8, "40.00", 2, "ITEM-8", "SHIPPED", "80.00")

    mysql(f"INSERT INTO {db}.{src} (id,name,amount,qty,status) "
          f"VALUES (11,'inc',110.00,3,'PAID');")
    count = poll(lambda: int(doris(f"SELECT COUNT(*) FROM {db}.{sink};") or -1),
                 lambda v: v == 9, timeout=180)
    check("增量 INSERT 到达目标（id=11）", count == 9, f"实际 {count}")
    check_row(11, "55.00", 3, "INC", "PAID", "110.00")

    mysql(f"UPDATE {db}.{src} SET name='updated-1', amount=200.00, qty=4 WHERE id=1;")
    got = poll(lambda: target_row(1),
               lambda r: r is not None and Decimal(r[1]) == Decimal("100.00"), timeout=180)
    check("增量 UPDATE 重算计算列（id=1 c_half=100.00）",
          got is not None and Decimal(got[1]) == Decimal("100.00"), str(got))
    check_row(1, "100.00", 4, "UPDATED-1", "PAID", "200.00")

    mysql(f"UPDATE {db}.{src} SET qty=0 WHERE id=2;")
    gone = poll(lambda: doris(f"SELECT COUNT(*) FROM {db}.{sink} WHERE id=2;"),
                lambda v: v == "0", timeout=180)
    check("过滤跨越出：id=2 从目标删除", gone == "0", f"实际 {gone}")

    mysql(f"UPDATE {db}.{src} SET qty=5, amount=50.00 WHERE id=2;")
    back = poll(lambda: target_row(2),
                lambda r: r is not None and Decimal(r[1]) == Decimal("25.00"), timeout=180)
    check("过滤跨越回：id=2 重新进入目标", back is not None and Decimal(back[1]) == Decimal("25.00"),
          str(back))
    check_row(2, "25.00", 5, "ITEM-2", "SHIPPED", "50.00")

    mysql(f"INSERT INTO {db}.{src} (id,name,amount,qty,status) "
          f"VALUES (12,'filtered',120.00,0,'PAID');")
    mysql(f"UPDATE {db}.{src} SET name='after-filter-insert' WHERE id=4;")
    fourth = poll(lambda: target_row(4),
                  lambda r: r is not None and r[3] == "AFTER-FILTER-INSERT", timeout=180)
    check("增量同步越过过滤插入继续推进（id=4 已更新）",
          fourth is not None and fourth[3] == "AFTER-FILTER-INSERT", str(fourth))
    check("过滤插入 id=12 未进入目标",
          doris(f"SELECT COUNT(*) FROM {db}.{sink} WHERE id=12;") == "0")
    check_row(4, "20.00", 2, "AFTER-FILTER-INSERT", "SHIPPED", "40.00")

    mysql(f"DELETE FROM {db}.{src} WHERE id=3;")
    deleted = poll(lambda: doris(f"SELECT COUNT(*) FROM {db}.{sink} WHERE id=3;"),
                   lambda v: v == "0", timeout=180)
    check("增量 DELETE 传播到目标（id=3 消失）", deleted == "0", f"实际 {deleted}")
    check("CDC 后目标 id 集合=1,2,4,5,6,7,8,11",
          target_ids() == "1,2,4,5,6,7,8,11", target_ids())

    code, body = api("POST", f"/runs/{run_id}/stop")
    check("停止 CDC 作业（drain/保存点）", code in (200, 202), f"{code} {str(body)[:300]}")
    final = poll(lambda: run_status(run_id),
                 lambda s: s in ("STOPPED", "CANCELED", "FINISHED", "FAILED"), timeout=300)
    check("CDC 作业已停止", final in ("STOPPED", "CANCELED", "FINISHED"), f"status={final}")

    # 证明补数会重新套用 SQL 表达式：先人为破坏目标计算列，再跑补数。
    doris(f"INSERT INTO {db}.{sink} (id,c_half,qty,name_upper,status,amount) "
          f"VALUES (1,-1.0,4,'BROKEN','PAID',200.00);")
    broken = target_row(1)
    check("补数前人为破坏 id=1 计算列",
          broken is not None and Decimal(broken[1]) == Decimal("-1")
          and broken[3] == "BROKEN", str(broken))

    code, body = api("POST", f"/tasks/{task_id}/backfills", {
        "tableName": src, "mode": "KEY", "rangeColumn": "id",
        "rangeStart": "1", "rangeEnd": "100", "shardCount": 2,
        "batchSize": 100, "maxAttempts": 3,
    })
    job = (body.get("data") or {}).get("id")
    if not check("创建补数任务（201）", code == 201 and bool(job), f"{code} {str(body)[:500]}"):
        return finish(state)
    code, body = api("POST", f"/backfills/{job}/start")
    check("启动补数", code in (200, 201, 202), f"{code} {str(body)[:300]}")
    data = poll(lambda: (api("GET", f"/backfills/{job}")[1].get("data") or {}).get("status"),
                lambda s: s in ("SUCCEEDED", "PARTIAL", "FAILED", "CANCELED"), timeout=300)
    # 上面的 poll 只取状态；再取一次完整对象做断言
    _, body = api("GET", f"/backfills/{job}")
    data = body.get("data") or {}
    check("补数成功", data.get("status") == "SUCCEEDED", f"status={data.get('status')}")
    check("补数写入 8 行（WHERE qty>0 且已删 id=3 不在 SELECT）",
          data.get("rowsLoaded") == 8, f"rowsLoaded={data.get('rowsLoaded')}")
    _, shards_body = api("GET", f"/backfills/{job}/shards")
    bad_shards = [(s.get("shardIndex"), s.get("rowsRead"), s.get("rowsLoaded"))
                  for s in (shards_body.get("data") or [])
                  if s.get("rowsRead") != s.get("rowsLoaded")]
    check("补数每片 rowsRead == rowsLoaded", not bad_shards, str(bad_shards))

    check("补数后 id=1 计算列已恢复",
          target_row(1) is not None and Decimal(target_row(1)[1]) == Decimal("100.00")
          and target_row(1)[3] == "UPDATED-1", str(target_row(1)))
    check("补数后目标 id 集合与过滤/删除一致",
          target_ids() == "1,2,4,5,6,7,8,11", target_ids())
    for absent_id in (3, 9, 10, 12):
        check(f"补数未复活 id={absent_id}",
              doris(f"SELECT COUNT(*) FROM {db}.{sink} WHERE id={absent_id};") == "0")
    check_row(2, "25.00", 5, "ITEM-2", "SHIPPED", "50.00")
    check_row(11, "55.00", 3, "INC", "PAID", "110.00")

    # CDC 刚停止且补数刚结束时，平台会要求至少 120 秒写入静默期；等到允许后再建核对，
    # 不绕过保护（不传 allowWhileWriting），这样 SUCCEEDED 才是真正的无写入核对。
    rec_payload = {
        "tableName": src, "keyColumns": ["id"],
        "comparedColumns": ["id", "c_half", "qty", "name_upper", "status", "amount"],
        "maxKeys": 100, "shards": 1,
    }
    rec = None
    deadline = time.time() + 180
    while True:
        code, body = api("POST", f"/tasks/{task_id}/reconciliations", rec_payload)
        rec = (body.get("data") or {}).get("id")
        if code == 201 and rec:
            break
        message = str(body.get("message") or "")
        if code == 409 and "最近一次运行结束不足 120 秒" in message and time.time() < deadline:
            time.sleep(5)
            continue
        break
    rec = (body.get("data") or {}).get("id")
    if not check("创建核对任务（201）", code == 201 and bool(rec), f"{code} {str(body)[:500]}"):
        return finish(state)
    code, body = api("POST", f"/reconciliations/{rec}/start")
    check("启动核对", code in (200, 201, 202), f"{code} {str(body)[:300]}")
    poll(lambda: (api("GET", f"/reconciliations/{rec}")[1].get("data") or {}).get("status"),
         lambda s: s in ("SUCCEEDED", "DIFF_FOUND", "FAILED", "CANCELED"), timeout=args.wait_seconds)
    _, body = api("GET", f"/reconciliations/{rec}")
    rec_data = body.get("data") or {}
    check("核对状态 SUCCEEDED", rec_data.get("status") == "SUCCEEDED",
          f"status={rec_data.get('status')} message={rec_data.get('message')}")
    check("核对两侧各 8 行",
          rec_data.get("sourceRows") == rec_data.get("sinkRows") == 8,
          f"{rec_data.get('sourceRows')}/{rec_data.get('sinkRows')}")
    check("核对四类差异与截断",
          rec_data.get("missingKeys") == 0 and rec_data.get("extraKeys") == 0
          and rec_data.get("fieldDiffs") == 0 and rec_data.get("truncated") is False,
          f"missing={rec_data.get('missingKeys')} extra={rec_data.get('extraKeys')} "
          f"field={rec_data.get('fieldDiffs')} truncated={rec_data.get('truncated')}")

    return finish(state)


def finish(state):
    print("\n== 汇总 ==", flush=True)
    if state["failures"]:
        print(f"{len(state['failures'])} 项失败：", flush=True)
        for item in state["failures"]:
            print("  - " + item, flush=True)
        return 1
    print("T09 全部断言通过", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
