#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 跨网测试环境：服务器端一键部署脚本
# =============================================================================
# 适用场景（C 方案）：
#   * 本平台部署在【服务器】上（例如 <server-ip>）；
#   * MySQL 源库在【另一台机器】（例如你本机的 <dev-machine-ip>:13306），跨网访问；
#   * Doris 与平台同机（<server-ip>:9030），走本机回环。
#
# 部署方式：**服务器上不构建镜像**。镜像由本机 build-images.sh 构建并上传，
#           本脚本只负责 docker load + 起容器，因此不需要外网、也不吃服务器 CPU。
#
# 为什么数据放 /data：该机根分区通常只剩个位数 GB，镜像与数据会把根分区撑爆。
#
# 用法（在服务器上、仓库根目录下执行；脚本会自动定位仓库根）：
#   bash deploy/cross-net/deploy-platform.sh check     # 只体检，不改动任何东西
#   bash deploy/cross-net/deploy-platform.sh load      # 只导入镜像包（不启动）
#   bash deploy/cross-net/deploy-platform.sh up        # 默认动作：导入镜像并部署/更新
#   bash deploy/cross-net/deploy-platform.sh status    # 看容器状态
#   bash deploy/cross-net/deploy-platform.sh logs      # 跟随日志
#   bash deploy/cross-net/deploy-platform.sh down      # 停止（保留数据卷）
#   bash deploy/cross-net/deploy-platform.sh destroy   # 停止并删除数据卷（会丢数据源配置）
#
# 可用环境变量覆盖（一般不用改）：
#   DATAARK_BASE=/data/dataark              状态与日志目录
#   DATAARK_COMPOSE_WEB_PORT=18098          页面端口（容器 80 → 宿主）
#   DATAARK_COMPOSE_SERVER_PORT=18099       后端端口（容器 8080 → 宿主）
#   DATAARK_IMAGE_DIR=$DATAARK_BASE/images  镜像包所在目录（*.tar / *.tar.gz）
#   DATAARK_MASTER_KEY=<Base64 32字节>       已有主密钥时指定，避免重新生成导致旧密文解不开
#   DATAARK_ADMIN_PASSWORD=<密码>            指定初始管理员密码，避免随机生成
#
# 幂等性：重复执行 up 会复用已有 .env（含主密钥）与数据卷；镜像已存在则跳过导入。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/deploy/compose/compose.images.yml"
ENV_FILE="$ROOT_DIR/.env"
BASE_DIR="${DATAARK_BASE:-/data/dataark}"
LOG_DIR="$BASE_DIR/logs"
IMAGE_DIR="${DATAARK_IMAGE_DIR:-$BASE_DIR/images}"
WEB_PORT="${DATAARK_COMPOSE_WEB_PORT:-18098}"
SERVER_PORT="${DATAARK_COMPOSE_SERVER_PORT:-18099}"
PROJECT_NAME="dataark-crossnet"
IMAGE_NAMESPACE="${DATAARK_IMAGE_NAMESPACE:-dataark}"
IMAGE_TAG="${DATAARK_TAG:-0.3.0}"
ACTION="${1:-up}"

# CDC 模式：--cdc 参数或 DATAARK_ENABLE_CDC=1
# 开启后会：用 -cdc 变体镜像（内含 Flink + CDC CLI）、写入引擎配置、额外起 Flink 集群容器
ENABLE_CDC="${DATAARK_ENABLE_CDC:-0}"
for arg in "$@"; do
  [ "$arg" = "--cdc" ] && ENABLE_CDC=1
done

if [ "$ENABLE_CDC" = "1" ]; then
  SERVER_IMAGE="$IMAGE_NAMESPACE/dataark-server:$IMAGE_TAG-cdc"
else
  SERVER_IMAGE="$IMAGE_NAMESPACE/dataark-server:$IMAGE_TAG"
fi
WEB_IMAGE="$IMAGE_NAMESPACE/dataark-web:$IMAGE_TAG"

# 导入镜像与起容器所需的磁盘余量（镜像解包到 /var/lib/docker）
MIN_ROOT_FREE_MB=3072

log()  { printf '[dataark] %s\n' "$*"; }
warn() { printf '[dataark][警告] %s\n' "$*" >&2; }
die()  { printf '[dataark][失败] %s\n' "$*" >&2; exit 1; }

# 只有真正会留下痕迹的动作才建日志目录（check 承诺「不改动任何东西」）
LOG_FILE="/dev/null"
if [ "$ACTION" != "check" ] && [ "$ACTION" != "down" ] && [ "$ACTION" != "stop" ]; then
  mkdir -p "$LOG_DIR"
  LOG_FILE="$LOG_DIR/deploy-$(date +%Y%m%d-%H%M%S).log"
  log "本次执行日志：$LOG_FILE"
fi

# ---------------------------------------------------------------- 体检
port_busy() { ss -lnt 2>/dev/null | grep -qE "[:.]$1[[:space:]]"; }

free_mb() {  # $1 = 路径
  df -Pk "$1" 2>/dev/null | awk 'NR==2{printf "%d", $4/1024}'
}

check_ports() {
  local bad=0 p
  # 端口被本项目自己的容器占着是**正常情况**（重新部署会先重建容器）。
  # 只有当占用者是"外人"时才判失败，否则每次更新镜像都会卡在体检这一关。
  local own_ips
  own_ips="$(docker ps --filter "label=com.docker.compose.project=$PROJECT_NAME" \
                 --format '{{.Ports}}' 2>/dev/null || true)"

  for p in "$WEB_PORT" "$SERVER_PORT"; do
    if port_busy "$p"; then
      # 判断占用是否来自本项目：容器端口映射里会出现 "0.0.0.0:<p>->"
      if printf '%s' "$own_ips" | grep -qE "(:|^)$p->|:$p-"; then
        log "     端口 $p 由本项目容器占用（重新部署会自动重建，无需处理）"
      elif docker ps --filter "name=${PROJECT_NAME}" --format '{{.Ports}}' 2>/dev/null | grep -qE ":$p->"; then
        log "     端口 $p 由本项目容器占用（重新部署会自动重建，无需处理）"
      else
        warn "端口 $p 已被其他程序占用，部署会失败（换端口：DATAARK_COMPOSE_WEB_PORT=xxxx 再执行）"
        bad=1
      fi
    fi
  done
  return $bad
}

preflight() {
  local failed=0

  log "1/6 检查 Docker"
  command -v docker >/dev/null 2>&1 || { warn "未安装 docker"; failed=1; }
  if docker info >/dev/null 2>&1; then
    log "     docker $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')"
  else
    warn "docker 守护进程不可用（systemctl status docker）"
    failed=1
  fi
  if docker compose version >/dev/null 2>&1; then
    log "     compose $(docker compose version --short 2>/dev/null || echo '?')"
  else
    warn "缺少 docker compose 插件"
    failed=1
  fi

  log "2/6 检查部署文件"
  [ -f "$COMPOSE_FILE" ] || { warn "找不到 $COMPOSE_FILE（请在仓库内执行本脚本）"; failed=1; }
  if [ ! -f "$ROOT_DIR/.env.example" ] && [ ! -f "$ENV_FILE" ]; then
    # 不判失败：prepare_env 会用内置模板兜底，这里只提示
    warn "没找到 .env.example（将使用内置模板生成 .env）"
  fi

  log "3/6 检查端口"
  if ! check_ports; then failed=1; fi

  log "4/6 检查磁盘"
  local root_free data_free
  root_free="$(free_mb /)"
  log "     根分区剩余 ${root_free} MB（导入镜像需要 ≥ ${MIN_ROOT_FREE_MB} MB）"
  if [ "${root_free:-0}" -lt "$MIN_ROOT_FREE_MB" ]; then
    warn "根分区空间不足，先执行：docker image prune -f"
    failed=1
  fi
  local probe_dir="$BASE_DIR"
  # check 承诺「不改动任何东西」：不创建目录，只向上找最近的已存在父目录测容量
  while [ ! -d "$probe_dir" ] && [ "$probe_dir" != "/" ] && [ "$probe_dir" != "." ]; do
    probe_dir="$(dirname "$probe_dir")"
  done
  data_free="$(free_mb "$probe_dir")"
  log "     $BASE_DIR 可用 ${data_free} MB（按 $probe_dir 统计）"
  if [ "${data_free:-0}" -lt 1024 ]; then
    warn "$BASE_DIR 空间不足 1 GB"
    failed=1
  fi

  log "5/6 检查内存（该机没有 swap，内存用满会直接 OOM 拖垮同机服务）"
  awk '/MemTotal/{t=$2}/MemAvailable/{a=$2}END{
        printf "     总 %.1f GiB，可用 %.1f GiB\n", t/1048576, a/1048576
        if (a/1048576 < 2.0) exit 1 }' /proc/meminfo || {
    warn "可用内存不足 2 GiB，建议等业务低峰再部署/压测"; failed=1; }

  log "6/6 检查镜像（服务器不构建，必须已有镜像包或已导入的镜像）"
  local have_images=0 tar_found=""
  if docker image inspect "$SERVER_IMAGE" >/dev/null 2>&1 && docker image inspect "$WEB_IMAGE" >/dev/null 2>&1; then
    log "     镜像已在本地：$SERVER_IMAGE / $WEB_IMAGE"
    have_images=1
  else
    tar_found="$(ls -1 "$IMAGE_DIR"/*.tar "$IMAGE_DIR"/*.tar.gz 2>/dev/null | head -1 || true)"
    if [ -n "$tar_found" ]; then
      log "     镜像未导入，但找到镜像包：$tar_found（执行 up 会自动导入）"
      have_images=1
    fi
  fi
  if [ "$have_images" -eq 0 ]; then
    warn "既没有镜像也没有镜像包。请先在本机执行：bash deploy/cross-net/build-images.sh"
    warn "（镜像包应位于 $IMAGE_DIR/dataark-images-<tag>.tar.gz）"
    failed=1
  fi

  if [ "$failed" -ne 0 ]; then
    die "体检未通过，请按上面的提示处理后再执行"
  fi
  log "体检通过"
}

# ---------------------------------------------------------------- .env 维护
# 只替换 key 所在行的取值，保留文件里其它内容与注释；不依赖 sed 的转义规则
set_env() {
  local key="$1" value="$2" file="$3"
  if grep -qE "^${key}=" "$file" 2>/dev/null; then
    awk -v k="$key" -v v="$value" '
      BEGIN { done = 0 }
      { if (!done && index($0, k "=") == 1) { print k "=" v; done = 1 } else print }
    ' "$file" > "$file.tmp" && mv "$file.tmp" "$file"
  else
    printf '%s=%s\n' "$key" "$value" >> "$file"
  fi
}

gen_secret() {
  # 主密钥要求正好 32 字节的 Base64（44 字符）。
  # 不能只依赖 openssl 或 /dev/urandom：Git Bash 里两者都可能不存在或不给读，
  # 静默拿到空值会让保存数据源直接报 MASTER_KEY_MISSING，所以这里逐级降级并校验。
  local out=""

  if command -v openssl >/dev/null 2>&1; then
    out="$(openssl rand -base64 32 2>/dev/null | tr -d '\n' || true)"
  fi

  if [ -z "$out" ] && head -c 1 /dev/urandom >/dev/null 2>&1; then
    out="$(head -c 32 /dev/urandom 2>/dev/null | base64 | tr -d '\n' || true)"
  fi

  if [ -z "$out" ] && command -v python >/dev/null 2>&1; then
    out="$(python -c 'import base64,os;print(base64.b64encode(os.urandom(32)).decode())' 2>/dev/null || true)"
  fi

  if [ -z "$out" ]; then
    # 最后兜底：时间戳 + 多个 $RANDOM 经 sha256 打散，取 32 个字符（128 bit）再 Base64
    local seed
    seed="$(printf '%s-%s-%s-%s-%s' "$(date +%s%N 2>/dev/null || date +%s)" "$RANDOM" "$RANDOM" "$RANDOM" "$RANDOM")"
    out="$(printf '%s' "$seed" | sha256sum | cut -c1-32 | tr -d '\n' | base64 | tr -d '\n')"
    warn "未能使用系统随机源，主密钥由时间戳派生（仅建议测试环境）"
  fi

  printf '%s' "$out"
}

gen_short_password() {
  # 管理员密码：只用字母数字，避免 = + / 在 .env 与命令行里产生歧义
  local out=""
  if command -v openssl >/dev/null 2>&1; then
    out="$(openssl rand -hex 6 2>/dev/null | tr -cd 'a-f0-9' || true)"
  fi
  if [ -z "$out" ] && head -c 1 /dev/urandom >/dev/null 2>&1; then
    out="$(od -An -tx1 -N6 /dev/urandom 2>/dev/null | tr -cd 'a-f0-9' || true)"
  fi
  if [ -z "$out" ]; then
    out="$(printf '%s-%s-%s' "$(date +%s 2>/dev/null)" "$RANDOM" "$RANDOM" | sha256sum | cut -c1-12)"
  fi
  # 兜底：无论来源如何，短于 8 位就重新派生，避免生成"ark-051d2"这种弱口令
  if [ "${#out}" -lt 8 ]; then
    out="$(printf '%s-%s-%s-%s' "$(date +%s 2>/dev/null)" "$RANDOM" "$RANDOM" "$out" | sha256sum | cut -c1-12)"
  fi
  printf '%s' "$out"
}

# 内置最小 .env 模板：.env.example 没被上传时用它兜底。
# 目的：让「只有 compose + 本脚本」的服务器也能一次部署成功，
#       而不是卡在「找不到 .env.example」——那属于上传环节的问题，不该阻断部署。
write_default_env() {
  cat > "$1" <<'ENVEOF'
# 由 deploy-platform.sh 生成（未找到 .env.example 时使用内置模板）
DATAARK_SERVER_PORT=8080
DATAARK_SERVER_LOG_LEVEL=INFO
DATAARK_STORAGE_PATH=./data/dataark.db
DATAARK_MASTER_KEY=
DATAARK_MASTER_KEY_ID=k1
DATAARK_ADMIN_PASSWORD=
DATAARK_ALLOWED_HOSTS=
DATAARK_PROBE_CONNECT_TIMEOUT_MS=3000
DATAARK_PROBE_READ_TIMEOUT_MS=5000
DATAARK_PROBE_ALLOW_PUBLIC_KEY_RETRIEVAL=true
DATAARK_COMPOSE_PROJECT=dataark-crossnet
DATAARK_IMAGE_NAMESPACE=dataark
DATAARK_TAG=0.3.0
DATAARK_COMPOSE_SERVER_PORT=18099
DATAARK_COMPOSE_WEB_PORT=18098
DATAARK_SERVER_JAVA_OPTS=-XX:MaxRAMPercentage=75
DATAARK_ENGINE_FLINK_CDC_HOME=
DATAARK_ENGINE_FLINK_HOME=
DATAARK_ENGINE_FLINK_REST_URL=
DATAARK_ENGINE_JARS=
DATAARK_ENGINE_CLIENT_OPTIONS=
DATAARK_ENGINE_SAVEPOINT_DIRECTORY=
ENVEOF
}

prepare_env() {
  if [ ! -f "$ENV_FILE" ]; then
    if [ -f "$ROOT_DIR/.env.example" ]; then
      cp "$ROOT_DIR/.env.example" "$ENV_FILE"
      log "已从 .env.example 生成 $ENV_FILE"
    else
      write_default_env "$ENV_FILE"
      warn "没找到 .env.example，已用内置模板生成 $ENV_FILE"
      warn "（如果你用 pack-upload.sh 传的源码，说明该文件被排除规则漏传了，建议重新上传）"
    fi
    chmod 600 "$ENV_FILE" 2>/dev/null || true
  else
    log "复用已有 $ENV_FILE（主密钥保持不变，旧密文仍可解密）"
  fi

  # 主密钥：缺失或为空则生成；已有值绝不覆盖
  local current_key
  current_key="$(grep -E '^DATAARK_MASTER_KEY=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
  if [ -z "${DATAARK_MASTER_KEY:-}" ] && [ -z "$current_key" ]; then
    set_env DATAARK_MASTER_KEY "$(gen_secret)" "$ENV_FILE"
    log "已生成数据源密码加密主密钥（DATAARK_MASTER_KEY）"
  elif [ -n "${DATAARK_MASTER_KEY:-}" ]; then
    set_env DATAARK_MASTER_KEY "$DATAARK_MASTER_KEY" "$ENV_FILE"
    log "使用环境变量指定的主密钥"
  fi

  # 主密钥最终必须非空，否则容器能起但保存数据源会失败（MASTER_KEY_MISSING）
  local final_key
  final_key="$(grep -E '^DATAARK_MASTER_KEY=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
  if [ -z "$final_key" ]; then
    die "主密钥生成失败（.env 里 DATAARK_MASTER_KEY 为空）。请手工指定：DATAARK_MASTER_KEY=<openssl rand -base64 32> 后重试"
  fi

  # 初始管理员密码：已有值不覆盖；未指定则生成一个可读的随机串
  local current_admin
  current_admin="$(grep -E '^DATAARK_ADMIN_PASSWORD=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
  if [ -n "${DATAARK_ADMIN_PASSWORD:-}" ]; then
    set_env DATAARK_ADMIN_PASSWORD "$DATAARK_ADMIN_PASSWORD" "$ENV_FILE"
  elif [ -z "$current_admin" ]; then
    set_env DATAARK_ADMIN_PASSWORD "ark-$(gen_short_password)" "$ENV_FILE"
    log "已生成初始管理员密码（见 .env 的 DATAARK_ADMIN_PASSWORD）"
  fi

  # 端口与项目名：避免撞上该机已有的 80/8080 服务
  set_env DATAARK_COMPOSE_PROJECT "$PROJECT_NAME" "$ENV_FILE"
  set_env DATAARK_COMPOSE_WEB_PORT "$WEB_PORT" "$ENV_FILE"
  set_env DATAARK_COMPOSE_SERVER_PORT "$SERVER_PORT" "$ENV_FILE"

  # 镜像坐标必须与构建端一致（compose 用它定位已导入的镜像，不一致会去联网拉取而失败）
  set_env DATAARK_IMAGE_NAMESPACE "$IMAGE_NAMESPACE" "$ENV_FILE"
  set_env DATAARK_TAG "$IMAGE_TAG" "$ENV_FILE"
  # 平台镜像：CDC 模式用 -cdc 变体（内含 Flink + CDC CLI）
  set_env DATAARK_SERVER_IMAGE "$SERVER_IMAGE" "$ENV_FILE"

  # CDC 模式：把引擎路径写进 .env（容器内路径，不是宿主机路径）
  if [ "$ENABLE_CDC" = "1" ]; then
    local jars
    jars="$(ls -1 "$ROOT_DIR"/.engine/flink-cdc/lib/mysql-connector-j-*.jar 2>/dev/null | head -1 || true)"
    jars="/opt/flink-cdc/lib/$(basename "${jars:-mysql-connector-j-8.4.0.jar}")"
    set_env DATAARK_ENGINE_FLINK_CDC_HOME "/opt/flink-cdc" "$ENV_FILE"
    set_env DATAARK_ENGINE_FLINK_HOME "/opt/flink" "$ENV_FILE"
    set_env DATAARK_ENGINE_FLINK_REST_URL "http://flink-jobmanager:8081" "$ENV_FILE"
    set_env DATAARK_ENGINE_JARS "$jars" "$ENV_FILE"
    # checkpoint / savepoint：必须作为 -D 传给 CLI，因为**作业级配置取自平台容器里的
    # Flink 配置**，而集群（JM/TM）的 config.yaml 不会自动作用到已提交的作业。
    # 踩过的坑：只配了集群侧，作业的 checkpoint 计数一直是 0，保存点也就无从谈起。
    local cur_opts
    cur_opts="$(grep -E '^DATAARK_ENGINE_CLIENT_OPTIONS=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
    if [ -n "${DATAARK_ENGINE_CLIENT_OPTIONS:-}" ]; then
      set_env DATAARK_ENGINE_CLIENT_OPTIONS "$DATAARK_ENGINE_CLIENT_OPTIONS" "$ENV_FILE"
      log "使用环境变量指定的引擎客户端参数"
    else
      local base_opts="-Drest.address=flink-jobmanager,-Djobmanager.rpc.address=flink-jobmanager"
      if [ -z "$cur_opts" ]; then
        cur_opts="$base_opts"
      fi
      case "$cur_opts" in
        *checkpointing.interval*)
          log "引擎客户端参数已含 checkpoint 配置，保持不变"
          set_env DATAARK_ENGINE_CLIENT_OPTIONS "$cur_opts" "$ENV_FILE"
          ;;
        *)
          set_env DATAARK_ENGINE_CLIENT_OPTIONS "${cur_opts},-Dexecution.checkpointing.interval=30s,-Dexecution.checkpointing.min-pause=10s,-Dexecution.checkpointing.timeout=10min,-Dexecution.checkpointing.externalized-checkpoint-retention=RETAIN_ON_CANCELLATION,-Dstate.checkpoints.dir=file:///data/dataark/checkpoints,-Dstate.savepoints.dir=file:///data/dataark/savepoints" "$ENV_FILE"
          log "已追加 checkpoint（30 秒）、保存点/checkpoint 目录与取消后保留策略：作业重启后可从保存点或 checkpoint 续跑"
          ;;
      esac
    fi
    set_env DATAARK_ENGINE_SAVEPOINT_DIRECTORY "file:///data/dataark/savepoints" "$ENV_FILE"
    log "已写入 CDC 引擎配置（镜像内路径 /opt/flink、/opt/flink-cdc）"

    # Flink Web UI 端口：共享主机上端口很紧张（实测 18081/18082/18091/18092 都被别人占用，
    # 一旦撞上会让整个部署失败）。所以这里自动挑一个空闲端口，并且只绑 127.0.0.1。
    local ui_port cur_ui ui_bind
    # 默认只绑 127.0.0.1；现场要从自己电脑打开时设 DATAARK_FLINK_UI_BIND=0.0.0.0（UI 无鉴权）
    ui_bind="${DATAARK_FLINK_UI_BIND:-127.0.0.1}"
    cur_ui="$(grep -E '^DATAARK_COMPOSE_FLINK_UI_PORT=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
    if [ -z "$cur_ui" ]; then
      ui_port=""
      for p in 18083 18084 18085 18086 18087 28081; do
        if ! port_busy "$p"; then ui_port="$p"; break; fi
      done
      if [ -n "$ui_port" ]; then
        set_env DATAARK_COMPOSE_FLINK_UI_PORT "${ui_bind}:$ui_port" "$ENV_FILE"
        log "Flink Web UI 映射到 ${ui_bind}:$ui_port（默认仅本机可看，可用 SSH 隧道访问）"
      else
        warn "找不到空闲端口给 Flink Web UI，将不做端口映射（不影响 CDC 提交）"
      fi
    fi
  fi

  # 该机没有 swap、且同机跑着别人的业务容器：
  # .env.example 默认的 MaxRAMPercentage=75 会让 JVM 按宿主机 62 GiB 算出 46 GiB 堆，
  # 一旦真的吃满就是直接 OOM 拖垮整机。这里把"没被人改过的默认值"收敛成固定上限。
  local current_opts
  current_opts="$(grep -E '^DATAARK_SERVER_JAVA_OPTS=' "$ENV_FILE" | head -1 | cut -d= -f2- || true)"
  if [ -n "${DATAARK_SERVER_JAVA_OPTS:-}" ]; then
    set_env DATAARK_SERVER_JAVA_OPTS "$DATAARK_SERVER_JAVA_OPTS" "$ENV_FILE"
    log "使用环境变量指定的 JVM 参数"
  elif [ -z "$current_opts" ] || printf '%s' "$current_opts" | grep -q 'MaxRAMPercentage'; then
    set_env DATAARK_SERVER_JAVA_OPTS "-Xms256m -Xmx1024m -XX:+ExitOnOutOfMemoryError" "$ENV_FILE"
    log "已把 JVM 上限收敛为 -Xmx1024m（共享主机 + 无 swap，避免吃满内存）"
  fi

  chmod 600 "$ENV_FILE"
}

compose() {
  # CDC 模式下带上 profile，Flink JobManager/TaskManager 才会被创建；
  # 其它动作（down/logs）也要带，否则停不干净或看不到集群日志。
  local profile_args=()
  if [ "$ENABLE_CDC" = "1" ]; then
    profile_args=(--profile cdc)
  fi
  docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" ${profile_args[@]+"${profile_args[@]}"} "$@"
}

# ---------------------------------------------------------------- 镜像导入
# 判断是否需要导入：镜像缺失 → 导入；有更新的镜像包（大小或改动时间变了）→ 导入；
# 否则跳过，保证重复部署是秒级的。
image_marker() { printf '%s/.loaded-%s' "$IMAGE_DIR" "$(printf '%s' "$IMAGE_TAG" | tr -c 'A-Za-z0-9._-' '_')"; }

newest_tar() { ls -1t "$IMAGE_DIR"/*.tar.gz "$IMAGE_DIR"/*.tar 2>/dev/null | head -1 || true; }

load_images() {
  local tar_file stamp marker current
  tar_file="$(newest_tar)"
  marker="$(image_marker)"

  if [ -n "$tar_file" ]; then
    stamp="$(stat -c '%Y-%s' "$tar_file" 2>/dev/null || echo '?')"
    current="$(cat "$marker" 2>/dev/null || true)"
    if docker image inspect "$SERVER_IMAGE" >/dev/null 2>&1 \
       && docker image inspect "$WEB_IMAGE" >/dev/null 2>&1 \
       && [ -n "$current" ] && [ "$current" = "$tar_file $stamp" ]; then
      log "镜像已是最新（$tar_file），跳过导入"
      return 0
    fi
  elif docker image inspect "$SERVER_IMAGE" >/dev/null 2>&1 \
       && docker image inspect "$WEB_IMAGE" >/dev/null 2>&1; then
    log "镜像已在本地（无镜像包），跳过导入：$SERVER_IMAGE / $WEB_IMAGE"
    return 0
  fi

  if [ -z "$tar_file" ]; then
    die "找不到镜像包（$IMAGE_DIR/*.tar.gz）。请先在本机执行：bash deploy/cross-net/build-images.sh"
  fi

  log "导入镜像包：$tar_file（约 100 MB，通常 10~60 秒）"
  if ! docker load -i "$tar_file" 2>&1 | tee -a "$LOG_FILE"; then
    die "镜像导入失败：文件可能不完整，请重新上传"
  fi

  # 导入后必须能在本地找到对应 tag，否则说明包里的 tag 与 .env 不一致
  if ! docker image inspect "$SERVER_IMAGE" >/dev/null 2>&1; then
    die "导入完成但找不到镜像 $SERVER_IMAGE：请确认构建时用的 tag 与这里一致（DATAARK_TAG）"
  fi
  if ! docker image inspect "$WEB_IMAGE" >/dev/null 2>&1; then
    die "导入完成但找不到镜像 $WEB_IMAGE：请确认构建时用的 tag 与这里一致（DATAARK_TAG）"
  fi
  printf '%s %s\n' "$tar_file" "$stamp" > "$marker"
  log "镜像导入完成"
}

# ---------------------------------------------------------------- 动作
action_up() {
  preflight
  mkdir -p "$BASE_DIR" "$LOG_DIR" "$BASE_DIR/savepoints"
  prepare_env

  load_images

  log "启动容器（不构建，直接使用已导入的镜像）"
  if ! compose up -d --no-build 2>&1 | tee -a "$LOG_FILE"; then
    die "启动失败：用 bash deploy/cross-net/deploy-platform.sh logs 查看原因"
  fi

  log "等待后端健康检查（最多 180 秒）"
  local i status=""
  for i in $(seq 1 60); do
    status="$(curl -fsS "http://127.0.0.1:${SERVER_PORT}/api/v1/health" 2>/dev/null || true)"
    case "$status" in
      *'"status":"UP"'*) log "后端已就绪"; break ;;
    esac
    sleep 3
  done
  if [ -z "$status" ]; then
    warn "后端 180 秒内未就绪，查看日志：bash deploy/cross-net/deploy-platform.sh logs"
  fi

  local ip="" candidates=""
  # 选「最可能被外部访问」的地址：
  #   1) 默认路由的出口地址（真正的业务网卡，最可靠）；
  #   2) 取不到才退回 hostname -I，并排除回环、link-local、docker 网桥（172.16.0.0/12）。
  # 只取 hostname -I 的第一个会踩坑：那台机第一个是 docker 网桥 172.24.0.1，外部根本到不了。
  if command -v ip >/dev/null 2>&1; then
    ip="$(ip -4 route get 1.1.1.1 2>/dev/null \
      | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}' || true)"
  fi
  if [ -z "$ip" ] && command -v hostname >/dev/null 2>&1; then
    ip="$(hostname -I 2>/dev/null | tr ' ' '\n' | awk '
      $0 == "" {next}
      $0 ~ /^127\./ {next}
      $0 ~ /^169\.254\./ {next}
      $0 ~ /^172\.(1[6-9]|2[0-9]|3[01])\./ {next}
      {print; exit}' || true)"
  fi
  ip="${ip:-<服务器IP>}"

  # 把所有像样的候选地址列出来：万一自动选的地址不对，用户能自己换一个试
  if command -v hostname >/dev/null 2>&1; then
    candidates="$(hostname -I 2>/dev/null | tr ' ' '\n' | awk '
      $0 == "" {next}
      $0 ~ /^127\./ {next}
      $0 ~ /^169\.254\./ {next}
      $0 ~ /^172\.(1[6-9]|2[0-9]|3[01])\./ {next}
      {printf "%s ", $0}' || true)"
  fi

  cat <<EOF

================ 部署完成 ================
页面入口 : http://${ip}:${WEB_PORT}
后端探活 : http://${ip}:${SERVER_PORT}/api/v1/health
$( if [ -n "$candidates" ]; then printf '候选地址 : %s' "$candidates"; echo; echo "           （上面的入口打不开时，换这里任意一个试试；已排除回环、链路本地与常见 docker 网桥）"; fi )
管理员   : admin
初始密码 : grep '^DATAARK_ADMIN_PASSWORD=' $ENV_FILE
配置文件 : $ENV_FILE  （权限 600，含主密钥，勿外传）
数据卷   : ${PROJECT_NAME}_dataark-data（docker volume ls 可见）
执行日志 : $LOG_FILE

下一步（在页面里操作，详见 docs/DEPLOY-CROSS-NET.md）：
  1. 登录 → 「数据源」新建 MySQL（填跨网那台机器的 IP:端口）
  2. 新建 Doris 数据源（同机 FE 9030 / HTTP 8030）
  3. 两个数据源都点「测试」→ 期望 PASS
  4. 建任务 → 历史补数（不依赖 Flink），验证数据真的落进 Doris

安全提醒：
  * 该机无 swap，且同机运行着 31 个业务容器；压测请在低峰期，并控制行数规模；
  * 平台未配置 Flink 引擎时，CDC「提交」会返回 409，这是预期行为（补数不受影响）。
==========================================
EOF
}

action_load() {
  mkdir -p "$IMAGE_DIR" "$LOG_DIR"
  load_images
  log "镜像已就绪，可执行 up 启动容器"
}

action_status() {
  compose ps
  log "页面端口 $WEB_PORT / 后端端口 $SERVER_PORT"
  curl -fsS "http://127.0.0.1:${SERVER_PORT}/api/v1/health" 2>/dev/null \
    && echo || warn "后端健康接口不可达"
}

action_logs() {
  local svc="${2:-dataark-server}"
  log "跟随 $svc 日志（Ctrl+C 退出）"
  compose logs -f --tail=200 "$svc"
}

action_down() {
  compose down
  log "已停止容器，数据卷保留（数据源配置不会丢）"
}

action_destroy() {
  warn "即将删除数据卷，平台内的数据源配置与密文会全部丢失"
  read -r -p "确认请输入 yes： " confirm
  [ "$confirm" = "yes" ] || die "已取消"
  compose down -v
  log "容器与数据卷已删除"
}

case "$ACTION" in
  check)    preflight ;;
  load)     action_load ;;
  up|deploy) action_up ;;
  status|ps) action_status ;;
  logs)     action_logs "$@" ;;
  down|stop) action_down ;;
  destroy)  action_destroy ;;
  *) die "未知动作：$ACTION（可用：check / load / up / status / logs / down / destroy）" ;;
esac
