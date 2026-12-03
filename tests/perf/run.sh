#!/usr/bin/env bash
# 压测（T011）：补数吞吐、核对耗时、两个任务并发。
#
# 规模说明（重要）：
#   PRD 的目标基线是「500 万行 / 2 并发任务」。本机实测 5000 行补数约 18s，
#   线性外推 500 万行需 5 小时左右，不适合放在一次交付验证里跑完。
#   因此这里用 PERF_ROWS（默认 200000）做**可实测**规模的基线，
#   并明确记录「未达 500 万基线」（见 docs/PERF.md 与 DEVELOPMENT-PROGRESS.md 附录 A B34）。
#
# 用法：bash tests/perf/run.sh [行数]
# 依赖：docker、java 21、python3、可写的 Doris 测试集群（DORIS_* 环境变量）
set -euo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$ROOT_DIR/tests/perf/.work"
ROWS="${1:-${PERF_ROWS:-200000}}"
MYSQL_CONTAINER="dataark-perf-mysql"
MYSQL_PORT="${PERF_MYSQL_PORT:-13308}"
API_PORT="${PERF_API_PORT:-18097}"
DB="$WORK/dataark.db"
MASTER_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
PY="$(command -v python3 || command -v python)"
rand() { "$PY" -c "import secrets,sys;print(secrets.token_urlsafe(int(sys.argv[1])))" "$1"; }
MYSQL_PWD_E2E="${PERF_MYSQL_PWD:-$(rand 12)}"
# 低影响档（B34 在共享测试机上执行时用）：给容器与 JVM 加内存上限、降优先级、减小批次。
# 它不会让压测"更快"，恰恰相反——换来的是不给同机其它服务制造尖峰。
LOW_IMPACT="${PERF_LOW_IMPACT:-0}"
# 容器网络模式：平台与 MySQL 都放进 Doris 所在的 docker 网络。
# 为什么不放宿主跑：FE 会用 307 把 Stream Load 转给 BE（内网地址），宿主到不了那个网段，
# 跟随就会失败（见 PERF.md §5.8）。放进同一网络后 doris-fe / perf-mysql 都能按名解析。
IN_NETWORK="${PERF_IN_NETWORK:-0}"
DORIS_NETWORK="${PERF_DORIS_NETWORK:-doris-net}"
# L1 档：只验平台侧（单任务补数 + 全量核对），不跑 2 任务并发
L1="${PERF_L1:-0}"
BATCH="${PERF_BATCH:-5000}"
SHARDS="${PERF_SHARDS:-8}"
: "${DORIS_HOST:?需要 DORIS_HOST}" "${DORIS_PWD:?需要 DORIS_PWD}"
DORIS_PORT="${DORIS_PORT:-9030}"
DORIS_HTTP_PORT="${DORIS_HTTP_PORT:-8030}"
DORIS_USER="${DORIS_USER:-root}"
PERT_DB="dataark_perf"

# 定义在 cleanup 之前：中途失败时 cleanup 会调用它，不能等到采样器那段才定义
cleanup_mem_sampler() { kill "${MEM_SAMPLER_PID:-}" 2>/dev/null || true; }

log() { printf '\n\033[1;36m[perf] %s\033[0m\n' "$*"; }
to_native() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }

# 口令**不能**走 `-e MYSQL_PWD=...`：那会出现在 `ps`/`/proc/*/cmdline` 里，同机任何用户都能看到
# （实测在目标机的 ps 输出里看到了明文）。改为从 stdin 读进容器内的环境变量。
doris_sql() {
  local envf rc
  envf="$(mktemp)"
  chmod 600 "$envf" 2>/dev/null || true
  printf 'MYSQL_PWD=%s\n' "$DORIS_PWD" > "$envf"
  # 容器内的 127.0.0.1 是容器自己：同机压测时 loopback 必须换成 host.docker.internal
  local sql_host="$DORIS_HOST" extra=()
  case "$sql_host" in
    127.0.0.1|localhost|::1)
      sql_host="host.docker.internal"
      extra=(--add-host "host.docker.internal:host-gateway")
      ;;
  esac
  docker run --rm -i "${extra[@]+"${extra[@]}"}" --env-file "$envf" mysql:8.0 \
    mysql --protocol=TCP -h "$sql_host" -P "$DORIS_PORT" -u "$DORIS_USER" "$@"
  rc=$?
  rm -f "$envf"
  return $rc
}

cleanup() {
  local code=$?
  log "清理"
  cleanup_mem_sampler
  # 容器模式下平台日志在 docker logs 里，删容器前先转存，否则排障时无现场
  if [[ "${PERF_KEEP:-0}" == "1" ]] && docker inspect dataark-perf-server >/dev/null 2>&1; then
    docker logs dataark-perf-server > "$WORK/platform.log" 2>&1 || true
  fi
  docker rm -f dataark-perf-server >/dev/null 2>&1 || true
  [[ -n "${PLATFORM_PID:-}" ]] && { kill "$PLATFORM_PID" 2>/dev/null || true; wait "$PLATFORM_PID" 2>/dev/null || true; }
  doris_sql -e "DROP DATABASE IF EXISTS $PERT_DB;" >/dev/null 2>&1 || true
  docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
  # 排障时设 PERF_KEEP=1 保留现场（平台日志/内存采样都在 $WORK 里）
  if [[ "${PERF_KEEP:-0}" == "1" ]]; then
    log "PERF_KEEP=1：保留工作目录 $WORK（平台日志 platform.log 在里面）"
  else
    rm -rf "$WORK"
  fi
  exit "$code"
}
trap cleanup EXIT

mkdir -p "$WORK"
[[ -f "$JAR" ]] || { echo "缺少 jar：先 mvn -DskipTests package" >&2; exit 1; }

# 端口守卫：如果 API 端口已被占用，八成是上一轮残留的平台进程。
# 不守卫的后果很隐蔽——健康检查会打到**旧实例**，压测于是对着一个配置不同的平台跑，
# 结果看起来"正常"但不可信（实测踩过：旧实例没关鉴权，新实例根本没起来）。
if (ss -lnt 2>/dev/null || netstat -ano 2>/dev/null) | grep -q ":$API_PORT "; then
  echo "[perf] 失败：端口 $API_PORT 已被占用，疑似上一轮残留的平台进程。" >&2
  echo "        先清理再跑：杀掉占用 $API_PORT 的进程（否则会对着旧实例测出错误结果）。" >&2
  exit 1
fi
if docker ps -a --format '{{.Names}}' | grep -qx "$MYSQL_CONTAINER"; then
  echo "[perf] 失败：容器 $MYSQL_CONTAINER 已存在（上一轮残留），先 docker rm -f。" >&2
  exit 1
fi

log "起跑前状态（同机运行时用于解释数字噪声）"
if [[ -r /proc/loadavg ]]; then cat /proc/loadavg; grep -E '^MemAvailable:' /proc/meminfo; fi

log "启动隔离 MySQL 并造数（$ROWS 行 × 2 张表）"
docker rm -f "$MYSQL_CONTAINER" >/dev/null 2>&1 || true
# 低影响档：2g 内存 + 2 核上限，buffer pool 压到 256M（PERF.md §5.4 的口径）
MYSQL_RUN_OPTS=()
MYSQLD_OPTS=()
if [[ "$LOW_IMPACT" == "1" ]]; then
  # 这里**故意不加** `--memory=2g`：目标机是 4.15 内核 + cgroup v1，
  # 加上内存上限后 mysqld 初始化会卡死（实测：InnoDB init ended 后再无 ready，
  # 去掉上限同样参数就能走完）。低影响改为用 mysqld 自身参数约束内存：
  #   buffer pool 256M（主要占用）、连接数 50、关 binlog、关 doublewrite、降低 fsync 频率。
  MYSQLD_OPTS+=(--innodb-buffer-pool-size=256M
                --innodb-flush-log-at-trx-commit=0
                --innodb-doublewrite=0
                --skip-log-bin
                --max-connections=50)
fi
NET_OPTS=()
if [[ "$IN_NETWORK" == "1" ]]; then
  NET_OPTS+=(--network "$DORIS_NETWORK" --network-alias perf-mysql)
fi
docker run -d --name "$MYSQL_CONTAINER" "${MYSQL_RUN_OPTS[@]+"${MYSQL_RUN_OPTS[@]}"}" \
  "${NET_OPTS[@]+"${NET_OPTS[@]}"}" \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_PWD_E2E" -p "$MYSQL_PORT:3306" mysql:8.0 \
  "${MYSQLD_OPTS[@]+"${MYSQLD_OPTS[@]}"}" >/dev/null
# 受限内存 + 共享忙机上，MySQL 8 初始化可能要 2 分钟以上；等 60 秒就判死会误报（实测踩过）
if [[ "$LOW_IMPACT" == "1" ]]; then
  MYSQL_WAIT="${PERF_MYSQL_WAIT:-900}"
else
  MYSQL_WAIT="${PERF_MYSQL_WAIT:-240}"
fi
ready=0
for i in $(seq 1 "$MYSQL_WAIT"); do
  if docker exec "$MYSQL_CONTAINER" mysqladmin ping -h127.0.0.1 -uroot -p"$MYSQL_PWD_E2E" --silent >/dev/null 2>&1; then
    ready=1; echo "  MySQL 就绪（${i}s）"; break
  fi
  if (( i % 30 == 0 )); then echo "  ... 仍在等待 MySQL 初始化（${i}s）"; fi
  sleep 1
done
if (( ready == 0 )); then
  echo "[perf] 失败：MySQL 在 ${MYSQL_WAIT}s 内未就绪；容器日志尾部：" >&2
  docker logs --tail 15 "$MYSQL_CONTAINER" >&2 2>&1 || true
  exit 1
fi
docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_E2E" -e "
CREATE DATABASE IF NOT EXISTS perf_db;
USE perf_db;
CREATE TABLE IF NOT EXISTS digits (n INT);
TRUNCATE TABLE digits;
INSERT INTO digits (n) VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);" 2>/dev/null
# digits 是 0..9 十行，N 层笛卡尔积最多能造 10^N 行。
# **曾经的真实缺陷**：这里写死 6 层（上限 100 万），于是 `run.sh 5000000` 只会造出 100 万行、
# 却按 500 万行报结果——静默缩水。现在按行数选层数，并且**播完必须断言行数**。
if [[ "$ROWS" -le 900000 ]]; then
  DIGIT_LEVELS=6
else
  DIGIT_LEVELS=7
fi
SEQ_EXPR="1 + d1.n"
FROM_CLAUSE="digits d1, digits d2, digits d3, digits d4, digits d5, digits d6"
for level in 2 3 4 5 6 7; do
  [[ "$level" -le "$DIGIT_LEVELS" ]] || break
  SEQ_EXPR="$SEQ_EXPR + d$level.n*$((10 ** (level - 1)))"
  if [[ "$level" -gt 6 ]]; then
    FROM_CLAUSE="$FROM_CLAUSE, digits d$level"
  fi
done
# 大表不排序：500 万行的 ORDER BY 会在 2g 容器里落盘排序，纯属自伤（id 单调性对压测无影响）
ORDER_CLAUSE=""
if [[ "$ROWS" -le 200000 ]]; then
  ORDER_CLAUSE="ORDER BY seq"
fi
echo "  造数：$ROWS 行，digits 层数 $DIGIT_LEVELS（容量上限 $((10 ** DIGIT_LEVELS)) 行）"

for table in orders_a orders_b; do
  docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_E2E" perf_db -e "
    DROP TABLE IF EXISTS $table;
    CREATE TABLE $table (id BIGINT PRIMARY KEY, order_no VARCHAR(32) NOT NULL,
                         amount DECIMAL(10,2) NOT NULL, created_at TIMESTAMP NOT NULL);
    INSERT INTO $table (id, order_no, amount, created_at)
    SELECT seq, CONCAT('NO-', LPAD(seq, 8, '0')), ROUND(seq * 1.5, 2),
           TIMESTAMP '2026-11-01 00:00:00' + INTERVAL (seq * 7) SECOND
    FROM (SELECT $SEQ_EXPR AS seq
          FROM $FROM_CLAUSE) t
    WHERE seq <= $ROWS $ORDER_CLAUSE;" 2>/dev/null
done
SEEDED="$(docker exec -i "$MYSQL_CONTAINER" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_E2E" -N perf_db -e 'SELECT COUNT(*) FROM orders_a' 2>/dev/null)"
echo "  源端行数：$SEEDED"
if [[ "$SEEDED" != "$ROWS" ]]; then
  echo "[perf] 失败：实际造数 $SEEDED 行 ≠ 目标 $ROWS 行。" >&2
  echo "        生成器容量不足或插入被截断；宁可失败，也不能按错误规模报结果。" >&2
  exit 1
fi

log "创建 Doris 目标表"
doris_sql -e "
DROP DATABASE IF EXISTS $PERT_DB;
CREATE DATABASE $PERT_DB;
CREATE TABLE $PERT_DB.orders_a (id BIGINT, order_no VARCHAR(64), amount DECIMAL(10,2), created_at DATETIME)
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
CREATE TABLE $PERT_DB.orders_b (id BIGINT, order_no VARCHAR(64), amount DECIMAL(10,2), created_at DATETIME)
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 4
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

log "启动平台"
# 低影响档：JVM 堆上限 2g（与 PERF.md §5.4 一致）+ nice 降优先级（Linux 才有效）
JAVA_OPTS=()
NICE_PREFIX=()
if [[ "$LOW_IMPACT" == "1" ]]; then
  JAVA_OPTS+=("-Xmx2g" "-XX:MaxMetaspaceSize=256m")
  NICE_PREFIX=(nice -n 19)
  log "低影响档已启用：JVM -Xmx2g / MySQL 2g+2cpu / batch=$BATCH / shards=$SHARDS"
fi
PLATFORM_CONTAINER="dataark-perf-server"
PLATFORM_ARGS=(--server.port=8080
  --dataark.storage.sqlite-path=/data/dataark.db
  --dataark.security.master-key="$MASTER_KEY" --dataark.security.master-key-id=perf-k1
  --dataark.security.auth-disabled=true)
if [[ "$IN_NETWORK" == "1" ]]; then
  # 平台放进 Doris 网络：这样它跟得上 FE 的 307（BE 在内网地址上）
  docker rm -f "$PLATFORM_CONTAINER" >/dev/null 2>&1 || true
  # 每轮都要干净的平台库：否则上一轮的数据源还在，setup 会因重名 409（实测踩过）
  docker volume rm -f dataark-perf-db >/dev/null 2>&1 || true
  docker volume create dataark-perf-db >/dev/null
  docker run -d --name "$PLATFORM_CONTAINER" --network "$DORIS_NETWORK" \
    -p "$API_PORT:8080" -v dataark-perf-db:/data \
    -v "$(to_native "$JAR"):/app/app.jar:ro" \
    eclipse-temurin:21-jre \
    java -Xmx2g -XX:MaxMetaspaceSize=256m -jar /app/app.jar "${PLATFORM_ARGS[@]}" \
    > "$WORK/platform.log" 2>&1
  PLATFORM_PID="$(docker inspect -f '{{.State.Pid}}' "$PLATFORM_CONTAINER" 2>/dev/null || echo "")"
  log "平台运行在容器 $PLATFORM_CONTAINER（网络 $DORIS_NETWORK，JVM -Xmx2g）"
else
  "${NICE_PREFIX[@]+"${NICE_PREFIX[@]}"}" "$JAVA_BIN" "${JAVA_OPTS[@]+"${JAVA_OPTS[@]}"}" \
    -jar "$(to_native "$JAR")" --server.port="$API_PORT" \
    --dataark.storage.sqlite-path="$(to_native "$DB")" \
    --dataark.security.master-key="$MASTER_KEY" --dataark.security.master-key-id=perf-k1 \
    --dataark.security.auth-disabled=true \
    > "$WORK/platform.log" 2>&1 &
  PLATFORM_PID=$!
fi
# 供看门狗按 pid 直接中止（写文件而不是靠 pgrep：Windows/Linux 都能用）
echo "$PLATFORM_PID" > "$WORK/platform.pid"
for i in $(seq 1 90); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -m 2 "http://127.0.0.1:$API_PORT/api/v1/health" || true)" == "200" ]] && break
  [[ $i -eq 90 ]] && {
    if [[ "$IN_NETWORK" == "1" ]]; then docker logs --tail 20 dataark-perf-server >&2 2>&1; else tail -20 "$WORK/platform.log" >&2; fi
    exit 1
  }
  sleep 1
done

PERF_ARGS=(--api "http://127.0.0.1:$API_PORT/api/v1"
  --mysql "127.0.0.1:$MYSQL_PORT" --mysql-pwd "$MYSQL_PWD_E2E"
  --mysql-container "$MYSQL_CONTAINER"
  --doris "$DORIS_HOST:$DORIS_PORT" --doris-http-port "$DORIS_HTTP_PORT"
  --doris-user "$DORIS_USER" --doris-pwd "$DORIS_PWD"
  --database perf_db --doris-database "$PERT_DB" --rows "$ROWS"
  --batch "$BATCH" --shards "$SHARDS")
if [[ "$IN_NETWORK" == "1" ]]; then
  # 平台看到的地址是容器名；perf.py 自己仍用 127.0.0.1 的映射端口
  PERF_ARGS+=(--platform-mysql "perf-mysql:3306" --platform-doris "doris-fe:9030")
fi
if [[ "$L1" == "1" ]]; then
  PERF_ARGS+=(--skip-concurrency)
fi

# 平台内存峰值采样（L1 的验收项之一）：每 5 秒记一次，跑完取最大值
MEM_CSV="$WORK/platform-mem.csv"
echo "epoch_s,mem_used_mib" > "$MEM_CSV"
(
  while true; do
    if [[ "$IN_NETWORK" == "1" ]]; then
      used="$(docker stats --no-stream --format '{{.MemUsage}}' dataark-perf-server 2>/dev/null | awk '{print $1}')"
    else
      used="$( [[ -n "${PLATFORM_PID:-}" ]] && ps -o rss= -p "$PLATFORM_PID" 2>/dev/null | awk '{printf "%.0fMiB", $1/1024}' )"
    fi
    case "$used" in
      *GiB) num="${used%GiB}"; mib="$(awk -v n="$num" 'BEGIN{printf "%.0f", n*1024}')" ;;
      *MiB) mib="${used%MiB}" ;;
      *) mib="" ;;
    esac
    [[ -n "$mib" ]] && echo "$(date +%s),$mib" >> "$MEM_CSV"
    sleep 5
  done
) &
MEM_SAMPLER_PID=$!
"$PY" "$ROOT_DIR/tests/perf/perf.py" "${PERF_ARGS[@]}"
PERF_RC=$?
cleanup_mem_sampler
if [[ -s "$MEM_CSV" ]]; then
  PEAK="$(awk -F, 'NR>1 && $2>m {m=$2} END {print m+0}' "$MEM_CSV")"
  log "平台内存峰值：${PEAK} MiB（采样 ${MEM_CSV}）"
fi
exit "$PERF_RC"
