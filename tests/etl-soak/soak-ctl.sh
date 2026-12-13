#!/usr/bin/env bash
# 可独立执行的长稳测试器（压缩版验收 §六）。
#
# 设计目标（逐条对应授权要求）：
#   1. **不依赖 Agent 会话**：纯 shell + python 采样器，用 nohup 起、文件锁防重入；
#   2. **独立启动/查看/停止**：`start` / `status` / `stop` 三个子命令；
#   3. **自动采集**：数据一致性、平台/JM/TM 内存、checkpoint 计数、作业状态、容器重启；
#   4. **自动生成报告**：`report` 子命令输出 Markdown + JSON（可贴进验收文档）；
#   5. **异常告警与资源保护**：连续不一致/作业消失/容器重启/内存超过上限比例 → 记账并可选退出；
#   6. **记录实际测试时间与中断情况**：每轮写 ts，报告里算出"有效连续时长"（中断会断开）；
#   7. **可补齐 24h/72h**：`start --hours 72`；中断后重跑不会把时长累加成"连续通过"。
#
# 用法（在仓库根目录）：
#   bash tests/etl-soak/soak-ctl.sh start --hours 24 [--interval 300]
#   bash tests/etl-soak/soak-ctl.sh status
#   bash tests/etl-soak/soak-ctl.sh stop
#   bash tests/etl-soak/soak-ctl.sh report
#
# 产物：.loop/soak/<run-id>/{samples.jsonl,soak.log,meta.json,report.md,report.json}
#       `.loop` 已被 git 忽略，避免把机器本地数据提交进仓库。
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE_DIR="${DATAARK_SOAK_DIR:-$ROOT_DIR/.loop/soak}"
CURRENT="$STATE_DIR/CURRENT"
SAMPLER="$ROOT_DIR/tests/etl-soak/soak-sample.py"

log() { printf '%s\n' "$*"; }
fail() { printf '错误：%s\n' "$*" >&2; exit 1; }

cmd_start() {
  local hours=24 interval=300 label=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --hours) hours="$2"; shift 2 ;;
      --interval) interval="$2"; shift 2 ;;
      --label) label="$2"; shift 2 ;;
      *) fail "未知参数 $1" ;;
    esac
  done
  [[ -f "$SAMPLER" ]] || fail "缺少采样器 $SAMPLER"

  # 防重入：已有运行中的 run 直接拒绝（长稳最怕两个实例写同一份采样）
  if [[ -f "$CURRENT" ]]; then
    local running
    running="$(cat "$CURRENT")"
    if [[ -f "$STATE_DIR/$running/pid" ]] && kill -0 "$(cat "$STATE_DIR/$running/pid")" 2>/dev/null; then
      fail "已有长稳在跑：$running（先 soak-ctl.sh stop）"
    fi
    log "发现上次未清理的 run：$running（进程已不在，按中断处理）"
  fi

  local run_id
  run_id="soak-$(date +%Y%m%d-%H%M%S)"
  local dir="$STATE_DIR/$run_id"
  mkdir -p "$dir"
  printf '%s\n' "$run_id" > "$CURRENT"

  nohup python3 "$SAMPLER" --out-dir "$dir" --hours "$hours" --interval "$interval" \
        --label "${label:-$run_id}" > "$dir/soak.log" 2>&1 &
  printf '%s\n' "$!" > "$dir/pid"

  cat > "$dir/meta.json" <<EOF
{
  "runId": "$run_id",
  "startedAt": "$(date -Iseconds)",
  "plannedHours": $hours,
  "intervalSeconds": $interval,
  "label": "${label:-$run_id}",
  "commit": "$(git -C "$ROOT_DIR" rev-parse HEAD 2>/dev/null || echo unknown)",
  "host": "$(hostname)",
  "note": "中断后重新执行不会把时长累加为连续运行；报告用 effectiveContinuousHours 表示最长连续段"
}
EOF
  log "已启动：$run_id（计划 ${hours}h，采样间隔 ${interval}s）"
  log "目录：$dir"
  log "查看：bash tests/etl-soak/soak-ctl.sh status"
}

cmd_status() {
  [[ -f "$CURRENT" ]] || { log "没有正在跑的长稳（$CURRENT 不存在）"; return 0; }
  local run_id dir
  run_id="$(cat "$CURRENT")"
  dir="$STATE_DIR/$run_id"
  [[ -d "$dir" ]] || fail "CURRENT 指向的目录不存在：$dir"
  local alive="否"
  if [[ -f "$dir/pid" ]] && kill -0 "$(cat "$dir/pid")" 2>/dev/null; then alive="是"; fi
  local samples=0
  [[ -f "$dir/samples.jsonl" ]] && samples="$(wc -l < "$dir/samples.jsonl" | tr -d ' ')"
  log "run: $run_id"
  log "进程存活: $alive"
  log "已采样: $samples 条"
  log "目录: $dir"
  [[ -f "$dir/samples.jsonl" ]] && tail -n 1 "$dir/samples.jsonl"
}

cmd_stop() {
  [[ -f "$CURRENT" ]] || { log "没有正在跑的长稳"; return 0; }
  local run_id dir
  run_id="$(cat "$CURRENT")"
  dir="$STATE_DIR/$run_id"
  if [[ -f "$dir/pid" ]]; then
    local pid; pid="$(cat "$dir/pid")"
    if kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      for _ in $(seq 1 30); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
      kill -0 "$pid" 2>/dev/null && kill -KILL "$pid" 2>/dev/null || true
      log "已停止：$run_id（中断已记录，时长不累加）"
    else
      log "$run_id 的进程已不在（按中断处理）"
    fi
  fi
  printf '%s\n' "$(date -Iseconds)" > "$dir/stopped-at.txt"
  rm -f "$CURRENT"
}

cmd_report() {
  [[ -f "$CURRENT" ]] && local run_id; run_id="$(cat "$CURRENT" 2>/dev/null || true)"
  if [[ -z "${run_id:-}" ]]; then
    run_id="$(ls -1 "$STATE_DIR" 2>/dev/null | grep '^soak-' | sort | tail -1 || true)"
  fi
  [[ -n "${run_id:-}" ]] || fail "找不到任何 run"
  local dir="$STATE_DIR/$run_id"
  [[ -d "$dir" ]] || fail "目录不存在：$dir"
  python3 "$ROOT_DIR/tests/etl-soak/soak-report.py" --dir "$dir"
}

case "${1:-}" in
  start) shift; cmd_start "$@" ;;
  status) cmd_status ;;
  stop) cmd_stop ;;
  report) cmd_report ;;
  *) cat <<'USAGE'
用法：
  bash tests/etl-soak/soak-ctl.sh start --hours 24 [--interval 300] [--label 说明]
  bash tests/etl-soak/soak-ctl.sh status
  bash tests/etl-soak/soak-ctl.sh stop
  bash tests/etl-soak/soak-ctl.sh report
USAGE
     exit 2 ;;
esac
