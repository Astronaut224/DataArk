#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 现场离线交付包：一行命令构建 + 打包
# =============================================================================
# 这条命令产出**一个可以直接拷到现场的文件**，里面包含运维需要的一切：
#   平台镜像、前端镜像、（可选）Flink + Flink CDC 引擎镜像、compose 文件、
#   安装脚本、配置模板、校验和、清单。
#
# 用法（开发机 / Git Bash / 仓库根目录，Docker 已启动）：
#
#   bash deploy/onsite/build-bundle.sh
#       默认：构建「平台 + 前端 + Flink CDC」三个镜像，打成 amd64 交付包
#
#   bash deploy/onsite/build-bundle.sh --arch arm64
#       给 ARM 服务器（鲲鹏/飞腾）打包。**需确认基础镜像有 arm64 变体**（见 README）
#
#   bash deploy/onsite/build-bundle.sh --platform-only
#       只打平台（不含 Flink/CDC），用于不需要实时同步的项目
#
#   bash deploy/onsite/build-bundle.sh --tag 0.2.1 --out-dir /d/deliver
#       指定版本号与输出目录
#
# 产物：
#   ./dist-bundle/dataark-offline-<tag>-<arch>.tar
#   解压后是一个目录，运维进去执行 `bash install.sh` 即可。
#
# 为什么做成"一个包"而不是只给 images.tar：
#   实测现场最容易出问题的不是镜像，而是"compose 文件漏传了"".env 模板版本不对"
#   "忘了告诉运维要先 docker load"。把脚本、compose、模板和镜像放在同一个包里，
#   运维只需要拷一个文件、解压、执行一条命令。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

TAG="${DATAARK_TAG:-0.3.0}"
NAMESPACE="${DATAARK_IMAGE_NAMESPACE:-dataark}"
ARCH="${DATAARK_ARCH:-amd64}"
OUT_BASE="${DATAARK_BUNDLE_DIR:-$ROOT_DIR/dist-bundle}"
WITH_CDC=1
MAVEN_MIRROR="${DATAARK_MAVEN_MIRROR-https://maven.aliyun.com/repository/public}"
# npm 镜像源：容器内直连 registry.npmjs.org 在国内网络常被 reset（实测 ECONNRESET）
NPM_REGISTRY="${DATAARK_NPM_REGISTRY-https://registry.npmmirror.com}"

# Flink CDC 发行版必须来自本机已有目录（现场无外网，构建期也不联网下载 Flink）
CDC_DIST="${DATAARK_CDC_DIST:-}"
if [ -z "$CDC_DIST" ]; then
  for cand in "$ROOT_DIR/.loop/flink-cdc" "/d/opt/dataark-tools/flink-cdc-3.7.0-1.20" \
              "$HOME/opt/flink-cdc-3.7.0-1.20"; do
    if [ -x "$cand/bin/flink-cdc.sh" ]; then CDC_DIST="$cand"; break; fi
  done
fi

die()  { echo "[错误] $*" >&2; exit 1; }
log()  { echo "[dataark] $*"; }
warn() { echo "[注意] $*" >&2; }

usage() {
  cat <<'USAGE'
载数方舟（DataArk）离线交付包构建

用法：
  bash deploy/onsite/build-bundle.sh
       默认：构建「平台 + 前端 + Flink CDC」三个镜像，打成 amd64 交付包

可选参数：
  --arch amd64|arm64   目标服务器架构（默认 amd64）
  --tag 0.2.1          版本号（默认取 DATAARK_TAG 或 0.3.0）
  --namespace dataark  镜像前缀
  --out-dir <目录>     输出目录（默认 ./dist-bundle）
  --platform-only      只打平台镜像，不含 Flink/CDC
  --with-cdc           显式要求包含 CDC（默认就是）

环境变量：
  DATAARK_CDC_DIST     Flink CDC 发行版目录（需含 bin/flink-cdc.sh）
  DATAARK_MAVEN_MIRROR Maven 镜像源，默认阿里云；置空用官方中央仓库

产物：
  dist-bundle/dataark-offline-<tag>-<arch>.tar
  解压后执行 bash install.sh 即可安装。
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --arch)          ARCH="${2:?--arch 需要 amd64 或 arm64}"; shift 2 ;;
    --tag)           TAG="${2:?--tag 需要版本号}"; shift 2 ;;
    --namespace)     NAMESPACE="${2:?--namespace 需要镜像前缀}"; shift 2 ;;
    --out-dir)       OUT_BASE="${2:?--out-dir 需要目录}"; shift 2 ;;
    --platform-only) WITH_CDC=0; shift ;;
    --with-cdc)      WITH_CDC=1; shift ;;
    -h|--help)       usage; exit 0 ;;
    *) die "未知参数：$1（--help 查看用法）" ;;
  esac
done

case "$ARCH" in
  amd64|arm64) ;;
  *) die "架构只支持 amd64 / arm64，收到：$ARCH" ;;
esac
PLATFORM="linux/$ARCH"

SERVER_IMG="$NAMESPACE/dataark-server:$TAG"
ENGINE_IMG="$NAMESPACE/dataark-server:$TAG-cdc"
WEB_IMG="$NAMESPACE/dataark-web:$TAG"

command -v docker >/dev/null 2>&1 || die "找不到 docker，请先安装/启动 Docker Desktop"
docker info >/dev/null 2>&1 || die "Docker 未运行（先启动 Docker Desktop 再执行）"

# MSYS/Git Bash：docker save -o 只认 Windows 路径，必须转换
winpath() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }

bundle_name="dataark-offline-$TAG-$ARCH"
stage="$OUT_BASE/$bundle_name"
mkdir -p "$OUT_BASE"
rm -rf "$stage"
mkdir -p "$stage"

# ---------------------------------------------------------------- 1) 构建镜像
build_args=()
if [ -n "$MAVEN_MIRROR" ]; then
  log "Maven 镜像源：$MAVEN_MIRROR"
  build_args+=(--build-arg "MAVEN_MIRROR=$MAVEN_MIRROR")
fi
# Debian/Ubuntu 官方源在国内构建机常不可达（实测 apt-get exit 100）
APT_MIRROR="${DATAARK_APT_MIRROR:-mirrors.tuna.tsinghua.edu.cn}"
build_args+=(--build-arg "APT_MIRROR=$APT_MIRROR")
log "apt 镜像源：$APT_MIRROR"

# 构建可追溯性（2026-12-08）：把「这次是哪个提交、什么时候、打的哪个 tag」同时写进
# jar（健康接口 + 启动日志）与镜像 label。此前 LABEL 写死 0.2.0，0.2.9 的包仍自称 0.2.0，
# 现场无法从运行实例判断装的是哪个包。
# 工作区有未提交改动时打 +dirty —— 最怕"看着像发版包，其实夹着本地改动"。
GIT_COMMIT="$(git -C "$ROOT_DIR" rev-parse --short HEAD 2>/dev/null || echo unknown)"
if [ "$GIT_COMMIT" != "unknown" ] && [ -n "$(git -C "$ROOT_DIR" status --porcelain 2>/dev/null)" ]; then
  GIT_COMMIT="${GIT_COMMIT}+dirty"
fi
BUILD_TIME="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
build_args+=(--build-arg "VERSION=$TAG")
build_args+=(--build-arg "COMMIT=$GIT_COMMIT")
build_args+=(--build-arg "BUILD_TIME=$BUILD_TIME")
log "构建标识：version=$TAG commit=$GIT_COMMIT buildTime=$BUILD_TIME"

log "构建平台镜像 $SERVER_IMG（首次 5~10 分钟，需联网下载 Maven 依赖）"
docker build --platform "$PLATFORM" ${build_args[@]+"${build_args[@]}"} \
  -f deploy/docker/server/Dockerfile -t "$SERVER_IMG" "$ROOT_DIR"

log "构建前端镜像 $WEB_IMG"
docker build --platform "$PLATFORM" \
  --build-arg "NPM_REGISTRY=$NPM_REGISTRY" \
  --build-arg "VERSION=$TAG" \
  --build-arg "COMMIT=$GIT_COMMIT" \
  --build-arg "BUILD_TIME=$BUILD_TIME" \
  -f deploy/docker/web/Dockerfile -t "$WEB_IMG" "$ROOT_DIR"

IMAGES=("$SERVER_IMG" "$WEB_IMG")

if [ "$WITH_CDC" -eq 1 ]; then
  [ -n "$CDC_DIST" ] && [ -x "$CDC_DIST/bin/flink-cdc.sh" ] || die \
"找不到本机 Flink CDC 发行版（需要其中的 bin/flink-cdc.sh）。
   请用 DATAARK_CDC_DIST=<目录> 指定，例如：
     DATAARK_CDC_DIST=/d/opt/dataark-tools/flink-cdc-3.7.0-1.20 bash deploy/onsite/build-bundle.sh
   或用 --platform-only 只打平台镜像。"

  log "CDC 发行版：$CDC_DIST（$(du -sh "$CDC_DIST" 2>/dev/null | cut -f1)）"
  stage_ctx="$ROOT_DIR/.engine"
  rm -rf "$stage_ctx/flink-cdc"; mkdir -p "$stage_ctx"
  log "拷贝 CDC 发行版到构建上下文（约 84MB）"
  cp -a "$CDC_DIST" "$stage_ctx/flink-cdc"

  log "构建引擎镜像 $ENGINE_IMG（内含 Flink 1.20.1 + CDC 3.7.0，约 700MB）"
  docker build --platform "$PLATFORM" ${build_args[@]+"${build_args[@]}"} \
    -f deploy/docker/server/Dockerfile.engine -t "$ENGINE_IMG" "$ROOT_DIR"
  rm -rf "$stage_ctx/flink-cdc"

  IMAGES+=("$ENGINE_IMG")
fi

# ---------------------------------------------------------------- 2) 架构自检
# 这一步是"通用性"的关键：给 ARM 现场打包却混进 amd64 镜像，
# 到现场表现为 exec format error，而且看日志根本想不到是架构问题。
for img in "${IMAGES[@]}"; do
  got_arch="$(docker image inspect --format '{{.Architecture}}' "$img" 2>/dev/null || echo '?')"
  got_os="$(docker image inspect --format '{{.Os}}' "$img" 2>/dev/null || echo '?')"
  log "  $img  os=$got_os arch=$got_arch"
  [ "$got_os" = "linux" ] || die "$img 不是 linux 镜像（os=$got_os），现场跑不起来"
  [ "$got_arch" = "$ARCH" ] || die \
"$img 的架构是 $got_arch，但本次要打 $ARCH 的包。
   常见原因：Docker Desktop 没开 arm64 模拟（设置里 Enable Rosetta / buildx 多架构），
   或基础镜像没有 $ARCH 变体。请改用 --arch amd64，或在支持该架构的机器上打包。"
done

# ---------------------------------------------------------------- 3) 导出镜像
log "导出镜像：${IMAGES[*]}"
docker save -o "$(winpath "$stage/images.tar")" "${IMAGES[@]}"

# ---------------------------------------------------------------- 4) 组装交付包
log "计算校验和"
if command -v sha256sum >/dev/null 2>&1; then
  ( cd "$stage" && sha256sum images.tar > images.tar.sha256 )
else
  ( cd "$stage" && shasum -a 256 images.tar > images.tar.sha256 )
fi

log "复制 compose、安装脚本、说明"
cp "$ROOT_DIR/deploy/compose/compose.images.yml" "$stage/compose.yml"
cp "$ROOT_DIR/deploy/onsite/install.sh" "$stage/install.sh"
# upgrade.sh 必须一起打进去：升级时用的是**新包**里的脚本，
# 包里没有它就变成"升到新版本后才发现没有升级脚本"，那时旧的已经不管用了。
cp "$ROOT_DIR/deploy/onsite/upgrade.sh" "$stage/upgrade.sh"
# smoke.sh：交付前自检（容量+端口）。现场装完先跑一遍再交付，比人工核对快也更可靠。
cp "$ROOT_DIR/deploy/onsite/smoke.sh" "$stage/smoke.sh"
cp "$ROOT_DIR/deploy/onsite/README-ONSITE.md" "$stage/README-ONSITE.md"
# 完整手册也放进包：README 里多处写"详见 DEPLOY-ONSITE.md"，
# 包里没有这份文件的话，那些引用在现场就是死链。
cp "$ROOT_DIR/docs/DEPLOY-ONSITE.md" "$stage/DEPLOY-ONSITE.md"
chmod +x "$stage/install.sh" "$stage/upgrade.sh" "$stage/smoke.sh"

# 清单：现场核对"我拿到的包是什么"最省事的一页
img_list=""
for img in "${IMAGES[@]}"; do
  size="$(docker image inspect --format '{{.Size}}' "$img" 2>/dev/null || echo 0)"
  img_list="${img_list}  - ${img}  ($(( size / 1048576 )) MB)"$'\n'
done

cat > "$stage/MANIFEST.txt" <<EOF
载数方舟（DataArk）离线交付包
========================================
版本        : $TAG
代码提交    : $GIT_COMMIT
目标架构    : $ARCH（$PLATFORM）
是否含 CDC  : $([ "$WITH_CDC" -eq 1 ] && echo "是（含 Flink 1.20.1 + Flink CDC 3.7.0）" || echo "否")
构建时间    : $(date '+%Y-%m-%d %H:%M:%S %z')
镜像清单    :
${img_list}
校验        : images.tar 的 SHA256 见 images.tar.sha256

包内文件：
  images.tar / images.tar.sha256   三个镜像与校验和
  compose.yml                      容器编排（不要改，参数走 .env）
  install.sh                       安装（--check / 安装 / --status / --down）
  upgrade.sh                       无缝升级（停作业取保存点 → 换镜像 → 恢复）
  smoke.sh                         自检（容量 + 端口，23 项）
  README-ONSITE.md                 现场说明（先看这个）
  DEPLOY-ONSITE.md                 完整手册（README 里引用它）

安装（现场服务器上，解开本包后执行）：
  bash install.sh --check    # 先跑一次检查，不动任何东西
  bash install.sh            # 正式安装
  bash smoke.sh              # 装完自检，全绿再交付

从旧版本升级（在**旧包**目录里执行，指向新包）：
  bash upgrade.sh --images /path/to/新包目录 --dry-run
  bash upgrade.sh --images /path/to/新包目录
EOF

# ---------------------------------------------------------------- 5) 打成单文件
# 注意：images.tar 里的层已是压缩过的 blob，外面再 gzip 常常没收益（实测 863MB → 略大）。
# 所以只在"真的变小"时才保留 .tar.gz，避免给运维一个更大的文件。
bundle_tar="$OUT_BASE/$bundle_name.tar"
log "打包单文件：$(basename "$bundle_tar")"
tar -C "$OUT_BASE" -cf "$bundle_tar" "$bundle_name"

final="$bundle_tar"
if command -v gzip >/dev/null 2>&1; then
  gz="$bundle_tar.gz"
  if gzip -1 -c "$bundle_tar" > "$gz" 2>/dev/null; then
    if [ "$(wc -c < "$gz")" -lt "$(wc -c < "$bundle_tar")" ]; then
      rm -f "$bundle_tar"; final="$gz"
      log "压缩有效，保留 .tar.gz"
    else
      rm -f "$gz"; log "压缩无收益，保留未压缩 .tar"
    fi
  else
    rm -f "$gz"
  fi
fi

pkg_bytes="$(wc -c < "$final")"
pkg_mb=$(( pkg_bytes / 1048576 ))

cat <<EOF

================ 打包完成 ================
交付文件 : $final
大小     : ${pkg_mb} MB
版本     : $TAG
架构     : $ARCH
含 CDC   : $([ "$WITH_CDC" -eq 1 ] && echo "是" || echo "否")

拷到现场后：
  tar -xf $(basename "$final")
  cd $bundle_name
  bash install.sh --check     # 先检查环境（不改动任何东西）
  bash install.sh             # 正式安装

⚠ 架构提醒：本包是 $ARCH。目标服务器必须一致（uname -m 看：
  x86_64 → amd64；aarch64 → arm64），否则容器会报 exec format error。
==========================================
EOF
