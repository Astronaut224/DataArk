#!/usr/bin/env bash
# 载数方舟——本地全栈联调环境（MySQL → Flink CDC → Doris + 平台）
#
# 为什么需要这个脚本：
#   compose.loop.yml 只能描述"有哪些容器"，真正恶心的四件事它做不了：
#   1. Flink CDC 发行版要下载并塞进平台容器的挂载目录（否则提交时报
#      "Cannot find factory with identifier mysql"）；
#   2. Doris FE 在 JDK17 + cgroup v2 下会 NPE 起不来，必须换一份 fe.conf；
#   3. 口令随机生成、Doris root 口令要等 FE 起来后才能设；
#   4. slot 数是"总量"概念，要换算成 TaskManager 个数与每 TM 的 slot 数。
#
# 用法（在仓库任意位置执行都可以）：
#   bash deploy/scripts/loop-stack.sh up                     # 默认 8 slot → 2×TM(4)
#   bash deploy/scripts/loop-stack.sh up --slots 4           # 小环境
#   bash deploy/scripts/loop-stack.sh up --slots 16 --per-tm 4 --tm-mem 8192
#   bash deploy/scripts/loop-stack.sh up --web               # 顺带起前端(nginx, :8080)
#   bash deploy/scripts/loop-stack.sh up --seed              # 起来后自动建演示数据源+任务
#   bash deploy/scripts/loop-stack.sh status
#   bash deploy/scripts/loop-stack.sh logs [服务名]
#   bash deploy/scripts/loop-stack.sh seed [--start]         # 单独补建演示数据
#   bash deploy/scripts/loop-stack.sh down [--purge]         # --purge 连数据一起删
#
# 环境变量（都有默认值，改这些不用改脚本）：
#   DATAARK_LOOP_SLOTS=8            期望的集群总 slot 数
#   DATAARK_LOOP_SLOTS_PER_TM=4     每个 TaskManager 的 slot 数
#   DATAARK_LOOP_TM_MEM_MB=8192     每个 TaskManager 进程内存（MiB）→ 每 slot 2048MiB
#   DATAARK_LOOP_SERVER_PORT=8081   平台直连端口（前端在 8080）
#   DATAARK_LOOP_STATE=<仓库>/.loop 状态目录（口令、CDC 发行版、SQLite 元数据）
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/deploy/compose/compose.loop.yml"
STATE="${DATAARK_LOOP_STATE:-$ROOT_DIR/.loop}"
CDC_VERSION="3.7.0-1.20"
CDC_DIR="$STATE/flink-cdc"
LOG_TAG="[loop-stack]"

log()  { printf '\n\033[1;36m%s %s\033[0m\n' "$LOG_TAG" "$*"; }
warn() { printf '\033[1;33m%s %s\033[0m\n' "$LOG_TAG" "$*"; }
fail() { printf '\033[1;31m%s 失败：%s\033[0m\n' "$LOG_TAG" "$*" >&2; exit 1; }

# Windows(Git Bash) 下 docker 需要 Windows 形式路径；-m 保留正斜杠，YAML 里不用转义
native_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

need() { command -v "$1" >/dev/null 2>&1 || fail "需要 $1"; }

# ---------------------------------------------------------------- 参数解析
CMD="${1:-up}"
shift || true
SLOTS="${DATAARK_LOOP_SLOTS:-8}"
PER_TM="${DATAARK_LOOP_SLOTS_PER_TM:-4}"
TM_MEM="${DATAARK_LOOP_TM_MEM_MB:-8192}"
WITH_WEB=0
SEED=0
SEED_START=0
PURGE=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --slots)     SLOTS="$2"; shift 2 ;;
    --per-tm)    PER_TM="$2"; shift 2 ;;
    --tm-mem)    TM_MEM="$2"; shift 2 ;;
    --state)     STATE="$2"; shift 2 ;;
    --web)       WITH_WEB=1; shift ;;
    --seed)      SEED=1; shift ;;
    --start)     SEED_START=1; shift ;;
    --purge)     PURGE=1; shift ;;
    -h|--help)   sed -n '2,40p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *)           fail "未知参数：$1" ;;
  esac
done
[[ "$SLOTS" =~ ^[0-9]+$ ]] && (( SLOTS > 0 )) || fail "--slots 必须是正整数"
[[ "$PER_TM" =~ ^[0-9]+$ ]] && (( PER_TM > 0 )) || fail "--per-tm 必须是正整数"
TM_COUNT=$(( (SLOTS + PER_TM - 1) / PER_TM ))

export DATAARK_LOOP_STATE="$(native_path "$STATE")"
export DATAARK_LOOP_SLOTS_PER_TM="$PER_TM"
export DATAARK_LOOP_TM_MEM_MB="$TM_MEM"

compose() { docker compose --env-file "$STATE/compose.env" -f "$COMPOSE_FILE" "$@"; }

# 把所有插值变量落到状态目录：这样用户直接敲 `docker compose --env-file .loop/compose.env
# -f deploy/compose/compose.loop.yml ps` 也能用，不必先 export 一堆变量
write_compose_env() {
  mkdir -p "$STATE"
  cat > "$STATE/compose.env" <<EOF
# 由 deploy/scripts/loop-stack.sh 生成（含口令，勿提交/外传）
DATAARK_LOOP_STATE=$DATAARK_LOOP_STATE
DATAARK_LOOP_SLOTS_PER_TM=$PER_TM
DATAARK_LOOP_TM_MEM_MB=$TM_MEM
DATAARK_MASTER_KEY=$DATAARK_MASTER_KEY
DATAARK_LOOP_MYSQL_PASSWORD=$DATAARK_LOOP_MYSQL_PASSWORD
DATAARK_LOOP_MYSQL_APP_PASSWORD=$DATAARK_LOOP_MYSQL_APP_PASSWORD
DATAARK_LOOP_DORIS_PASSWORD=$DATAARK_LOOP_DORIS_PASSWORD
EOF
  chmod 600 "$STATE/compose.env" 2>/dev/null || true
}

# ---------------------------------------------------------------- 口令与主密钥
# 主密钥优先复用仓库根的 .env：否则重建后已加密的数据源密码会解不开
load_secrets() {
  mkdir -p "$STATE"
  local secrets="$STATE/secrets.env"
  local root_env="$ROOT_DIR/.env"
  if [[ -f "$secrets" ]]; then
    # shellcheck disable=SC1090
    set -a; . "$secrets"; set +a
  fi
  local key_from_repo=""
  if [[ -f "$root_env" ]]; then
    key_from_repo="$(grep -E '^DATAARK_MASTER_KEY=' "$root_env" | head -1 | cut -d= -f2- || true)"
  fi
  if [[ ! -f "$secrets" ]]; then
    local gen='const c=require("crypto");const g=n=>c.randomBytes(n).toString("base64").replace(/[^A-Za-z0-9]/g,"");console.log(g(18))'
    DATAARK_LOOP_MYSQL_PASSWORD="${DATAARK_LOOP_MYSQL_PASSWORD:-$(node -e "$gen")}"
    DATAARK_LOOP_MYSQL_APP_PASSWORD="${DATAARK_LOOP_MYSQL_APP_PASSWORD:-$(node -e "$gen")}"
    DATAARK_LOOP_DORIS_PASSWORD="${DATAARK_LOOP_DORIS_PASSWORD:-$(node -e "$gen")}"
    DATAARK_MASTER_KEY="${key_from_repo:-$(node -e 'console.log(require("crypto").randomBytes(32).toString("base64"))')}"
    {
      echo "# 本地联调口令（git 忽略；不要用于任何真实环境）"
      echo "DATAARK_LOOP_MYSQL_PASSWORD=$DATAARK_LOOP_MYSQL_PASSWORD"
      echo "DATAARK_LOOP_MYSQL_APP_PASSWORD=$DATAARK_LOOP_MYSQL_APP_PASSWORD"
      echo "DATAARK_LOOP_DORIS_PASSWORD=$DATAARK_LOOP_DORIS_PASSWORD"
      echo "DATAARK_MASTER_KEY=$DATAARK_MASTER_KEY"
    } > "$secrets"
    chmod 600 "$secrets" 2>/dev/null || warn "无法设置 secrets.env 权限（Windows 正常），请勿外传该文件"
  fi
  [[ -n "${DATAARK_MASTER_KEY:-}" ]] || fail "secrets.env 缺少 DATAARK_MASTER_KEY"
  export DATAARK_MASTER_KEY DATAARK_LOOP_MYSQL_PASSWORD
  export DATAARK_LOOP_MYSQL_APP_PASSWORD DATAARK_LOOP_DORIS_PASSWORD
}

# ---------------------------------------------------------------- Flink CDC 发行版
prepare_cdc() {
  local lib="$CDC_DIR/lib"
  if [[ -f "$lib/flink-cdc-dist-$CDC_VERSION.jar" && -f "$lib/mysql-connector-j-8.4.0.jar" \
        && -f "$lib/flink-cdc-pipeline-connector-mysql.jar" \
        && -f "$lib/flink-cdc-pipeline-connector-doris.jar" ]]; then
    log "Flink CDC 已就绪（$CDC_DIR）"
    return
  fi
  need curl
  mkdir -p "$STATE/dl" "$lib"
  local tarball="$STATE/dl/flink-cdc-$CDC_VERSION-bin.tar.gz"
  if [[ ! -s "$tarball" ]]; then
    log "下载 Flink CDC $CDC_VERSION（约 20MB）"
    # 官方归档在国内经常几十 KB/s；优先镜像，失败再回退官方
    curl -fL --retry 3 --connect-timeout 15 -o "$tarball" \
        "https://mirrors.aliyun.com/apache/flink/flink-cdc-3.7.0/flink-cdc-$CDC_VERSION-bin.tar.gz" \
      || curl -fL --retry 3 --connect-timeout 15 -o "$tarball" \
        "https://archive.apache.org/dist/flink/flink-cdc-3.7.0/flink-cdc-$CDC_VERSION-bin.tar.gz" \
      || fail "Flink CDC 下载失败（可手工放到 $tarball）"
  fi
  log "校验并解压 Flink CDC"
  local expected actual
  expected="$(curl -fsSL --connect-timeout 15 \
      "https://archive.apache.org/dist/flink/flink-cdc-3.7.0/flink-cdc-$CDC_VERSION-bin.tar.gz.sha512" \
      2>/dev/null | awk '{print $1}' || true)"
  actual="$( (sha512sum "$tarball" 2>/dev/null || shasum -a 512 "$tarball") | awk '{print $1}')"
  if [[ -n "$expected" && "$expected" != "$actual" ]]; then
    fail "Flink CDC 校验和不匹配（期望 ${expected:0:16}…，实际 ${actual:0:16}…）"
  elif [[ -z "$expected" ]]; then
    warn "取不到官方校验和，跳过完整性校验"
  fi
  rm -rf "$CDC_DIR"; mkdir -p "$CDC_DIR"
  tar -xzf "$tarball" -C "$CDC_DIR" --strip-components=1
  # pipeline 连接器不在发行包里，必须单独放进 lib/，否则 CLI 找不到 mysql/doris 工厂。
  # 依赖走阿里云镜像：Maven Central 在国内实测单个 40MB 的 doris 连接器能拖十几分钟，
  # 而镜像 10 秒就下完（2026-11-30 实测）。每个下载都带 --max-time，避免"看起来在跑其实卡死"。
  local mirrors=(
    "https://maven.aliyun.com/repository/public"
    "https://repo1.maven.org/maven2"
  )
  fetch_maven() {
    local path="$1" dest="$2" mirror
    for mirror in "${mirrors[@]}"; do
      if curl -fsSL --max-time 300 --retry 2 -o "$dest.part" "$mirror/$path"; then
        mv "$dest.part" "$dest"
        return 0
      fi
      rm -f "$dest.part"
      warn "镜像 $mirror 取 $path 失败，换下一个"
    done
    return 1
  }
  for name in mysql doris; do
    fetch_maven "org/apache/flink/flink-cdc-pipeline-connector-$name/$CDC_VERSION/flink-cdc-pipeline-connector-$name-$CDC_VERSION.jar" \
      "$lib/flink-cdc-pipeline-connector-$name.jar" \
      || fail "下载 $name 连接器失败（可手工放到 $lib/flink-cdc-pipeline-connector-$name.jar）"
  done
  fetch_maven "com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar" \
    "$lib/mysql-connector-j-8.4.0.jar" \
    || fail "下载 MySQL JDBC 驱动失败"
  log "Flink CDC 准备完成：$(ls "$lib" | tr '\n' ' ')"
}

# ---------------------------------------------------------------- Doris fe.conf
prepare_fe_conf() {
  local target="$STATE/fe.conf"
  if [[ -f "$target" ]]; then return; fi
  log "生成 Doris fe.conf（绕开 JDK17 + cgroup v2 的 NPE）"
  docker run --rm --entrypoint sh "${DATAARK_LOOP_DORIS_FE_IMAGE:-apache/doris:fe-3.1.4}" \
      -c 'cat /opt/apache-doris/fe/conf/fe.conf' > "$STATE/fe.conf.base"
  # 默认给 8g 堆且开启容器探测；本机联调既不需要 8g，容器探测还会直接抛 NPE
  sed -E 's/-Xmx8192m -Xms8192m/-Xmx2g -Xms2g -XX:-UseContainerSupport/' \
      "$STATE/fe.conf.base" > "$target"
  grep -q -- '-XX:-UseContainerSupport' "$target" \
    || fail "fe.conf 生成失败（未成功替换 JVM 参数，镜像默认值可能已变化）"
}

# ---------------------------------------------------------------- 演示库表
seed_mysql() {
  log "初始化 MySQL 演示库表与 CDC 授权"
  compose exec -T -e MYSQL_PWD="$DATAARK_LOOP_MYSQL_PASSWORD" mysql \
    mysql -uroot -e "
      CREATE USER IF NOT EXISTS 'dataark'@'%' IDENTIFIED BY '$DATAARK_LOOP_MYSQL_APP_PASSWORD';
      ALTER USER 'dataark'@'%' IDENTIFIED BY '$DATAARK_LOOP_MYSQL_APP_PASSWORD';
      GRANT SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'dataark'@'%';
      GRANT ALL PRIVILEGES ON ark_demo.* TO 'dataark'@'%';
      FLUSH PRIVILEGES;
      CREATE TABLE IF NOT EXISTS ark_demo.orders (
        id INT NOT NULL PRIMARY KEY,
        user_name VARCHAR(64) NOT NULL,
        amount DECIMAL(12,2) NOT NULL,
        updated_at DATETIME NOT NULL
      );
      REPLACE INTO ark_demo.orders VALUES
        (1,'alice',100.50,NOW()),(2,'bob',220.00,NOW()),(3,'carol',33.30,NOW());
    " 2>/dev/null || fail "MySQL 初始化失败（容器是否健康？）"
}

seed_doris() {
  log "初始化 Doris 演示库、专用账号与目标表"
  # 为什么用专用账号而不是 root：
  #   1. 这版 Doris（3.1.4-rc02 容器）上 `SET PASSWORD FOR 'root'` 执行不报错但**不生效**，
  #      实测仍可无口令登录，把设计建在它上面等于假安全；
  #   2. 与 RUNBOOK §6.5.5 的授权建议一致：只给演示库、只给需要的权限。
  #
  # 为什么带重试：BE 刚注册时 Doris 会报
  #   "replication num should be less than the number of available backends"
  # ——那是后端还没完成首次心跳上报，稍等即可，不该直接判环境不可用。
  local i
  for i in $(seq 1 20); do
    if compose exec -T doris-fe sh -c "mysql -h127.0.0.1 -P9030 -uroot -e \"
         CREATE DATABASE IF NOT EXISTS ark_demo;
         CREATE USER IF NOT EXISTS 'dataark'@'%' IDENTIFIED BY '$DATAARK_LOOP_DORIS_PASSWORD';
         GRANT ALL ON internal.ark_demo.* TO 'dataark'@'%';
         CREATE TABLE IF NOT EXISTS ark_demo.orders (
           id INT NOT NULL, user_name VARCHAR(64) NOT NULL,
           amount DECIMAL(12,2) NOT NULL, updated_at DATETIME NOT NULL
         ) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
         PROPERTIES('replication_num'='1');
       \"" >/dev/null 2>&1; then
      log "Doris 初始化完成（约 $((i*3))s）"
      return
    fi
    sleep 3
  done
  fail "Doris 初始化失败：建表始终不成功（看 docker compose logs doris-be 确认 BE 是否可用）"
}

# ---------------------------------------------------------------- 等待就绪
wait_mysql() {
  local i
  for i in $(seq 1 60); do
    if compose exec -T -e MYSQL_PWD="$DATAARK_LOOP_MYSQL_PASSWORD" mysql \
         sh -c 'mysqladmin ping -h127.0.0.1 -uroot -p"$MYSQL_PWD" --silent' >/dev/null 2>&1; then
      log "MySQL 就绪（约 $((i*3))s）"; return
    fi
    sleep 3
  done
  fail "MySQL 未在 180s 内就绪"
}

wait_doris() {
  local i
  for i in $(seq 1 60); do
    if compose exec -T doris-fe sh -c 'mysql -h127.0.0.1 -P9030 -uroot -e "select 1" >/dev/null 2>&1'; then
      log "Doris FE 就绪（约 $((i*5))s）"; break
    fi
    sleep 5
    [[ $i -eq 60 ]] && fail "Doris FE 未在 300s 内就绪（看 docker compose logs doris-fe）"
  done
  # FE 可查 ≠ BE 可用：这里只等到「能查到 backends」，
  # 真正可用的判定交给 seed_doris 的建表重试（它才是唯一的硬证据）
  for i in $(seq 1 40); do
    if compose exec -T doris-fe sh -c 'mysql -h127.0.0.1 -P9030 -uroot -N -e "show backends"' 2>/dev/null \
        | grep -q 'true'; then
      log "Doris BE 已注册"; return
    fi
    sleep 5
  done
  fail "Doris BE 未注册成功（看 docker compose logs doris-be）"
}

wait_flink() {
  local i total
  for i in $(seq 1 60); do
    total="$(curl -fsS -m 3 "http://127.0.0.1:${DATAARK_LOOP_FLINK_PORT:-18081}/overview" 2>/dev/null \
      | sed -E 's/.*"slots-total":([0-9]+).*/\1/' || true)"
    if [[ "$total" =~ ^[0-9]+$ ]] && (( total >= SLOTS )); then
      log "Flink 就绪：$total 个 slot"; return
    fi
    sleep 3
  done
  warn "Flink 在 180s 内未报满 $SLOTS 个 slot（当前 ${total:-?}），继续等待平台启动"
}

wait_server() {
  local i port="${DATAARK_LOOP_SERVER_PORT:-8081}"
  for i in $(seq 1 60); do
    if curl -fsS -m 3 "http://127.0.0.1:$port/api/v1/health" >/dev/null 2>&1; then
      log "平台就绪"; return
    fi
    sleep 3
  done
  fail "平台未在 180s 内就绪（看 docker compose logs dataark-server）"
}

# ---------------------------------------------------------------- 子命令
cmd_up() {
  need docker; need node; need curl
  mkdir -p "$STATE"
  log "目标：$SLOTS 个 slot（$TM_COUNT × TM，每 TM $PER_TM slot，单 TM ${TM_MEM}MiB）"
  docker image inspect "${DATAARK_LOOP_MYSQL_IMAGE:-mysql:8.0}" >/dev/null 2>&1 || warn "宿主机没有 mysql:8.0，首次会拉取"
  prepare_cdc
  prepare_fe_conf
  [[ -f "$ROOT_DIR/backend/dataark-server/target/dataark-server.jar" ]] \
    || fail "缺少平台 jar，先执行：mvn -f backend/pom.xml -B -DskipTests package"
  # 镜像里不带 jar（.dockerignore 排除 **/target），由挂载提供：
  # 这样改了后端代码只需重新 package 再 up，不用重建镜像
  cp "$ROOT_DIR/backend/dataark-server/target/dataark-server.jar" "$STATE/app.jar"
  mkdir -p "$STATE/data" "$STATE/savepoints" "$STATE/mysql-init"

  # 单文件挂载绑的是 inode：cp 原地覆盖后**运行中的 JVM 不会重新读 jar**，
  # 结果是老类照跑、新类懒加载时抛 NoClassDefFoundError
  # （实测：新接口全部超时，日志里是 ch/qos/logback/classic/spi/ThrowableProxy 找不到）。
  # 所以 jar 一变就必须重建平台容器，不能指望 compose 自己发现。
  local jar_hash
  jar_hash="$( (sha256sum "$STATE/app.jar" 2>/dev/null || shasum -a 256 "$STATE/app.jar") | awk '{print $1}')"
  if [[ "$(cat "$STATE/app.jar.sha256" 2>/dev/null || true)" != "$jar_hash" ]]; then
    echo "$jar_hash" > "$STATE/app.jar.sha256"
    RECREATE_SERVER=1
  fi

  # 前端镜像**每次都重建**：本地已有的同名镜像可能来自很久以前的提交
  # （实测踩过：镜像存在但页面还是 T002 时代的构建，少了一大半菜单）。
  # pnpm 依赖走 BuildKit 缓存，二次构建很快。
  if (( WITH_WEB == 1 )); then
    log "构建前端镜像（首次需要下载 pnpm 依赖，几分钟）"
    docker build -f "$ROOT_DIR/deploy/docker/web/Dockerfile" \
      -t "${DATAARK_LOOP_WEB_IMAGE:-dataark/dataark-web:0.3.0}" "$ROOT_DIR" >/dev/null
  fi

  # --profile 是 compose 的全局参数，必须排在子命令之前
  local args=()
  (( WITH_WEB == 1 )) && args+=(--profile web)
  args+=(up -d --build --scale "taskmanager=$TM_COUNT")
  log "启动容器（首次构建镜像需要几分钟）"
  compose "${args[@]}"
  if [[ "${RECREATE_SERVER:-0}" == "1" ]]; then
    log "平台 jar 已变更，重建 dataark-server 容器"
    compose up -d --no-deps --force-recreate dataark-server
  fi

  wait_mysql
  wait_doris
  wait_flink
  wait_server
  seed_mysql
  seed_doris
  show_summary
  (( SEED == 1 )) && cmd_seed || true
}

cmd_down() {
  if (( PURGE == 1 )); then
    log "停止并删除容器、网络与数据卷（元数据/口令文件保留在 $STATE）"
    compose --profile web down -v --remove-orphans
  else
    log "停止容器（保留数据卷）"
    compose --profile web down --remove-orphans
  fi
}

cmd_status() {
  compose ps
  echo
  local port="${DATAARK_LOOP_FLINK_PORT:-18081}"
  if curl -fsS -m 3 "http://127.0.0.1:$port/overview" >/dev/null 2>&1; then
    echo "Flink overview:"
    curl -fsS "http://127.0.0.1:$port/overview"; echo
  else
    echo "Flink 不可达（http://127.0.0.1:$port）"
  fi
}

cmd_logs() {
  local service="${1:-}"
  if [[ -n "$service" ]]; then compose logs --tail 200 -f "$service"; else compose logs --tail 100 -f; fi
}

# 通过平台 API 建演示数据源与任务；node 用来处理 JSON（前端开发本身也依赖 node）
cmd_seed() {
  need node
  local port="${DATAARK_LOOP_SERVER_PORT:-8081}"
  local pwd_file="$STATE/data/initial-admin-password.txt"
  [[ -f "$pwd_file" ]] || fail "找不到管理员初始密码：$pwd_file"
  DATAARK_LOOP_SEED_PORT="$port" \
  DATAARK_LOOP_SEED_PWD_FILE="$(native_path "$pwd_file")" \
  DATAARK_LOOP_SEED_MYSQL_APP_PASSWORD="$DATAARK_LOOP_MYSQL_APP_PASSWORD" \
  DATAARK_LOOP_SEED_DORIS_PASSWORD="$DATAARK_LOOP_DORIS_PASSWORD" \
  DATAARK_LOOP_SEED_START="$SEED_START" \
  node "$ROOT_DIR/deploy/scripts/loop-seed.mjs"
}

show_summary() {
  local port="${DATAARK_LOOP_SERVER_PORT:-8081}"
  local web_port="${DATAARK_LOOP_WEB_PORT:-8080}"
  cat <<EOF

$(printf '\033[1;32m')载数方舟本地全栈已就绪$(printf '\033[0m')
  平台 API      http://127.0.0.1:$port
  健康检查      http://127.0.0.1:$port/api/v1/health
  Flink UI      http://127.0.0.1:${DATAARK_LOOP_FLINK_PORT:-18081}
  Doris FE      mysql -h127.0.0.1 -P${DATAARK_LOOP_DORIS_QUERY_PORT:-9030} -udataark -p
  MySQL 源      mysql -h127.0.0.1 -P${DATAARK_LOOP_MYSQL_PORT:-13306} -udataark -p
                （口令见 $STATE/secrets.env；Doris root 无口令，仅供本地运维）

  集群 slot     $((TM_COUNT * PER_TM))（$TM_COUNT × TaskManager，每 TM $PER_TM 个）
  管理员        admin ／ 密码见 $STATE/data/initial-admin-password.txt
  口令与主密钥  $STATE/secrets.env（git 忽略，勿外传）

  前端两种方式：
    a) 容器：bash deploy/scripts/loop-stack.sh up --web → http://127.0.0.1:$web_port
    b) 开发：cd frontend && DATAARK_WEB_PROXY_TARGET=http://127.0.0.1:$port pnpm dev

  说明：调整 slot 只需重新执行 up（脚本会重建 TM 数量），数据卷与元数据都会保留；
        但正在运行的作业会随 TM 重建而中断，需要重新启动。
EOF
}

# 所有子命令都先加载口令并写 compose.env：compose 插值需要这些变量
load_secrets
write_compose_env

case "$CMD" in
  up)     cmd_up ;;
  down)   cmd_down ;;
  status) cmd_status ;;
  logs)   cmd_logs "${1:-}" ;;
  seed)   cmd_seed ;;
  *)      fail "未知子命令：$CMD（支持 up / down / status / logs / seed）" ;;
esac
