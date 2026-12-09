#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 无缝升级脚本
# =============================================================================
# 做的事（顺序很重要，不能颠倒）：
#   1. 找出所有正在跑的同步作业
#   2. 逐个「优雅停止」并**取回保存点**（此时平台还活着，才能调 Flink REST）
#   3. 导入新镜像
#   4. 重建容器（此时作业已停，不会半途被杀）
#   5. 等平台就绪后，逐个「从保存点恢复」
#
# 为什么必须先停作业再换容器：
#   直接 compose up 重建，正在跑的作业会被 Flink 标记为 FAILED，
#   数据只能靠猜一个 checkpoint 去恢复；而优雅停止会写一个**完整保存点**并告诉我们路径。
#
# 用法（在交付包目录里执行）：
#   bash upgrade.sh --images /path/to/new/dataark-offline-0.2.1-amd64
#   bash upgrade.sh --images ... --dry-run      # 只看计划，不动任何东西
#   bash upgrade.sh --images ... --force        # 有作业取不到保存点时仍然继续（有丢数风险）
#   bash upgrade.sh --rollback                  # 升级失败后回滚到 .env.upgrade-backup
#
# 安全保证：
#   * 任一作业取不到保存点 → 默认**中止**（不换镜像），平台保持原样；
#   * 每一步的进度写入 .upgrade-state，中途被打断后重跑会接着做，不会重复停作业；
#   * 升级前的 .env 备份为 .env.upgrade-backup（主密钥不变，随时可回滚）。
# =============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"

STATE_FILE="$HERE/.upgrade-state"
ENV_BACKUP="$HERE/.env.upgrade-backup"
# 升级会把本目录的 compose.yml 换成新包里的那份（see ③），旧文件留这个备份供回滚
COMPOSE_BACKUP="$HERE/compose.yml.upgrade-backup"
NEW_IMAGES_DIR=""
DRY_RUN=0
FORCE=0
ROLLBACK=0
STOP_TIMEOUT=300          # 单个作业优雅停止最多等多久（秒）
HEALTH_TIMEOUT=180

die()  { echo "[错误] $*" >&2; exit 1; }
log()  { echo "[dataark] $*"; }
warn() { echo "[注意] $*" >&2; }

usage() {
  cat <<'USAGE'
载数方舟（DataArk）无缝升级

用法：
  bash upgrade.sh --images <新交付包目录或 images.tar 路径>
  bash upgrade.sh --images ... --dry-run     只看计划，不改动任何东西
  bash upgrade.sh --images ... --force       取不到保存点时仍然继续（会丢数据）
  bash upgrade.sh --rollback                 回滚到升级前的配置

说明：
  * 升级会「优雅停止 → 换镜像 → 从保存点恢复」，数据不丢；
  * 需要 .env 里配了 DATAARK_ADMIN_PASSWORD 且平台在运行；
  * 进度记在 .upgrade-state，中途失败可修好后重跑。
USAGE
}

while [ $# -gt 0 ]; do
  case "$1" in
    --images)   NEW_IMAGES_DIR="${2:?--images 需要路径}"; shift 2 ;;
    --dry-run)  DRY_RUN=1; shift ;;
    --force)    FORCE=1; shift ;;
    --rollback) ROLLBACK=1; shift ;;
    -h|--help)  usage; exit 0 ;;
    *) die "未知参数：$1（--help 查看用法）" ;;
  esac
done

# ---------------------------------------------------------------- 基础工具
if docker compose version >/dev/null 2>&1; then DC=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then DC=(docker-compose)
else DC=(); fi

[ "${#DC[@]}" -gt 0 ] || die "缺少 docker compose"

env_get() {
  local key="$1"
  { grep -E "^${key}=" .env 2>/dev/null || true; } | head -1 | cut -d= -f2- || true
}

set_env() {
  local k="$1" v="$2"
  if grep -qE "^${k}=" .env; then
    sed -i "s|^${k}=.*|${k}=${v}|" .env
  else
    printf '%s=%s\n' "$k" "$v" >> .env
  fi
}

compose_proj() {
  local proj="$1"; shift
  "${DC[@]}" -p "$proj" --env-file "$HERE/.env" -f "$HERE/compose.yml" "$@"
}

# JSON 取值：优先 jq，其次 python3，都没有就明确失败（不做脆弱的正则解析）
json_ready() {
  command -v jq >/dev/null 2>&1 || command -v python3 >/dev/null 2>&1
}

# 从 stdin 的 JSON 里按表达式取值；expr 形如 "data.token"
json_get() {
  local expr="$1"
  local raw; raw="$(cat)"
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "$raw" | jq -r ".${expr} // empty" 2>/dev/null || true
  elif command -v python3 >/dev/null 2>&1; then
    printf '%s' "$raw" | python3 -c '
import json,sys
expr=sys.argv[1]
try:
    d=json.load(sys.stdin)
except Exception:
    sys.exit(0)
cur=d
for part in expr.split("."):
    if isinstance(cur,dict):
        cur=cur.get(part)
    else:
        cur=None; break
if cur is None:
    sys.exit(0)
print(cur if not isinstance(cur,bool) else str(cur).lower())
' "$expr" 2>/dev/null || true
  fi
}

# 把 JSON 数组转成逐行输出（每行一个对象序列化），供 while read 使用。
# 兼容两种输入：直接是数组，或平台统一信封 {code,message,data:[...]}。
# 少了这一步就会出现"接口明明有 RUNNING 作业，脚本却认为 0 个"（实测踩过）。
json_each() {
  local raw; raw="$(cat)"
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "$raw" | jq -c 'if type=="array" then .[] else (.data // [])[] end' 2>/dev/null || true
  elif command -v python3 >/dev/null 2>&1; then
    printf '%s' "$raw" | python3 -c '
import json,sys
try:
    d=json.load(sys.stdin)
except Exception:
    sys.exit(0)
if isinstance(d,dict):
    d=d.get("data")
if not isinstance(d,list):
    sys.exit(0)
for item in d:
    print(json.dumps(item,ensure_ascii=False))
' 2>/dev/null || true
  fi
}

# ---------------------------------------------------------------- HTTP
API=""
TOKEN=""

api_init() {
  local port; port="$(env_get DATAARK_COMPOSE_SERVER_PORT)"
  API="http://127.0.0.1:${port:-8081}/api/v1"
  local pw; pw="$(env_get DATAARK_ADMIN_PASSWORD)"
  [ -n "$pw" ] || die ".env 里没有 DATAARK_ADMIN_PASSWORD，无法调用平台接口。
   如果密码被手工改过，请先把新密码写进 .env 再执行升级。"

  local body
  body="$(curl -fsS -X POST "$API/auth/login" -H 'Content-Type: application/json' \
      -d "{\"username\":\"admin\",\"password\":\"$pw\"}" 2>/dev/null || true)"
  [ -n "$body" ] || die "无法登录平台（$API）。请确认平台在运行：bash install.sh --status"
  TOKEN="$(printf '%s' "$body" | json_get data.token)"
  [ -n "$TOKEN" ] || die "登录失败：用户名或密码不对（检查 .env 的 DATAARK_ADMIN_PASSWORD）"
}

api() {
  local method="$1" path="$2" data="${3:-}"
  if [ -n "$data" ]; then
    curl -sS -X "$method" "$API$path" -H "Authorization: Bearer $TOKEN" \
      -H 'Content-Type: application/json' -d "$data" || true
  else
    curl -sS -X "$method" "$API$path" -H "Authorization: Bearer $TOKEN" || true
  fi
}

# ---------------------------------------------------------------- 状态文件
# 每行：taskId<TAB>runId<TAB>savepointPath<TAB>phase
# phase: saved（已拿到保存点）/ failed（没拿到）/ resumed（已恢复）
#
# 为什么不能"开始时清空"：如果升级在「换镜像」那一步挂了（磁盘满、镜像损坏），
# 作业已经停了、保存点也拿到了；下次重跑若把状态清掉，就再也找不到那个保存点，
# 只能人工去猜——那是最坏的结果。所以状态是**跨次保留**的，成功跑完才归档。

# 某个任务是否已有记录
state_has() {
  [ -f "$STATE_FILE" ] && grep -qE "^$1	" "$STATE_FILE" 2>/dev/null
}

state_add() {
  local task="$1" run="$2" sp="$3" phase="$4"
  state_has "$task" || printf '%s\t%s\t%s\t%s\n' "$task" "$run" "${sp:--}" "$phase" >> "$STATE_FILE"
}

# 把某任务改写成指定阶段（幂等，不产生重复行）
state_set_phase() {
  local task="$1" phase="$2" tmp="$STATE_FILE.tmp"
  awk -F'\t' -v OFS='\t' -v t="$task" -v ph="$phase" \
    '{ if ($1==t) $4=ph; print }' "$STATE_FILE" > "$tmp" 2>/dev/null && mv "$tmp" "$STATE_FILE"
}

# 尚未恢复的任务
state_pending() {
  [ -f "$STATE_FILE" ] || return 0
  awk -F'\t' '$4 != "resumed"' "$STATE_FILE" 2>/dev/null || true
}

state_done_all() {
  [ -f "$STATE_FILE" ] || return 0
  [ -z "$(state_pending)" ]
}

# ---------------------------------------------------------------- 1) 找出运行中的作业
collect_runs() {
  local raw
  raw="$(api GET /runs/active)"
  printf '%s' "$raw" | json_each | while IFS= read -r obj; do
    local st task run job
    st="$(printf '%s' "$obj" | json_get status)"
    # 只处理真正占着 Flink 作业的运行；QUEUED/SUBMITTING 由队列自己收敛
    [ "$st" = "RUNNING" ] || continue
    task="$(printf '%s' "$obj" | json_get taskId)"
    run="$(printf '%s' "$obj" | json_get id)"
    job="$(printf '%s' "$obj" | json_get jobId)"
    printf '%s\t%s\t%s\t%s\n' "$task" "$run" "$job" "$st"
  done
}

# ---------------------------------------------------------------- 2) 优雅停止
stop_one() {
  local task="$1" run="$2" job="$3"
  log "  停止作业 $job（run ${run:0:18}…）"

  local resp
  resp="$(api POST "/runs/$run/stop" '{}')"
  local st msg sp
  st="$(printf '%s' "$resp" | json_get data.status)"
  msg="$(printf '%s' "$resp" | json_get data.message)"
  sp="$(printf '%s' "$resp" | json_get data.savepointPath)"
  log "    平台返回: $st${sp:+，保存点 $sp}"

  # 轮询到终态，期间拿保存点
  local waited=0
  while [ "$waited" -lt "$STOP_TIMEOUT" ]; do
    local r; r="$(api POST "/runs/$run/refresh" '{}')"
    st="$(printf '%s' "$r" | json_get data.status)"
    local p; p="$(printf '%s' "$r" | json_get data.savepointPath)"
    [ -n "$p" ] && sp="$p"
    case "$st" in
      STOPPED|FINISHED|CANCELED) log "    已停止（$st）"; break ;;
      FAILED) warn "    作业收敛为 FAILED：$(printf '%s' "$r" | json_get data.message | cut -c1-160)"; break ;;
    esac
    sleep 5; waited=$((waited + 5))
  done

  if [ -n "$sp" ] && [ "$sp" != "null" ]; then
    state_add "$task" "$run" "$sp" saved
    log "    保存点：$sp"
    return 0
  fi
  state_add "$task" "$run" "-" failed
  warn "    这个作业没有拿到保存点"
  return 1
}

# ---------------------------------------------------------------- 5) 恢复
resume_one() {
  local task="$1" run="$2" sp="$3"
  if [ "$sp" = "-" ]; then
    log "  跳过 $task（当时没拿到保存点，需要人工决定是否重跑）"
    return 1
  fi
  log "  从保存点恢复 $task"
  local resp st job
  resp="$(api POST "/tasks/$task/resume" "{\"savepointPath\":\"$sp\"}")"
  st="$(printf '%s' "$resp" | json_get data.status)"
  job="$(printf '%s' "$resp" | json_get data.jobId)"
  if [ -n "$job" ]; then
    log "    已提交，新作业 $job（$st）"
    return 0
  fi
  local msg; msg="$(printf '%s' "$resp" | json_get message)"
  warn "    恢复失败：${msg:-未知原因}"
  warn "    可手工从保存点恢复：平台 → 任务 → 运行面板 → 从保存点恢复，路径 $sp"
  return 1
}

# ---------------------------------------------------------------- 回滚
do_rollback() {
  [ -f "$ENV_BACKUP" ] || die "找不到 $ENV_BACKUP，无法回滚（可能没执行过升级）"
  log "回滚到升级前的 .env"
  cp "$ENV_BACKUP" .env
  # 编排也要一起回滚：升级时换成了新包的 compose.yml，只还原 .env 会出现
  # "旧镜像 + 新编排"（例如新编排给平台挂了 checkpoints 卷），不算真正回滚
  if [ -f "$HERE/compose.yml.upgrade-backup" ]; then
    cp "$HERE/compose.yml.upgrade-backup" compose.yml
    log "已恢复升级前的 compose.yml"
  fi
  local proj; proj="$(env_get DATAARK_COMPOSE_PROJECT)"; proj="${proj:-dataark}"
  local has_cdc; has_cdc="$(env_get DATAARK_SERVER_IMAGE)"
  local prof=(); case "$has_cdc" in *-cdc) prof=(--profile cdc) ;; esac
  compose_proj "$proj" ${prof[@]+"${prof[@]}"} up -d --no-build
  log "已按升级前的版本重建容器。若作业需要恢复，请用保存点（路径见 .upgrade-state）"
}

# ================================================================ 主流程
json_ready || die "需要 jq 或 python3 中的一个来解析接口返回（本机都没有）"
[ -f .env ] || die "找不到 .env，请在交付包目录里执行（先 bash install.sh）"
[ -f compose.yml ] || die "找不到 compose.yml，交付包不完整"

if [ "$ROLLBACK" -eq 1 ]; then
  do_rollback
  exit 0
fi

[ -n "$NEW_IMAGES_DIR" ] || die "请用 --images 指定新交付包目录或 images.tar 路径"

# 解析新镜像来源
NEW_TAR=""
NEW_MANIFEST=""
if [ -d "$NEW_IMAGES_DIR" ]; then
  NEW_DIR="$NEW_IMAGES_DIR"
  NEW_TAR="$NEW_IMAGES_DIR/images.tar"
  NEW_MANIFEST="$NEW_IMAGES_DIR/MANIFEST.txt"
elif [ -f "$NEW_IMAGES_DIR" ]; then
  # 直接指向 images.tar 时，compose.yml / MANIFEST 都在它所在目录
  NEW_DIR="$(dirname "$NEW_IMAGES_DIR")"
  NEW_TAR="$NEW_IMAGES_DIR"
  NEW_MANIFEST="$NEW_DIR/MANIFEST.txt"
else
  die "路径不存在：$NEW_IMAGES_DIR"
fi
[ -f "$NEW_TAR" ] || die "找不到镜像包：$NEW_TAR"

# 新版本号（从 MANIFEST 读，读不到就用文件名兜底）
NEW_TAG=""
if [ -n "$NEW_MANIFEST" ] && [ -f "$NEW_MANIFEST" ]; then
  NEW_TAG="$({ grep -E '^版本 *:' "$NEW_MANIFEST" 2>/dev/null || true; } | head -1 \
    | sed 's/.*: *//' | awk '{print $1}')"
fi
[ -n "$NEW_TAG" ] || die "读不出新版本号（MANIFEST.txt 缺失或格式不对）：$NEW_MANIFEST"

OLD_TAG="$(env_get DATAARK_TAG)"
PROJ="$(env_get DATAARK_COMPOSE_PROJECT)"; PROJ="${PROJ:-dataark}"

if [ "$NEW_TAG" = "$OLD_TAG" ]; then
  warn "新旧版本号相同（都是 $NEW_TAG）。如果这是重打同版本包，可以继续；"
  warn "如果你本想升级版本，请检查 MANIFEST.txt 与 --images 是否指向了新包。"
fi

log "升级计划"
log "  当前版本 : $OLD_TAG"
log "  目标版本 : $NEW_TAG"
log "  项目名   : $PROJ"
log "  镜像包   : $NEW_TAR（$(du -h "$NEW_TAR" 2>/dev/null | cut -f1)）"

# 先看有哪些作业要停（dry-run 也走这一步，好让运维知道会影响谁）
api_init
RUNS="$(collect_runs)"
RUN_COUNT="$(printf '%s' "$RUNS" | grep -c . || true)"
log "  运行中作业: ${RUN_COUNT} 个"

if [ "$DRY_RUN" -eq 1 ]; then
  echo
  log "这将执行的步骤（--dry-run，未改动任何东西）："
  i=0
  while IFS=$'\t' read -r task run job st; do
    [ -n "${task:-}" ] || continue
    i=$((i + 1))
    log "  $i. 优雅停止 $job（任务 $task），记录保存点"
  done <<< "$RUNS"
  log "  $((i + 1)). 导入新镜像（$NEW_TAG）"
  if [ -f "$NEW_DIR/compose.yml" ] && ! cmp -s "$NEW_DIR/compose.yml" compose.yml; then
    log "  $((i + 1)). 替换 compose.yml（旧文件备份为 compose.yml.upgrade-backup，回滚时一并还回）"
  fi
  log "  $((i + 2)). 重建容器并等待健康"
  j=$((i + 2))
  while IFS=$'\t' read -r task run job st; do
    [ -n "${task:-}" ] || continue
    j=$((j + 1))
    log "  $j. 从保存点恢复任务 $task"
  done <<< "$RUNS"
  echo
  log "确认无误后去掉 --dry-run 再执行"
  exit 0
fi

# ---------------------------------------------------------------- 备份配置
if [ ! -f "$ENV_BACKUP" ]; then
  cp .env "$ENV_BACKUP"
  log "已备份 .env → $(basename "$ENV_BACKUP")"
fi

# compose.yml 的替换放在"换镜像前一刻"，不放在这里：
# 若升级在"停作业"阶段中止（取不到保存点就会中止），此刻编排已经换掉，
# 会留下"新编排 + 旧容器"的不一致（下次有人手工 compose up 就会按新编排重建）。

# 上次没跑完（例如换镜像时磁盘满）：沿用已记录的保存点，别重新开始
if [ -s "$STATE_FILE" ] && [ -n "$(state_pending)" ]; then
  warn "发现上次未完成的升级记录（$(basename "$STATE_FILE")）："
  state_pending | while IFS=$'\t' read -r t_ run_ sp_ ph_; do
    warn "  任务 $t_ 阶段 $ph_ 保存点 $sp_"
  done
  warn "将沿用这些保存点继续；若想丢弃重来，删掉 $(basename "$STATE_FILE") 后再执行。"
fi

# ---------------------------------------------------------------- 停作业
STOP_FAILED=0
if [ "$RUN_COUNT" -gt 0 ]; then
  log "① 优雅停止作业（最多每个等 ${STOP_TIMEOUT}s）"
  while IFS=$'\t' read -r task run job st; do
    [ -n "${task:-}" ] || continue
    if state_has "$task"; then
      log "  任务 $task 已有保存点记录，跳过停止"
      continue
    fi
    stop_one "$task" "$run" "$job" || STOP_FAILED=$((STOP_FAILED + 1))
  done <<< "$RUNS"

  if [ "$STOP_FAILED" -gt 0 ]; then
    if [ "$FORCE" -eq 1 ]; then
      warn "有 $STOP_FAILED 个作业没拿到保存点，按要求（--force）继续升级"
      warn "这些作业升级后不会自动恢复，需人工判断从哪个 checkpoint 重跑"
    else
      echo
      die "有 $STOP_FAILED 个作业没拿到保存点，升级已中止（平台未改动）。
   两个选择：
     a) 先处理这些作业（看平台上的失败原因），再重跑本脚本；
     b) 确认可以接受丢这部分进度，加 --force 重跑。
   已拿到的保存点记在 $(basename "$STATE_FILE")，不会丢。"
    fi
  fi
else
  log "① 没有运行中的作业，跳过停止"
fi

# ---------------------------------------------------------------- 换镜像
log "② 导入新镜像"
docker load -i "$NEW_TAR" | sed 's/^/    /'

# 元数据库备份（2026-12-09 加）。
# 升级会在启动时自动应用新迁移（0.3.0 是 V031/V032），而这一步此前完全没有 DB 备份：
# 迁移一旦出问题，最值钱的那份状态（数据源/任务/版本/审计）只能靠运气。
# 先停平台容器再打包，是为了拿到**一致**的 SQLite 快照——直接 tar 一个正在写的库，
# 可能拷到写了一半的页（WAL 尤其）。此时作业已在 ① 停好，平台短暂不可用是安全的。
OLD_IMG="$(env_get DATAARK_SERVER_IMAGE)"; OLD_IMG="${OLD_IMG:-dataark/dataark-server:0.2.9-cdc}"
DB_BACKUP="dataark-meta-pre-$(printf '%s' "$NEW_TAG" | tr -c '0-9A-Za-z._-' '_')-$(date +%Y%m%d-%H%M%S).tar.gz"
log "   备份元数据库 → $(basename "$DB_BACKUP")"
compose_proj "$PROJ" stop dataark-server >/dev/null 2>&1 || true
hostdir() { if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
if docker run --rm \
     -v "${PROJ}_dataark-data:/d" -v "$(hostdir "$HERE"):/b" \
     --entrypoint sh "$OLD_IMG" -c 'tar czf "/b/$1" -C /d .' _ "$DB_BACKUP" >/tmp/dataark-db-backup.log 2>&1; then
  log "   已备份：$DB_BACKUP（$(du -h "$HERE/$DB_BACKUP" 2>/dev/null | cut -f1)）"
else
  warn "元数据库备份失败（原因见下），继续升级，但迁移不可逆——建议先手工备份再重跑："
  sed 's/^/      /' /tmp/dataark-db-backup.log | tail -5 >&2
fi

log "③ 更新配置到 $NEW_TAG 并重建容器"
# compose.yml 必须跟着换（2026-12-09 修）。本脚本一直用**本目录**的 compose.yml
# （`-f "$HERE/compose.yml"`），只改 .env 里的 tag；于是新版本对编排的改动
# （0.3.0：平台补挂 dataark-checkpoints 只读卷、Flink 加 externalized-checkpoint-retention
# 与 num-retained）在"就地升级"时**根本不会生效**——升完版本功能还是老样子，而且不报错。
# 旧文件留 compose.yml.upgrade-backup，回滚时一并还原。
NEW_COMPOSE="$NEW_DIR/compose.yml"
if [ -f "$NEW_COMPOSE" ]; then
  if cmp -s "$NEW_COMPOSE" compose.yml; then
    log "  compose.yml 与新包一致，无需替换"
  else
    [ -f "$COMPOSE_BACKUP" ] || cp compose.yml "$COMPOSE_BACKUP"
    cp "$NEW_COMPOSE" compose.yml
    log "  已更新 compose.yml（旧文件备份为 $(basename "$COMPOSE_BACKUP")）"
    if command -v diff >/dev/null 2>&1; then
      diff -u "$COMPOSE_BACKUP" compose.yml 2>/dev/null | sed -n '3,$p' | sed 's/^/    /' | head -40 || true
    fi
  fi
else
  warn "新包目录里没有 compose.yml，沿用现有编排（若新版本改过编排，请手工核对）"
fi
set_env DATAARK_TAG "$NEW_TAG"
CUR_IMG="$(env_get DATAARK_SERVER_IMAGE)"
case "$CUR_IMG" in
  *-cdc) set_env DATAARK_SERVER_IMAGE "dataark/dataark-server:${NEW_TAG}-cdc"; PROF=(--profile cdc) ;;
  *)     set_env DATAARK_SERVER_IMAGE "dataark/dataark-server:${NEW_TAG}"; PROF=() ;;
esac
compose_proj "$PROJ" ${PROF[@]+"${PROF[@]}"} up -d --no-build

log "④ 等待平台就绪（最多 ${HEALTH_TIMEOUT}s）"
API_PORT="$(env_get DATAARK_COMPOSE_SERVER_PORT)"; API_PORT="${API_PORT:-8081}"
waited=0; ok=0
while [ "$waited" -lt "$HEALTH_TIMEOUT" ]; do
  if curl -fsS "http://127.0.0.1:${API_PORT}/api/v1/health" >/dev/null 2>&1; then ok=1; break; fi
  sleep 5; waited=$((waited + 5))
done
if [ "$ok" -ne 1 ]; then
  die "平台在 ${HEALTH_TIMEOUT}s 内没就绪。
   看日志：docker logs ${PROJ}-dataark-server-1 --tail 100
   回滚  ：bash upgrade.sh --rollback
   保存点仍在 $(basename "$STATE_FILE")，容器起来后可手工恢复。"
fi
log "  平台已就绪（$NEW_TAG）"

# 平台重启后 token 失效，重新登录
api_init

# ---------------------------------------------------------------- 恢复
RESUME_OK=0; RESUME_FAIL=0
PENDING="$(state_pending)"
if [ -n "$PENDING" ]; then
  log "⑤ 从保存点恢复作业"
  while IFS=$'\t' read -r task run sp phase; do
    [ -n "${task:-}" ] || continue
    if resume_one "$task" "$run" "$sp"; then
      RESUME_OK=$((RESUME_OK + 1))
      state_set_phase "$task" resumed
    else
      RESUME_FAIL=$((RESUME_FAIL + 1))
    fi
  done <<< "$PENDING"
else
  log "⑤ 没有需要恢复的作业"
fi

# 全部恢复成功才归档状态文件；留一份带时间戳的记录便于追溯
if [ "$RESUME_FAIL" -eq 0 ] && state_done_all && [ -s "$STATE_FILE" ]; then
  mv "$STATE_FILE" "$STATE_FILE.done-$(date +%Y%m%d-%H%M%S)"
fi

# ---------------------------------------------------------------- 总结
echo
cat <<EOF
================ 升级完成 ================
版本     : $OLD_TAG → $NEW_TAG
恢复成功 : $RESUME_OK 个作业
需人工   : $RESUME_FAIL 个（保存点路径见 $(basename "$STATE_FILE")）

检查点：
  * 任务详情页「Checkpoint 状态」应为「正常」，且「从检查点恢复」次数 ≥ 1
  * 数据侧建议核对一次（平台「核对」功能）

回滚（若发现问题）：
  bash upgrade.sh --rollback
==========================================
EOF
