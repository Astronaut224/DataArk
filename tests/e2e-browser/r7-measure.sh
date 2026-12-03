#!/usr/bin/env bash
#
# R7：总览自动刷新会不会把 Flink REST 打爆？（ADR-0053 的最后一条验收）
# ---------------------------------------------------------------------------
# 量什么：**容量查询**（`GET /overview` + `GET /taskmanagers`）。这是自动刷新唯一会放大的调用，
# 也是唯一有服务端缓存（CapacityProbeCache，3 秒）保护的调用。
# 状态采集（`/jobs/...`）按路径过滤掉，否则 E2E 里 2 秒一轮的巡检会把信号淹掉。
#
# 怎么量：
#   A 自动刷新（10 分钟，15 秒一次 = 有活跃作业时的节奏）
#   B 人工点击（3 分钟，30 秒一次 = 一个很勤快的运维的节奏）
#   C 三个标签页同时自动刷新（2 分钟）—— 看服务端缓存对并发的收敛效果
# 结论用**每分钟调用量**比，而不是绝对条数（间隔不同，绝对数不可比）。
#
# 计量探针是 stub Flink REST 的 `/__stats`（按路径计数，jobId 归一化）。
# 后端用**生产同款** 30 秒巡检，避免 E2E 的 2 秒配置污染判断。
#
# 用法：bash tests/e2e-browser/r7-measure.sh
#       bash tests/e2e-browser/r7-measure.sh --minutes 10 --baseline-minutes 3
set -uo pipefail
export PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
WORK_DIR="$ROOT_DIR/tests/e2e-browser/.work/r7"
STATE_DIR="$WORK_DIR/stub-state"
DATA_DIR="$WORK_DIR/data"
LOG_DIR="$WORK_DIR/logs"
CONTAINER="dataark-r7-server"
JAR="$ROOT_DIR/backend/dataark-server/target/dataark-server.jar"
ADMIN_PASSWORD="R7-Admin-Pass-1"

AUTO_MINUTES=10
BASELINE_MINUTES=3
CONCURRENT_MINUTES=2
STAGGERED_MINUTES=2

while [ $# -gt 0 ]; do
  case "$1" in
    --minutes) AUTO_MINUTES="${2:-10}"; shift 2 ;;
    --baseline-minutes) BASELINE_MINUTES="${2:-3}"; shift 2 ;;
    --concurrent-minutes) CONCURRENT_MINUTES="${2:-2}"; shift 2 ;;
    --staggered-minutes) STAGGERED_MINUTES="${2:-2}"; shift 2 ;;
    -h|--help) sed -n '2,25p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done

log() { printf '[r7] %s\n' "$*"; }
die() { printf '[r7][失败] %s\n' "$*" >&2; exit 1; }

[ -f "$JAR" ] || die "找不到 $JAR（先跑一次 tests/e2e-browser/run.sh 或 mvn package）"
command -v docker >/dev/null 2>&1 || die "需要 docker"
command -v curl >/dev/null 2>&1 || die "需要 curl"

native_path() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

port_free() { ! netstat -ano 2>/dev/null | grep -q ":$1 .*LISTENING"; }
pick() {
  local p="$1"
  while ! port_free "$p"; do p=$(( p + 1 )); done
  printf '%s' "$p"
}

BACKEND_PORT="$(pick 18090)"
STUB_PORT="$(pick $(( BACKEND_PORT + 20 )))"
BASE="http://127.0.0.1:$BACKEND_PORT"
STUB="http://127.0.0.1:$STUB_PORT"

STUB_PID=""
cleanup() {
  local rc=$?
  echo
  log "清理"
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  if [ -n "$STUB_PID" ] && kill -0 "$STUB_PID" 2>/dev/null; then kill "$STUB_PID" 2>/dev/null || true; fi
  for pid in $(netstat -ano 2>/dev/null | grep ":$STUB_PORT " | grep LISTENING | awk '{print $5}' | sort -u); do
    powershell -NoProfile -Command "Stop-Process -Id $pid -Force -ErrorAction SilentlyContinue" >/dev/null 2>&1 || true
  done
  log "退出码 $rc"
  exit "$rc"
}
trap cleanup EXIT

mkdir -p "$STATE_DIR/jobs" "$DATA_DIR" "$LOG_DIR"
rm -rf "$DATA_DIR"/* "$STATE_DIR"/jobs/* 2>/dev/null || true
mkdir -p "$DATA_DIR" "$STATE_DIR/jobs"
mkdir -p "$ROOT_DIR/tests/e2e-browser/stub-engine/flink"

# ---------------------------------------------------------------- 起栈
log "端口：后端 $BACKEND_PORT / stub $STUB_PORT"
docker rm -f "$CONTAINER" >/dev/null 2>&1 || true

# 关键：STUB_STATE_DIR 必须传 Windows 原生路径（B66），否则 REST 与容器读写不同目录
STUB_STATE_DIR="$(native_path "$STATE_DIR")" STUB_PORT="$STUB_PORT" \
  python "$ROOT_DIR/tests/e2e-browser/stub-engine/flink-rest.py" > "$LOG_DIR/stub.log" 2>&1 &
STUB_PID=$!
for _ in $(seq 1 40); do curl -sf "$STUB/overview" >/dev/null 2>&1 && break; sleep 0.25; done
curl -sf "$STUB/overview" >/dev/null 2>&1 || die "stub 未就绪（见 $LOG_DIR/stub.log）"

MASTER_KEY="MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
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
  -e DATAARK_ENGINE_SAVEPOINT_DIRECTORY=file:///tmp/dataark-r7-savepoints \
  -e DATAARK_ENGINE_STATUS_POLL_ENABLED=true \
  -e DATAARK_ENGINE_STATUS_INTERVAL_SECONDS=30 \
  -e DATAARK_SECURITY_AUTH_DISABLED=false \
  -e DATAARK_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  -e DATAARK_SECURITY_MASTER_KEY="$MASTER_KEY" \
  -e DATAARK_SECURITY_MASTER_KEY_ID=r7-k1 \
  eclipse-temurin:21-jre java -jar /app/app.jar > "$LOG_DIR/container.log" 2>&1 \
  || die "容器启动失败"

for _ in $(seq 1 120); do curl -sf "$BASE/api/v1/health" >/dev/null 2>&1 && break; sleep 0.5; done
curl -sf "$BASE/api/v1/health" >/dev/null 2>&1 || { docker logs "$CONTAINER" > "$LOG_DIR/backend.log" 2>&1; die "后端未就绪（见 $LOG_DIR/backend.log）"; }
log "后端 OK（巡检间隔 30 秒，生产同款）"

python "$ROOT_DIR/tests/e2e-browser/seed.py" "$BASE" "$LOG_DIR/seed.json" "$ADMIN_PASSWORD" >/dev/null 2>&1 \
  || die "造数失败（见 $LOG_DIR/seed.json）"
log "造数完成（数据源 + 任务；**不启动作业**，本测量只关心容量查询）"

# ---------------------------------------------------------------- 登录
TOKEN_FILE="$LOG_DIR/token.txt"
curl -s -X POST "$BASE/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASSWORD\"}" > "$LOG_DIR/login.json"
python - "$LOG_DIR/login.json" "$TOKEN_FILE" <<'PY'
import json, pathlib, sys
body = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
token = (body.get("data") or {}).get("token") or ""
if not token:
    raise SystemExit("登录失败：" + json.dumps(body, ensure_ascii=False)[:200])
pathlib.Path(sys.argv[2]).write_text(token, encoding="utf-8")
PY
TOKEN="$(cat "$TOKEN_FILE")"
[ -n "$TOKEN" ] || die "拿不到 token"

# 容量查询计数（只数这两条：它们是 capacity() 打的 Flink REST）
capacity_calls() {
  curl -s -m 5 "$STUB/__stats" | python -c "
import json,sys
d=json.load(sys.stdin)['counts']
print(d.get('GET /overview',0)+d.get('GET /taskmanagers',0))
"
}

reset_stats() { curl -s -m 5 "$STUB/__stats/reset" >/dev/null; }

summary_once() {
  curl -s -m 10 -o /dev/null -H "Authorization: Bearer $TOKEN" "$BASE/api/v1/overview/summary?window=24h"
}

# ---------------------------------------------------------------- A：自动刷新节奏
log "A 阶段：自动刷新节奏（15 秒一次，共 ${AUTO_MINUTES} 分钟）"
reset_stats
AUTO_ROUNDS=$(( AUTO_MINUTES * 60 / 15 ))
for _ in $(seq 1 "$AUTO_ROUNDS"); do
  summary_once
  sleep 15
done
sleep 1
AUTO_CALLS="$(capacity_calls)"

# ---------------------------------------------------------------- B：人工点击节奏
log "B 阶段：人工点击节奏（30 秒一次，共 ${BASELINE_MINUTES} 分钟）"
reset_stats
BASE_ROUNDS=$(( BASELINE_MINUTES * 60 / 30 ))
for _ in $(seq 1 "$BASE_ROUNDS"); do
  summary_once
  sleep 30
done
sleep 1
BASE_CALLS="$(capacity_calls)"

# ---------------------------------------------------------------- C：三个标签页并发
log "C 阶段：3 个标签页同时自动刷新（15 秒一次，共 ${CONCURRENT_MINUTES} 分钟）"
reset_stats
CONC_ROUNDS=$(( CONCURRENT_MINUTES * 60 / 15 ))
for _ in $(seq 1 "$CONC_ROUNDS"); do
  # 必须显式收集 PID 再 wait：`wait` 不带参数会等**本 shell 所有**后台作业，
  # 而 stub 服务也是用 `&` 起的——那样会永久阻塞（第一次冒烟就卡在这里）。
  p1=; p2=; p3=
  summary_once & p1=$!
  summary_once & p2=$!
  summary_once & p3=$!
  wait "$p1" "$p2" "$p3"
  sleep 15
done
sleep 1
CONC_CALLS="$(capacity_calls)"

# ---------------------------------------------------------------- D：三个标签页错开（真实情况）
#
# C 阶段三个请求是**同时**发出的，3 秒缓存会把它们合并成一次 Flink 查询——这是最好情况。
# 真实浏览器的刷新有 ±15% 抖动，三个标签页几乎不会同相位；错开之后缓存基本不命中，
# 成本就是线性的。这一阶段用三个错开 5 秒的"标签页循环"还原那个最坏情况。
log "D 阶段：3 个标签页错开 5 秒（15 秒一次，共 ${STAGGERED_MINUTES} 分钟）"
reset_stats

# 每个"标签页"就是一个独立循环：先等偏移，再每 15 秒拉一次
tab_loop() {
  local offset="$1" elapsed="$1"
  sleep "$offset"
  while [ "$elapsed" -lt $(( STAGGERED_MINUTES * 60 )) ]; do
    summary_once
    elapsed=$(( elapsed + 15 ))
    [ "$elapsed" -lt $(( STAGGERED_MINUTES * 60 )) ] && sleep 15
  done
}
tab_loop 0 & T1=$!
tab_loop 5 & T2=$!
tab_loop 10 & T3=$!
# 只等这三个循环：裸 `wait` 会连 stub 服务一起等（永久阻塞，已踩过两次）
wait "$T1" "$T2" "$T3"
sleep 1
STG_CALLS="$(capacity_calls)"
STG_MINUTES="$STAGGERED_MINUTES"

# ---------------------------------------------------------------- 汇总
python - "$AUTO_CALLS" "$AUTO_ROUNDS" "$BASE_CALLS" "$BASE_ROUNDS" "$CONC_CALLS" "$CONC_ROUNDS" "$STG_CALLS" "$STG_MINUTES" <<'PY'
import json, sys
(auto_calls, auto_rounds, base_calls, base_rounds,
 conc_calls, conc_rounds, stg_calls, stg_minutes) = map(int, sys.argv[1:9])

def rate(calls, rounds, interval_s):
    minutes = rounds * interval_s / 60
    return calls / minutes if minutes else 0.0

# 每分钟容量查询次数（这才是可比的量：间隔不同，绝对条数不可比）
auto_rate = rate(auto_calls, auto_rounds, 15)
base_rate = rate(base_calls, base_rounds, 30)
conc_rate = rate(conc_calls, conc_rounds, 15)
# D 是三个错开的标签页并行跑了 stg_minutes 分钟：直接按分钟数折算
stg_rate = (stg_calls / stg_minutes) if stg_minutes else 0.0
ratio = (auto_rate / base_rate) if base_rate else float("inf")

print(json.dumps({
    "A_自动刷新_15s": {"rounds": auto_rounds, "capacityCalls": auto_calls,
                     "callsPerRequest": round(auto_calls / auto_rounds, 2) if auto_rounds else 0,
                     "callsPerMinute": round(auto_rate, 2)},
    "B_人工点击_30s": {"rounds": base_rounds, "capacityCalls": base_calls,
                     "callsPerRequest": round(base_calls / base_rounds, 2) if base_rounds else 0,
                     "callsPerMinute": round(base_rate, 2)},
    "C_三标签页_同相位": {"rounds": conc_rounds, "capacityCalls": conc_calls,
                     "callsPerRequest": round(conc_calls / conc_rounds, 2) if conc_rounds else 0,
                     "callsPerMinute": round(conc_rate, 2)},
    "D_三标签页_错开5s": {"minutes": stg_minutes, "capacityCalls": stg_calls,
                     "callsPerMinute": round(stg_rate, 2)},
    "R7_比值_自动除人工": round(ratio, 2),
    "R7_判定_不超过3倍": ratio <= 3.0,
    "多标签页_错开时相对人工的倍数": round(stg_rate / base_rate, 2) if base_rate else None,
    "说明": "容量查询 = GET /overview + GET /taskmanagers；状态采集按路径过滤",
}, ensure_ascii=False, indent=2))
PY
