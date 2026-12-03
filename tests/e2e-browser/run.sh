#!/usr/bin/env bash
#
# B09：真实浏览器 + 真实后端的任务运行页 E2E
#
# 它验证什么（这一段是真的）：
#   前端构建产物 → 真实 HTTP → 真实后端（Spring Boot + SQLite）→ 平台状态机
#   → Flink REST 适配层 → 状态回调 → 界面渲染
#
# 它不验证什么（必须说清，见 README 与 PRD §8）：
#   真实 Flink 提交/消费/保存点、真实 Doris 写入 —— 作业是 stub 出来的。
#   所以这个脚本的结论是「界面与平台状态流转正确」，**不是**「同步功能端到端通过」。
#
# 为什么后端跑在 Docker 里：平台用 ProcessBuilder 直接执行 `bin/flink-cdc.sh`，
# 而 Windows 无法直接执行 .sh。放到 Linux 容器里最接近真实部署，也免了给平台加"假引擎"开关
# （那会把测试后门带进生产代码）。
#
# 用法：
#   bash tests/e2e-browser/run.sh              # 全量：起 stub + 后端 + 前端 + 浏览器脚本
#   bash tests/e2e-browser/run.sh --no-browser # 只起环境并做 HTTP 级冒烟（排查用）
#   bash tests/e2e-browser/run.sh --keep       # 保留容器与进程，便于手工看界面
#   bash tests/e2e-browser/run.sh --env-only   # 只起环境（stub+后端+前端）并保留，便于单独调浏览器脚本
#   bash tests/e2e-browser/run.sh --skip-build # 复用已构建的 jar 与前端依赖
set -uo pipefail

# Windows 控制台默认 GBK：脚本里既读 UTF-8 的 JSON 也打印中文，统一按 UTF-8 处理
export PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
WORK_DIR="$ROOT_DIR/tests/e2e-browser/.work"
STATE_DIR="$WORK_DIR/stub-state"
DATA_DIR="$WORK_DIR/data"
LOG_DIR="$WORK_DIR/logs"
ARTIFACT_DIR="$WORK_DIR/artifacts"

BACKEND_PORT="${BACKEND_PORT:-18080}"
STUB_PORT="${STUB_PORT:-18081}"
WEB_PORT="${WEB_PORT:-5173}"
CONTAINER="dataark-e2e-server"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"

# 端口被占是这台机器上的常见情况（上次没清干净的容器、别的 dev server）。
# 与其让 E2E 因为"端口已使用"这种与功能无关的原因失败，不如自动往后找空端口。
port_free() {
  ! netstat -ano 2>/dev/null | grep -q ":$1 .*LISTENING"
}

# 已分配出去的端口必须互斥：三个服务都用 127.0.0.1，
# 若 stub 与后端拿到同一个端口，容器访问 host.docker.internal 会打到后端自己（表现为"Flink 404"）。
USED_PORTS=" "

# 结果写入全局 PICKED 而不是 echo：$( ) 是子 shell，命令替换里的变量更新会丢失，
# 那样 USED_PORTS 永远是空的 —— 三个服务就会拿到同一个端口（曾导致"Flink 404"的假故障）。
pick_port() {
  local port="$1" limit=$(( $1 + 40 ))
  while [ "$port" -lt "$limit" ]; do
    if port_free "$port" && ! printf '%s' "$USED_PORTS" | grep -q " $port "; then
      USED_PORTS="$USED_PORTS$port "
      PICKED="$port"
      return 0
    fi
    port=$(( port + 1 ))
  done
  return 1
}

PICKED=""
pick_port "$BACKEND_PORT" || { echo "找不到空闲后端端口" >&2; exit 2; }
BACKEND_PORT="$PICKED"
pick_port "$STUB_PORT" || { echo "找不到空闲 stub 端口" >&2; exit 2; }
STUB_PORT="$PICKED"
pick_port "$WEB_PORT" || { echo "找不到空闲前端端口" >&2; exit 2; }
WEB_PORT="$PICKED"
echo "[E2E] 端口：后端 $BACKEND_PORT / stub $STUB_PORT / 前端 $WEB_PORT"
BASE="http://127.0.0.1:$BACKEND_PORT"

KEEP=0
RUN_BROWSER=1
SKIP_BUILD=0
ENV_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --keep) KEEP=1 ;;
    --env-only) ENV_ONLY=1; KEEP=1 ;;
    --no-browser) RUN_BROWSER=0 ;;
    --skip-build) SKIP_BUILD=1 ;;
    -h|--help) sed -n '3,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$arg" >&2; exit 2 ;;
  esac
done

# Docker 要的是 Windows 路径，且 -v 用 ':' 分隔卷与容器路径——
# 所以必须是 `D:/...` 形式（`cygpath -m`），不能是带冒号的 `D:\...`。
native_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -m "$1"
  elif pwd -W >/dev/null 2>&1; then
    printf '%s' "$(cd "$(dirname "$1")" && pwd -W)/$(basename "$1")"
  else
    printf '%s' "$1"
  fi
}

# 文件或目录都必须存在，否则挂载会静默变成空目录——那种失败最难查
require_path() {
  [ -e "$1" ] || fail "路径不存在：$1"
}

STUB_PID=""
WEB_PID=""

# 按端口兜底清理：`kill` 只杀 bash 记下的那个包装进程，
# 而 `pnpm dev` 真正的 node 子进程会活下来（Windows 上尤其明显，曾留下占着 5173 的 vite）。
kill_port() {
  local port="$1" pid
  for pid in $(netstat -ano 2>/dev/null | grep ":$port " | grep LISTENING | awk '{print $5}' | sort -u); do
    # MSYS 会把 /F 当路径转换，这里走 PowerShell，避免误杀与参数损坏
    powershell -NoProfile -Command "Stop-Process -Id $pid -Force -ErrorAction SilentlyContinue" \
      >/dev/null 2>&1 || true
  done
}

cleanup() {
  local rc=$?
  echo
  echo "[E2E] 清理"
  if [ "$KEEP" -eq 0 ]; then
    if [ -n "$WEB_PID" ] && kill -0 "$WEB_PID" 2>/dev/null; then
      kill "$WEB_PID" 2>/dev/null || true
    fi
    if [ -n "$STUB_PID" ] && kill -0 "$STUB_PID" 2>/dev/null; then
      kill "$STUB_PID" 2>/dev/null || true
    fi
    kill_port "$WEB_PORT"
    kill_port "$STUB_PORT"
  fi
  if [ "$KEEP" -eq 0 ]; then
    docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  else
    echo "[E2E] --keep：保留容器 $CONTAINER、stub(pid=$STUB_PID)、web(pid=$WEB_PID)"
    echo "        后端 $BASE / 前端 http://127.0.0.1:$WEB_PORT / stub :$STUB_PORT"
  fi
  echo "[E2E] 退出码 $rc"
  exit "$rc"
}
trap cleanup EXIT

step() { printf '\n=== %s ===\n' "$1"; }
fail() { echo "[E2E] 失败：$1" >&2; exit 1; }

mkdir -p "$STATE_DIR/jobs" "$DATA_DIR" "$LOG_DIR" "$ARTIFACT_DIR"
rm -rf "$DATA_DIR"/* "$STATE_DIR"/jobs/* 2>/dev/null || true
mkdir -p "$DATA_DIR" "$STATE_DIR/jobs"
# 假的 --flink-home 目录（平台会把它传给 CLI，stub 不看内容，但必须存在）
mkdir -p "$ROOT_DIR/tests/e2e-browser/stub-engine/flink"

# ------------------------------------------------------------------ 1. 构建
step "1/6 准备产物"
if [ "$SKIP_BUILD" -eq 0 ] || [ ! -f "$JAR" ]; then
  echo "构建后端 jar（-DskipTests，测试已由 mvn verify 覆盖）"
    # 需要 JDK 21：优先用 JAVA_HOME；未设置时 mvn 使用 PATH 中的 java
  JAVA_HOME="${JAVA_HOME:-}" \
    mvn -f "$ROOT_DIR/backend/pom.xml" -B -ntp -q -pl dataark-server -am -DskipTests package \
    || fail "后端构建失败"
fi
[ -f "$JAR" ] || fail "找不到 $JAR"
echo "jar: $(du -h "$JAR" | cut -f1)"

if [ "$RUN_BROWSER" -eq 1 ] && [ ! -d "$ROOT_DIR/frontend/node_modules" ]; then
  echo "安装前端依赖"
  ( cd "$ROOT_DIR/frontend" && pnpm install --frozen-lockfile ) || fail "前端依赖安装失败"
fi

# ------------------------------------------------------------------ 2. stub 引擎
step "2/6 启动 stub 引擎（假 Flink REST :$STUB_PORT）"
docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
# 注意：这里必须传 **Windows 原生路径**（`D:/...`）。
# Python 是原生 Windows 程序，MSYS 只会转换命令行参数、**不会转换环境变量**：
# 传 `/d/workspace/...` 时它会被解释成「当前盘符根下的 d\workspace\...」，
# 于是 stub REST 读的目录与容器里 CLI 写的目录不是同一个 →
# `/jobs/{id}` 永远 404 → 平台把 RUNNING 判成 LOST/FAILED。
# 这个缺陷潜伏很久：旧流程在第一次巡检（2 秒）之前就点了停止，靠时序侥幸通过。
STUB_STATE_DIR="$(native_path "$STATE_DIR")" STUB_PORT="$STUB_PORT" \
  python "$ROOT_DIR/tests/e2e-browser/stub-engine/flink-rest.py" \
  > "$LOG_DIR/stub.log" 2>&1 &
STUB_PID=$!
for _ in $(seq 1 40); do
  if curl -sf "http://127.0.0.1:$STUB_PORT/overview" >/dev/null 2>&1; then break; fi
  sleep 0.25
done
curl -sf "http://127.0.0.1:$STUB_PORT/overview" >/dev/null 2>&1 \
  || fail "stub REST 未起来（见 $LOG_DIR/stub.log）"
echo "stub REST OK"

# ------------------------------------------------------------------ 3. 后端容器
step "3/6 启动后端容器（Linux + stub CLI，端口 $BACKEND_PORT）"
MASTER_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
# 管理员口令：E2E 用固定值（只在本机临时库上生效，库里都不落明文）
E2E_ADMIN_PASSWORD="${E2E_ADMIN_PASSWORD:-E2E-Admin-Pass-1}"
docker run -d --name "$CONTAINER" \
  -p "127.0.0.1:$BACKEND_PORT:8080" \
  --add-host=host.docker.internal:host-gateway \
  -v "$(native_path "$JAR"):/app/app.jar:ro" \
  -v "$(native_path "$ROOT_DIR/tests/e2e-browser/stub-engine"):/stub:ro" \
  -v "$(native_path "$STATE_DIR"):/stub-state" \
  -v "$(native_path "$DATA_DIR"):/data" \
  -e DATAARK_STORAGE_SQLITE_PATH=/data/dataark.db \
  -e DATAARK_ENGINE_FLINK_CDC_HOME=/stub/flink-cdc \
  -e DATAARK_ENGINE_FLINK_HOME=/stub/flink \
  -e DATAARK_ENGINE_FLINK_REST_URL="http://host.docker.internal:$STUB_PORT" \
  -e DATAARK_ENGINE_SAVEPOINT_DIRECTORY=file:///tmp/dataark-e2e-savepoints \
  -e DATAARK_ENGINE_STATUS_POLL_ENABLED=true \
  -e DATAARK_ENGINE_STATUS_INTERVAL_SECONDS=2 \
  -e DATAARK_SECURITY_AUTH_DISABLED=false \
  -e DATAARK_ADMIN_PASSWORD="$E2E_ADMIN_PASSWORD" \
  -e DATAARK_SECURITY_MASTER_KEY="$MASTER_KEY" \
  -e DATAARK_SECURITY_MASTER_KEY_ID=e2e-k1 \
  eclipse-temurin:21-jre java -jar /app/app.jar > "$LOG_DIR/container-id.log" 2>&1 \
  || fail "容器启动失败（见 $LOG_DIR/container-id.log）"

echo "等待后端健康检查"
HEALTH_FILE="$LOG_DIR/health.json"
for _ in $(seq 1 120); do
  if curl -sf "$BASE/api/v1/health" -o "$HEALTH_FILE" 2>/dev/null; then break; fi
  sleep 0.5
done
curl -sf "$BASE/api/v1/health" -o "$HEALTH_FILE" 2>/dev/null \
  || { docker logs "$CONTAINER" > "$LOG_DIR/backend.log" 2>&1; fail "后端未就绪（见 $LOG_DIR/backend.log）"; }
echo "后端 OK：$(head -c 120 "$HEALTH_FILE")"

# ------------------------------------------------------------------ 4. 造数
step "4/6 造数（数据源 + 任务）"
python "$ROOT_DIR/tests/e2e-browser/seed.py" "$BASE" "$LOG_DIR/seed.json" "$E2E_ADMIN_PASSWORD" \
  || { docker logs "$CONTAINER" > "$LOG_DIR/backend.log" 2>&1; fail "造数失败（见 $LOG_DIR/seed.json）"; }
TASK_ID="$(python -c "import json,sys;print(json.load(open(sys.argv[1],encoding='utf-8'))['taskId'])" "$LOG_DIR/seed.json")"
[ -n "$TASK_ID" ] || fail "造数结果里没有 taskId（见 $LOG_DIR/seed.json）"
echo "任务：$TASK_ID"

if [ "$RUN_BROWSER" -eq 0 ]; then
  step "跳过浏览器（--no-browser），做一次 HTTP 级冒烟"
  SMOKE_OUT="$LOG_DIR/smoke.txt"
  # 注意：不能用管道取最后一行——管道会把退出码换掉，失败会被当成成功
  if ! bash "$ROOT_DIR/tests/e2e-browser/http-smoke.sh" "$BASE" "$TASK_ID" "$E2E_ADMIN_PASSWORD" > "$SMOKE_OUT" 2>&1; then
    cat "$SMOKE_OUT" >&2
    fail "HTTP 冒烟失败（见 $SMOKE_OUT）"
  fi
  tail -3 "$SMOKE_OUT"
  echo "冒烟通过"
  exit 0
fi

# ------------------------------------------------------------------ 5. 前端
step "5/6 启动前端 dev server（:$WEB_PORT，代理到 $BASE）"
( cd "$ROOT_DIR/frontend" \
    && DATAARK_WEB_PROXY_TARGET="$BASE" DATAARK_WEB_PORT="$WEB_PORT" pnpm dev \
       > "$LOG_DIR/web.log" 2>&1 ) &
WEB_PID=$!
for _ in $(seq 1 120); do
  if curl -sf "http://127.0.0.1:$WEB_PORT/" >/dev/null 2>&1; then break; fi
  sleep 0.5
done
curl -sf "http://127.0.0.1:$WEB_PORT/" >/dev/null 2>&1 \
  || fail "前端 dev server 未就绪（见 $LOG_DIR/web.log）"
echo "前端 OK"

if [ "$ENV_ONLY" -eq 1 ]; then
  echo
  echo "[E2E] 环境就绪（--env-only，进程保留）："
  echo "  后端 $BASE"
  echo "  前端 http://127.0.0.1:$WEB_PORT"
  echo "  任务 $TASK_ID"
  echo "  截图目录 $(native_path "$ARTIFACT_DIR")"
  echo "  单独跑浏览器：见 run.sh 里 browser-flow.mjs 的占位符替换"
  exit 0
fi

# ------------------------------------------------------------------ 6. 浏览器
step "6/6 真实浏览器执行（ego-browser）"
# ego-browser 的脚本不继承 shell 环境变量，所以把参数以占位符注入到生成的脚本里
BROWSER_SCRIPT="$WORK_DIR/browser-flow.mjs"
sed -e "s#__TASK_ID__#$TASK_ID#g" \
    -e "s#__WEB_URL__#http://127.0.0.1:$WEB_PORT#g" \
    -e "s#__ARTIFACT_DIR__#$(native_path "$ARTIFACT_DIR")#g" \
    -e "s#__ADMIN_PASSWORD__#$E2E_ADMIN_PASSWORD#g" \
    -e "s#__CONVERGE_BUDGET_MS__#8000#g" \
    "$ROOT_DIR/tests/e2e-browser/browser-flow.mjs" > "$BROWSER_SCRIPT"
[ -s "$BROWSER_SCRIPT" ] || fail "浏览器脚本生成失败"
ego-browser nodejs < "$BROWSER_SCRIPT" || fail "浏览器脚本失败（截图在 $ARTIFACT_DIR）"
echo
echo "[E2E] 通过：截图与日志在 $WORK_DIR"
