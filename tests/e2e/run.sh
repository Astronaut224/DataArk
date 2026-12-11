#!/usr/bin/env bash
# 载数方舟 E2E（B23）：MySQL → Doris 补数 + 逐键核对，一键跑完并断言。
#
# 用法：
#   export DORIS_HOST=... DORIS_PORT=9030 DORIS_HTTP_PORT=8030 DORIS_USER=root DORIS_PWD=...
#   bash tests/e2e/run.sh
#
# 为什么要这个脚本：ADR-0016 记录的 4 个缺陷（label 复用丢数据、时区 +8h、JDBC URL 反引号、
# 截断假差异）**都只在真实环境出现**，假实现测试全绿也发现不了。把它们固化成断言，
# 以后每次发版前跑一遍，等于给「协议/时区/label」这三类问题上了护栏。
#
# 平台跑法（默认宿主 JVM）：
#   E2E_PLATFORM_CONTAINER=1 让平台**跑在容器里并接入 e2e 的 docker 网络**。
#   为什么需要：Doris 的 Stream Load 会从 FE 回 307 指向 **BE 的内部地址**，
#   宿主机进程根本到不了那个地址（实测：补数写 0 行，源 4000/目标 0）。
#   容器内跑就没有这个问题（生产部署本来也是容器）。
#   该模式下会用 dataark-loop-* 的镜像与环境变量（DORIS_HOST 仍按你传入的值）。
#
# 安全：Doris 凭据只从环境变量读取，脚本与仓库不含任何密码；测试库/容器名带 dataark_e2e 前缀，
#       结束时一律 DROP/删除，并复核 `dataark%` 库计数为 0。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK_DIR="$ROOT_DIR/tests/e2e/.work"
# 先确定 python（后面生成随机口令要用，必须早于第一次使用）
PY="$(command -v python3 || command -v python)"
command -v "$PY" >/dev/null || { echo "需要 python3"; exit 1; }

MYSQL_CONTAINER="dataark-e2e-mysql"
MYSQL_PORT="${E2E_MYSQL_PORT:-13306}"
E2E_DB="dataark_e2e"
# 造数行数（B24：可提到百万级做真实规模验证；默认保持 5000，日常 E2E 不该变慢）
E2E_ROWS="${E2E_ROWS:-5000}"
# 表级映射场景（ADR-0060）的行数：t_busiform → t_order_master，默认 200 行够断言、不拖慢主链路
E2E_RENAME_ROWS="${E2E_RENAME_ROWS:-200}"
# 隔离容器的口令：优先用 E2E_MYSQL_PWD，否则**运行时随机生成**——
# 仓库里不出现任何口令字面量（避免被误当作真实凭据，也避免有人拿去复用）。
# 只取字母数字：token_urlsafe 会产生 '-'/'_'，以 '-' 开头时会被 argparse/mysql CLI 当成选项
MYSQL_ROOT_PWD="${E2E_MYSQL_PWD:-$("$PY" -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')}"
API_PORT="${E2E_API_PORT:-18099}"
# 平台跑容器时使用的 docker 网络与容器名（默认模式不用）
E2E_NET="${E2E_NET:-dataark-e2e-net}"
PLATFORM_CONTAINER="dataark-e2e-platform"
PLATFORM_IN_CONTAINER="${E2E_PLATFORM_CONTAINER:-0}"
# E2E 专用管理员（一次性本地进程，不是任何真实环境的口令）
E2E_ADMIN_USER="e2e-admin"
E2E_ADMIN_PASSWORD="E2e-Admin-Pass-9"
# 仅测试用主密钥（明文 0123456789abcdef0123456789abcdef），与 src/test/resources/application-test.yml 一致
TEST_MASTER_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="

log() { printf '\n\033[1;36m[e2e] %s\033[0m\n' "$*"; }

# Windows 上的 java.exe 不认 MSYS 路径（/d/...）：交给它之前必须转成 Windows 形式
to_native() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}
fail() { printf '\n\033[1;31m[e2e] 失败：%s\033[0m\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 前置检查
log "前置检查"
command -v docker >/dev/null || fail "需要 docker"
command -v python3 >/dev/null || command -v python >/dev/null || fail "需要 python3"
: "${DORIS_HOST:?需要 DORIS_HOST}" || fail "需要环境变量 DORIS_HOST"
: "${DORIS_PWD:?需要 DORIS_PWD（不会写入仓库）}" || fail "需要环境变量 DORIS_PWD"
DORIS_PORT="${DORIS_PORT:-9030}"
DORIS_HTTP_PORT="${DORIS_HTTP_PORT:-8030}"
DORIS_USER="${DORIS_USER:-root}"

JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
"$JAVA_BIN" -version 2>&1 | grep -q "version \"2[1-9]" || fail "需要 Java 21+（当前：$("$JAVA_BIN" -version 2>&1 | head -1)）"

# 用一个只在 CI/本机临时存在的 mysql 客户端容器查 Doris（Doris 走 MySQL 协议）
doris_sql() {
  docker run --rm -i -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
    mysql --protocol=TCP -h "$DORIS_HOST" -P "$DORIS_PORT" -u "$DORIS_USER" "$@"
}

cleanup() {
  local code=$?
  log "清理"
  if [[ -n "${PLATFORM_PID:-}" ]]; then
    kill "$PLATFORM_PID" 2>/dev/null || true
    wait "$PLATFORM_PID" 2>/dev/null || true
  fi
  doris_sql -e "DROP DATABASE IF EXISTS $E2E_DB;" >/dev/null 2>&1 || true
  local leftover
  leftover=$(doris_sql -N -e "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name LIKE 'dataark%';" 2>/dev/null | tr -d '[:space:]' || echo "?")
  if [[ "$leftover" == "0" ]]; then
    log "Doris 清理完成（dataark% 库计数 0）"
  else
    printf '\033[1;33m[e2e] 警告：Doris 仍有 %s 个 dataark%% 库，请人工复核\033[0m\n' "$leftover" >&2
  fi
  docker rm -f "$PLATFORM_CONTAINER" >/dev/null 2>&1 || true
  docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
  rm -rf "$WORK_DIR"
  exit "$code"
}
trap cleanup EXIT

# ---------------------------------------------------------------- 1. MySQL 源
log "启动隔离 MySQL（容器 $MYSQL_CONTAINER，端口 $MYSQL_PORT）"
docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
if [[ "$PLATFORM_IN_CONTAINER" == "1" ]]; then
  docker network inspect "$E2E_NET" >/dev/null 2>&1 || docker network create "$E2E_NET" >/dev/null
fi
# 容器模式下 MySQL 也要接入该网络，平台才能用容器名连它。
# 注意：`"${ARR[@]}"` 在空数组 + set -u 的老 bash 下会退化成"少一个参数"，所以用 ${ARR[@]+...} 形式。
NET_ARG=""
[[ "$PLATFORM_IN_CONTAINER" == "1" ]] && NET_ARG="--network $E2E_NET"
# shellcheck disable=SC2086  # 这里就是需要按空格分词
docker run -d --name "$MYSQL_CONTAINER" $NET_ARG \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_ROOT_PWD" -e MYSQL_DATABASE="$E2E_DB" \
  -p "$MYSQL_PORT:3306" mysql:8.0 >/dev/null
for i in $(seq 1 60); do
  if docker exec "$MYSQL_CONTAINER" mysqladmin ping -h127.0.0.1 -uroot -p"$MYSQL_ROOT_PWD" --silent >/dev/null 2>&1; then
    log "MySQL 就绪（${i}s）"
    break
  fi
  [[ $i -eq 60 ]] && fail "MySQL 未在 60s 内就绪"
  sleep 1
done

log "造数（$E2E_ROWS 行）"
# seed.sql 里 __TARGET_ROWS__ 是占位符：行数由 E2E_ROWS 决定，避免维护两份造数脚本
SEED_SQL="$WORK_DIR/seed.generated.sql"
mkdir -p "$WORK_DIR"
sed -e "s/__TARGET_ROWS__/$E2E_ROWS/g" -e "s/__RENAME_ROWS__/$E2E_RENAME_ROWS/g" \
  "$ROOT_DIR/tests/e2e/seed.sql" > "$SEED_SQL"
docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_ROOT_PWD" "$E2E_DB" < "$SEED_SQL" 2>/dev/null
SOURCE_COUNT=$(docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_ROOT_PWD" -N "$E2E_DB" \
  -e "SELECT COUNT(*) FROM orders;" 2>/dev/null | tr -d '[:space:]')
[[ "$SOURCE_COUNT" == "$E2E_ROWS" ]] || fail "造数失败：源端 $SOURCE_COUNT 行（期望 $E2E_ROWS）"
RENAME_COUNT=$(docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_ROOT_PWD" -N "$E2E_DB" \
  -e "SELECT COUNT(*) FROM t_busiform;" 2>/dev/null | tr -d '[:space:]')
[[ "$RENAME_COUNT" == "$E2E_RENAME_ROWS" ]] || fail "造数失败：t_busiform $RENAME_COUNT 行（期望 $E2E_RENAME_ROWS）"
log "源端 $SOURCE_COUNT 行（orders）、$RENAME_COUNT 行（t_busiform）"

# ---------------------------------------------------------------- 2. Doris 目标表
log "创建 Doris 目标库表（$E2E_DB.orders + $E2E_DB.t_order_master，UNIQUE KEY）"
# 注意：**故意不建** $E2E_DB.t_busiform —— 表级映射用例要证明数据真的写进了「改了名的」目标表，
# 而不是同名表；最后一条断言会检查 Doris 里没有同名 t_busiform。
doris_sql -e "
DROP DATABASE IF EXISTS $E2E_DB;
CREATE DATABASE $E2E_DB;
CREATE TABLE $E2E_DB.orders (
  id BIGINT, order_no VARCHAR(64), amount DECIMAL(10,2), created_at DATETIME
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
CREATE TABLE $E2E_DB.t_order_master (
  id BIGINT, order_name VARCHAR(64), amount DECIMAL(10,2), created_at DATETIME
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

# ---------------------------------------------------------------- 3. 平台
mkdir -p "$WORK_DIR"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
if [[ ! -f "$JAR" ]]; then
  log "构建平台 jar（首次需要几分钟）"
  command -v mvn >/dev/null || fail "缺少 jar 且没有 mvn"
  ( cd "$ROOT_DIR" && mvn -s deploy/config/maven-settings.example.xml -f backend/pom.xml -B -q -DskipTests package )
fi

log "启动平台（端口 $API_PORT，模式=$([[ "$PLATFORM_IN_CONTAINER" == "1" ]] && echo 容器 || echo 宿主JVM)）"
# B12 起平台默认要求登录：这里显式给出管理员账号，E2E 会真实登录后带 token 跑完全流程。
if [[ "$PLATFORM_IN_CONTAINER" == "1" ]]; then
  # 容器模式：平台与 e2e MySQL 同一 docker 网络，因此源库用**容器名**。
  # 目标 Doris 用宿主传入的 DORIS_HOST（容器可达的地址，如宿主 LAN IP）。
  # 为什么必须这样：Stream Load 307 指向 BE 内部地址，宿主进程到不了（见文件头说明）。
  PLATFORM_IMAGE="${E2E_PLATFORM_IMAGE:-$(docker inspect -f '{{.Config.Image}}' dataark-loop-dataark-server-1 2>/dev/null || true)}"
  [[ -n "$PLATFORM_IMAGE" ]] || fail "容器模式需要 E2E_PLATFORM_IMAGE（或本机已有 dataark-loop-dataark-server-1）"
  docker rm -f "$PLATFORM_CONTAINER" >/dev/null 2>&1 || true
  # 镜像的入口是 `java -jar /app/app.jar`，但镜像里**不含** jar（loop 栈是把它挂进去的），
  # 所以这里同样挂载 jar；/data 用匿名卷，避免污染工作目录。
  JAR_NATIVE="$(to_native "$JAR")"
  mkdir -p "$WORK_DIR/platform-data"
  # 必须**同时**接入 Doris 所在网络：Stream Load 会 307 到 BE 的内网地址，
  # 只挂在 e2e 网络上时那个地址跨网不可达（实测：补数写 0 行，但核对正常）。
  DORIS_NET="${E2E_DORIS_NET:-dataark-loop-net}"
  docker network inspect "$DORIS_NET" >/dev/null 2>&1 \
    || fail "找不到 Doris 网络 $DORIS_NET（可用 E2E_DORIS_NET 指定）"
  docker run -d --name "$PLATFORM_CONTAINER" --network "$E2E_NET" \
    -v "$JAR_NATIVE:/app/app.jar:ro" \
    -v "$(to_native "$WORK_DIR/platform-data"):/data" \
    -p "$API_PORT:8080" \
    -e DATAARK_ADMIN_USERNAME="$E2E_ADMIN_USER" \
    -e DATAARK_ADMIN_PASSWORD="$E2E_ADMIN_PASSWORD" \
    -e DATAARK_STORAGE_PATH=/data/dataark.db \
    -e DATAARK_MASTER_KEY="$TEST_MASTER_KEY" \
    -e DATAARK_MASTER_KEY_ID=e2e-k1 \
    "$PLATFORM_IMAGE" >/dev/null
  docker network connect "$DORIS_NET" "$PLATFORM_CONTAINER" >/dev/null
  SQLITE_FOR_API="$(to_native "$WORK_DIR/platform-data/dataark.db")"
  PLATFORM_PID=""
  # 容器内走 docker 网络：主机名是容器名，端口是**容器内**的 3306
  # （$MYSQL_PORT 是发布到宿主机的端口，容器之间不用它）
  MYSQL_FOR_API="$MYSQL_CONTAINER"
  MYSQL_PORT_FOR_API=3306
else
  DATAARK_ADMIN_USERNAME="$E2E_ADMIN_USER" DATAARK_ADMIN_PASSWORD="$E2E_ADMIN_PASSWORD" \
  "$JAVA_BIN" -jar "$(to_native "$JAR")" \
    --server.port="$API_PORT" \
    --dataark.storage.sqlite-path="$(to_native "$WORK_DIR/dataark.db")" \
    --dataark.security.master-key="$TEST_MASTER_KEY" \
    --dataark.security.master-key-id=e2e-k1 \
    > "$WORK_DIR/platform.log" 2>&1 &
  PLATFORM_PID=$!
  MYSQL_FOR_API="127.0.0.1"
  MYSQL_PORT_FOR_API="$MYSQL_PORT"
  SQLITE_FOR_API="$(to_native "$WORK_DIR/dataark.db")"
fi

for i in $(seq 1 90); do
  if [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]]; then
    log "平台就绪（${i}s）"
    break
  fi
  if [[ "$PLATFORM_IN_CONTAINER" == "1" ]]; then
    docker inspect -f '{{.State.Running}}' "$PLATFORM_CONTAINER" 2>/dev/null | grep -q true \
      || { docker logs "$PLATFORM_CONTAINER" 2>&1 | tail -20 >&2; fail "平台容器启动失败"; }
  else
    kill -0 "$PLATFORM_PID" 2>/dev/null || { tail -20 "$WORK_DIR/platform.log" >&2; fail "平台启动失败"; }
  fi
  [[ $i -eq 90 ]] && fail "平台未在 90s 内就绪"
  sleep 1
done

# ---------------------------------------------------------------- 4. 断言
log "执行补数 + 核对断言"
PYTHONUTF8=1 PYTHONIOENCODING=utf-8 "$PY" "$ROOT_DIR/tests/e2e/e2e.py" \
  --api="http://127.0.0.1:$API_PORT/api/v1" \
  --mysql="$MYSQL_FOR_API:$MYSQL_PORT_FOR_API" \
  --mysql-pwd="$MYSQL_ROOT_PWD" \
  --mysql-container="$MYSQL_CONTAINER" \
  --doris="$DORIS_HOST:$DORIS_PORT" \
  --doris-http-port="$DORIS_HTTP_PORT" \
  --doris-user="$DORIS_USER" \
  --doris-pwd="$DORIS_PWD" \
  --database="$E2E_DB" \
  --expected-rows="$SOURCE_COUNT" \
  --rename-rows="$RENAME_COUNT" \
  --wait-seconds="${E2E_WAIT_SECONDS:-600}" \
  --admin-user="$E2E_ADMIN_USER" \
  --admin-password="$E2E_ADMIN_PASSWORD" \
  --sqlite="$SQLITE_FOR_API"

log "全部断言通过"
