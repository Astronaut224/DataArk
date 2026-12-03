#!/usr/bin/env bash
#
# B34：在**共享**测试机上按低影响模式跑 500 万行压测。
#
# 为什么要有这个脚本，而不是直接 `bash tests/perf/run.sh 5000000`：
#   目标机是共享测试机（单 BE / swap=0 / 31 个在用容器 / 51 个 Doris 业务库）。
#   直接跑会：① 批次大 → Stream Load 尖峰；② 没有主机级监控 → 拖垮别人也不知道。
#   这个入口把「低影响档 + 主机看门狗」绑在一起，避免下次又靠人肉记忆。
#
# 它做的事：
#   1. 打开低影响档（容器/JVM 内存上限、nice、小批次、多分片）；
#   2. 起看门狗：SSH 采样目标机 load 与可用内存，超阈值就杀平台进程并中止；
#   3. 跑 tests/perf/run.sh（造数 → 建 Doris 表 → 起平台 → 并发/单任务补数 → 核对 → 清理）；
#   4. 收尾：停看门狗、打印采样摘要与被中止与否。
#
# 凭据一律从环境变量读，不入仓库：
#   DORIS_HOST / DORIS_PWD（必需，DORIS_PORT/USER 可选）
#   TARGET_HOST / TARGET_PWD（必需，看门狗用；TARGET_USER 默认 root）
#
# 用法：
#   TARGET_HOST=<server-ip> TARGET_PWD=*** DORIS_HOST=<server-ip> DORIS_PWD=*** \
#     bash tests/perf/run-on-shared-host.sh [行数]
#
# 退出码：0 正常跑完；2 缺少凭据/前置条件；3 被看门狗中止；其它 = run.sh 的退出码。
set -uo pipefail
export PYTHONUTF8=1 PYTHONIOENCODING=utf-8

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)" || exit 2
ROWS="${1:-${PERF_ROWS:-5000000}}"
WORK="$ROOT_DIR/tests/perf/.work"
# 状态必须放在 WORK **之外**：run.sh 结束时会 rm -rf 自己的 WORK，
# 而看门狗还在往里写 CSV/标记，删不掉会报 "Device or resource busy"（实测踩过）。
STATE="${PERF_STATE_DIR:-$ROOT_DIR/tests/perf/.work-state}"

: "${DORIS_HOST:?需要 DORIS_HOST}"
: "${DORIS_PWD:?需要 DORIS_PWD}"

# 两种形态：
#   WATCHDOG_LOCAL=1：压测**就在目标机上跑**，看门狗直接读本机 /proc（推荐；无 SSH 依赖）
#   否则：压测在本机、目标机是远程机器，看门狗走 SSH
WATCHDOG_LOCAL="${WATCHDOG_LOCAL:-0}"
if [[ "$WATCHDOG_LOCAL" != "1" ]]; then
  : "${TARGET_HOST:?需要 TARGET_HOST（或设 WATCHDOG_LOCAL=1）}"
  : "${TARGET_PWD:?需要 TARGET_PWD}"
fi

# 低影响档的默认参数（可用同一批环境变量覆盖）
export PERF_LOW_IMPACT="${PERF_LOW_IMPACT:-1}"
export PERF_BATCH="${PERF_BATCH:-2000}"     # 小批次：单次 Stream Load 更小，尖峰更低
export PERF_SHARDS="${PERF_SHARDS:-16}"     # 多分片：写入更平滑

# 看门狗阈值：**相对基线**判定（目标机本来就忙，绝对阈值会误杀）
WATCH_INTERVAL="${WATCH_INTERVAL:-25}"
WATCH_LOAD_DELTA="${WATCH_LOAD_DELTA:-6}"   # load1 超过 基线+6 连续两次 → 中止
WATCH_MEM_FLOOR_MB="${WATCH_MEM_FLOOR_MB:-6144}"
# 绝对上限（>0 生效）：机器本来就忙时，"基线+余量"可能随基线漂移，
# 再加一道硬闸防止一起被拖进雪崩。
WATCH_LOAD_CEILING="${WATCH_LOAD_CEILING:-0}"

mkdir -p "$STATE"
PIDFILE="$WORK/platform.pid"
CSV="$STATE/watchdog.csv"
ABORT="$STATE/aborted.flag"
STOP="$STATE/stop.flag"
WATCH_LOG="$STATE/watchdog.log"
rm -f "$ABORT" "$STOP"

log() { printf '\n\033[1;36m[b34] %s\033[0m\n' "$*"; }

# Windows 上 python 收到 MSYS 的 /d/... 会解析成 D:\d\...（实测踩过），统一转一次
to_native() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }

log "低影响档：batch=$PERF_BATCH shards=$PERF_SHARDS；行数=$ROWS"
if [[ "$WATCHDOG_LOCAL" == "1" ]]; then
  log "看门狗：本机 /proc 每 ${WATCH_INTERVAL}s 采样，load 超过基线+$WATCH_LOAD_DELTA（硬上限 ${WATCH_LOAD_CEILING:-关}）或内存低于 ${WATCH_MEM_FLOOR_MB}MB 即中止"
else
  log "看门狗：$TARGET_HOST 每 ${WATCH_INTERVAL}s 采样，load 超过基线+$WATCH_LOAD_DELTA 或内存低于 ${WATCH_MEM_FLOOR_MB}MB 即中止"
fi

# 目标机 python 可能是 2.7（Ubuntu 18.04 的 `python`），看门狗需要 python3
PY3="$(command -v python3 || command -v python)"

WATCH_TARGET_ARGS=()
if [[ "$WATCHDOG_LOCAL" == "1" ]]; then
  WATCH_TARGET_ARGS+=(--local)
else
  WATCH_TARGET_ARGS+=(--host "$TARGET_HOST" --user "${TARGET_USER:-root}")
fi

"$PY3" "$(to_native "$ROOT_DIR/tests/perf/watchdog.py")" \
  "${WATCH_TARGET_ARGS[@]}" \
  --interval "$WATCH_INTERVAL" \
  --load-delta "$WATCH_LOAD_DELTA" \
  --load-ceiling "$WATCH_LOAD_CEILING" \
  --mem-floor-mb "$WATCH_MEM_FLOOR_MB" \
  --pidfile "$(to_native "$PIDFILE")" --csv "$(to_native "$CSV")" \
  --abort-file "$(to_native "$ABORT")" --stop-file "$(to_native "$STOP")" \
  > "$WATCH_LOG" 2>&1 &
WATCH_PID=$!

sleep 2
log "开始压测（$ROWS 行）"
bash "$ROOT_DIR/tests/perf/run.sh" "$ROWS"
RUN_RC=$?

# 收尾：通知看门狗退出，并等它把 CSV 落盘
touch "$STOP"
for _ in $(seq 1 20); do
  kill -0 "$WATCH_PID" 2>/dev/null || break
  sleep 1
done
kill "$WATCH_PID" 2>/dev/null || true

log "看门狗采样摘要"
tail -12 "$WATCH_LOG" 2>/dev/null || true

if [[ -f "$ABORT" ]]; then
  log "压测被看门狗中止（原因：$(cat "$ABORT")）"
  echo "[b34] 采样明细：$CSV" >&2
  exit 3
fi

log "完成（run.sh 退出码 $RUN_RC）；采样明细 $CSV"
exit "$RUN_RC"
