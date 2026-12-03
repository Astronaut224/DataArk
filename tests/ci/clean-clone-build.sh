#!/usr/bin/env bash
#
# B10 干净克隆构建门禁
#
# 做法：把仓库**克隆到临时目录**（克隆只含已提交内容，天然排除未跟踪/被忽略的文件），
# 在克隆里跑「仓库完整性检查 + 后端 verify + 前端 typecheck/test/build」。
# 本地能过、克隆里过不了，就说明有东西只存在于本机磁盘上——这正是 T006 那次事故的形态。
#
# 为什么不能只靠"本地构建通过"：本地构建看的是工作区（含未提交文件），
# 而 CI/别人拿到的是提交内容，两者不是同一棵树。
#
# 用法：
#   bash tests/ci/clean-clone-build.sh                 # 全量（后端 + 前端）
#   bash tests/ci/clean-clone-build.sh --skip-frontend # 只验后端
#   bash tests/ci/clean-clone-build.sh --skip-backend  # 只验前端
#   bash tests/ci/clean-clone-build.sh --keep          # 保留克隆目录供排查
#
# 退出码：0 = 通过；1 = 克隆构建失败；2 = 环境问题。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2

SKIP_BACKEND=0
SKIP_FRONTEND=0
KEEP=0

while [ $# -gt 0 ]; do
  case "$1" in
    --skip-backend) SKIP_BACKEND=1 ;;
    --skip-frontend) SKIP_FRONTEND=1 ;;
    --keep) KEEP=1 ;;
    -h|--help)
      sed -n '3,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "未知参数：$1（--help 查看用法）" >&2
      exit 2
      ;;
  esac
  shift
done

if ! git -C "$ROOT_DIR" rev-parse --git-dir >/dev/null 2>&1; then
  echo "[B10] 失败：$ROOT_DIR 不是 git 仓库" >&2
  exit 2
fi

# 后端需要 JDK 21（与 README 的环境要求一致）：有 JAVA_HOME 就用它的 java 做检查
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA_BIN="${JAVA_BIN:-java}"
if [ "$SKIP_BACKEND" -eq 0 ]; then
  if ! "$JAVA_BIN" -version 2>&1 | grep -q 'version "2[1-9]'; then
    echo "[B10] 失败：需要 JDK 21+（当前：$("$JAVA_BIN" -version 2>&1 | head -1)）" >&2
    echo "      设置 JAVA_HOME 指向 JDK 21 后重试" >&2
    exit 2
  fi
fi
if [ "$SKIP_FRONTEND" -eq 0 ] && ! command -v pnpm >/dev/null 2>&1; then
  echo "[B10] 失败：需要 pnpm（版本由 frontend/package.json#packageManager 固定）" >&2
  exit 2
fi

BASE_DIR="$(mktemp -d "${TMPDIR:-/tmp}/dataark-clean-clone-XXXXXX")"
CLONE_DIR="$BASE_DIR/repo"

cleanup() {
  local rc=$?
  if [ "$KEEP" -eq 1 ]; then
    echo "[B10] 保留克隆目录：$CLONE_DIR（--keep 指定）"
  else
    # Windows 上 JVM/pnpm 可能短暂占用句柄，删除失败不应改变门禁结论
    rm -rf "$BASE_DIR" 2>/dev/null || echo "[B10] 提示：临时目录未能删除，可手动清理：$BASE_DIR"
  fi
  exit "$rc"
}
trap cleanup EXIT

# 克隆只含**已提交**内容：有未提交改动时，门禁验证的是 HEAD 而不是你眼前的工作区。
# 这不是缺陷（正是本门禁的意义），但必须说清楚，否则会被误读成"我刚改的代码通过/失败了"。
if [ -n "$(git -C "$ROOT_DIR" status --porcelain)" ]; then
  echo "  注意：工作区有未提交改动。本门禁验证的是 HEAD 的提交内容，" \
       "不代表当前工作区（提交后再跑一次才是最终结论）。"
fi

echo "[B10] 干净克隆构建"
echo "  源仓库：$ROOT_DIR"
echo "  克隆到：$CLONE_DIR"

# --no-hardlinks：确保是独立副本，排除"靠硬链接共享工作区文件"的假象
git clone --quiet --no-hardlinks "$ROOT_DIR" "$CLONE_DIR"

cd "$CLONE_DIR"
HEAD_SHA="$(git rev-parse --short HEAD)"
HEAD_SUBJECT="$(git log -1 --format=%s)"
echo "  HEAD：$HEAD_SHA $HEAD_SUBJECT"

# 克隆不该带任何未提交改动；有的话说明克隆语义被破坏，直接失败而不是继续跑
if [ -n "$(git status --porcelain)" ]; then
  echo "[B10] 失败：克隆后工作区不干净（预期为空）" >&2
  git status --short >&2
  exit 2
fi

# 克隆里同样要过完整性门禁：证明**提交内容自身**是自洽的。
# 检查脚本取源树里的那一份（而不是克隆里的），这样在脚本尚未提交时本地也能跑。
echo
bash "$ROOT_DIR/tests/ci/check-repo-completeness.sh" "$CLONE_DIR"

if [ "$SKIP_BACKEND" -eq 0 ]; then
  echo
  echo "[B10] 后端：mvn -B -ntp clean verify（克隆内）"
  mvn -B -ntp -f backend/pom.xml clean verify
fi

if [ "$SKIP_FRONTEND" -eq 0 ]; then
  echo
  echo "[B10] 前端：pnpm install --frozen-lockfile → typecheck → test → build（克隆内）"
  (
    cd frontend
    pnpm install --frozen-lockfile
    pnpm typecheck
    pnpm test
    pnpm build
  )
fi

echo
echo "[B10] OK：干净克隆可构建（$HEAD_SHA）"
