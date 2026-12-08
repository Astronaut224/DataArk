#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 现场安装脚本（在服务器上、解开的交付包目录里执行）
# =============================================================================
# 一条命令完成：校验包 → 导入镜像 → 生成配置 → 启动 → 自检 → 打印访问地址
#
#   bash install.sh --check      # 只检查环境，不改动任何东西（建议先跑这个）
#   bash install.sh              # 正式安装（或重装/升级）
#   bash install.sh --status     # 看运行状态
#   bash install.sh --down       # 停止（保留数据卷）
#
# 可选参数：
#   --web-port 8080      浏览器访问端口（默认 8080）
#   --api-port 8081      后端直连端口（仅排障用，默认 8081）
#   --project dataark    compose 项目名（同一台机器装多套时用它隔离）
#   --no-cdc             不启动 Flink（平台不含实时同步）
#   --data-dir /data/dataark   持久化数据根目录（默认 /var/lib/dataark 由 docker 卷管理）
#
# 幂等性：.env 已存在时**绝不覆盖**主密钥和管理员密码，
#         所以升级/重装不会让已有数据源密文解不开。
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"

PROJECT="${DATAARK_PROJECT:-dataark}"
WEB_PORT="${DATAARK_WEB_PORT:-8080}"
API_PORT="${DATAARK_API_PORT:-8081}"
# 是否由用户/环境变量显式指定。没指定时要沿用 .env 里已有的值，
# 否则"改完 .env 再跑 install.sh"会被命令行默认值 8080/8081 覆盖回去（实测踩过）。
WEB_SET=${DATAARK_WEB_PORT:+1}; WEB_SET=${WEB_SET:-0}
API_SET=${DATAARK_API_PORT:+1}; API_SET=${API_SET:-0}
FLINK_SET=${DATAARK_FLINK_UI_PORT:+1}; FLINK_SET=${FLINK_SET:-0}
WITH_CDC=1
MODE="install"
# Flink Web UI 端口。默认绑 127.0.0.1，只给排障用。
# 必须可覆盖：同一台机器装第二套、或该端口被别的服务占用时，
# compose 里写死的默认值会让 up 直接失败（实测 "port is already allocated"）。
FLINK_UI_PORT="${DATAARK_FLINK_UI_PORT:-}"
# Flink Web UI 绑定地址：默认只绑 127.0.0.1（UI 没有鉴权，不该默认暴露）。
# 现场确需从自己电脑打开时显式 --flink-ui-public，或直接设 DATAARK_FLINK_UI_BIND=0.0.0.0。
FLINK_UI_HOST="${DATAARK_FLINK_UI_BIND:-127.0.0.1}"
FLINK_UI_HOST_SET=0
[ -n "${DATAARK_FLINK_UI_BIND:-}" ] && FLINK_UI_HOST_SET=1

die()  { echo "[错误] $*" >&2; exit 1; }
log()  { echo "[dataark] $*"; }
warn() { echo "[注意] $*" >&2; }

usage() {
  # 用内联文本而不是 sed 取脚本自身前 26 行：
  # 在 Git Bash/MSYS 下 ${BASH_SOURCE[0]} 的路径会被转换，sed 读不到文件（实测）。
  cat <<'USAGE'
载数方舟（DataArk）现场安装脚本

用法：
  bash install.sh --check     只检查环境，不改动任何东西（建议先跑）
  bash install.sh             安装 / 重装 / 升级
  bash install.sh --status    查看容器状态
  bash install.sh --down      停止容器（保留数据卷）

可选参数：
  --web-port 8080      浏览器访问端口（默认 8080）
  --api-port 8081      后端直连端口，仅排障用（默认 8081）
  --project dataark    compose 项目名，同机装多套时用它隔离
  --flink-ui-port N    Flink Web UI 端口，默认自动挑空闲（仅绑 127.0.0.1）
  --flink-ui-public    把 Flink Web UI 绑到 0.0.0.0（无鉴权，仅内网可信时使用）
  --no-cdc             不启动 Flink（没有实时同步需求时）

说明：
  * .env 已存在时不会覆盖主密钥与管理员密码，升级不会让旧密文失效；
  * Flink UI 端口会自动避开被占用的端口，重装时沿用上次的端口。
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --check)    MODE="check"; shift ;;
    --status)   MODE="status"; shift ;;
    --down)     MODE="down"; shift ;;
    --web-port) WEB_PORT="${2:?}"; WEB_SET=1; shift 2 ;;
    --api-port) API_PORT="${2:?}"; API_SET=1; shift 2 ;;
    --project)  PROJECT="${2:?}"; shift 2 ;;
    --flink-ui-port) FLINK_UI_PORT="${2:?}"; FLINK_SET=1; shift 2 ;;
    --flink-ui-public) FLINK_UI_HOST="0.0.0.0"; FLINK_UI_HOST_SET=1; shift ;;
    --no-cdc)   WITH_CDC=0; shift ;;
    -h|--help)  usage; exit 0 ;;
    *) die "未知参数：$1（--help 查看用法）" ;;
  esac
done

# ---------------------------------------------------------------- compose 兼容
if docker compose version >/dev/null 2>&1; then
  DC=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then
  DC=(docker-compose)
else
  DC=()
fi

compose() {
  "${DC[@]}" -p "$PROJECT" --env-file "$HERE/.env" -f "$HERE/compose.yml" "$@"
}

# 指定项目的 compose（--status 要用 .env 里记的项目名）
compose_proj() {
  local proj="$1"; shift
  "${DC[@]}" -p "$proj" --env-file "$HERE/.env" -f "$HERE/compose.yml" "$@"
}

# 命令行没指定端口时，沿用 .env 里已有的值。
# 少了这一步，"改完 .env 再 bash install.sh"会用默认 8080/8081 把改动覆盖掉，
# 表现为"端口改了但没生效"，而且脚本不会报任何错（实测踩过）。
inherit_ports_from_env() {
  [ -f "$HERE/.env" ] || return 0
  if [ "$WEB_SET" -eq 0 ]; then
    local v; v="$(grep -E '^DATAARK_COMPOSE_WEB_PORT=' "$HERE/.env" 2>/dev/null | head -1 | cut -d= -f2- || true)"
    [ -n "$v" ] && WEB_PORT="$v" && log "沿用 .env 里的页面端口：$WEB_PORT"
  fi
  if [ "$API_SET" -eq 0 ]; then
    local v; v="$(grep -E '^DATAARK_COMPOSE_SERVER_PORT=' "$HERE/.env" 2>/dev/null | head -1 | cut -d= -f2- || true)"
    [ -n "$v" ] && API_PORT="$v" && log "沿用 .env 里的后端端口：$API_PORT"
  fi
  if [ "$FLINK_SET" -eq 0 ] && [ -z "${FLINK_UI_PORT:-}" ]; then
    local v; v="$(grep -E '^DATAARK_COMPOSE_FLINK_UI_PORT=' "$HERE/.env" 2>/dev/null | head -1 | cut -d= -f2- || true)"
    [ -n "$v" ] && FLINK_UI_PORT="$v"
  fi
}

# 老版本的 .env 里没有容量两行；补上默认值让运维看得见、改得到。
# 只追加"缺失"的键，已有值一律不动，因此行为与之前完全一致。
seed_capacity_keys() {
  [ -f "$HERE/.env" ] || return 0
  local added=0
  if ! grep -qE '^DATAARK_FLINK_TASK_SLOTS=' "$HERE/.env" 2>/dev/null; then
    printf '\n# 容量：每个 TM 的 slot 数（总容量 = TM 个数 × 本值）\nDATAARK_FLINK_TASK_SLOTS=2\n' >> "$HERE/.env"
    added=1
  fi
  if ! grep -qE '^DATAARK_FLINK_TM_MEMORY=' "$HERE/.env" 2>/dev/null; then
    printf '# 容量：TM 进程总内存（默认 1728m 为 Flink 官方 TM 默认；CDC 全量快照会涨，建议每 slot ≥ 1GB）\nDATAARK_FLINK_TM_MEMORY=1728m\n' >> "$HERE/.env"
    added=1
  fi
  [ "$added" -eq 1 ] && log "已把容量参数（slot 数 / TM 内存）补进 .env，可直接编辑"
  return 0
}

# 端口是否有人在监听
port_in_use() {
  local p="$1"
  command -v ss >/dev/null 2>&1 || return 1
  ss -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]${p}$"
}

# 占用该端口的 docker 容器是否属于本项目（升级场景要能识别出来）
port_held_by_self() {
  local p="$1" names ctr
  command -v docker >/dev/null 2>&1 || return 1
  names="$(docker ps --filter "publish=${p}" --format '{{.Names}}' 2>/dev/null || true)"
  [ -n "$names" ] || return 1
  for ctr in $names; do
    # compose 生成的容器名形如 <project>-<service>-1
    case "$ctr" in
      "${PROJECT}-"*) ;;
      *) return 1 ;;
    esac
  done
  return 0
}

# 从给定区间里找一个当前没人监听的端口；找不到就退回区间首端口（让 compose 自己报错）
pick_free_port() {
  local lo="$1" hi="$2" port
  for port in $(seq "$lo" "$hi"); do
    if command -v ss >/dev/null 2>&1; then
      if ! ss -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]${port}$"; then
        echo "$port"; return 0
      fi
    else
      echo "$port"; return 0
    fi
  done
  echo "$lo"
}

# 从 .env 里取一个键的值；不存在时输出空串，**永远返回 0**。
#
# 为什么必须有它：本脚本是 `set -euo pipefail`，而
#   x="$(grep '^KEY=' .env | head -1 | cut -d= -f2-)"
# 在 KEY 还不存在时 grep 退出码是 1，pipefail 会把整条管道判为失败，
# 于是**赋值语句直接终止整个脚本**——表现为"安装跑到某一步就无声退出"，
# 而且没有任何错误输出（实测卡在「生成 .env」这一步）。
env_get() {
  local key="$1"
  [ -f .env ] || { echo ""; return 0; }
  { grep -E "^${key}=" .env 2>/dev/null || true; } | head -1 | cut -d= -f2- || true
}

# 从 "8080" 或 "127.0.0.1:8080" 里取出纯端口号。
#
# 为什么要这个：端口值允许写成 "宿主机IP:端口"（只绑本机时要这么写），
# 但探活 URL 和 docker publish 过滤都只认纯数字。
# 直接拿 "127.0.0.1:18099" 拼 URL 会得到 http://127.0.0.1:127.0.0.1:18099（实测踩过）。
bare_port() {
  printf '%s' "${1##*:}"
}

host_arch() {
  case "$(uname -m)" in
    x86_64|amd64)  echo amd64 ;;
    aarch64|arm64) echo arm64 ;;
    *)             echo unknown ;;
  esac
}

# ---------------------------------------------------------------- 环境自检
preflight() {
  log "检查运行环境"

  command -v docker >/dev/null 2>&1 || die "未安装 docker（请先安装 Docker 20.10+ 与 compose v2）"
  docker info >/dev/null 2>&1 || die "docker 未运行或当前用户无权限（试试 sudo，或把用户加入 docker 组）"
  [ "${#DC[@]}" -gt 0 ] || die "缺少 docker compose（v2 插件或独立版 docker-compose 均可）"

  local ha
  ha="$(host_arch)"
  [ "$ha" != "unknown" ] || warn "识别不出本机架构（uname -m=$(uname -m)），跳过架构校验"

  # 包里的架构写在 MANIFEST 里；对不上时给出人话，而不是让容器 exec format error
  local pkg_arch=""
  if [ -f MANIFEST.txt ]; then
    # MANIFEST 里这行长这样：`目标架构    : amd64（linux/amd64）`
    # 末尾是**全角括号**，所以不能用 sed 's/.*: *//' 直接取整段——
    # 那样会得到 "amd64（linux/amd64）"，与本机 arch 永远不相等（实测直接拦住了正常安装）。
    # 正确做法：按冒号切开后只取第一个空格前的 token。
    pkg_arch="$({ grep -E '^目标架构' MANIFEST.txt 2>/dev/null || true; } | head -1 \
      | sed 's/.*: *//' | sed 's/（.*//' | awk '{print $1}')"
  fi
  if [ -n "$pkg_arch" ] && [ -n "$ha" ] && [ "$pkg_arch" != "$ha" ]; then
    die "交付包是 $pkg_arch 架构，但本机是 $ha。
   → 请向开发方要 $ha 版本的交付包（打包命令加 --arch $ha），
     不要在本机强行安装：镜像会启动失败并报 exec format error。"
  fi

  [ -f images.tar ] || die "当前目录缺少 images.tar，请在**解开的交付包目录**里执行本脚本"
  [ -f compose.yml ] || die "当前目录缺少 compose.yml，交付包不完整，请重新索取"

  # 校验和：能算就算，算不了就提示（不让校验成为安装阻塞）
  if [ -f images.tar.sha256 ]; then
    if command -v sha256sum >/dev/null 2>&1; then
      log "校验镜像包完整性（约 1 分钟，大文件）"
      if sha256sum -c images.tar.sha256 >/dev/null 2>&1; then
        log "  校验通过"
      else
        die "images.tar 校验失败：文件在传输中损坏了。请重新拷贝一次（建议用 scp/rsync，别用文本方式传输）"
      fi
    else
      warn "本机没有 sha256sum，跳过完整性校验（可用 sha256sum images.tar 手工比对）"
    fi
  fi

  # 端口占用：宁可提前报错并告诉怎么换，也不要 compose up 到一半失败
  local p
  local ports_to_check=("$WEB_PORT" "$API_PORT")
  # Flink UI 端口只在**显式指定**时预检：没指定时安装阶段会自动挑空闲端口，
  # 这里若拿默认 18083 去查，同机装第二套就会误报占用（实测踩过）。
  [ "$WITH_CDC" -eq 1 ] && [ -n "$FLINK_UI_PORT" ] && ports_to_check+=("$FLINK_UI_PORT")
  for raw in "${ports_to_check[@]}"; do
    # 允许写成 "127.0.0.1:18099"，判断占用时只取端口号
    p="$(bare_port "$raw")"
    port_in_use "$p" || continue
    # 端口被占，但要先确认占用者不是**本项目自己**：
    # 升级/重装时容器还在跑，若一律报"被占用"，那升级就永远做不成（实测踩过）。
    if port_held_by_self "$p"; then
      log "  端口 $p 由本项目现有容器占用，稍后会重建"
      continue
    fi
    die "端口 $p 已被占用（不是本平台的容器）。
   → 换端口重跑：bash install.sh --web-port 18080 --api-port 18081
   → 或先查是谁占用：ss -ltnp | grep $p"
  done

  # 磁盘：镜像解压后约 3GB，留 8GB 余量比较稳妥
  local avail_gb
  avail_gb="$(df -Pk "$HERE" | awk 'NR==2 {print int($4/1048576)}')"
  if [ -n "$avail_gb" ] && [ "$avail_gb" -lt 8 ]; then
    warn "可用磁盘只有 ${avail_gb}GB，镜像展开后约 3GB，建议清理后再装"
  fi

  log "  架构 $ha，Docker $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')，磁盘 ${avail_gb:-?}GB 可用"
}

# ---------------------------------------------------------------- 配置生成
gen_secret() {
  # 32 字节随机 → Base64；主密钥就是它
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 32 | tr -d '\n'
  else
    head -c 32 /dev/urandom | base64 | tr -d '\n'
  fi
}

gen_password() {
  # 去掉容易看错的字符（0/O、1/l/I），现场抄写不会错
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 18 | tr -dc 'A-Za-z2-9' | head -c 16
  else
    head -c 32 /dev/urandom | base64 | tr -dc 'A-Za-z2-9' | head -c 16
  fi
}

write_env() {
  if [ -f .env ]; then
    log "复用已有 .env（主密钥与管理员密码保持不变，旧密文仍可解密）"
  else
    log "生成 .env（首次安装）"
    local key pw pkg_tag pkg_ver
    key="$(gen_secret)"
    pw="ark-$(gen_password)"
    # 版本号从 MANIFEST 里读（交付包自描述），读不到就退回 0.3.0。
    # 必须在 heredoc 之前算好：.env 是给 docker compose 的 key=value 文件，
    # 里面不能出现 shell 语句（写成 `[ -n "$X" ] || X=...` 会被 compose 判为非法行）。
    pkg_ver="$(sed -n 's/^版本 *: *//p' MANIFEST.txt 2>/dev/null | head -1 | awk '{print $1}')"
    pkg_tag="${pkg_ver:-0.3.0}"
    cat > .env <<ENVEOF
# 载数方舟现场配置（由 install.sh 生成于 $(date '+%Y-%m-%d %H:%M:%S')）
# 主密钥用于加密数据源密码。**丢失它旧密文就解不开**，请随备份一起保存。
DATAARK_MASTER_KEY=$key
DATAARK_MASTER_KEY_ID=k1
# 初始管理员密码。首次登录后请立即在「系统」里修改，并删除本文件或改权限。
DATAARK_ADMIN_PASSWORD=$pw

DATAARK_COMPOSE_PROJECT=$PROJECT
DATAARK_IMAGE_NAMESPACE=dataark
DATAARK_TAG=$pkg_tag
DATAARK_COMPOSE_WEB_PORT=$WEB_PORT
DATAARK_COMPOSE_SERVER_PORT=$API_PORT

# ---- 容量旋钮（改完执行 bash install.sh 生效，平台侧不用改任何配置）----
# 每个 TaskManager 的 slot 数。总容量 = TM 个数 × 本值。
# 建议：slot 数不超过可分配 CPU 核数，且每个 slot 至少留 1GB 内存。
DATAARK_FLINK_TASK_SLOTS=2
# TaskManager 进程总内存。默认 1728m 是 Flink 对 TM 的官方默认值
# （别和 JobManager 的 1600m 记混）。CDC 全量快照阶段内存会上涨，
# 现场按"每 slot ≥ 1GB"配更稳（2 个 slot → 2g）。
DATAARK_FLINK_TM_MEMORY=1728m
DATAARK_SERVER_JAVA_OPTS=-XX:MaxRAMPercentage=75
DATAARK_SERVER_LOG_LEVEL=INFO
# 慢链路/跨网时把探测超时调大，否则"明明能连"也会被判超时
DATAARK_PROBE_CONNECT_TIMEOUT_MS=5000
DATAARK_PROBE_READ_TIMEOUT_MS=10000
ENVEOF
    chmod 600 .env
  fi

  # CDC 开关：用镜像 tag 的 -cdc 变体表达（compose 里 jobmanager/taskmanager 也读同一个变量）
  local tag
  tag="$(env_get DATAARK_TAG)"
  tag="${tag:-0.3.0}"
  if [ "$WITH_CDC" -eq 1 ]; then
    set_env DATAARK_SERVER_IMAGE "dataark/dataark-server:${tag}-cdc"
    set_env DATAARK_ENGINE_FLINK_CDC_HOME "/opt/flink-cdc"
    set_env DATAARK_ENGINE_FLINK_HOME "/opt/flink"
    set_env DATAARK_ENGINE_FLINK_REST_URL "http://flink-jobmanager:8081"
    set_env DATAARK_ENGINE_JARS "/opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar"
    set_env DATAARK_ENGINE_SAVEPOINT_DIRECTORY "file:///data/dataark/savepoints"
    # checkpoint 必须随提交参数下发（集群侧配置对 CLI 提交的作业不生效，实测踩过）
    # externalized retention：作业被取消后保留 checkpoint，否则平台记录的 external_path 会变成死路径
    # （2026-12-08 实测，ADR-0057 B1）。`num-retained` 不能走这里——实测 -D 传下去不生效，只能配集群。
    if ! grep -q '^DATAARK_ENGINE_CLIENT_OPTIONS=.*checkpointing.interval' .env; then
      set_env DATAARK_ENGINE_CLIENT_OPTIONS \
"-Drest.address=flink-jobmanager,-Djobmanager.rpc.address=flink-jobmanager,-Dexecution.checkpointing.interval=30s,-Dexecution.checkpointing.min-pause=10s,-Dexecution.checkpointing.timeout=10min,-Dexecution.checkpointing.externalized-checkpoint-retention=RETAIN_ON_CANCELLATION,-Dstate.checkpoints.dir=file:///data/dataark/checkpoints,-Dstate.savepoints.dir=file:///data/dataark/savepoints"
    fi
  else
    set_env DATAARK_SERVER_IMAGE "dataark/dataark-server:${tag}"
  fi

  # 端口可能在命令行改过，以本次参数为准
  set_env DATAARK_COMPOSE_WEB_PORT "$WEB_PORT"
  set_env DATAARK_COMPOSE_SERVER_PORT "$API_PORT"
  set_env DATAARK_COMPOSE_PROJECT "$PROJECT"
}

# 幂等地写一行（不存在则追加）
set_env() {
  local k="$1" v="$2"
  if grep -qE "^${k}=" .env; then
    # 用 | 作分隔符，避免值里的 / 与 : 破坏 sed
    sed -i "s|^${k}=.*|${k}=${v}|" .env
  else
    printf '%s=%s\n' "$k" "$v" >> .env
  fi
}

# ---------------------------------------------------------------- 各模式
do_check() {
  preflight
  echo
  log "环境检查通过。可以正式安装："
  log "  bash install.sh --web-port $(bare_port "$WEB_PORT") --api-port $(bare_port "$API_PORT")"
}

do_install() {
  preflight

  log "导入镜像（约 1~3 分钟，取决于磁盘）"
  docker load -i images.tar | sed 's/^/    /'

  write_env
  seed_capacity_keys

  # Flink UI 端口：没显式指定时自动挑一个空闲的。
  # 不做这件事的后果：同机第二套实例 up 到一半报
  # "Bind for 127.0.0.1:18083 failed: port is already allocated"，
  # 而且容器已经建了一半，运维得手工清理。
  if [ "$WITH_CDC" -eq 1 ] && [ -z "$FLINK_UI_PORT" ]; then
    # 升级时要**沿用 .env 里已记的端口**：每次都重新挑会让 Flink 容器无谓重建，
    # 而且运维记住的排障地址会变。只有该端口确实被外人占了才重新挑。
    local saved saved_full saved_host
    # .env 里存的是 "127.0.0.1:18084" 或 "0.0.0.0:18084"，取端口时要先剥掉主机部分
    saved_full="$(env_get DATAARK_COMPOSE_FLINK_UI_PORT)"
    saved="$(bare_port "$saved_full")"
    # 没显式要求 public 时，沿用 .env 里已有的绑定地址——
    # 否则一次普通升级会把运维特意打开的对外访问悄悄改回仅本机。
    if [ "$FLINK_UI_HOST_SET" -eq 0 ]; then
      saved_host="${saved_full%%:*}"
      case "$saved_host" in
        0.0.0.0|127.0.0.1) FLINK_UI_HOST="$saved_host" ;;
      esac
    fi
    # 注意：端口"被占用"时还要看占用者是不是**自己这套**（升级时 JM 容器还在跑，
    # 它占着这个端口）。只判 port_in_use 会导致每次升级都换端口（实测 18086→18084）。
    if [ -n "$saved" ] && { ! port_in_use "$saved" || port_held_by_self "$saved"; }; then
      FLINK_UI_PORT="$saved"
      log "Flink Web UI 沿用端口 ${FLINK_UI_HOST}:${FLINK_UI_PORT}（仅排障用）"
    else
      FLINK_UI_PORT="$(pick_free_port 18083 18092)"
      log "Flink Web UI 使用端口 ${FLINK_UI_HOST}:${FLINK_UI_PORT}（仅排障用）"
    fi
  fi
  # 默认只绑本机（Flink UI 没有鉴权）；确需对外时用 --flink-ui-public 显式打开
  [ "$WITH_CDC" -eq 1 ] && set_env DATAARK_COMPOSE_FLINK_UI_PORT "${FLINK_UI_HOST}:$(bare_port "${FLINK_UI_PORT:-18083}")"

  log "启动容器"
  local profile_args=()
  [ "$WITH_CDC" -eq 1 ] && profile_args=(--profile cdc)
  compose ${profile_args[@]+"${profile_args[@]}"} up -d --no-build

  log "等待平台就绪"
  local i ok=0
  for i in $(seq 1 40); do
    if curl -fsS "http://127.0.0.1:$(bare_port "$API_PORT")/actuator/health" >/dev/null 2>&1 \
       || curl -fsS "http://127.0.0.1:$(bare_port "$API_PORT")/api/v1/health" >/dev/null 2>&1; then
      ok=1; break
    fi
    sleep 3
  done

  echo
  if [ "$ok" -eq 1 ]; then
    log "平台已就绪"
  else
    warn "平台健康检查未在 120 秒内通过，请查看日志：docker logs ${PROJECT}-dataark-server-1"
  fi

  local admin_pw
  admin_pw="$(env_get DATAARK_ADMIN_PASSWORD)"

  cat <<EOF

================ 安装完成 ================
访问地址 : http://<本机IP>:$(bare_port "$WEB_PORT")/
管理员   : admin
初始密码 : ${admin_pw}

  * 首次登录后请立即修改密码，并妥善保管 .env（里面是主密钥，丢了旧密文解不开）
  * 配置文件：$HERE/.env
  * 看状态  ：bash install.sh --status
  * 停服务  ：bash install.sh --down（数据卷保留，不会删数据）

数据源按现场实际情况填写（MySQL 主机/端口/库名、Doris FE 的 9030 端口）。
Doris 若只有 1 个 BE，建表时 replication_num 必须为 1，否则建表会失败。
==========================================
EOF
}

do_status() {
  [ -f .env ] || die "还没安装（找不到 .env）。先执行：bash install.sh"
  # 用 .env 里记的项目名，而不是命令行默认值：
  # 安装时若用过 --project，这里不带就会显示一个空表，看着像"没装上"（实测踩过）。
  local proj
  proj="$(env_get DATAARK_COMPOSE_PROJECT)"
  proj="${proj:-$PROJECT}"
  compose_proj "$proj" --profile cdc ps
}

do_down() {
  [ -f .env ] || die "还没安装（找不到 .env）"
  local profile_args=()
  [ "$WITH_CDC" -eq 1 ] && profile_args=(--profile cdc)
  local proj
  proj="$(env_get DATAARK_COMPOSE_PROJECT)"
  proj="${proj:-$PROJECT}"
  # 必须用 .env 里记的项目名执行 down：只用 $PROJECT（命令行默认值）会去停一个
  # 不存在的项目，命令"成功返回"但容器一个没停（实测踩过，且万一项目名撞上会误停别人的）。
  compose_proj "$proj" ${profile_args[@]+"${profile_args[@]}"} down
  log "已停止容器。数据卷仍保留；要连数据一起删需显式执行："
  log "  docker volume rm ${proj}_dataark-data ${proj}_dataark-savepoints ${proj}_dataark-checkpoints"
}

# 未显式指定端口时，先沿用 .env 里的值（升级/重装都不会把端口改回默认）
inherit_ports_from_env

case "$MODE" in
  check)  do_check ;;
  status) do_status ;;
  down)   do_down ;;
  install) do_install ;;
esac
