#!/usr/bin/env bash
#
# HTTP 级冒烟：登录 → 提交 → 轮询到 RUNNING → 停止 → 轮询到 STOPPED。
#
# 用途：`run.sh --no-browser` 时快速确认"后端 + stub 引擎 + 状态机"这段通了，
# 把浏览器问题与环境问题分开排查。成功时最后一行打印 run id。
set -euo pipefail

BASE="${1:?用法: http-smoke.sh <base> <taskId> <adminPassword>}"
TASK_ID="${2:?用法: http-smoke.sh <base> <taskId> <adminPassword>}"
PASSWORD="${3:?用法: http-smoke.sh <base> <taskId> <adminPassword>}"

json_get() {
  python -c "import json,sys
cur=json.load(sys.stdin)
for key in sys.argv[1].split('.'):
    cur=cur[key]
print(cur)" "$1"
}

echo "登录（真实鉴权，与浏览器同一条路径）"
TOKEN="$(curl -s -X POST "$BASE/api/v1/auth/login" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$PASSWORD\"}" | json_get 'data.token')" || {
  echo "登录失败" >&2
  exit 1
}
[ -n "$TOKEN" ] || { echo "登录未返回 token" >&2; exit 1; }
AUTH="Authorization: Bearer $TOKEN"

echo "提交任务 $TASK_ID"
SUBMIT_BODY="$(curl -s -X POST "$BASE/api/v1/tasks/$TASK_ID/submit" \
  -H "$AUTH" -H 'Content-Type: application/json' -d '{}')"
if [ -z "$SUBMIT_BODY" ]; then
  echo "提交返回空响应（后端未就绪或端口不对）" >&2
  exit 1
fi
RUN_ID="$(printf '%s' "$SUBMIT_BODY" | json_get 'data.id')" || {
  echo "提交失败，响应：$SUBMIT_BODY" >&2
  exit 1
}
echo "run=$RUN_ID"

wait_status() {
  local want="$1" timeout="$2" current=""
  for _ in $(seq 1 "$timeout"); do
    current="$(curl -s "$BASE/api/v1/runs/$RUN_ID" -H "$AUTH" | json_get 'data.status')"
    if [ "$current" = "$want" ]; then
      return 0
    fi
    if [ "$want" = "STOPPED" ] && [ "$current" = "FINISHED" ]; then
      return 0
    fi
    sleep 1
  done
  echo "等待 $want 超时（当前 $current）" >&2
  return 1
}

wait_status RUNNING 30
echo "状态：RUNNING"

echo "请求优雅停止"
curl -s -X POST "$BASE/api/v1/runs/$RUN_ID/stop" -H "$AUTH" >/dev/null
wait_status STOPPED 60
echo "状态：STOPPED"

echo "$RUN_ID"
