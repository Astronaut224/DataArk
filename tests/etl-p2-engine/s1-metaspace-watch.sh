#!/usr/bin/env bash
# S1 Metaspace 观测采样（**只读**：本脚本不提交、不取消、不重启任何作业）。
#
# 目的：落实 docs/ETL-HANDOFF.md §7 待办⑦——每次采样都记录「进程标识 / 是否重启」，
# 避免把重启前后的数据当成同一进程连续增长（上次正是踩了这个坑：JM restarts 4→5）。
#
# 输出：一行 CSV（追加到 $S1_OUT），列顺序见 docs/S1-METASPACE-ANALYSIS.md §5.4。
# 不改任何生产配置，不引入依赖；解析用宿主机 python3（与 metaspace-baseline.sh 的用法一致）。
#
# 用法：
#   S1_PHASE=before S1_KIND=plain S1_ROUND=1 bash tests/etl-p2-engine/s1-metaspace-watch.sh "before-A1"
#   S1_PHASE=cancel S1_KIND=plain S1_ROUND=1 S1_JOB_ID=<jobid> bash ... "after-A1"
#   # 由运维在提交/取消前后各调用一次即可，不需要跑作业的脚本配合
#
# 环境变量：
#   S1_OUT         CSV 路径（默认 /tmp/s1-metaspace.csv）
#   S1_JM          Flink REST（默认 http://flink-jobmanager:8081，容器内可见地址）
#   PLATFORM       平台容器名（默认自动找 dataark-server）
#   S1_JM_CONTAINER / S1_TM_CONTAINER  Flink 容器名（用于 docker inspect 取进程标识，可留空）
set -uo pipefail

LABEL="${1:-snapshot}"
PHASE="${S1_PHASE:-manual}"
KIND="${S1_KIND:-unknown}"
ROUND="${S1_ROUND:-0}"
JOB_ID="${S1_JOB_ID:-}"
OUT="${S1_OUT:-/tmp/s1-metaspace.csv}"
STATE="${OUT%.csv}.state"
JM="${S1_JM:-http://flink-jobmanager:8081}"
PLATFORM="${PLATFORM-$(docker ps --format '{{.Names}}' 2>/dev/null | grep 'dataark-server' | head -1)}"
JM_C="${S1_JM_CONTAINER-$(docker ps --format '{{.Names}}' 2>/dev/null | grep -E 'flink.*(jm|jobmanager)' | head -1)}"
TM_C="${S1_TM_CONTAINER-$(docker ps --format '{{.Names}}' 2>/dev/null | grep -E 'flink.*taskmanager' | head -1)}"

PY="$(command -v python3 || command -v python || true)"
if [[ -z "$PY" ]]; then
  echo "需要 python3/python 解析 JSON（宿主机）" >&2
  exit 2
fi

# 统一取数：容器内 curl（loop 网络的 DNS 只有容器内可解析）；平台容器不存在时退回本机 curl
fetch() {
  if [[ -n "$PLATFORM" ]]; then
    docker exec "$PLATFORM" curl -s "$1" 2>/dev/null
  else
    curl -s --max-time 5 "$1" 2>/dev/null
  fi
}

# 6 个关键指标 → "used,committed,max,loaded,unloaded,gc_count"
key_metrics() {
  fetch "$1?get=Status.JVM.Memory.Metaspace.Used,Status.JVM.Memory.Metaspace.Committed,Status.JVM.Memory.Metaspace.Max,Status.JVM.ClassLoader.ClassesLoaded,Status.JVM.ClassLoader.ClassesUnloaded" \
    | "$PY" -c '
import sys, json
try:
    data = json.load(sys.stdin)
    d = {m["id"]: m["value"] for m in data}
except Exception:
    print("NA,NA,NA,NA,NA,NA"); raise SystemExit
keys = ["Status.JVM.Memory.Metaspace.Used", "Status.JVM.Memory.Metaspace.Committed",
        "Status.JVM.Memory.Metaspace.Max", "Status.JVM.ClassLoader.ClassesLoaded",
        "Status.JVM.ClassLoader.ClassesUnloaded"]
print(",".join(str(d.get(k, "NA")) for k in keys) + ",NA")' 2>/dev/null
}

# GC 次数合计（指标名随收集器变化，先取全量列表再按前缀求和）
gc_total() {
  fetch "$1/metrics" \
    | "$PY" -c '
import sys, json
try:
    data = json.load(sys.stdin)
except Exception:
    print("NA"); raise SystemExit
total = 0; seen = False
for m in data:
    k = m.get("id", "")
    if k.startswith("Status.JVM.GarbageCollector.") and k.endswith(".Count"):
        try:
            total += int(float(m["value"])); seen = True
        except Exception:
            pass
print(total if seen else "NA")' 2>/dev/null
}

# 进程标识：容器启动时间与重启次数（拿不到就写 NA，不猜）
container_id() {
  local name="$1"
  [[ -z "$name" ]] && { echo "NA|NA"; return; }
  local raw
  raw="$(docker inspect -f '{{.State.StartedAt}}|{{.RestartCount}}' "$name" 2>/dev/null)"
  [[ -z "$raw" ]] && raw="NA|NA"
  printf '%s' "$raw"
}

JM_ID="$(container_id "$JM_C")"; JM_STARTED="${JM_ID%%|*}"; JM_RESTARTS="${JM_ID##*|}"
TM_ID="$(container_id "$TM_C")"; TM_STARTED="${TM_ID%%|*}"; TM_RESTARTS="${TM_ID##*|}"

JM_ROW="$(key_metrics "$JM/jobmanager/metrics")"
TM_ID_NET="$(fetch "$JM/taskmanagers" | "$PY" -c 'import sys,json
try: print(json.load(sys.stdin)["taskmanagers"][0]["id"])
except Exception: print("")' 2>/dev/null)"
if [[ -n "$TM_ID_NET" ]]; then
  TM_ROW="$(key_metrics "$JM/taskmanagers/$TM_ID_NET/metrics")"
else
  TM_ROW="NA,NA,NA,NA,NA,NA"
fi
JM_GC="$(gc_total "$JM/jobmanager")"
if [[ -n "$TM_ID_NET" ]]; then TM_GC="$(gc_total "$JM/taskmanagers/$TM_ID_NET")"; else TM_GC="NA"; fi

IFS=',' read -r JM_USED JM_COMMITTED JM_MAX JM_LOADED JM_UNLOADED _ <<<"$JM_ROW"
IFS=',' read -r TM_USED TM_COMMITTED TM_MAX TM_LOADED TM_UNLOADED _ <<<"$TM_ROW"

# ---- 重启识别 + 分段：单调计数器变小、启动时间变化、重启次数增加，任一成立即开新段 ----
SEG=1; PREV_SEG=""; PREV_STARTED=""; PREV_RESTARTS=""; PREV_JML=""; PREV_TML=""
if [[ -f "$STATE" ]]; then
  IFS='|' read -r PREV_SEG PREV_STARTED PREV_RESTARTS PREV_JML PREV_TML <"$STATE"
  [[ -n "$PREV_SEG" ]] && SEG="$PREV_SEG"
fi

is_num() { [[ "$1" =~ ^[0-9]+$ ]]; }

RESTART="no"
if [[ -n "$PREV_SEG" ]]; then
  [[ -n "$JM_STARTED" && "$JM_STARTED" != "NA" && "$PREV_STARTED" != "NA" && "$JM_STARTED" != "$PREV_STARTED" ]] && RESTART="yes"
  is_num "$JM_RESTARTS" && is_num "$PREV_RESTARTS" && (( JM_RESTARTS > PREV_RESTARTS )) && RESTART="yes"
  is_num "$JM_LOADED" && is_num "$PREV_JML" && (( JM_LOADED < PREV_JML )) && RESTART="yes"
  is_num "$TM_LOADED" && is_num "$PREV_TML" && (( TM_LOADED < PREV_TML )) && RESTART="yes"
fi
if [[ "$RESTART" == "yes" ]]; then
  SEG=$(( ${SEG:-1} + 1 ))
  echo "[WARN] 检测到进程重启（JM started ${PREV_STARTED:-?} → ${JM_STARTED:-?}，restarts ${PREV_RESTARTS:-?} → ${JM_RESTARTS:-?}，" \
       "loaded ${PREV_JML:-?} → ${JM_LOADED:-?}）：开启新 segment=$SEG，**不要**与上一段合算增量" >&2
fi

printf '%s|%s|%s|%s|%s\n' "$SEG" "$JM_STARTED" "$JM_RESTARTS" "$JM_LOADED" "$TM_LOADED" >"$STATE"

if [[ ! -f "$OUT" ]]; then
  printf '%s\n' "ts_iso,label,segment,restart,phase,kind,round,job_id,jm_meta_used,jm_meta_committed,jm_meta_max,jm_loaded,jm_unloaded,tm_meta_used,tm_meta_committed,tm_meta_max,tm_loaded,tm_unloaded,jm_gc_count,tm_gc_count,jm_started_at,jm_restarts,tm_started_at,tm_restarts" >"$OUT"
fi

TS="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
  "$TS" "$LABEL" "$SEG" "$RESTART" "$PHASE" "$KIND" "$ROUND" "${JOB_ID:-NA}" \
  "$JM_USED" "$JM_COMMITTED" "$JM_MAX" "$JM_LOADED" "$JM_UNLOADED" \
  "$TM_USED" "$TM_COMMITTED" "$TM_MAX" "$TM_LOADED" "$TM_UNLOADED" \
  "$JM_GC" "$TM_GC" "$JM_STARTED" "$JM_RESTARTS" "$TM_STARTED" "$TM_RESTARTS" >>"$OUT"

# 人读摘要（便于 SSH 回传时只看数字）
mb() { case "$1" in ''|NA) printf '   NA' ;; *) "$PY" -c "print('%6.1f' % (float('$1')/1048576))" 2>/dev/null || printf '   NA' ;; esac; }
printf '%-16s seg=%s restart=%s  JM %s MB / loaded %-7s unloaded %-6s gc %-5s   TM %s MB / loaded %-7s unloaded %-6s gc %-5s\n' \
  "$LABEL" "$SEG" "$RESTART" "$(mb "$JM_USED")" "${JM_LOADED:-NA}" "${JM_UNLOADED:-NA}" "${JM_GC:-NA}" \
  "$(mb "$TM_USED")" "${TM_LOADED:-NA}" "${TM_UNLOADED:-NA}" "${TM_GC:-NA}"
echo "  → 已追加到 $OUT（增量只在同一 segment 内计算）"
