#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 跨网测试环境：在本机构建镜像并打包上传（在你本机 Git Bash 里执行）
# =============================================================================
# 为什么在本机构建：服务器通常没有外网/不允许直连 Docker Hub 与 Maven Central，
# 构建还会把 CPU 和磁盘吃满。改成「本机构建一次 → 传到服务器 → 服务器只 load 镜像」，
# 服务器部署从 10 分钟降到 10 秒，并且完全可以重复。
#
# 用法（Git Bash，仓库根目录；Docker Desktop 必须已启动）：
#   bash deploy/cross-net/build-images.sh                  # 构建 + 打包 + 上传
#   bash deploy/cross-net/build-images.sh --save-only      # 只构建并生成本地包，不上传
#   bash deploy/cross-net/build-images.sh --mirror          # 先经镜像源预拉基础镜像（国内网络）
#   bash deploy/cross-net/build-images.sh --tag 0.2.1       # 指定 tag
#   bash deploy/cross-net/build-images.sh --with-cdc        # 额外构建「带 Flink+CDC 引擎」的镜像
#
# --with-cdc 会额外产出 dataark/dataark-server:<tag>-cdc（约 700MB）：
#   内含 Flink 1.20.1 + Flink CDC 3.7.0 CLI，服务器上无需下载任何 Flink 组件。
#   CDC 发行版从本机已有目录打包（不联网），位置可用 DATAARK_CDC_DIST 指定。
#
# 产物：本地 ./dist-images/dataark-images-<tag>.tar.gz，同时上传到
#       <服务器>:/data/dataark/images/dataark-images-<tag>.tar.gz
#
# 说明：镜像统一按 linux/amd64 构建——服务器是 x86_64 Linux；
#       如果你在 ARM 的 Windows 上构建，不指定平台会得到 arm64 镜像，到服务器上跑不起来。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# 目标服务器（SSH 目标）：必须由调用方提供，例如 deploy@192.0.2.10
# 未设置时只能使用 --save-only 生成本地镜像包。
SERVER="${DATAARK_SERVER:-}"
REMOTE_IMAGE_DIR="${DATAARK_REMOTE_IMAGE_DIR:-/data/dataark/images}"
TAG="${DATAARK_TAG:-0.3.0}"
NAMESPACE="${DATAARK_IMAGE_NAMESPACE:-dataark}"
PLATFORM="${DATAARK_BUILD_PLATFORM:-linux/amd64}"
MIRROR="${DATAARK_REGISTRY_MIRROR:-docker.m.daocloud.io}"
# Maven 镜像源：实测中央仓库约 94 KB/s、阿里云约 4.2 MB/s（差 45 倍）。
# 默认走阿里云；想用官方中央仓库请显式置空：DATAARK_MAVEN_MIRROR= bash ...
MAVEN_MIRROR="${DATAARK_MAVEN_MIRROR-https://maven.aliyun.com/repository/public}"

SERVER_IMG="$NAMESPACE/dataark-server:$TAG"
ENGINE_IMG="$NAMESPACE/dataark-server:$TAG-cdc"
WEB_IMG="$NAMESPACE/dataark-web:$TAG"
OUT_DIR="$ROOT_DIR/dist-images"
OUT_FILE="dataark-images-$TAG.tar.gz"

# Flink CDC 发行版所在目录（本地已有，无需联网下载）：
#   优先 DATAARK_CDC_DIST，其次常见位置；找不到时若指定了 --with-cdc 会失败并给出提示
CDC_DIST="${DATAARK_CDC_DIST:-}"
if [ -z "$CDC_DIST" ]; then
  for cand in "$ROOT_DIR/.loop/flink-cdc" "/d/opt/dataark-tools/flink-cdc-3.7.0-1.20" "$HOME/opt/flink-cdc-3.7.0-1.20"; do
    if [ -x "$cand/bin/flink-cdc.sh" ]; then CDC_DIST="$cand"; break; fi
  done
fi

SAVE_ONLY=0
USE_MIRROR=0
WITH_CDC=0
while [ $# -gt 0 ]; do
  case "$1" in
    --save-only) SAVE_ONLY=1 ;;
    --mirror)    USE_MIRROR=1 ;;
    --with-cdc)  WITH_CDC=1 ;;
    --tag)       TAG="$2"; SERVER_IMG="$NAMESPACE/dataark-server:$TAG"; ENGINE_IMG="$NAMESPACE/dataark-server:$TAG-cdc"; WEB_IMG="$NAMESPACE/dataark-web:$TAG"; OUT_FILE="dataark-images-$TAG.tar.gz"; shift ;;
    -h|--help)   sed -n '2,30p' "$0"; exit 0 ;;
    *) echo "[dataark][失败] 未知参数：$1" >&2; exit 1 ;;
  esac
  shift
done

log()  { printf '[dataark] %s\n' "$*"; }
warn() { printf '[dataark][警告] %s\n' "$*" >&2; }
die()  { printf '[dataark][失败] %s\n' "$*" >&2; exit 1; }

cd "$ROOT_DIR"
[ -f deploy/docker/server/Dockerfile ] && [ -f deploy/docker/web/Dockerfile ] \
  || die "找不到 Dockerfile，请在仓库根目录执行"

# ---------------------------------------------------------------- 检查 Docker
log "检查 Docker Desktop"
if ! docker info >/dev/null 2>&1; then
  die "Docker 没有运行。请先启动 Docker Desktop（开始菜单搜索 Docker Desktop），托盘图标变绿后重试。"
fi
log "     Docker $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')"

# ---------------------------------------------------------------- 可选：镜像源预拉基础镜像
if [ "$USE_MIRROR" -eq 1 ]; then
  log "经镜像源 $MIRROR 预拉基础镜像（国内网络用它绕过 Docker Hub 不可达）"
  for img in maven:3.9-eclipse-temurin-21 eclipse-temurin:21-jdk-alpine alpine:3.21 \
             node:22-alpine nginx:1.27-alpine; do
    if docker image inspect "$img" >/dev/null 2>&1; then
      log "     已存在：$img"
      continue
    fi
    log "     拉取 $MIRROR/library/$img"
    if docker pull "$MIRROR/library/$img" >/dev/null 2>&1; then
      docker tag "$MIRROR/library/$img" "$img"
    else
      warn "     拉取失败：$img（继续，构建时再尝试）"
    fi
  done
fi

# ---------------------------------------------------------------- 构建
build_args=()
if [ -n "$MAVEN_MIRROR" ]; then
  log "使用 Maven 镜像源：$MAVEN_MIRROR"
  build_args+=(--build-arg "MAVEN_MIRROR=$MAVEN_MIRROR")
fi

log "构建后端镜像 $SERVER_IMG（首次约 5~10 分钟，要下 Maven 依赖）"
docker build --platform "$PLATFORM" \
  ${build_args[@]+"${build_args[@]}"} \
  -f deploy/docker/server/Dockerfile \
  -t "$SERVER_IMG" .

log "构建前端镜像 $WEB_IMG"
docker build --platform "$PLATFORM" \
  --build-arg "NPM_REGISTRY=${DATAARK_NPM_REGISTRY-https://registry.npmmirror.com}" \
  -f deploy/docker/web/Dockerfile \
  -t "$WEB_IMG" .

# ---------------------------------------------------------------- 可选：带 CDC 引擎的镜像
IMAGES_TO_SAVE=("$SERVER_IMG" "$WEB_IMG")
if [ "$WITH_CDC" -eq 1 ]; then
  [ -n "$CDC_DIST" ] && [ -x "$CDC_DIST/bin/flink-cdc.sh" ] || die \
    "找不到 Flink CDC 发行版。请用 DATAARK_CDC_DIST=<flink-cdc 目录> 指定（该目录下应有 bin/flink-cdc.sh）"
  log "使用本地 CDC 发行版：$CDC_DIST（$(du -sh "$CDC_DIST" 2>/dev/null | cut -f1)）"

  # 把 CDC 发行版放进构建上下文（.dockerignore 未排除 .engine/）
  stage_dir="$ROOT_DIR/.engine"
  rm -rf "$stage_dir/flink-cdc"
  mkdir -p "$stage_dir"
  log "拷贝 CDC 发行版到构建上下文（约 84MB，几秒钟）"
  cp -a "$CDC_DIST" "$stage_dir/flink-cdc"

  log "构建带引擎的镜像 $ENGINE_IMG（含 Flink 1.20.1 + CDC 3.7.0，约 700MB）"
  docker build --platform "$PLATFORM" \
    ${build_args[@]+"${build_args[@]}"} \
    -f deploy/docker/server/Dockerfile.engine \
    -t "$ENGINE_IMG" .

  rm -rf "$stage_dir/flink-cdc"
  IMAGES_TO_SAVE+=("$ENGINE_IMG")
fi

# ---------------------------------------------------------------- 架构自检
for img in "${IMAGES_TO_SAVE[@]}"; do
  arch="$(docker image inspect --format '{{.Architecture}}' "$img" 2>/dev/null || echo '?')"
  os_name="$(docker image inspect --format '{{.Os}}' "$img" 2>/dev/null || echo '?')"
  log "     $img  os=$os_name arch=$arch"
  if [ "$os_name" != "linux" ]; then
    die "$img 不是 linux 镜像（os=$os_name），服务器上跑不起来"
  fi
  if [ "$arch" != "amd64" ]; then
    die "$img 架构是 $arch，服务器是 x86_64/amd64；请用 DATAARK_BUILD_PLATFORM=linux/amd64 重新构建"
  fi
done

# ---------------------------------------------------------------- 打包
mkdir -p "$OUT_DIR"
base_name="dataark-images-$TAG"
raw_tar="$OUT_DIR/$base_name.tar"

# docker save 直接写文件，避免 MSYS 的二进制管道偶发损坏
if command -v cygpath >/dev/null 2>&1; then
  raw_arg="$(cygpath -w "$raw_tar")"
else
  raw_arg="$raw_tar"
fi

log "导出镜像（docker save）：${IMAGES_TO_SAVE[*]}"
docker save -o "$raw_arg" "${IMAGES_TO_SAVE[@]}"

# 有 gzip 就尝试压缩，但**只在真的变小的时候才保留**：
# docker save 产出的层本身已是压缩过的 blob，再 gzip 往往没收益甚至更大（实测 103.5 MB vs 103.1 MB）。
tarball="$raw_tar"
if command -v gzip >/dev/null 2>&1; then
  gz_candidate="$OUT_DIR/$base_name.tar.gz"
  log "尝试压缩（gzip）"
  if gzip -1 -c "$raw_tar" > "$gz_candidate" 2>/dev/null; then
    raw_bytes="$(wc -c < "$raw_tar")"
    gz_bytes="$(wc -c < "$gz_candidate")"
    if [ "$gz_bytes" -lt "$raw_bytes" ]; then
      rm -f "$raw_tar"
      tarball="$gz_candidate"
      log "     压缩有效：${raw_bytes} -> ${gz_bytes} 字节"
    else
      rm -f "$gz_candidate"
      warn "压缩没有收益（${gz_bytes} >= ${raw_bytes} 字节），保留未压缩 tar"
    fi
  else
    rm -f "$gz_candidate"
    warn "gzip 压缩失败，保留未压缩 tar"
  fi
else
  warn "本机没有 gzip，输出未压缩 tar（同样可用，只是上传稍慢）"
fi

OUT_FILE="$(basename "$tarball")"
# 注意：这里必须两步写。MSYS/Git Bash 下 $(( $(cmd) / N )) 会被当字面量输出，不参与运算。
pkg_bytes="$(wc -c < "$tarball")"
size_mb=$(( pkg_bytes / 1048576 ))
log "本地包已生成：$tarball（${size_mb} MB）"

if [ "$SAVE_ONLY" -eq 1 ]; then
  target_hint="${SERVER:-<user>@<host>}"
  cat <<EOF

================ 仅构建完成（未上传） ================
本地镜像包：$tarball
需要时手工上传（先把 DATAARK_SERVER 设为 <user>@<host>）：
  ssh $target_hint "mkdir -p $REMOTE_IMAGE_DIR"
  cat "$tarball" | ssh $target_hint "cat > $REMOTE_IMAGE_DIR/$OUT_FILE"
=====================================================
EOF
  exit 0
fi

# ---------------------------------------------------------------- 上传
[ -n "$SERVER" ] || die "未指定部署服务器：请设置 DATAARK_SERVER=<user>@<host>，或改用 --save-only 只生成本地镜像包"
log "上传到 $SERVER:$REMOTE_IMAGE_DIR（会提示输入服务器登录密码）"
ssh "$SERVER" "mkdir -p '$REMOTE_IMAGE_DIR'" || die "无法在服务器上创建目录（检查 ssh 与密码）"
cat "$tarball" | ssh "$SERVER" "cat > '$REMOTE_IMAGE_DIR/$OUT_FILE'" || die "上传失败"

log "校验服务器端文件大小"
remote_size="$(ssh "$SERVER" "wc -c < '$REMOTE_IMAGE_DIR/$OUT_FILE'" 2>/dev/null || echo 0)"
local_size="$(wc -c < "$tarball")"
if [ "$remote_size" != "$local_size" ]; then
  die "上传不完整：本地 $local_size 字节，服务器 $remote_size 字节，请重试"
fi
log "     服务器端 ${remote_size} 字节，与本地一致"

cat <<EOF

================ 镜像已就绪 ================
本地包      ：$tarball
服务器包    ：$SERVER:$REMOTE_IMAGE_DIR/$OUT_FILE
镜像名称    ：$SERVER_IMG
              $WEB_IMG          （架构 linux/amd64）

下一步：在服务器上部署（不会重新构建，只 load 镜像）
  # 0) 若部署文件有改动，先在本机上传（PowerShell 用户用 pack-upload.ps1）
  #      powershell -ExecutionPolicy Bypass -File deploy\\cross-net\\pack-upload.ps1

  # 1) 登录服务器执行（Linux 里用 bash）
  ssh $SERVER
  cd /data/dataark/src
  bash deploy/cross-net/deploy-platform.sh check
  bash deploy/cross-net/deploy-platform.sh up
============================================
EOF
