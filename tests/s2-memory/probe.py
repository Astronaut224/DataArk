#!/usr/bin/env python3
"""环境现状探针：登录 → 列任务 / 数据源 / 历史核对作业 → 关键表行数。"""
from __future__ import annotations

import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "tests", "etl-p3-orchestration"))

import driver as p3  # noqa: E402

p3.SECRETS = p3.load_secrets()
p3.login()

st, tasks = p3.api("GET", "/api/v1/tasks")
print("tasks:", st, json.dumps([{k: t.get(k) for k in ("id", "name", "status", "parallelism")} for t in (tasks.get("data") or [])], ensure_ascii=False)[:1500])

st, ds = p3.api("GET", "/api/v1/datasources")
print("datasources:", st, json.dumps([{k: d.get(k) for k in ("id", "name", "type")} for d in (ds.get("data") or [])], ensure_ascii=False)[:800])

st, jobs = p3.api("GET", "/api/v1/reconciliations?limit=50")
data = jobs.get("data") or []
if isinstance(data, dict):
    data = data.get("items") or data.get("content") or []
print("reconciliations:", st, "count=", len(data))
for j in data[:12]:
    print("   ", j.get("id"), j.get("status"), j.get("tableName"), "keys=", j.get("maxKeys"),
          "shards=", j.get("shardCount"), "srcKeys=", j.get("sourceKeys"), j.get("createdAt"))

for sql in (
    "SELECT COUNT(*) FROM p3_verify.scale_src",
    "SELECT COUNT(*) FROM p3_verify.scale_dst",
    "SELECT COUNT(*) FROM p3_verify.p3_orders",
):
    try:
        out = p3.mysql_root(sql).strip().splitlines()
        print(sql, "=>", out[-1] if out else "?")
    except Exception as exc:  # noqa: BLE001
        print(sql, "=> ERROR", exc)
