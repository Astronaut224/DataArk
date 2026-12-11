#!/usr/bin/env bash
# CDC 表级映射 E2E（ADR-0060）：真实 Flink CDC 下验证 t_busiform → t_order_master。
#
# 前置：已有一套能跑 CDC 的 DataArk 部署（平台镜像内含 Flink + flink-cdc，外加一个运行中的
#       Flink 集群）。本脚本**复用它的 Flink 与引擎配置**，但自建隔离的 MySQL 源库、
#       独立的平台实例（独立 SQLite 卷）与独立的 Doris 库，跑完全部删除。
#
# 用法：
#   export E2E_ENGINE_SOURCE_CONTAINER=<已有平台容器名>   # 拷引擎 env + 取 docker 网络
#   export DORIS_HOST=<Doris FE 地址> DORIS_PWD=<口令>
#   bash tests/e2e-cdc/run.sh
#
# 可选：
#   DORIS_PORT(9030) / DORIS_HTTP_PORT(8030) / DORIS_USER(root)
#   E2E_PLATFORM_IMAGE（默认取源容器的镜像） / E2E_API_PORT(18199)
#   E2E_ROWS(200) / E2E_MYSQL_TMPFS(1，慢盘上必须用内存盘，否则初始化要几分钟)
#   E2E_KEEP(1 = 失败时保留环境便于排查)
#
# 安全：口令只从环境变量读；脚本与仓库不含任何地址与凭据。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MYSQL_NAME="dataark-cdc-e2e-mysql"
PLAT_NAME="dataark-cdc-e2e-platform"
VOL_NAME="dataark-cdc-e2e-data"
DB="cdc_verify"
SRC_TABLE="t_busiform"
SINK_TABLE="t_order_master"

log() { printf '\n\033[1;36m[e2e-cdc] %s\033[0m\n' "$*"; }
fail() { printf '\n\033[1;31m[e2e-cdc] 失败：%s\033[0m\n' "$*" >&2; exit 1; }

: "${E2E_ENGINE_SOURCE_CONTAINER:?需要 E2E_ENGINE_SOURCE_CONTAINER（已有平台容器名）}"
: "${DORIS_HOST:?需要 DORIS_HOST}"
: "${DORIS_PWD:?需要 DORIS_PWD（不会写入仓库）}"
DORIS_PORT="${DORIS_PORT:-9030}"
DORIS_HTTP_PORT="${DORIS_HTTP_PORT:-8030}"
DORIS_USER="${DORIS_USER:-root}"
API_PORT="${E2E_API_PORT:-18199}"
ROWS="${E2E_ROWS:-200}"
MYSQL_TMPFS="${E2E_MYSQL_TMPFS:-1}"
KEEP="${E2E_KEEP:-0}"

command -v docker >/dev/null || fail "需要 docker"
command -v python3 >/dev/null || fail "需要 python3"
command -v curl >/dev/null || fail "需要 curl"
docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" >/dev/null 2>&1 || fail "容器 $E2E_ENGINE_SOURCE_CONTAINER 不存在"

IMAGE="${E2E_PLATFORM_IMAGE:-$(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{.Config.Image}}')}"
NET="$(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
[[ -n "$NET" ]] || fail "无法确定源容器的 docker 网络"
# 平台/Flink 在容器里，Doris 在宿主机上：默认走 docker 网关
PLAT_DORIS_HOST="${E2E_DORIS_HOST_FOR_PLATFORM:-$(docker network inspect "$NET" --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}')}"

MYSQL_PWD_V="$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')"
ADMIN_PWD_V="$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')"
MASTER_KEY="$(python3 -c 'import base64,os;print(base64.b64encode(os.urandom(32)).decode())')"

echo "image=$IMAGE"
echo "network=$NET  platform→doris=$PLAT_DORIS_HOST:$DORIS_PORT  api=127.0.0.1:$API_PORT"
echo "mysql datadir=$([[ "$MYSQL_TMPFS" == "1" ]] && echo /dev/shm 内存盘 || echo 容器卷)"

# 注意：这里必须用 $DORIS_HOST，**不能硬编码 127.0.0.1**。
# 脚本用 `--network host` 是为了让临时 mysql 客户端容器"看到宿主的网络"，但那在 Linux 上才成立；
# Docker Desktop（Windows/macOS）上 `--network host` 并不是真宿主，容器里的 127.0.0.1 还是它自己
# → 硬编码 127.0.0.1 会连不上 Doris。用 $DORIS_HOST（由调用方给一个容器可达地址）两种平台都对。
doris_sql() {
  docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
    mysql --protocol=TCP -h "$DORIS_HOST" -P "$DORIS_PORT" -u "$DORIS_USER" -N -e "$1"
}

cleanup() {
  local code=$?
  if [[ $code -ne 0 && "$KEEP" == "1" ]]; then
    echo "[e2e-cdc] E2E_KEEP=1，保留现场：$MYSQL_NAME / $PLAT_NAME / $VOL_NAME"
    exit "$code"
  fi
  log "清理"
  docker rm -f "$PLAT_NAME" "$MYSQL_NAME" >/dev/null 2>&1 || true
  docker volume rm "$VOL_NAME" >/dev/null 2>&1 || true
  [[ "$MYSQL_TMPFS" == "1" ]] && rm -rf "/dev/shm/dataark-cdc-e2e-mysql"
  doris_sql "DROP DATABASE IF EXISTS $DB;" >/dev/null 2>&1 || true
  local left
  left=$(doris_sql "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$DB';" 2>/dev/null | tr -d '[:space:]' || echo "?")
  [[ "$left" == "0" ]] && log "Doris 清理完成（$DB 不存在）" || printf '\033[1;33m[e2e-cdc] 警告：%s 仍存在，请人工复核\033[0m\n' "$DB" >&2
  exit "$code"
}
trap cleanup EXIT

# ---------------------------------------------------------------- 1. MySQL 源库
log "启动隔离 MySQL（binlog ROW/FULL）"
docker rm -f "$MYSQL_NAME" >/dev/null 2>&1 || true
VOL_ARGS=()
if [[ "$MYSQL_TMPFS" == "1" ]]; then
  # 慢盘上 mysqld 初始化能卡几分钟（实测 /data 卷上 4 分钟仍未 ready），内存盘 8 秒就绪
  rm -rf /dev/shm/dataark-cdc-e2e-mysql
  mkdir -p /dev/shm/dataark-cdc-e2e-mysql
  VOL_ARGS=(-v /dev/shm/dataark-cdc-e2e-mysql:/var/lib/mysql)
else
  docker volume create "$VOL_NAME-mysql" >/dev/null
  VOL_ARGS=(-v "$VOL_NAME-mysql:/var/lib/mysql")
fi
docker run -d --name "$MYSQL_NAME" --network "$NET" "${VOL_ARGS[@]}" \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_PWD_V" -e MYSQL_ROOT_HOST=% \
  mysql:8.0 \
  --server-id=223344 --log-bin=mysql-bin --binlog-format=ROW \
  --binlog-row-image=FULL --default-authentication-plugin=mysql_native_password \
  --innodb-buffer-pool-size=256M --innodb-log-file-size=64M \
  --innodb-flush-method=fsync --innodb-flush-log-at-trx-commit=2 --sync-binlog=0 \
  --innodb-redo-log-capacity=134217728 >/dev/null

# 注意：**不能用 `ready for connections` 日志标记判断就绪**——官方镜像的初始化临时实例
# 也会打这一行，随后容器会重启真正实例，此时连接仍是拒绝的（实测踩到：
# 6 秒时看到标记，紧接着 mysql 客户端 ERROR 2003）。必须用真实连接重试。
for i in $(seq 1 180); do
  if docker exec "$MYSQL_NAME" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$MYSQL_PWD_V" -e "SELECT 1" >/dev/null 2>&1; then
    log "MySQL 就绪（${i}s，已能建立连接）"; break
  fi
  docker ps --format '{{.Names}}' | grep -qx "$MYSQL_NAME" || { docker logs --tail 20 "$MYSQL_NAME"; fail "MySQL 启动失败"; }
  [[ $i -eq 180 ]] && { docker logs --tail 20 "$MYSQL_NAME"; fail "MySQL 未在 180s 内就绪"; }
  sleep 1
done

log "造数（$ROWS 行）"
SEED_LOG="$(mktemp)"
if ! docker exec -i "$MYSQL_NAME" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_V" >"$SEED_LOG" 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
DROP TABLE IF EXISTS $DB.$SRC_TABLE;
CREATE TABLE $DB.$SRC_TABLE (
  id BIGINT PRIMARY KEY,
  busi_name VARCHAR(64) NOT NULL,
  amount DECIMAL(10,2) NOT NULL,
  created_at DATETIME NOT NULL
);
INSERT INTO $DB.$SRC_TABLE (id, busi_name, amount, created_at)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < $ROWS)
SELECT n, CONCAT('BUSI-', LPAD(n, 6, '0')), ROUND(n * 2.5, 2),
       TIMESTAMP '2026-11-02 00:00:00' + INTERVAL (n * 61) SECOND
FROM seq;
SQL
then
  tail -5 "$SEED_LOG" >&2
  rm -f "$SEED_LOG"
  fail "造数失败（见上面的 MySQL 报错）"
fi
rm -f "$SEED_LOG"
COUNT=$(docker exec "$MYSQL_NAME" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_V" -N -e "SELECT COUNT(*) FROM $DB.$SRC_TABLE;" 2>/dev/null | tr -d '[:space:]')
[[ "$COUNT" == "$ROWS" ]] || fail "造数失败：$COUNT 行（期望 $ROWS）"

# ---------------------------------------------------------------- 2. Doris 目标表
log "重建 Doris 库（只有改名后的 $SINK_TABLE）"
doris_sql "DROP DATABASE IF EXISTS $DB;
CREATE DATABASE $DB;
CREATE TABLE $DB.$SINK_TABLE (
  id BIGINT, order_name VARCHAR(64), amount DECIMAL(10,2), created_at DATETIME
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null
TABLES=$(doris_sql "SHOW TABLES FROM $DB;" | tr '\n' ' ')
[[ "$TABLES" == *"$SINK_TABLE"* ]] || fail "Doris 建表失败：[$TABLES]"
# 注意：**不能写成 `[[ 条件 ]] && fail "..."`**。当条件为假时整条语句返回 1，
# 而它在 `set -e` 下是脚本体的最后一条命令 → 脚本会"无缘无故"以 1 退出，
# 且不打印任何错误（实测踩到：表检查明明通过，脚本却静默结束）。
if [[ "$TABLES" == *"$SRC_TABLE"* ]]; then
  fail "Doris 里不应存在同名 $SRC_TABLE 表"
fi

# ---------------------------------------------------------------- 3. 隔离平台
log "启动隔离平台实例（复用现有 Flink，独立 SQLite 卷）"
docker rm -f "$PLAT_NAME" >/dev/null 2>&1 || true
docker volume rm "$VOL_NAME" >/dev/null 2>&1 || true

mapfile -t ENVS < <(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range .Config.Env}}{{println .}}{{end}}' \
  | grep -E '^(DATAARK_|FLINK_)' \
  | grep -vE '^(DATAARK_STORAGE_PATH|DATAARK_ADMIN_PASSWORD|DATAARK_ADMIN_USERNAME|DATAARK_SSO_|DATAARK_MASTER_KEY)' )
ARGS=()
for e in "${ENVS[@]}"; do ARGS+=(--env "$e"); done

# 平台镜像的入口是 `java -jar /app/app.jar`，但镜像里**不含** jar
# （部署时把它挂进去的）。所以从源容器把这两个挂载照抄过来，
# 否则新实例起来就报 `Unable to access jarfile /app/app.jar`（实测踩到）。
MOUNT_ARGS=()
while IFS=$'\t' read -r src dst; do
  [[ -n "$src" && -n "$dst" ]] || continue
  case "$dst" in
    /app/app.jar|/opt/flink-cdc) MOUNT_ARGS+=(-v "$src:$dst") ;;
  esac
done < <(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" \
  --format '{{range .Mounts}}{{.Source}}{{"\t"}}{{.Destination}}{{"\n"}}{{end}}' \
  | grep -E '/app/app\.jar|/opt/flink-cdc' || true)
[[ ${#MOUNT_ARGS[@]} -gt 0 ]] \
  || fail "源容器 $E2E_ENGINE_SOURCE_CONTAINER 没有 /app/app.jar 挂载，无法启动隔离实例"

docker run -d --name "$PLAT_NAME" --network "$NET" -p "127.0.0.1:${API_PORT}:8080" \
  "${MOUNT_ARGS[@]}" \
  "${ARGS[@]}" \
  --env DATAARK_STORAGE_PATH=/var/lib/dataark/dataark.db \
  --env DATAARK_ADMIN_USERNAME=e2e-admin \
  --env DATAARK_ADMIN_PASSWORD="$ADMIN_PWD_V" \
  --env DATAARK_MASTER_KEY="$MASTER_KEY" \
  --env DATAARK_MASTER_KEY_ID=e2e-cdc \
  --env DATAARK_SSO_ENABLED=false \
  -v "$VOL_NAME":/var/lib/dataark \
  "$IMAGE" >/dev/null

for i in $(seq 1 120); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]] \
    && { log "平台就绪（${i}s）"; break; }
  docker ps --format '{{.Names}}' | grep -qx "$PLAT_NAME" || { docker logs --tail 30 "$PLAT_NAME"; fail "平台启动失败"; }
  [[ $i -eq 120 ]] && { docker logs --tail 30 "$PLAT_NAME"; fail "平台未在 120s 内就绪"; }
  sleep 1
done

# ---------------------------------------------------------------- 4. 断言
log "跑 CDC 断言（快照 + 增量 INSERT/UPDATE/DELETE）"
PYTHONUTF8=1 python3 "$ROOT_DIR/tests/e2e-cdc/verify.py" \
  --api="http://127.0.0.1:$API_PORT/api/v1" \
  --admin-user=e2e-admin --admin-password="$ADMIN_PWD_V" \
  --mysql-host="$MYSQL_NAME" --mysql-password="$MYSQL_PWD_V" \
  --doris-host="$PLAT_DORIS_HOST" --doris-port="$DORIS_PORT" \
  --doris-http-port="$DORIS_HTTP_PORT" --doris-user="$DORIS_USER" \
  --doris-password="$DORIS_PWD" \
  --database="$DB" --source-table="$SRC_TABLE" --sink-table="$SINK_TABLE" \
  --rows="$ROWS"

log "全部断言通过"
