#!/usr/bin/env bash
# 批次 S / T09：受限 SQL 表输入的真实 MySQL + Doris + Flink CDC 端到端验收。
#
# 复用一套已启动的本地全栈（deploy/scripts/loop-stack.sh up）中的 MySQL/Doris/Flink，
# 另起一个隔离平台实例（独立 SQLite 卷、随机管理员与主密钥、显式 ETL=true）。
# 只创建/清理测试库 t09_sql 与平台容器/卷，不修改 ark_demo 或原 .loop 数据。
#
# 前置：E2E_ENGINE_SOURCE_CONTAINER 指向已启动的 loop 平台容器，供脚本继承镜像/网络/引擎挂载与
# Flink、Flink CDC 路径；源容器自身的 ETL 开关不必为 true，隔离平台会显式设置 ETL=true、
# L4=required。若未传 E2E_PLATFORM_JAR，则源容器的 /app/app.jar 会被挂载。
#
# 用法：
#   source .loop/secrets.env
#   export E2E_ENGINE_SOURCE_CONTAINER=dataark-loop-dataark-server-1
#   export E2E_MYSQL_CONTAINER=dataark-loop-mysql-1
#   export E2E_DORIS_CONTAINER=dataark-loop-doris-fe-1
#   export E2E_MYSQL_APP_PASSWORD="$DATAARK_LOOP_MYSQL_APP_PASSWORD"
#   export E2E_DORIS_APP_PASSWORD="$DATAARK_LOOP_DORIS_PASSWORD"
#   bash tests/e2e-sql/run.sh
#
# 可选：E2E_API_PORT(18299) / E2E_SQL_DB(t09_sql) / E2E_WAIT_SECONDS(300) /
#       E2E_KEEP=1（失败时保留平台与测试库）；E2E_MYSQL_APP_USER/E2E_DORIS_APP_USER(默认 dataark)；
#       E2E_PLATFORM_JAR（可选：显式指定本轮新构建的 jar，不覆盖 loop 栈现有 jar）；
#       E2E_MIN_FREE_MEMORY_MB（默认 0：仅隔离平台关闭宿主机物理内存余量准入；T09 不验证排队/容量准入，
#       避免小内存开发机上真实 CDC 作业因队列不启动）。
set -euo pipefail
# Git Bash/MSYS 会把 `docker run --env ...=/opt/flink-cdc` 当成宿主 POSIX 路径改写为
# `C:/Program Files/Git/opt/flink-cdc`，导致容器内 L4 找不到 CDC 目录。Docker 参数不做路径转换。
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
VERIFY_PY="$ROOT_DIR/tests/e2e-sql/verify.py"
if command -v cygpath >/dev/null 2>&1; then VERIFY_PY="$(cygpath -m "$VERIFY_PY")"; fi
API_PORT="${E2E_API_PORT:-18299}"
DB="${E2E_SQL_DB:-t09_sql}"
SRC="t09_orders"
SINK="t09_orders_out"
PLAT_NAME="dataark-sql-e2e-platform"
VOL_NAME="dataark-sql-e2e-data"

log() { printf '\n\033[1;36m[e2e-sql] %s\033[0m\n' "$*"; }
fail() { printf '\n\033[1;31m[e2e-sql] 失败：%s\033[0m\n' "$*" >&2; exit 1; }

: "${E2E_ENGINE_SOURCE_CONTAINER:?需要 E2E_ENGINE_SOURCE_CONTAINER（已开启 ETL 的 loop 平台容器）}"
: "${E2E_MYSQL_CONTAINER:?需要 E2E_MYSQL_CONTAINER}"
: "${E2E_DORIS_CONTAINER:?需要 E2E_DORIS_CONTAINER}"
: "${E2E_MYSQL_APP_PASSWORD:?需要 E2E_MYSQL_APP_PASSWORD（不要写入仓库）}"
: "${E2E_DORIS_APP_PASSWORD:?需要 E2E_DORIS_APP_PASSWORD（不要写入仓库）}"
MYSQL_APP_USER="${E2E_MYSQL_APP_USER:-dataark}"
DORIS_APP_USER="${E2E_DORIS_APP_USER:-dataark}"
MYSQL_APP_PWD="$E2E_MYSQL_APP_PASSWORD"
DORIS_APP_PWD="$E2E_DORIS_APP_PASSWORD"
[[ "$DB" =~ ^[A-Za-z0-9_]+$ ]] || fail "E2E_SQL_DB 只允许字母数字下划线：$DB"
[[ "$MYSQL_APP_USER" =~ ^[A-Za-z0-9_]+$ ]] || fail "E2E_MYSQL_APP_USER 非法"
[[ "$DORIS_APP_USER" =~ ^[A-Za-z0-9_]+$ ]] || fail "E2E_DORIS_APP_USER 非法"

PY="$(command -v python3 || command -v python || true)"
[[ -n "$PY" ]] || fail "需要 python3"
command -v docker >/dev/null || fail "需要 docker"
command -v curl >/dev/null || fail "需要 curl"

for container in "$E2E_ENGINE_SOURCE_CONTAINER" "$E2E_MYSQL_CONTAINER" "$E2E_DORIS_CONTAINER"; do
  [[ "$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null || true)" == "true" ]] \
    || fail "容器不存在或未运行：$container"
done

IMAGE="${E2E_PLATFORM_IMAGE:-$(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{.Config.Image}}')}"
NET="$(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
[[ -n "$NET" ]] || fail "无法确定源容器网络"
PLATFORM_JAR="${E2E_PLATFORM_JAR:-}"
if [[ -n "$PLATFORM_JAR" ]]; then
  if command -v cygpath >/dev/null 2>&1; then PLATFORM_JAR="$(cygpath -m "$PLATFORM_JAR")"; fi
  [[ -f "$PLATFORM_JAR" ]] || fail "E2E_PLATFORM_JAR 不存在：$PLATFORM_JAR"
fi
MYSQL_HOST_FOR_PLATFORM="${E2E_MYSQL_HOST_FOR_PLATFORM:-mysql}"
MYSQL_PORT_FOR_PLATFORM="${E2E_MYSQL_PORT_FOR_PLATFORM:-3306}"
DORIS_HOST_FOR_PLATFORM="${E2E_DORIS_HOST_FOR_PLATFORM:-doris-fe}"
DORIS_QUERY_PORT_FOR_PLATFORM="${E2E_DORIS_PORT_FOR_PLATFORM:-9030}"
DORIS_HTTP_PORT_FOR_PLATFORM="${E2E_DORIS_HTTP_PORT_FOR_PLATFORM:-8030}"

ADMIN_USER="e2e-sql-admin"
ADMIN_PWD="$("$PY" -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')"
MASTER_KEY="$("$PY" -c 'import base64,os;print(base64.b64encode(os.urandom(32)).decode())')"

# 容器内 root：口令只存在于容器自身的 MYSQL_ROOT_PASSWORD 环境变量里，不出现在宿主命令行/仓库。
mysql_root() {
  docker exec -i "$E2E_MYSQL_CONTAINER" sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=TCP -h127.0.0.1 -uroot "$@"' sh "$@"
}

doris_root() {
  docker exec -i "$E2E_DORIS_CONTAINER" sh -c \
    'exec mysql -h127.0.0.1 -P9030 -uroot "$@"' sh "$@"
}

cleanup() {
  local code=$?
  if [[ $code -ne 0 && "${E2E_KEEP:-0}" == "1" ]]; then
    echo "[e2e-sql] E2E_KEEP=1，保留现场：$PLAT_NAME / $VOL_NAME / $DB"
    exit "$code"
  fi
  log "清理"
  docker rm -f "$PLAT_NAME" >/dev/null 2>&1 || true
  docker volume rm "$VOL_NAME" >/dev/null 2>&1 || true
  if [[ "${E2E_MYSQL_CONTAINER:-}" != "" ]]; then
    mysql_root -e "DROP DATABASE IF EXISTS $DB;" >/dev/null 2>&1 || true
    mysql_root -e "REVOKE ALL PRIVILEGES ON $DB.* FROM '$MYSQL_APP_USER'@'%';" >/dev/null 2>&1 || true
  fi
  if [[ "${E2E_DORIS_CONTAINER:-}" != "" ]]; then
    doris_root -e "REVOKE ALL ON internal.$DB.* FROM '$DORIS_APP_USER'@'%';" >/dev/null 2>&1 || true
    doris_root -e "DROP DATABASE IF EXISTS $DB;" >/dev/null 2>&1 || true
  fi
  local left_mysql="" left_doris=""
  left_mysql="$(mysql_root -N -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$DB';" 2>/dev/null || true)"
  left_doris="$(doris_root -N -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$DB';" 2>/dev/null || true)"
  [[ "$left_mysql" == "0" && "$left_doris" == "0" ]] \
    || printf '\033[1;33m[e2e-sql] 警告：残留库计数 MySQL=%s Doris=%s\033[0m\n' "${left_mysql:-?}" "${left_doris:-?}" >&2
  exit "$code"
}
trap cleanup EXIT

log "检查 loop MySQL 应用账号"
USER_EXISTS="$(mysql_root -N -e "SELECT COUNT(*) FROM mysql.user WHERE user='$MYSQL_APP_USER' AND host='%';")"
[[ "$USER_EXISTS" == "1" ]] || fail "MySQL 账号 $MYSQL_APP_USER@% 不存在（先用 loop-stack.sh up 初始化）"

log "准备 MySQL 源库与 SQL 模式测试数据"
mysql_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SRC (
  id BIGINT NOT NULL PRIMARY KEY,
  name VARCHAR(32) NOT NULL,
  amount DECIMAL(12,4) NOT NULL,
  qty INT NOT NULL,
  status VARCHAR(16) NOT NULL
);
INSERT INTO $DB.$SRC (id, name, amount, qty, status) VALUES
  (1,'item-1',10.00,2,'PAID'),
  (2,'item-2',20.00,2,'SHIPPED'),
  (3,'item-3',30.00,2,'PAID'),
  (4,'item-4',40.00,2,'SHIPPED'),
  (5,'item-5',50.00,2,'PAID'),
  (6,'item-6',60.00,2,'SHIPPED'),
  (7,'item-7',70.00,2,'PAID'),
  (8,'item-8',80.00,2,'SHIPPED'),
  (9,'item-9',90.00,0,'PAID'),
  (10,'item-10',100.00,0,'SHIPPED');
GRANT ALL PRIVILEGES ON $DB.* TO '$MYSQL_APP_USER'@'%';
FLUSH PRIVILEGES;
SQL
ROWS="$(mysql_root -N -e "SELECT COUNT(*) FROM $DB.$SRC;")"
[[ "$ROWS" == "10" ]] || fail "MySQL 造数失败：$ROWS 行（期望 10）"

log "准备 Doris 目标表（列顺序与 SQL SELECT 交错顺序一致）"
doris_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SINK (
  id BIGINT,
  c_half DECIMAL(20,6),
  qty INT,
  name_upper VARCHAR(64),
  status VARCHAR(16),
  amount DECIMAL(18,4)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
GRANT ALL ON internal.$DB.* TO '$DORIS_APP_USER'@'%';
SQL
TABLES="$(doris_root -N -e "SHOW TABLES FROM $DB;")"
[[ "$TABLES" == *"$SINK"* ]] || fail "Doris 建表失败：[$TABLES]"

log "启动隔离平台实例（新 jar、独立 SQLite 卷、ETL=true、L4=required）"
docker rm -f "$PLAT_NAME" >/dev/null 2>&1 || true
docker volume rm "$VOL_NAME" >/dev/null 2>&1 || true

mapfile -t ENVS < <(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range .Config.Env}}{{println .}}{{end}}' \
  | grep -E '^(DATAARK_|FLINK_)' \
  | grep -vE '^(DATAARK_STORAGE_PATH|DATAARK_ADMIN_USERNAME|DATAARK_ADMIN_PASSWORD|DATAARK_MASTER_KEY|DATAARK_MASTER_KEY_ID|DATAARK_SSO_|DATAARK_ETL_ENABLED|DATAARK_ETL_L4_MODE|DATAARK_ENGINE_MIN_FREE_MEMORY_MB)')
ARGS=()
for e in "${ENVS[@]}"; do ARGS+=(--env "$e"); done

MOUNT_ARGS=()
HAS_JAR=0
HAS_CDC=0
while IFS=$'\t' read -r src dst; do
  [[ -n "$src" && -n "$dst" ]] || continue
  case "$dst" in
    /app/app.jar)
      MOUNT_ARGS+=(-v "${PLATFORM_JAR:-$src}:$dst:ro"); HAS_JAR=1 ;;
    /opt/flink-cdc)
      MOUNT_ARGS+=(-v "$src:$dst"); HAS_CDC=1 ;;
    /tmp/savepoints)
      MOUNT_ARGS+=(-v "$src:$dst") ;;
  esac
done < <(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" \
  --format '{{range .Mounts}}{{.Source}}{{"\t"}}{{.Destination}}{{"\n"}}{{end}}' \
  | grep -E '/app/app\.jar|/opt/flink-cdc|/tmp/savepoints' || true)
[[ "$HAS_JAR" == "1" && "$HAS_CDC" == "1" ]] \
  || fail "源容器缺少 /app/app.jar 或 /opt/flink-cdc 挂载"

docker run -d --name "$PLAT_NAME" --network "$NET" -p "127.0.0.1:${API_PORT}:8080" \
  "${MOUNT_ARGS[@]}" "${ARGS[@]}" \
  --env DATAARK_STORAGE_PATH=/var/lib/dataark/dataark.db \
  --env DATAARK_ADMIN_USERNAME="$ADMIN_USER" \
  --env DATAARK_ADMIN_PASSWORD="$ADMIN_PWD" \
  --env DATAARK_MASTER_KEY="$MASTER_KEY" \
  --env DATAARK_MASTER_KEY_ID=e2e-sql \
  --env DATAARK_SSO_ENABLED=false \
  --env DATAARK_ETL_ENABLED=true \
  --env DATAARK_ETL_L4_MODE=required \
  --env DATAARK_ENGINE_MIN_FREE_MEMORY_MB="${E2E_MIN_FREE_MEMORY_MB:-0}" \
  -v "$VOL_NAME":/var/lib/dataark \
  "$IMAGE" >/dev/null

for i in $(seq 1 120); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:${API_PORT}/api/v1/health" || true)" == "200" ]] \
    && { log "平台就绪（${i}s）"; break; }
  docker ps --format '{{.Names}}' | grep -qx "$PLAT_NAME" \
    || { docker logs --tail 40 "$PLAT_NAME"; fail "平台启动失败"; }
  [[ $i -eq 120 ]] && { docker logs --tail 40 "$PLAT_NAME"; fail "平台未在 120s 内就绪"; }
  sleep 1
done

log "执行 SQL 模式真机断言"
PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "$PY" "$VERIFY_PY" \
  --api="http://127.0.0.1:${API_PORT}/api/v1" \
  --admin-user="$ADMIN_USER" --admin-password="$ADMIN_PWD" \
  --mysql-container="$E2E_MYSQL_CONTAINER" --doris-container="$E2E_DORIS_CONTAINER" \
  --mysql-db-user="$MYSQL_APP_USER" --mysql-db-password="$MYSQL_APP_PWD" \
  --doris-db-user="$DORIS_APP_USER" --doris-db-password="$DORIS_APP_PWD" \
  --mysql-host-for-platform="$MYSQL_HOST_FOR_PLATFORM" \
  --mysql-port-for-platform="$MYSQL_PORT_FOR_PLATFORM" \
  --doris-host-for-platform="$DORIS_HOST_FOR_PLATFORM" \
  --doris-port-for-platform="$DORIS_QUERY_PORT_FOR_PLATFORM" \
  --doris-http-port-for-platform="$DORIS_HTTP_PORT_FOR_PLATFORM" \
  --database="$DB" --source-table="$SRC" --sink-table="$SINK" \
  --wait-seconds="${E2E_WAIT_SECONDS:-300}"

log "T09 全部断言通过"
