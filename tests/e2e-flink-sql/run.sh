#!/usr/bin/env bash
# R3-T06：Flink SQL 首期发布前真机验收（复合主键/UNIQUE KEY、表达式/WHERE、治理负向）。
# 默认仍运行 t03（R3-T03/T04 直通列），t05 运行表达式/WHERE/BIGINT，t06 运行复合键与治理矩阵。
#
# 复用已启动的 loop 栈（至少 MySQL / Doris FE / 一个平台容器；不需要共享 Flink 作业），
# 另起隔离平台容器：独立 SQLite 卷、随机管理员与主密钥、显式 Flink SQL=true、
# 专属集群=true；只创建/清理测试库 t03_flink_sql 与隔离平台容器/卷。
#
# 用法（在仓库根的 Git Bash 中）：
#   source .loop/secrets.env
#   export E2E_ENGINE_SOURCE_CONTAINER=dataark-loop-dataark-server-1
#   export E2E_MYSQL_CONTAINER=dataark-loop-mysql-1
#   export E2E_DORIS_CONTAINER=dataark-loop-doris-fe-1
#   export E2E_MYSQL_APP_PASSWORD="$DATAARK_LOOP_MYSQL_APP_PASSWORD"
#   export E2E_DORIS_APP_PASSWORD="$DATAARK_LOOP_DORIS_PASSWORD"
#   export E2E_PLATFORM_JAR=backend/dataark-server/target/dataark-server-<version>.jar
#   bash tests/e2e-flink-sql/run.sh                       # 默认 t03（R3-T03/T04 直通列）
#   E2E_SCENARIO=t05 bash tests/e2e-flink-sql/run.sh     # R3-T05 表达式/WHERE/BIGINT
#   E2E_SCENARIO=t06 bash tests/e2e-flink-sql/run.sh     # R3-T06 复合键 + 安全/治理
#
# 可选：E2E_SCENARIO(t03|t05|t06) / E2E_API_PORT(18300) /
#       E2E_FLINK_SQL_DB(t03_flink_sql|t05_flink_sql|t06_flink_sql) /
#       E2E_WAIT_SECONDS(420) / E2E_CHECKPOINT_INTERVAL(10s) /
#       E2E_DEDICATED_SUPERVISOR_INTERVAL_SECONDS(3) /
#       E2E_DEDICATED_SUPERVISOR_INITIAL_DELAY_SECONDS(3) /
#       E2E_STATUS_INTERVAL_SECONDS(2；隔离平台后台状态巡检间隔) /
#       E2E_CAPTURE_SQL=1（仅测试：挂载 sql-client.sh 包装器捕获真实提交 SQL，退出时删除）/
#       E2E_R06_EXTRA=1（t03 主断言后追加 R3-R06 治理/预览一致性/停止超时/失败收敛；约 20 分钟）/
#       E2E_R06_ONLY=1（仅执行 R3-R06 补充，使用 t03 平台/源表但跳过主断言；需 E2E_CAPTURE_SQL=1；约 15 分钟）/
#       E2E_R06_WAIT_SECONDS(900；补充脚本等待停止超时上限) /
#       E2E_KEEP=1（失败时保留隔离平台、卷与测试库）；
#       E2E_MYSQL_APP_USER/E2E_DORIS_APP_USER(默认 dataark)。
set -euo pipefail
# Git Bash/MSYS 会把 docker run --env ...=/opt/flink-cdc 当作宿主 POSIX 路径改写。
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

API_PORT="${E2E_API_PORT:-18300}"
PLAT_NAME="dataark-flinksql-e2e-platform"
VOL_NAME="dataark-flinksql-e2e-data"
CAPTURE_DIR=""

log() { printf '\n\033[1;36m[e2e-flink-sql] %s\033[0m\n' "$*"; }
fail() { printf '\n\033[1;31m[e2e-flink-sql] 失败：%s\033[0m\n' "$*" >&2; exit 1; }

SCENARIO="${E2E_SCENARIO:-t03}"
case "$SCENARIO" in
  t03)
    DEFAULT_DB="t03_flink_sql"
    ORDERS="t03_orders"
    CUSTOMERS="t03_customers"
    SINK="t03_order_wide"
    VERIFY_SCRIPT="verify.py"
    ;;
  t05)
    DEFAULT_DB="t05_flink_sql"
    ORDERS="t05_orders"
    CUSTOMERS="t05_customers"
    SINK="t05_order_wide"
    VERIFY_SCRIPT="verify-t05.py"
    ;;
  t06)
    DEFAULT_DB="t06_flink_sql"
    ORDERS="t06_orders"
    CUSTOMERS="t06_customers"
    SINK="t06_order_wide"
    VERIFY_SCRIPT="verify-t06.py"
    ;;
  *) fail "E2E_SCENARIO 只支持 t03、t05 或 t06：$SCENARIO" ;;
esac
DB="${E2E_FLINK_SQL_DB:-$DEFAULT_DB}"
VERIFY_PY="$ROOT_DIR/tests/e2e-flink-sql/$VERIFY_SCRIPT"
if command -v cygpath >/dev/null 2>&1; then VERIFY_PY="$(cygpath -m "$VERIFY_PY")"; fi
R06_VERIFY_PY="$ROOT_DIR/tests/e2e-flink-sql/verify-r06.py"
if command -v cygpath >/dev/null 2>&1; then R06_VERIFY_PY="$(cygpath -m "$R06_VERIFY_PY")"; fi

: "${E2E_ENGINE_SOURCE_CONTAINER:?需要 E2E_ENGINE_SOURCE_CONTAINER（提供镜像/网络/引擎挂载的 loop 平台容器）}"
: "${E2E_MYSQL_CONTAINER:?需要 E2E_MYSQL_CONTAINER}"
: "${E2E_DORIS_CONTAINER:?需要 E2E_DORIS_CONTAINER}"
: "${E2E_MYSQL_APP_PASSWORD:?需要 E2E_MYSQL_APP_PASSWORD（不要写入仓库）}"
: "${E2E_DORIS_APP_PASSWORD:?需要 E2E_DORIS_APP_PASSWORD（不要写入仓库）}"
MYSQL_APP_USER="${E2E_MYSQL_APP_USER:-dataark}"
DORIS_APP_USER="${E2E_DORIS_APP_USER:-dataark}"
MYSQL_APP_PWD="$E2E_MYSQL_APP_PASSWORD"
DORIS_APP_PWD="$E2E_DORIS_APP_PASSWORD"
[[ "$DB" =~ ^[A-Za-z0-9_]+$ ]] || fail "E2E_FLINK_SQL_DB 只允许字母数字下划线：$DB"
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
  [[ -f "$PLATFORM_JAR" ]] || fail "E2E_PLATFORM_JAR 不存在：$PLATFORM_JAR"
  PLATFORM_JAR="$(cd "$(dirname "$PLATFORM_JAR")" && pwd)/$(basename "$PLATFORM_JAR")"
  if command -v cygpath >/dev/null 2>&1; then PLATFORM_JAR="$(cygpath -m "$PLATFORM_JAR")"; fi
fi

MYSQL_HOST_FOR_PLATFORM="${E2E_MYSQL_HOST_FOR_PLATFORM:-mysql}"
MYSQL_PORT_FOR_PLATFORM="${E2E_MYSQL_PORT_FOR_PLATFORM:-3306}"
DORIS_HOST_FOR_PLATFORM="${E2E_DORIS_HOST_FOR_PLATFORM:-doris-fe}"
DORIS_QUERY_PORT_FOR_PLATFORM="${E2E_DORIS_PORT_FOR_PLATFORM:-9030}"
DORIS_HTTP_PORT_FOR_PLATFORM="${E2E_DORIS_HTTP_PORT_FOR_PLATFORM:-8030}"

ADMIN_USER="e2e-flinksql-admin"
ADMIN_PWD="$("$PY" -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')"
MASTER_KEY="$("$PY" -c 'import base64,os;print(base64.b64encode(os.urandom(32)).decode())')"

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
  if [[ -n "${CAPTURE_DIR:-}" ]]; then
    rm -rf "$CAPTURE_DIR"
  fi
  if [[ $code -ne 0 && "${E2E_KEEP:-0}" == "1" ]]; then
    echo "[e2e-flink-sql] E2E_KEEP=1，保留现场：$PLAT_NAME / $VOL_NAME / $DB"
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
  exit "$code"
}
trap cleanup EXIT

log "检查 loop MySQL 应用账号"
USER_EXISTS="$(mysql_root -N -e "SELECT COUNT(*) FROM mysql.user WHERE user='$MYSQL_APP_USER' AND host='%';")"
[[ "$USER_EXISTS" == "1" ]] || fail "MySQL 账号 $MYSQL_APP_USER@% 不存在（先用 loop-stack.sh up 初始化）"

log "准备 MySQL 源库与快照数据（$SCENARIO：orders / customers）"
if [[ "$SCENARIO" == "t06" ]]; then
  mysql_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$CUSTOMERS (
  tenant_id INT NOT NULL,
  id INT NOT NULL,
  name VARCHAR(64) NOT NULL,
  tier VARCHAR(8) NULL,
  PRIMARY KEY (tenant_id, id)
);
CREATE TABLE $DB.$ORDERS (
  tenant_id INT NOT NULL,
  id BIGINT NOT NULL,
  customer_id INT NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  big_amount BIGINT NOT NULL,
  status VARCHAR(16) NOT NULL,
  note VARCHAR(32) NULL,
  PRIMARY KEY (tenant_id, id)
);
INSERT INTO $DB.$CUSTOMERS (tenant_id, id, name, tier) VALUES
  (1, 1, 'alice', 'gold'), (1, 2, 'bob', 'silver'),
  (2, 1, 'alice-two', 'gold'), (2, 2, 'carol', 'gold');
INSERT INTO $DB.$ORDERS (tenant_id, id, customer_id, amount, big_amount, status, note) VALUES
  (1, 100, 1, 10.00, 1000, 'NEW', NULL),
  (1, 101, 1, 20.00, 2000, 'PAID', 'urgent'),
  (2, 100, 2, 30.00, 3000, 'NEW', NULL);
GRANT ALL PRIVILEGES ON $DB.* TO '$MYSQL_APP_USER'@'%';
FLUSH PRIVILEGES;
SQL
elif [[ "$SCENARIO" == "t05" ]]; then
  mysql_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$CUSTOMERS (
  id INT NOT NULL PRIMARY KEY,
  name VARCHAR(64) NOT NULL,
  tier VARCHAR(8) NULL
);
CREATE TABLE $DB.$ORDERS (
  id BIGINT NOT NULL PRIMARY KEY,
  customer_id INT NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  big_amount BIGINT NOT NULL,
  status VARCHAR(16) NOT NULL,
  note VARCHAR(32) NULL
);
INSERT INTO $DB.$CUSTOMERS (id, name, tier) VALUES
  (1, 'alice', 'gold'), (2, 'bob', 'silver'), (3, 'carol', 'gold');
INSERT INTO $DB.$ORDERS (id, customer_id, amount, big_amount, status, note) VALUES
  (100, 1, 10.00, 1000, 'NEW', NULL),
  (101, 1, 20.00, 2000, 'PAID', 'urgent'),
  (102, 2, 30.00, 3000, 'NEW', NULL);
GRANT ALL PRIVILEGES ON $DB.* TO '$MYSQL_APP_USER'@'%';
FLUSH PRIVILEGES;
SQL
else
  mysql_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$CUSTOMERS (
  id INT NOT NULL PRIMARY KEY,
  name VARCHAR(64) NOT NULL,
  tier VARCHAR(8) NULL
);
CREATE TABLE $DB.$ORDERS (
  id INT NOT NULL PRIMARY KEY,
  customer_id INT NOT NULL,
  amount DECIMAL(12,2) NOT NULL,
  status VARCHAR(16) NOT NULL
);
INSERT INTO $DB.$CUSTOMERS (id, name, tier) VALUES
  (1, 'alice', 'gold'), (2, 'bob', 'silver'), (3, 'carol', 'gold');
INSERT INTO $DB.$ORDERS (id, customer_id, amount, status) VALUES
  (100, 1, 10.00, 'NEW'), (101, 1, 20.00, 'PAID'), (102, 2, 30.00, 'NEW');
GRANT ALL PRIVILEGES ON $DB.* TO '$MYSQL_APP_USER'@'%';
FLUSH PRIVILEGES;
SQL
fi
CUSTOMERS_COUNT="$(mysql_root -N -e "SELECT COUNT(*) FROM $DB.$CUSTOMERS;")"
ORDERS_COUNT="$(mysql_root -N -e "SELECT COUNT(*) FROM $DB.$ORDERS;")"
if [[ "$SCENARIO" == "t06" ]]; then
  EXPECTED_CUSTOMERS="4"
else
  EXPECTED_CUSTOMERS="3"
fi
[[ "$CUSTOMERS_COUNT" == "$EXPECTED_CUSTOMERS" && "$ORDERS_COUNT" == "3" ]] \
  || fail "MySQL 造数失败：customers=$CUSTOMERS_COUNT orders=$ORDERS_COUNT"

log "准备 Doris 人工预建 UNIQUE KEY 目标表"
if [[ "$SCENARIO" == "t06" ]]; then
  doris_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SINK (
  tenant_id INT,
  order_id BIGINT,
  total_amount DECIMAL(14,2),
  big_amount BIGINT,
  customer_name VARCHAR(64),
  status_label VARCHAR(16)
) UNIQUE KEY(tenant_id, order_id) DISTRIBUTED BY HASH(tenant_id, order_id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
GRANT ALL ON internal.$DB.* TO '$DORIS_APP_USER'@'%';
SQL
elif [[ "$SCENARIO" == "t05" ]]; then
  doris_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SINK (
  order_id BIGINT,
  customer_id INT,
  total_amount DECIMAL(14,2),
  big_amount BIGINT,
  customer_name VARCHAR(64),
  status_label VARCHAR(16)
) UNIQUE KEY(order_id) DISTRIBUTED BY HASH(order_id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
GRANT ALL ON internal.$DB.* TO '$DORIS_APP_USER'@'%';
SQL
else
  doris_root <<SQL
DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SINK (
  order_id INT,
  customer_id INT,
  amount DECIMAL(12,2),
  customer_name VARCHAR(64),
  status VARCHAR(16)
) UNIQUE KEY(order_id) DISTRIBUTED BY HASH(order_id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
GRANT ALL ON internal.$DB.* TO '$DORIS_APP_USER'@'%';
SQL
fi
TABLES="$(doris_root -N -e "SHOW TABLES FROM $DB;")"
[[ "$TABLES" == *"$SINK"* ]] || fail "Doris 建表失败：[$TABLES]"

log "启动隔离平台（新 jar；Flink SQL=true；专属集群=true；独立卷/管理员/主密钥）"
docker rm -f "$PLAT_NAME" >/dev/null 2>&1 || true
docker volume rm "$VOL_NAME" >/dev/null 2>&1 || true

mapfile -t ENVS < <(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range .Config.Env}}{{println .}}{{end}}' \
  | grep -E '^(DATAARK_|FLINK_)' \
  | grep -vE '^(DATAARK_STORAGE_PATH|DATAARK_ADMIN_USERNAME|DATAARK_ADMIN_PASSWORD|DATAARK_MASTER_KEY|DATAARK_MASTER_KEY_ID|DATAARK_SSO_|DATAARK_ETL_ENABLED|DATAARK_FLINK_SQL_ENABLED|DATAARK_ENGINE_DEDICATED_ENABLED|DATAARK_ENGINE_DEDICATED_MAX_CLUSTERS|DATAARK_ENGINE_DEDICATED_MEMORY_BUDGET_MB|DATAARK_ENGINE_CHECKPOINT_INTERVAL|DATAARK_ENGINE_MIN_FREE_MEMORY_MB)')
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

if [[ "${E2E_CAPTURE_SQL:-0}" == "1" ]]; then
  CAPTURE_DIR="$(mktemp -d)"
  ORIGINAL_SQL_CLIENT="$CAPTURE_DIR/sql-client-real.sh"
  SQL_CLIENT_WRAPPER="$CAPTURE_DIR/sql-client.sh"
  docker run --rm --entrypoint cat "$IMAGE" /opt/flink-1.20.1/bin/sql-client.sh \
    > "$ORIGINAL_SQL_CLIENT" || fail "无法从镜像提取 Flink SQL Client 脚本"
  chmod 755 "$ORIGINAL_SQL_CLIENT"
  cat > "$SQL_CLIENT_WRAPPER" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1:-}" == "embedded" && "${2:-}" == "-f" && -n "${3:-}" ]]; then
  mkdir -p /tmp/dataark-sql-capture
  dest="/tmp/dataark-sql-capture/job-$(date +%s%N).sql"
  cp "$3" "$dest"
  chmod 600 "$dest"
fi
exec /opt/flink-1.20.1/bin/sql-client-real.sh "$@"
EOF
  chmod 755 "$SQL_CLIENT_WRAPPER"
  CAPTURE_MOUNT="$CAPTURE_DIR"
  ORIGINAL_SQL_CLIENT_MOUNT="$ORIGINAL_SQL_CLIENT"
  SQL_CLIENT_WRAPPER_MOUNT="$SQL_CLIENT_WRAPPER"
  if command -v cygpath >/dev/null 2>&1; then
    CAPTURE_MOUNT="$(cygpath -m "$CAPTURE_DIR")"
    ORIGINAL_SQL_CLIENT_MOUNT="$(cygpath -m "$ORIGINAL_SQL_CLIENT")"
    SQL_CLIENT_WRAPPER_MOUNT="$(cygpath -m "$SQL_CLIENT_WRAPPER")"
  fi
  MOUNT_ARGS+=(-v "$SQL_CLIENT_WRAPPER_MOUNT:/opt/flink-1.20.1/bin/sql-client.sh:ro")
  MOUNT_ARGS+=(-v "$ORIGINAL_SQL_CLIENT_MOUNT:/opt/flink-1.20.1/bin/sql-client-real.sh:ro")
  MOUNT_ARGS+=(-v "$CAPTURE_MOUNT:/tmp/dataark-sql-capture")
fi

docker run -d --name "$PLAT_NAME" --network "$NET" -p "127.0.0.1:${API_PORT}:8080" \
  "${MOUNT_ARGS[@]}" "${ARGS[@]}" \
  --env DATAARK_STORAGE_PATH=/var/lib/dataark/dataark.db \
  --env DATAARK_ADMIN_USERNAME="$ADMIN_USER" \
  --env DATAARK_ADMIN_PASSWORD="$ADMIN_PWD" \
  --env DATAARK_MASTER_KEY="$MASTER_KEY" \
  --env DATAARK_MASTER_KEY_ID=e2e-flinksql \
  --env DATAARK_SSO_ENABLED=false \
  --env DATAARK_ETL_ENABLED=false \
  --env DATAARK_FLINK_SQL_ENABLED=true \
  --env DATAARK_ENGINE_MIN_FREE_MEMORY_MB=0 \
  --env DATAARK_ENGINE_CHECKPOINT_INTERVAL="${E2E_CHECKPOINT_INTERVAL:-10s}" \
  --env DATAARK_ENGINE_DEDICATED_ENABLED=true \
  --env DATAARK_ENGINE_DEDICATED_MAX_CLUSTERS=1 \
  --env DATAARK_ENGINE_DEDICATED_MEMORY_BUDGET_MB=4096 \
  --env DATAARK_ENGINE_DEDICATED_SUPERVISOR_INTERVAL_SECONDS="${E2E_DEDICATED_SUPERVISOR_INTERVAL_SECONDS:-3}" \
  --env DATAARK_ENGINE_DEDICATED_SUPERVISOR_INITIAL_DELAY_SECONDS="${E2E_DEDICATED_SUPERVISOR_INITIAL_DELAY_SECONDS:-3}" \
  --env DATAARK_ENGINE_STATUS_INTERVAL_SECONDS="${E2E_STATUS_INTERVAL_SECONDS:-2}" \
  -v "$VOL_NAME":/var/lib/dataark \
  "$IMAGE" >/dev/null

for i in $(seq 1 120); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:${API_PORT}/api/v1/health" || true)" == "200" ]] \
    && { log "平台就绪（${i}s）"; break; }
  docker ps --format '{{.Names}}' | grep -qx "$PLAT_NAME" \
    || { docker logs --tail 60 "$PLAT_NAME"; fail "平台启动失败"; }
  [[ $i -eq 120 ]] && { docker logs --tail 60 "$PLAT_NAME"; fail "平台未在 120s 内就绪"; }
  sleep 1
done

VERIFY_ARGS=(
  --api="http://127.0.0.1:${API_PORT}/api/v1"
  --admin-user="$ADMIN_USER" --admin-password="$ADMIN_PWD"
  --platform-container="$PLAT_NAME"
  --mysql-container="$E2E_MYSQL_CONTAINER" --doris-container="$E2E_DORIS_CONTAINER"
  --mysql-db-user="$MYSQL_APP_USER" --mysql-db-password="$MYSQL_APP_PWD"
  --doris-db-user="$DORIS_APP_USER" --doris-db-password="$DORIS_APP_PWD"
  --mysql-host-for-platform="$MYSQL_HOST_FOR_PLATFORM"
  --mysql-port-for-platform="$MYSQL_PORT_FOR_PLATFORM"
  --doris-host-for-platform="$DORIS_HOST_FOR_PLATFORM"
  --doris-port-for-platform="$DORIS_QUERY_PORT_FOR_PLATFORM"
  --doris-http-port-for-platform="$DORIS_HTTP_PORT_FOR_PLATFORM"
  --database="$DB" --orders-table="$ORDERS" --customers-table="$CUSTOMERS" --sink-table="$SINK"
  --wait-seconds="${E2E_WAIT_SECONDS:-420}"
)

if [[ "${E2E_R06_ONLY:-0}" == "1" ]]; then
  [[ "$SCENARIO" == "t03" ]] || fail "E2E_R06_ONLY 目前只支持 t03"
  [[ "${E2E_CAPTURE_SQL:-0}" == "1" ]] || fail "E2E_R06_ONLY 需要 E2E_CAPTURE_SQL=1"
  log "跳过 t03 主断言，仅执行 R3-R06 补充真机断言（治理/预览一致性/checkpoint/停止超时/失败收敛）"
  PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "$PY" \
    "$R06_VERIFY_PY" "${VERIFY_ARGS[@]}" \
    --wait-seconds="${E2E_R06_WAIT_SECONDS:-900}"
  log "R3-R06 补充真机断言全部通过（本次未运行 t03 主断言）"
else
  log "执行 Flink SQL 真机断言"
  PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "$PY" "$VERIFY_PY" "${VERIFY_ARGS[@]}"

  if [[ "${E2E_R06_EXTRA:-0}" == "1" ]]; then
    [[ "$SCENARIO" == "t03" ]] || fail "E2E_R06_EXTRA 目前只支持 t03"
    [[ "${E2E_CAPTURE_SQL:-0}" == "1" ]] || fail "E2E_R06_EXTRA 需要 E2E_CAPTURE_SQL=1"
    log "执行 R3-R06 补充真机断言（治理/预览一致性/checkpoint/停止超时/失败收敛）"
    PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "$PY" \
      "$R06_VERIFY_PY" "${VERIFY_ARGS[@]}" \
      --wait-seconds="${E2E_R06_WAIT_SECONDS:-900}"
  fi

  if [[ "$SCENARIO" == "t06" ]]; then
    log "R3-T06 真机断言全部通过"
  elif [[ "$SCENARIO" == "t05" ]]; then
    log "R3-T05 真机断言全部通过"
  else
    log "R3-T03/T04 真机断言全部通过"
  fi
  if [[ "${E2E_R06_EXTRA:-0}" == "1" ]]; then
    log "R3-R06 补充真机断言全部通过"
  fi
fi
