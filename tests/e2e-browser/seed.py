#!/usr/bin/env python3
"""为浏览器 E2E 造最小数据集：一个 MySQL 源 + 一个 Doris 目标 + 一张表映射的任务。

为什么要造数：运行页的"启动/停止"必须有任务，而通过 UI 从零建三个对象
（数据源×2 + 任务）会把 E2E 变成"顺便测表单"，掩盖掉真正要验的状态流转。
所以造数走 API，浏览器只负责验证**运行页**这一段。

注意：数据源密码只需能被平台加密保存即可；作业是 stub 出来的，
不会有任何真实连接（这也是本脚本能在无集群环境下跑的原因）。
"""

import json
import sys
import urllib.error
import urllib.request
import uuid


def login(base, password):
    """真实登录拿 token：E2E 启用鉴权（前端的路由守卫本来就要求登录）。"""
    body = call(base, "POST", "/api/v1/auth/login", {"username": "admin", "password": password})
    return body["data"]["token"]


def call(base, method, path, payload=None, token=None):
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(base + path, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            body = response.read().decode("utf-8")
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as error:
        body = error.read().decode("utf-8")
        raise SystemExit(f"{method} {path} → {error.code}: {body}") from error


def create_datasource(base, token, name, kind, database, port, http_port=None):
    payload = {
        "name": name,
        "type": kind,
        "host": "127.0.0.1",
        "port": port,
        "database": database,
        "username": "reader",
        "password": "E2E#Browser-1",
    }
    if http_port:
        payload["httpPort"] = http_port
    data = call(base, "POST", "/api/v1/datasources", payload, token)["data"]
    return data["id"]


def main() -> None:
    base, out_path, password = sys.argv[1], sys.argv[2], sys.argv[3]
    suffix = uuid.uuid4().hex[:8]
    token = login(base, password)

    source_id = create_datasource(base, token, f"e2e-mysql-{suffix}", "MYSQL", "demo", 3306)
    sink_id = create_datasource(base, token, f"e2e-doris-{suffix}", "DORIS", "ods", 9030, http_port=8030)

    task = call(base, "POST", "/api/v1/tasks", {
        "name": f"e2e-订单同步-{suffix}",
        "sourceDatasourceId": source_id,
        "sinkDatasourceId": sink_id,
        "serverId": "88000-88004",
        "tables": [{
            "sourceTable": "demo.orders",
            "sinkTable": "ods.orders",
            "columns": [
                {"sourceColumn": "id", "sinkColumn": "id"},
                {"sourceColumn": "amount", "sinkColumn": "amount"},
            ],
        }],
    }, token)["data"]

    with open(out_path, "w", encoding="utf-8") as handle:
        json.dump({
            "taskId": task["id"],
            "taskName": task["name"],
            "sourceDatasourceId": source_id,
            "sinkDatasourceId": sink_id,
        }, handle, ensure_ascii=False, indent=2)
    print(f"已造数：task={task['id']} name={task['name']}")


if __name__ == "__main__":
    main()
