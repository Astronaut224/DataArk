#!/usr/bin/env bash
# 鉴权冒烟（B12）：真实进程上验证「未登录拦、登录通、登出失效」。
#
# 为什么除了单元/接口测试还要跑这个：MockMvc 不经过真实 Servlet 容器与过滤器顺序，
# 而鉴权最容易在「过滤器注册顺序/静态资源放行」这类真实装配上出错。
#
# 用法：bash tests/auth-smoke/run.sh
set -euo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$ROOT_DIR/tests/auth-smoke/.work"
DB="$WORK/dataark.db"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
API_PORT="${AUTH_SMOKE_PORT:-18096}"
PY="$(command -v python3 || command -v python)"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
ADMIN_USER="smoke-admin"
ADMIN_PASS="Smoke-Admin-Pass-9"
FAILED=0

log() { printf '\n\033[1;36m[auth] %s\033[0m\n' "$*"; }
check() {
  if [[ "$2" == "$3" ]]; then
    printf '  \033[32mPASS\033[0m %s\n' "$1"
  else
    printf '  \033[31mFAIL\033[0m %s（期望 %s，实际 %s）\n' "$1" "$3" "$2"
    FAILED=$((FAILED + 1))
  fi
}
to_native() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }

cleanup() {
  local code=$?
  log "清理"
  [[ -n "${PLATFORM_PID:-}" ]] && { kill "$PLATFORM_PID" 2>/dev/null || true; wait "$PLATFORM_PID" 2>/dev/null || true; }
  rm -rf "$WORK"
  exit "$code"
}
trap cleanup EXIT

mkdir -p "$WORK"
[[ -f "$JAR" ]] || { echo "缺少 jar：先 mvn -DskipTests package" >&2; exit 1; }

log "启动平台（空库 + 指定管理员密码）"
DATAARK_ADMIN_USERNAME="$ADMIN_USER" DATAARK_ADMIN_PASSWORD="$ADMIN_PASS" \
"$JAVA_BIN" -jar "$(to_native "$JAR")" \
  --server.port="$API_PORT" \
  --dataark.storage.sqlite-path="$(to_native "$DB")" \
  --dataark.security.master-key="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=" \
  --dataark.security.master-key-id=smoke-k1 \
  > "$WORK/platform.log" 2>&1 &
PLATFORM_PID=$!
for i in $(seq 1 90); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]] && break
  [[ $i -eq 90 ]] && { tail -30 "$WORK/platform.log" >&2; exit 1; }
  sleep 1
done
API="http://127.0.0.1:$API_PORT/api/v1"

log "未登录访问受保护接口"
CODE=$(curl -s -o "$WORK/anon.json" -w '%{http_code}' "$API/datasources")
check "未登录返回 401" "$CODE" "401"
check "401 有可读提示" "$("$PY" -c 'import json,sys;print("UNAUTHORIZED" in open(sys.argv[1]).read())' "$WORK/anon.json")" "True"

log "健康检查保持公开（否则没法探活）"
check "健康检查无需登录" "$(curl -s -o /dev/null -w '%{http_code}' "$API/health")" "200"

log "错误密码"
CODE=$(curl -s -o "$WORK/bad.json" -w '%{http_code}' -X POST "$API/auth/login" \
  -H 'Content-Type: application/json' -d "{\"username\":\"$ADMIN_USER\",\"password\":\"wrong-pass\"}")
check "错误密码返回 401" "$CODE" "401"
check "文案不暴露账号是否存在" "$("$PY" -c 'import json,sys;print(json.load(open(sys.argv[1]))["message"]=="用户名或密码不正确")' "$WORK/bad.json")" "True"

log "正确密码登录"
curl -s -o "$WORK/login.json" -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}"
TOKEN=$("$PY" -c 'import json,sys;print(json.load(open(sys.argv[1]))["data"]["token"])' "$WORK/login.json")
check "登录拿到 token" "$([[ ${#TOKEN} -ge 32 ]] && echo yes || echo no)" "yes"
check "登录响应不含密码哈希" "$(grep -c '\$2[aby]\$' "$WORK/login.json" || true)" "0"

log "带 token 访问"
check "带 token 可读数据源" "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$API/datasources")" "200"
check "带 token 可查当前用户" "$(curl -s -H "Authorization: Bearer $TOKEN" "$API/auth/me" | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["username"])')" "$ADMIN_USER"

log "伪造 token"
check "伪造 token 返回 401" "$(curl -s -o /dev/null -w '%{http_code}' -H 'Authorization: Bearer forged-token' "$API/datasources")" "401"

log "业务动作的审计归属（B41）"
# 只读打开元数据库：真实进程边写边读，验证的是落到磁盘的审计行，而不是内存里的对象
sql1() {
  "$PY" -c 'import sqlite3,sys
con = sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True)
print(con.execute(sys.argv[2]).fetchone()[0])' "$DB" "$1"
}
DS_NAME="smoke-ds-$RANDOM"
check "创建数据源返回 201" "$(curl -s -o "$WORK/ds.json" -w '%{http_code}' -X POST "$API/datasources" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d "{\"name\":\"$DS_NAME\",\"type\":\"MYSQL\",\"host\":\"127.0.0.1\",\"port\":3306,\"database\":\"demo\",\"username\":\"reader\",\"password\":\"Q#Smoke-1\"}")" "201"
check "业务动作审计归属登录用户" \
  "$(sql1 "SELECT actor FROM sync_audit_log WHERE action='DATASOURCE_CREATE' AND detail LIKE 'type=%' ORDER BY id DESC LIMIT 1")" \
  "$ADMIN_USER"
check "登录成功审计归属登录用户" \
  "$(sql1 "SELECT actor FROM sync_audit_log WHERE action='LOGIN_SUCCESS' ORDER BY id DESC LIMIT 1")" \
  "$ADMIN_USER"
check "登录失败记为 FAILED（不能一律 SUCCESS）" \
  "$(sql1 "SELECT result FROM sync_audit_log WHERE action='LOGIN_FAILED' ORDER BY id DESC LIMIT 1")" \
  "FAILED"
check "没有请求驱动的动作被误记成 system" \
  "$(sql1 "SELECT COUNT(*) FROM sync_audit_log WHERE actor='system'")" "0"

log "审计查询接口（B11）"
check "匿名查审计 401" "$(curl -s -o /dev/null -w '%{http_code}' "$API/audit-logs")" "401"
check "ADMIN 可查审计" "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$API/audit-logs")" "200"
check "审计查询返回分页结构且能查到刚创建的数据源" \
  "$(curl -s -H "Authorization: Bearer $TOKEN" \
      "$API/audit-logs?action=DATASOURCE_CREATE&keyword=smoke-ds-&size=10" \
      | "$PY" -c 'import json,sys
d = json.load(sys.stdin)["data"]
print(d["total"] >= 1 and len(d["items"]) >= 1 and d["size"] == 10 and d["page"] == 1)')" \
  "True"
check "审计查询按非法参数拒绝（400，不静默忽略）" \
  "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$API/audit-logs?result=UNKNOWN")" "400"
check "审计查询不产生新的审计行（否则结果集会被自己的查询污染）" \
  "$(sql1 "SELECT COUNT(*) FROM sync_audit_log WHERE action LIKE '%AUDIT%'")" "0"
check "审计动作清单可查" \
  "$(curl -s -H "Authorization: Bearer $TOKEN" "$API/audit-logs/actions" \
      | "$PY" -c 'import json,sys
print("DATASOURCE_CREATE" in json.load(sys.stdin)["data"])')" \
  "True"

log "越权拒绝留痕（B42）"
# 造一个只读账号，让它反复调写接口：应当有记录，但**记录条数远少于请求数**
VIEWER_USER="smoke-viewer"
VIEWER_PASS="Smoke-Viewer-Pass-9"
curl -s -o /dev/null -X POST "$API/auth/users" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$VIEWER_USER\",\"password\":\"$VIEWER_PASS\",\"role\":\"VIEWER\"}"
VIEWER_TOKEN=$(curl -s -X POST "$API/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"$VIEWER_USER\",\"password\":\"$VIEWER_PASS\"}" \
  | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["token"])')

# 先单独验证状态码（这本身也是第 1 次越权请求），再连打 20 次，
# 这样"回写后的次数"与"总请求数"能对上，断言可以写精确值而不是 >=N
check "越权请求返回 403" \
  "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$API/tasks" -H "Authorization: Bearer $VIEWER_TOKEN")" "403"

for _ in $(seq 1 20); do
  curl -s -o /dev/null -X POST "$API/tasks" -H "Authorization: Bearer $VIEWER_TOKEN" \
    -H 'Content-Type: application/json' -d '{}'
done
# 定时回写默认 15 秒一轮：等过一轮才能验证"次数被写回"这件事本身，
# 只等 1 秒只能看到首条 count=1，证明不了聚合在工作
sleep 17
check "越权被记入审计（能查到是谁）" \
  "$(sql1 "SELECT actor FROM sync_audit_log WHERE action='ACCESS_DENIED' ORDER BY id DESC LIMIT 1")" \
  "$VIEWER_USER"
check "21 次越权只落 1 条记录（限流采样，否则审计表会被刷爆）" \
  "$(sql1 "SELECT COUNT(*) FROM sync_audit_log WHERE action='ACCESS_DENIED'")" "1"
DENIED_COUNT=$(sql1 "SELECT detail FROM sync_audit_log WHERE action='ACCESS_DENIED' ORDER BY id DESC LIMIT 1")
check "累计次数被回写到 detail（证明聚合在工作，而不只是记了第一条）" \
  "$(printf '%s' "$DENIED_COUNT" | sed -n 's/.*count=\([0-9]*\).*/\1/p')" "21"
check "审计里不出现 token 或密码" \
  "$(sql1 "SELECT COUNT(*) FROM sync_audit_log WHERE action='ACCESS_DENIED' AND (detail LIKE '%$VIEWER_TOKEN%' OR detail LIKE '%$VIEWER_PASS%' OR object_id LIKE '%$VIEWER_TOKEN%')")" \
  "0"
check "正常请求不产生越权记录（管理员访问同一接口）" \
  "$(sql1 "SELECT COUNT(*) FROM sync_audit_log WHERE action='ACCESS_DENIED' AND actor<>'$VIEWER_USER'")" "0"

log "登出后 token 立即失效"
curl -s -o /dev/null -X POST "$API/auth/logout" -H "Authorization: Bearer $TOKEN"
check "登出后原 token 失效" "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$API/datasources")" "401"

log "日志里不得出现明文密码或 token"
check "日志无明文密码" "$(grep -c "$ADMIN_PASS" "$WORK/platform.log" || true)" "0"
check "日志无 token 明文" "$(grep -c "$TOKEN" "$WORK/platform.log" || true)" "0"

log "汇总"
if [[ $FAILED -eq 0 ]]; then
  printf '\033[32m全部断言通过\033[0m\n'
else
  printf '\033[31m%d 项断言失败\033[0m\n' "$FAILED"
  exit 1
fi
