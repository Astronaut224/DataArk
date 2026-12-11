#!/usr/bin/env bash
# JM/TM Metaspace 与类加载器基线测量（**有界**：默认 3 轮，最多 5 轮）。
#
# 目的：回答"反复提交/取消作业后，Metaspace 与已加载类数是否持续增长"
# ——而不是先加大 Metaspace 或定期重启把问题盖住。
#
# 用法：E2E_MS_ROUNDS=3 bash tests/etl-p2-engine/metaspace-baseline.sh
set -uo pipefail
ROUNDS="${E2E_MS_ROUNDS:-3}"
[[ "$ROUNDS" -gt 5 ]] && ROUNDS=5
PLATFORM="${PLATFORM:-$(docker ps --format '{{.Names}}' | grep 'dataark-server' | head -1)}"
JID=""
flink(){ docker exec "$PLATFORM" curl -s "$@"; }
metric(){ # metric <scope:jm|tm> <name>
  local scope="$1" name="$2"
  if [[ "$scope" == "jm" ]]; then
    flink "http://flink-jobmanager:8081/jobmanager/metrics?get=${name}" \
      | python3 -c 'import sys,json;d=json.load(sys.stdin);print(d[0]["value"] if d else "")' 2>/dev/null
  else
    local tm
    tm=$(flink "http://flink-jobmanager:8081/taskmanagers" \
      | python3 -c 'import sys,json;print(json.load(sys.stdin)["taskmanagers"][0]["id"])' 2>/dev/null)
    flink "http://flink-jobmanager:8081/taskmanagers/${tm}/metrics?get=${name}" \
      | python3 -c 'import sys,json;d=json.load(sys.stdin);print(d[0]["value"] if d else "")' 2>/dev/null
  fi
}
snap(){ # snap <label>
  local label="$1"
  local jm_used tm_used jm_loaded tm_loaded jm_unloaded tm_unloaded jm_max tm_max
  jm_used=$(metric jm Status.JVM.Memory.Metaspace.Used); tm_used=$(metric tm Status.JVM.Memory.Metaspace.Used)
  jm_loaded=$(metric jm Status.JVM.ClassLoader.ClassesLoaded); tm_loaded=$(metric tm Status.JVM.ClassLoader.ClassesLoaded)
  jm_unloaded=$(metric jm Status.JVM.ClassLoader.ClassesUnloaded); tm_unloaded=$(metric tm Status.JVM.ClassLoader.ClassesUnloaded)
  jm_max=$(metric jm Status.JVM.Memory.Metaspace.Max); tm_max=$(metric tm Status.JVM.Memory.Metaspace.Max)
  printf '  %-22s JM: %6.1f MB / loaded %-6s unloaded %-5s (max %s)   TM: %6.1f MB / loaded %-6s unloaded %-5s (max %s)\n' \
    "$label" \
    "$(python3 -c "print((${jm_used:-0})/1048576)")" "${jm_loaded:--}" "${jm_unloaded:--}" "${jm_max:--}" \
    "$(python3 -c "print((${tm_used:-0})/1048576)")" "${tm_loaded:--}" "${tm_unloaded:--}" "${tm_max:--}"
}
jobs_active(){ flink "http://flink-jobmanager:8081/jobs/overview" \
  | python3 -c 'import sys,json;d=json.load(sys.stdin);print(sum(1 for j in d["jobs"] if j["state"] not in ("FINISHED","CANCELED","FAILED")))' 2>/dev/null; }

echo "== JM/TM Metaspace 基线测量（$ROUNDS 轮提交+取消）=="
snap "baseline"
for i in $(seq 1 "$ROUNDS"); do
  echo "  -- 第 $i 轮：提交一个真实作业"
  # 用已有渲染产物拼最小作业；提交后立刻取消，制造"类加载器已创建→作业终止"
  YAML="${E2E_MS_YAML:-$(docker exec "$PLATFORM" sh -c 'ls /tmp/p2*.yaml 2>/dev/null | head -1')}"
  if [[ -z "$YAML" ]]; then
    echo "     没有可用的 YAML：用 E2E_MS_YAML=/tmp/xxx.yaml 指定，或先跑 run-incremental.sh"
    break
  fi
  OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh "$YAML" --flink-home /opt/flink -t remote \
    -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
    -Dexecution.checkpointing.interval=30s \
    -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
    -Dstate.savepoints.dir=file:///data/dataark/savepoints \
    --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1)
  JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
  echo "     jobId=${JID:-提交失败}"
  sleep 8
  if [[ -n "$JID" ]]; then
    flink -X PATCH "http://flink-jobmanager:8081/jobs/$JID?mode=cancel" >/dev/null 2>&1
    for i2 in $(seq 1 20); do
      st=$(flink "http://flink-jobmanager:8081/jobs/$JID" | python3 -c 'import sys,json;print(json.load(sys.stdin)["state"])' 2>/dev/null)
      [[ "$st" == "CANCELED" || "$st" == "FINISHED" ]] && break; sleep 3
    done
  fi
  sleep 10
  snap "after round $i"
done
echo
echo "== 判读 =="
echo "  * 每轮增量若远小于 1 MB 且 loaded/unloaded 同步变化 => 无持续泄漏"
echo "  * 若 loaded 单调上升且 unloaded 不涨 => 类加载器未释放（真泄漏）"
echo "  * 结论必须由本脚本输出判定，不预设"
