#!/usr/bin/env bash
# 备份恢复演练（T011）：证明「恢复后数据回来了，而且数据源密码还能解密」。
#
# 为什么必须做这个演练：备份脚本能跑通不等于恢复可用。最典型的假恢复是
#   「库恢复了、服务起得来、但所有数据源连接测试全失败」——
# 因为备份不含主密钥，用错密钥时数据库本身完全正常，只是密文解不开。
# 所以这里用**连接测试**作为验收点，而不是只看行数。
#
# 用法：bash tests/backup-restore/run.sh
# 依赖：docker、java 21、python3
set -euo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$ROOT_DIR/tests/backup-restore/.work"
DB="$WORK/dataark.db"
BACKUPS="$WORK/backups"
PY="$(command -v python3 || command -v python)"
# 随机串统一用 python（/dev/urandom 在部分环境不存在）
rand() { "$PY" -c "import secrets,sys;print(secrets.token_urlsafe(int(sys.argv[1])))" "$1"; }

MYSQL_CONTAINER="dataark-br-mysql"
MYSQL_PORT="${BR_MYSQL_PORT:-13307}"
MYSQL_PWD_E2E="${BR_MYSQL_PWD:-$(rand 12)}"
API_PORT="${BR_API_PORT:-18098}"
MASTER_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
# B12 起平台默认要求登录：脚本必须真实登录后带 token，否则所有请求都是 401
ADMIN_USER="br-admin"
ADMIN_PASS="Br-Admin-Pass-9"
TOKEN=""
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
FAILED=0

log() { printf '\n\033[1;36m[br] %s\033[0m\n' "$*"; }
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
  docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
  rm -rf "$WORK"
  exit "$code"
}
trap cleanup EXIT

# 统一带上 token：B12 起除 health/login 外都需要认证
api() {
  if [[ -n "${TOKEN:-}" ]]; then
    curl -s -m 30 -H "Authorization: Bearer $TOKEN" "$@"
  else
    curl -s -m 30 "$@"
  fi
}

# 登录拿 token。注意：会话存在**进程内存**里，每次重启平台都必须重新登录。
login() {
  local body
  body=$(curl -s -m 30 -X POST "$API/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASS\"}")
  TOKEN=$(printf '%s' "$body" | "$PY" -c 'import json,sys
try:
    print(json.load(sys.stdin)["data"]["token"])
except Exception:
    print("")')
  [[ -n "$TOKEN" ]] || { echo "登录失败：$body" >&2; return 1; }
}

start_platform() {
  DATAARK_ADMIN_USERNAME="$ADMIN_USER" DATAARK_ADMIN_PASSWORD="$ADMIN_PASS" \
  "$JAVA_BIN" -jar "$(to_native "$JAR")" \
    --server.port="$API_PORT" \
    --dataark.storage.sqlite-path="$(to_native "$DB")" \
    --dataark.security.master-key="$MASTER_KEY" \
    --dataark.security.master-key-id=br-k1 \
    >> "$WORK/platform.log" 2>&1 &
  PLATFORM_PID=$!
  for i in $(seq 1 90); do
    if [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]]; then
      return 0
    fi
    kill -0 "$PLATFORM_PID" 2>/dev/null || { tail -20 "$WORK/platform.log" >&2; return 1; }
    sleep 1
  done
  return 1
}

stop_platform() {
  [[ -n "${PLATFORM_PID:-}" ]] || return 0
  kill "$PLATFORM_PID" 2>/dev/null || true
  wait "$PLATFORM_PID" 2>/dev/null || true
  PLATFORM_PID=""
  sleep 1
}

mkdir -p "$WORK" "$BACKUPS"
[[ -f "$JAR" ]] || { echo "缺少 jar，请先 mvn -DskipTests package" >&2; exit 1; }

log "启动隔离 MySQL（连接测试用）"
docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
docker run -d --name "$MYSQL_CONTAINER" -e MYSQL_ROOT_PASSWORD="$MYSQL_PWD_E2E" \
  -e MYSQL_DATABASE=br_demo -p "$MYSQL_PORT:3306" mysql:8.0 >/dev/null
for i in $(seq 1 60); do
  docker exec "$MYSQL_CONTAINER" mysqladmin ping -h127.0.0.1 -uroot -p"$MYSQL_PWD_E2E" --silent >/dev/null 2>&1 && break
  [[ $i -eq 60 ]] && { echo "MySQL 未就绪" >&2; exit 1; }
  sleep 1
done

log "启动平台（临时库）"
start_platform || { echo "平台启动失败" >&2; exit 1; }
API="http://127.0.0.1:$API_PORT/api/v1"
login || exit 1

log "准备数据：1 个带密码的数据源 + 1 个任务"
DS_ID=$(api -X POST "$API/datasources" -H 'Content-Type: application/json' -d "{
  \"name\":\"br-mysql\",\"type\":\"MYSQL\",\"host\":\"127.0.0.1\",\"port\":$MYSQL_PORT,
  \"database\":\"br_demo\",\"username\":\"root\",\"password\":\"$MYSQL_PWD_E2E\"}" \
  | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["id"])')
DS_DORIS=$(api -X POST "$API/datasources" -H 'Content-Type: application/json' -d '{
  "name":"br-doris","type":"DORIS","host":"127.0.0.1","port":9030,"httpPort":8030,
  "database":"br_demo","username":"root","password":"unused"}' \
  | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["id"])')
TASK_ID=$(api -X POST "$API/tasks" -H 'Content-Type: application/json' -d "{
  \"name\":\"br-task\",\"sourceDatasourceId\":\"$DS_ID\",\"sinkDatasourceId\":\"$DS_DORIS\",
  \"tables\":[{\"sourceTable\":\"br_demo.t\",\"sinkTable\":\"br_demo.t\",
    \"columns\":[{\"sourceColumn\":\"id\",\"sinkColumn\":\"id\"}]}]}" \
  | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["id"])')
check "数据源已创建" "${DS_ID:0:2}" "ds"
check "任务已创建" "${TASK_ID:0:4}" "task"

CONN_BEFORE=$(api -X POST "$API/datasources/$DS_ID/test" | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["success"])')
check "备份前连接测试通过（密文可解密）" "$CONN_BEFORE" "True"

log "执行备份"
DATAARK_STORAGE_PATH="$DB" DATAARK_BACKUP_DIR="$BACKUPS" DATAARK_MASTER_KEY_ID=br-k1 \
  bash "$ROOT_DIR/deploy/scripts/backup.sh" --db "$DB" --out "$BACKUPS" | tail -3
BACKUP_FILE=$(ls -t "$BACKUPS"/dataark-*.db | head -1)
[[ -f "$BACKUP_FILE.manifest.json" ]] || { echo "缺少 manifest" >&2; exit 1; }
check "备份文件已生成" "$([[ -s "$BACKUP_FILE" ]] && echo yes || echo no)" "yes"

log "制造丢失：停服务 → 删库 → 恢复"
stop_platform
rm -f "$DB" "$DB-wal" "$DB-shm"
check "库已删除（模拟灾难）" "$([[ -f "$DB" ]] && echo yes || echo no)" "no"

bash "$ROOT_DIR/deploy/scripts/restore.sh" "$BACKUP_FILE" --db "$DB" | tail -4
check "恢复后库文件存在" "$([[ -f "$DB" ]] && echo yes || echo no)" "yes"

log "重启平台并验证恢复完整性"
start_platform || { echo "平台重启失败" >&2; exit 1; }
login || exit 1

DS_COUNT=$(api "$API/datasources" | "$PY" -c 'import json,sys;print(len(json.load(sys.stdin)["data"]))')
TASK_COUNT=$(api "$API/tasks" | "$PY" -c 'import json,sys;print(len(json.load(sys.stdin)["data"]))')
check "数据源已恢复（2 个）" "$DS_COUNT" "2"
check "任务已恢复（1 个）" "$TASK_COUNT" "1"

CONN_AFTER=$(api -X POST "$API/datasources/$DS_ID/test" | "$PY" -c 'import json,sys;print(json.load(sys.stdin)["data"]["success"])')
check "恢复后连接测试通过（主密钥匹配、密文可解密）" "$CONN_AFTER" "True"

TASK_AFTER=$(api "$API/tasks/$TASK_ID" | "$PY" -c 'import json,sys;d=json.load(sys.stdin)["data"];print(d["id"])')
check "任务详情可读（版本与表映射完整）" "$TASK_AFTER" "$TASK_ID"

log "负向验证：用错误主密钥恢复，连接测试必须失败（否则说明我们没真正校验密钥）"
stop_platform
cp "$BACKUP_FILE" "$WORK/wrong-key.db"
"$JAVA_BIN" -jar "$(to_native "$JAR")" \
  --server.port="$API_PORT" \
  --dataark.storage.sqlite-path="$(to_native "$WORK/wrong-key.db")" \
  --dataark.security.master-key="$("$PY" -c 'import base64,secrets;print(base64.b64encode(secrets.token_bytes(32)).decode())')" \
  --dataark.security.master-key-id=wrong-key \
  >> "$WORK/platform-wrong.log" 2>&1 &
PLATFORM_PID=$!
for i in $(seq 1 60); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]] && break
  sleep 1
done
# 必须真的登录成功再断言：否则 401 也会被下面的判定当成「不是 True」，
# 测试就会因为「没登录」而假通过，根本没验证到错误主密钥这件事
login || { echo "错误主密钥实例上无法登录（用户表应来自恢复的库，不受主密钥影响）" >&2; exit 1; }
WRONG_RAW=$(api -X POST "$API/datasources/$DS_ID/test" || true)
echo "  响应：$(printf '%s' "$WRONG_RAW" | head -c 160)"
# 期望「不是 True」：可能是 graceful 的 success=false，也可能是 400/500（解密失败）
WRONG_VERDICT=$(printf '%s' "$WRONG_RAW" | "$PY" -c '
import json,sys
raw=sys.stdin.read()
try:
    d=json.loads(raw)
    print("False" if d.get("data",{}).get("success") is not True else "True")
except Exception:
    print("rejected")
' 2>/dev/null || echo "rejected")
[[ "$WRONG_VERDICT" != "True" ]] && WRONG_VERDICT="not-true"
check "错误主密钥下连接测试不通（说明恢复必须配对密钥）" "$WRONG_VERDICT" "not-true"

log "审计保留期脚本：dry-run 只报数不删，--apply 才删且只删过期行（B11）"
# 造一条「400 天前」的审计记录，才能真正走到清理分支
# （刚恢复的库里记录的审计都是刚刚发生的，30/180 天窗口内没有可删数据）
OLD_TS=$("$PY" -c 'from datetime import datetime,timedelta,timezone
print((datetime.now(timezone.utc)-timedelta(days=400)).strftime("%Y-%m-%dT%H:%M:%S")+".000000000Z")')
"$PY" - "$DB" "$OLD_TS" <<'PY'
import sqlite3, sys
con = sqlite3.connect(sys.argv[1])
con.execute("INSERT INTO sync_audit_log (actor, action, object_type, object_id, result, detail, created_at)"
            " VALUES ('system','BR_OLD_PROBE','task','probe','SUCCESS','retention-probe',?)", (sys.argv[2],))
con.commit(); con.close()
PY
audit_count() { "$PY" -c 'import sqlite3,sys;print(sqlite3.connect(sys.argv[1]).execute("SELECT COUNT(1) FROM sync_audit_log").fetchone()[0])' "$DB"; }
audit_old_probe() { "$PY" -c 'import sqlite3,sys;print(sqlite3.connect(sys.argv[1]).execute("SELECT COUNT(1) FROM sync_audit_log WHERE action=\"BR_OLD_PROBE\"").fetchone()[0])' "$DB"; }

AUDIT_BEFORE=$(audit_count)
RETENTION_OUT=$(bash "$ROOT_DIR/deploy/scripts/audit-retention.sh" --db "$DB" --days 180 2>&1 || true)
printf '%s\n' "$RETENTION_OUT" | sed 's/^/  /'
check "dry-run 报出可清理条数" "$(printf '%s' "$RETENTION_OUT" | grep -c '命中清理条件：1 条' || true)" "1"
check "dry-run 明确说明未删除" "$(printf '%s' "$RETENTION_OUT" | grep -c '未删除任何数据' || true)" "1"
check "dry-run 后审计行数不变" "$(audit_count)" "$AUDIT_BEFORE"
check "dry-run 后过期行仍在" "$(audit_old_probe)" "1"
check "拒绝过小的保留天数（--days 0 必须报错退出）" \
  "$(bash "$ROOT_DIR/deploy/scripts/audit-retention.sh" --db "$DB" --days 0 >/dev/null 2>&1; echo $?)" "2"

APPLY_OUT=$(bash "$ROOT_DIR/deploy/scripts/audit-retention.sh" --db "$DB" --days 180 --apply 2>&1 || true)
printf '%s\n' "$APPLY_OUT" | sed 's/^/  /'
check "--apply 只删过期行（旧探针被删）" "$(audit_old_probe)" "0"
check "--apply 不误删未过期审计" "$(audit_count)" "$((AUDIT_BEFORE - 1))"

log "汇总"
if [[ $FAILED -eq 0 ]]; then
  printf '\033[32m全部断言通过\033[0m\n'
else
  printf '\033[31m%d 项断言失败\033[0m\n' "$FAILED"
  exit 1
fi
