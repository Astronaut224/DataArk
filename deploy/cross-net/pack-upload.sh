#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 跨网测试环境：把源码打包并传到服务器（在你本机 Git Bash 里执行）
# =============================================================================
# 为什么不用 scp 传整个仓库：frontend/node_modules（几百 MB）、各模块 target/、.git
# 都不需要，传上去既慢又可能把本机 .env 里的密钥带上服务器。
#
# 用法（Git Bash，仓库根目录）：
#   bash deploy/cross-net/pack-upload.sh                 # 上传到 $DATAARK_SERVER:/data/dataark/src
#   DATAARK_SERVER=deploy@<server-ip> bash deploy/cross-net/pack-upload.sh
#   DATAARK_REMOTE_DIR=/data/dataark/src bash deploy/cross-net/pack-upload.sh
#
# 执行过程中会提示输入服务器登录密码（OpenSSH 交互输入，不会写进任何文件/历史）。
# 传完立刻会打印「下一步在服务器上执行的命令」。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# SSH 目标必须由调用方提供，例如 deploy@<server-ip>；不提供就拒绝执行，避免误连他机。
SERVER="${DATAARK_SERVER:-}"
REMOTE_DIR="${DATAARK_REMOTE_DIR:-/data/dataark/src}"

log() { printf '[dataark] %s\n' "$*"; }
die() { printf '[dataark][失败] %s\n' "$*" >&2; exit 1; }

cd "$ROOT_DIR"

[ -d backend ] && [ -d frontend ] && [ -f deploy/compose/compose.dev.yml ] \
  || die "当前目录不像 DataArk 仓库根：$ROOT_DIR"

[ -n "$SERVER" ] || die "未指定服务器：请设置 DATAARK_SERVER=<user>@<host>（例如 deploy@<server-ip>）"

command -v ssh >/dev/null 2>&1 || die "未找到 ssh 客户端（Windows 设置→可选功能→OpenSSH 客户端）"
command -v tar >/dev/null 2>&1 || die "未找到 tar"

# 排除清单：依赖、构建产物、本地状态、以及绝不能上传的真实 .env（含主密钥）
# 注意：不能写成 --exclude='./.env.*'，那会把 .env.example 一起排掉，
#       而部署脚本要靠它生成 .env（曾经因此导致服务器上「找不到 .env.example」）。
EXCLUDES=(
  --exclude='./frontend/node_modules'
  --exclude='./frontend/dist'
  --exclude='./frontend/.pnpm-store'
  --exclude='*/target'
  --exclude='./.git'
  # 只排真实密钥文件；示例文件必须上传
  --exclude='./.env'
  --exclude='./.env.local'
  --exclude='./.env.*.local'
  # 本地闭环联调（loop-stack）的状态目录，含 40 MB 的 app.jar 与 MySQL 数据
  --exclude='./.loop'
  --exclude='./run'
  --exclude='./.tmp'
  --exclude='./data'
  # 本机构建出的镜像包（~100 MB）：由 build-images.sh 单独上传，绝不混进源码包
  --exclude='./dist-images'
  --exclude='*.log'
)

# 体积预报：让小白知道要传多少、要等多久
payload_size="$(tar czf - "${EXCLUDES[@]}" . 2>/dev/null | wc -c)"
log "待传输体积约 $(( payload_size / 1024 )) KB（已排除 node_modules / target / .loop / dist-images / .env）"
if [ "$payload_size" -lt 10240 ]; then
  die "打包内容异常小（不足 10 KB），请确认在仓库根目录执行"
fi

log "开始传输到 $SERVER:$REMOTE_DIR（会提示输入服务器密码）"
tar czf - "${EXCLUDES[@]}" . \
  | ssh "$SERVER" "mkdir -p '$REMOTE_DIR' && tar xzf - -C '$REMOTE_DIR' && echo '[dataark] 服务器端解包完成：$REMOTE_DIR'"

cat <<EOF

================ 源码已上传 ================
服务器目录：$REMOTE_DIR

下一步（在服务器上执行，两选一）：

  # 方式 A：一次性执行（不用登录服务器）
  ssh $SERVER "cd $REMOTE_DIR && bash deploy/cross-net/deploy-platform.sh check"

  # 方式 B：先登录再执行（更直观，适合第一次用）
  ssh $SERVER
  cd $REMOTE_DIR
  bash deploy/cross-net/deploy-platform.sh check    # 先体检
  bash deploy/cross-net/deploy-platform.sh up       # 再部署

提醒：如果服务器上执行 bash 时报 \\\$'\\r': command not found，
说明脚本被 Windows 编辑器改成了 CRLF 换行，在服务器上执行一次即可修复：
  sed -i 's/\\r\$//' deploy/cross-net/*.sh
============================================
EOF
