#!/usr/bin/env bash
#
# B10 仓库完整性门禁（本地与 CI 共用）
#
# 拦什么：**只存在于磁盘、却没进 git 的源码**。这类问题本地永远看不见——文件在、
# 编译能过、测试能绿，只有干净克隆才暴露。这不是假想：
# T006 时 .gitignore 里一条裸 `run/` 把 Java 包 `backend/.../task/run/` 整包忽略了，
# 提交缺少核心实现，而本地构建毫无异常。
#
# 两道检查：
#   1. 源码文件是否都已跟踪（未跟踪 或 被 .gitignore 忽略 都算失败）；
#   2. .gitignore 的目录规则是否写明了深度（裸 `xxx/` 会在任意层级匹配，
#      「任意层级」和「手滑吞掉源码包」在语法上没有区别）。
#
# 用法：
#   bash tests/ci/check-repo-completeness.sh              # 检查本仓库
#   bash tests/ci/check-repo-completeness.sh <目录>        # 检查指定仓库（如干净克隆）
#
# 退出码：0 = 通过；1 = 有违规；2 = 环境问题（不在 git 仓库等）。
set -uo pipefail

if [ $# -gt 0 ]; then
  ROOT_DIR="$(cd "$1" && pwd)" || exit 2
else
  ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
fi
cd "$ROOT_DIR" || exit 2

# 需要检查的源码根（相对仓库根）
SOURCE_ROOTS=(
  backend/dataark-engine
  backend/dataark-migrator
  backend/dataark-server
  frontend/src
  frontend/tests
  tests
  deploy
  .github
)

# 算「源码」的扩展名：能编译/执行/直接决定运行时行为的都算
SOURCE_EXTS=(java ts tsx vue js mjs cjs scss css sql sh bash yml yaml properties xml conf ftl py)

# 构建产物与工具目录：即使在源码根之下也不参与（它们本来就该被忽略）
BUILD_DIR_RE='(/|^)(target|node_modules|dist|dist-ssr|coverage|\.work|__pycache__|\.venv)(/|$)'

problems=0
# CI 日志里彩色转义码只是噪音：非终端或显式 NO_COLOR 时输出纯文本
if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  red() { printf '  \033[1;31m✗\033[0m %s\n' "$1"; }
  green() { printf '  \033[1;32m✓\033[0m %s\n' "$1"; }
else
  red() { printf '  [FAIL] %s\n' "$1"; }
  green() { printf '  [ OK ] %s\n' "$1"; }
fi
note() { printf '      %s\n' "$1"; }

if ! git rev-parse --git-dir >/dev/null 2>&1; then
  echo "[B10] 失败：当前目录不是 git 仓库（本门禁基于 git 索引判断，压缩包/导出目录无法运行）" >&2
  exit 2
fi

is_source_file() {
  local file="$1" ext
  if [[ "$file" =~ $BUILD_DIR_RE ]]; then
    return 1
  fi
  for ext in "${SOURCE_EXTS[@]}"; do
    case "$file" in
      *."$ext") return 0 ;;
    esac
  done
  return 1
}

echo "[B10] 仓库完整性门禁（干净克隆是否可构建）"

# ---------------------------------------------------------------- 1/2 未跟踪源码
echo "  1/2 未跟踪源码扫描"

untracked_list="$(mktemp)"
ignored_list="$(mktemp)"
cleanup() { rm -f "$untracked_list" "$ignored_list"; }
trap cleanup EXIT

git ls-files --others --exclude-standard -- "${SOURCE_ROOTS[@]}" >"$untracked_list" 2>/dev/null
git ls-files --others --ignored --exclude-standard -- "${SOURCE_ROOTS[@]}" >"$ignored_list" 2>/dev/null

orphan_found=0
while IFS= read -r file; do
  [ -n "$file" ] || continue
  is_source_file "$file" || continue
  orphan_found=$((orphan_found + 1))
  red "未跟踪源码：$file"
  note "尚未 git add（提交后会进仓库）"
done <"$untracked_list"

while IFS= read -r file; do
  [ -n "$file" ] || continue
  is_source_file "$file" || continue
  orphan_found=$((orphan_found + 1))
  red "被忽略的源码：$file"
  reason="$(git check-ignore -v -- "$file" 2>/dev/null | head -1)"
  if [ -n "$reason" ]; then
    note "命中规则：${reason%%$'\t'*}"
  else
    note "被 .gitignore 忽略（用 git check-ignore -v 查看来源）"
  fi
  note "修法：把规则改成 /xxx/（仅根）或 **/xxx/（任意层），或对确需提交的文件用 git add -f"
done <"$ignored_list"

if [ "$orphan_found" -eq 0 ]; then
  tracked_sources=0
  while IFS= read -r file; do
    is_source_file "$file" && tracked_sources=$((tracked_sources + 1))
  done < <(git ls-files -- "${SOURCE_ROOTS[@]}")
  green "磁盘上的源码都已跟踪（已跟踪源码 ${tracked_sources} 个）"
else
  problems=$((problems + orphan_found))
  echo "      → 干净克隆会缺少上面这 ${orphan_found} 个文件，本地却构建正常"
fi

# ---------------------------------------------------------------- 2/2 规则深度
echo "  2/2 .gitignore 目录规则深度审计"

bare_rules=0
line_no=0
while IFS= read -r raw || [ -n "$raw" ]; do
  line_no=$((line_no + 1))
  line="${raw%$'\r'}"          # Windows 换行
  case "$line" in
    ''|\#*|'!'*) continue ;;
  esac
  case "$line" in
    */)
      body="${line%/}"
      case "$body" in
        */*) continue ;;        # 已写明深度：/logs/ 或 **/logs/ 或 deploy/data/
      esac
      bare_rules=$((bare_rules + 1))
      red ".gitignore:${line_no} 裸目录规则：$line"
      note "会在任意层级匹配（可能吞掉同名源码包）"
      note "改为 /${body}/（仅仓库根）或 **/${body}/（确需任意层）"
      ;;
  esac
done < .gitignore

if [ "$bare_rules" -eq 0 ]; then
  green ".gitignore 的目录规则都写明了深度（根锚定 / 或显式 **/）"
else
  problems=$((problems + bare_rules))
fi

# ---------------------------------------------------------------- 汇总
echo
if [ "$problems" -eq 0 ]; then
  echo "[B10] OK：仓库内容自洽，干净克隆可构建"
  exit 0
fi
printf '[B10] 失败：%d 处问题（修复后重跑；详见上文）\n' "$problems" >&2
exit 1
