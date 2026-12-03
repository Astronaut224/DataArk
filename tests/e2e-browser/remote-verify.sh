#!/usr/bin/env bash
#
# 对**已部署的远端实例**做 R1/R6 验收（不改代码、不构建、不动服务器文件）
# ---------------------------------------------------------------------------
# 与 run.sh 的区别：
#   run.sh        本机构建 + 起容器 + stub 引擎 + 前端 dev server（隔离环境）；
#   remote-verify 只连一个已经在跑的实例（例如 <server-ip>:18098），用真实浏览器验收。
#
# 两种模式：
#   --discover（默认）  只读：登录 + 拉任务清单 + 截图，用于"先确认要操作哪个任务"；
#   --task <id>         完整验收：启动 → RUNNING → 停止 → 自动收敛（R1）→ 三页零轮询（R6）。
#
# 用法（Git Bash）：
#   bash tests/e2e-browser/remote-verify.sh \
#        --web http://<server-ip>:18098 \
#        --password-file tests/e2e-browser/.work/server-admin.txt
#
#   bash tests/e2e-browser/remote-verify.sh \
#        --web http://<server-ip>:18098 \
#        --password-file tests/e2e-browser/.work/server-admin.txt \
#        --task task_xxxxxxxx
#
# 口令为什么从文件读：ego-browser 脚本不继承环境变量，而把口令写在命令行里
# 会进 shell 历史与进程列表。文件放在 .work/（已 gitignore），脚本只在内存里用，不打印。
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
WORK_DIR="$ROOT_DIR/tests/e2e-browser/.work"
ARTIFACT_DIR="$WORK_DIR/artifacts-remote"

WEB_URL=""
PASSWORD_FILE=""
TASK_ID=""
MODE_INFO=0
# 收敛预算：真实部署的后端巡检默认 30 秒，停止还要先等 savepoint（最长 15 秒），
# 所以"自动收敛"的正确预期是 15s + 一个巡检周期 ≈ 45s，这里给到 90s 留余量；
# 本机 stub 环境走 run.sh，那里固定 8000（巡检 2 秒）。
CONVERGE_BUDGET_MS="${DATAARK_CONVERGE_BUDGET_MS:-90000}"

while [ $# -gt 0 ]; do
  case "$1" in
    --web) WEB_URL="${2:-}"; shift 2 ;;
    --password-file) PASSWORD_FILE="${2:-}"; shift 2 ;;
    --task) TASK_ID="${2:-}"; shift 2 ;;
    --info) MODE_INFO=1; shift ;;
    --converge-budget-ms) CONVERGE_BUDGET_MS="${2:-}"; shift 2 ;;
    --discover) TASK_ID=""; shift ;;
    -h|--help) sed -n '2,26p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

die() { echo "[remote] 失败：$*" >&2; exit 1; }

[ -n "$WEB_URL" ] || die "必须给 --web（例如 http://<server-ip>:18098）"
[ -n "$PASSWORD_FILE" ] || die "必须给 --password-file（管理员口令所在文件）"
[ -f "$PASSWORD_FILE" ] || die "口令文件不存在：$PASSWORD_FILE"

command -v ego-browser >/dev/null 2>&1 || die "未找到 ego-browser"

mkdir -p "$ARTIFACT_DIR"
export PYTHONIOENCODING=utf-8

if [ "$MODE_INFO" -eq 1 ]; then
  [ -n "$TASK_ID" ] || die "--info 需要同时给 --task <id>"
  TEMPLATE="$ROOT_DIR/tests/e2e-browser/remote-task-info.mjs"
  OUT="$WORK_DIR/remote-task-info.generated.mjs"
  MODE="info"
elif [ -z "$TASK_ID" ]; then
  TEMPLATE="$ROOT_DIR/tests/e2e-browser/remote-inventory.mjs"
  OUT="$WORK_DIR/remote-inventory.generated.mjs"
  MODE="discover"
else
  TEMPLATE="$ROOT_DIR/tests/e2e-browser/browser-flow.mjs"
  OUT="$WORK_DIR/remote-flow.generated.mjs"
  MODE="full"
fi

# 用 python 做占位符替换而不是 sed：口令里可能含 / & # 等 sed 元字符，
# 而 run.sh 的 sed 写法只对固定口令安全（本机 E2E 口令是常量，远端不是）。
python - "$TEMPLATE" "$OUT" "$WEB_URL" "$PASSWORD_FILE" "$ARTIFACT_DIR" "$TASK_ID" "$MODE" "$CONVERGE_BUDGET_MS" <<'PY'
import pathlib, sys

template, out, web_url, password_file, artifact_dir, task_id, mode, budget = sys.argv[1:9]
text = pathlib.Path(template).read_text(encoding="utf-8")
password = pathlib.Path(password_file).read_text(encoding="utf-8").strip()

# 口令里若出现双引号/反斜杠会破坏 JS 字符串字面量，先转义
escaped = password.replace("\\", "\\\\").replace('"', '\\"')

replacements = {
    "__WEB_URL__": web_url,
    "__ADMIN_PASSWORD__": escaped,
    "__ARTIFACT_DIR__": artifact_dir.replace("\\", "/"),
    "__TASK_ID__": task_id,
    "__CONVERGE_BUDGET_MS__": budget,
}
for key, value in replacements.items():
    text = text.replace(key, value)

pathlib.Path(out).write_text(text, encoding="utf-8")
print(f"[remote] 模式 {mode} → {out}")
PY

echo "[remote] 目标 $WEB_URL"
if [ "$MODE" = "discover" ]; then
  echo "[remote] 只读发现模式：不会启动/停止任何任务"
elif [ "$MODE" = "info" ]; then
  echo "[remote] 前置体检（只读）：任务 $TASK_ID 的启动模式与表映射，不启动任何作业"
else
  echo "[remote] 完整验收：任务 $TASK_ID（会启动并停止一次，产生审计记录）"
fi

ego-browser nodejs < "$OUT"
rc=$?
echo "[remote] 截图目录 $ARTIFACT_DIR"
exit $rc
