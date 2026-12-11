#!/usr/bin/env python3
"""CDC 表级映射验证（在平台容器所在主机上运行）。

验证「源表与目标表不同名 + 列改名」在**真实 Flink CDC** 下成立：
快照、增量 INSERT / UPDATE / DELETE 都落到改名后的目标表，且目标库里不会出现同名表。

只用标准库；Doris 侧查询复用容器内的 mysql 客户端。

由 run.sh 调用，也可单独跑：
  python3 verify.py --api=http://127.0.0.1:18199/api/v1 --admin-user=... --admin-password=...
"""
import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--api", required=True)
    parser.add_argument("--admin-user", required=True)
    parser.add_argument("--admin-password", required=True)
    parser.add_argument("--mysql-host", required=True, help="MySQL 容器名（平台与 Flink 都能解析）")
    parser.add_argument("--mysql-password", required=True)
    parser.add_argument("--doris-host", required=True, help="平台容器视角可达的 Doris 地址")
    parser.add_argument("--doris-port", default="9030")
    parser.add_argument("--doris-http-port", default="8030")
    parser.add_argument("--doris-user", default="root")
    parser.add_argument("--doris-password", required=True)
    parser.add_argument("--database", default="cdc_verify")
    parser.add_argument("--source-table", default="t_busiform")
    parser.add_argument("--sink-table", default="t_order_master")
    parser.add_argument("--rows", type=int, default=200)
    parser.add_argument("--wait-seconds", type=int, default=300)
    args = parser.parse_args()

    state = {"token": None, "failures": []}

    def check(name, ok, detail=""):
        print(("  PASS " if ok else "  FAIL ") + name + ("" if ok else f"  {detail}"), flush=True)
        if not ok:
            state["failures"].append(f"{name} {detail}")
        return ok

    def api(method, path, payload=None, timeout=120):
        data = json.dumps(payload).encode() if payload is not None else None
        headers = {}
        if data:
            headers["Content-Type"] = "application/json"
        if state["token"]:
            headers["Authorization"] = "Bearer " + state["token"]
        request = urllib.request.Request(args.api + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, json.loads(response.read() or b"{}")
        except urllib.error.HTTPError as error:
            return error.code, json.loads(error.read() or b"{}")

    def docker_mysql(statement, host, port, pwd):
        result = subprocess.run(
            ["docker", "run", "--rm", "--network", "host", "-e", f"MYSQL_PWD={pwd}", "mysql:8.0",
             "mysql", "--protocol=TCP", "-h", host, "-P", port, "-u" + args.doris_user, "-N", "-e", statement],
            capture_output=True, text=True, timeout=120)
        return result.stdout.strip()

    def doris(statement):
        return docker_mysql(statement, "127.0.0.1", args.doris_port, args.doris_password)

    def source(statement):
        result = subprocess.run(
            ["docker", "exec", "-i", args.mysql_host, "mysql", "--protocol=TCP", "-h127.0.0.1",
             "-uroot", f"-p{args.mysql_password}", "-N", args.database, "-e", statement],
            capture_output=True, text=True, timeout=120)
        if result.returncode != 0:
            raise RuntimeError(result.stderr.strip()[:200])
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

    db, src, sink = args.database, args.source_table, args.sink_table
    print(f"== CDC 表级映射：{db}.{src} → {db}.{sink} ==", flush=True)

    code, body = api("POST", "/auth/login", {"username": args.admin_user, "password": args.admin_password})
    assert code == 200, body
    state["token"] = (body.get("data") or {}).get("token")
    check("登录平台", bool(state["token"]), str(body)[:200])

    code, body = api("POST", "/datasources", {
        "name": "e2e-cdc-mysql", "type": "MYSQL", "host": args.mysql_host, "port": 3306,
        "database": db, "username": "root", "password": args.mysql_password})
    check("建 MySQL 数据源", code == 201, f"{code} {body}")
    source_ds = body["data"]["id"]

    code, body = api("POST", "/datasources", {
        "name": "e2e-cdc-doris", "type": "DORIS", "host": args.doris_host,
        "port": int(args.doris_port), "httpPort": int(args.doris_http_port), "database": db,
        "username": args.doris_user, "password": args.doris_password})
    check("建 Doris 数据源", code == 201, f"{code} {body}")
    sink_ds = body["data"]["id"]

    code, body = api("POST", f"/datasources/{source_ds}/test", {})
    detail = (body.get("data") or {}).get("detail", "")
    check("MySQL 探测通过（含 CDC 前置条件）", code == 200 and "FAIL" not in detail.upper(),
          f"{code} {detail[:200]}")
    code, body = api("POST", f"/datasources/{sink_ds}/test", {})
    detail = (body.get("data") or {}).get("detail", "")
    check("Doris 探测通过", code == 200 and "FAIL" not in detail.upper(), f"{code} {detail[:200]}")

    columns = [
        {"sourceColumn": "id", "sinkColumn": "id"},
        {"sourceColumn": "busi_name", "sinkColumn": "order_name"},
        {"sourceColumn": "amount", "sinkColumn": "amount"},
        {"sourceColumn": "created_at", "sinkColumn": "created_at"},
    ]
    code, body = api("POST", "/tasks", {
        "name": "e2e-cdc-rename", "sourceDatasourceId": source_ds, "sinkDatasourceId": sink_ds,
        "parallelism": 1,
        "tables": [{"sourceTable": f"{db}.{src}", "sinkTable": f"{db}.{sink}", "columns": columns}]})
    check("建任务：目标表与源表不同名", code == 201, f"{code} {body}")
    task_id = body["data"]["id"]

    _, version = api("GET", f"/tasks/{task_id}/versions/1")
    yaml = (version.get("data") or {}).get("yamlPreview") or ""
    check("YAML route.sink-table 指向改名表", f'sink-table: "{db}.{sink}"' in yaml, yaml[:300])

    code, body = api("POST", f"/tasks/{task_id}/submit")
    check("提交 CDC 作业", code in (200, 201, 202), f"{code} {body}")
    run_id = (body.get("data") or {}).get("id")
    check("拿到 runId", bool(run_id), str(body)[:200])

    status = poll(lambda: (api("POST", f"/runs/{run_id}/refresh")[1].get("data") or {}).get("status"),
                  lambda s: s in ("RUNNING", "FAILED", "CANCELED", "STOPPED"), timeout=240, interval=5)
    check("作业进入 RUNNING", status == "RUNNING", f"status={status}")

    count = poll(lambda: doris(f"SELECT COUNT(*) FROM {db}.{sink};"),
                 lambda v: v == str(args.rows))
    check(f"快照 {args.rows} 行落到改名后的表", count == str(args.rows), f"实际 [{count}]")

    same = doris(f"SHOW TABLES FROM {db} LIKE '{src}';")
    check("目标端没有同名表（反证：确实写进了改名表）", same == "", f"实际 [{same}]")

    src_name = source(f"SELECT busi_name FROM {src} WHERE id = 1;")
    dst_name = doris(f"SELECT order_name FROM {db}.{sink} WHERE id = 1;")
    check("列改名落对列（busi_name → order_name）", src_name == dst_name and src_name != "",
          f"源 [{src_name}] 目标 [{dst_name}]")

    source(f"INSERT INTO {src} (id, busi_name, amount, created_at) "
           f"VALUES (1001, 'INC-INSERT', 1234.50, '2026-12-10 10:00:00');")
    got = poll(lambda: doris(f"SELECT order_name FROM {db}.{sink} WHERE id = 1001;"),
               lambda v: v == "INC-INSERT", timeout=180)
    check("增量 INSERT 到达改名表", got == "INC-INSERT", f"实际 [{got}]")

    source(f"UPDATE {src} SET amount = 8888.00 WHERE id = 1001;")
    got = poll(lambda: doris(f"SELECT amount FROM {db}.{sink} WHERE id = 1001;"),
               lambda v: v in ("8888.00", "8888"), timeout=180)
    check("增量 UPDATE 生效（amount=8888）", got in ("8888.00", "8888"), f"实际 [{got}]")

    source(f"UPDATE {src} SET busi_name = 'BUSI-UPDATED' WHERE id = 5;")
    got = poll(lambda: doris(f"SELECT order_name FROM {db}.{sink} WHERE id = 5;"),
               lambda v: v == "BUSI-UPDATED", timeout=180)
    check("改名列的增量 UPDATE 生效", got == "BUSI-UPDATED", f"实际 [{got}]")

    source(f"DELETE FROM {src} WHERE id = 6;")
    got = poll(lambda: doris(f"SELECT COUNT(*) FROM {db}.{sink} WHERE id = 6;"),
               lambda v: v == "0", timeout=180)
    check("增量 DELETE 生效（id=6 消失）", got == "0", f"实际 [{got}]")

    code, body = api("POST", f"/runs/{run_id}/stop")
    check("停止作业（drain，生成保存点）", code in (200, 202), f"{code} {body}")
    final = poll(lambda: (api("POST", f"/runs/{run_id}/refresh")[1].get("data") or {}).get("status"),
                 lambda s: s in ("STOPPED", "CANCELED", "FINISHED", "FAILED"), timeout=300, interval=5)
    check("作业已停止", final in ("STOPPED", "CANCELED", "FINISHED"), f"status={final}")

    print("\n== 汇总 ==", flush=True)
    if state["failures"]:
        print(f"{len(state['failures'])} 项失败：")
        for item in state["failures"]:
            print("  - " + item)
        return 1
    print("全部断言通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
