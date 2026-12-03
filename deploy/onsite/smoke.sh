#!/usr/bin/env bash
#
# 载数方舟（DataArk）—— 交付前 / 现场自检（容量 + 端口）
# =============================================================================
# 把部署手册 3.6（容量）与 3.7（端口）里那些命令变成可执行检查：
#   * .env 里的配置，是否真的落到了容器和 Flink 上
#   * 端口映射是否与 .env 一致、页面与反代是否真的通
#   * slot 数 / TM 内存是否与 .env 声明的一致
#   * 内存余量是否已经贴近准入门槛（那个最容易踩的坑）
#
# 用法（交付包目录里执行）：
#   bash smoke.sh                 # 全部检查
#   bash smoke.sh --verbose       # 打印每条命令的原始输出
#   bash smoke.sh --quiet         # 只打印 FAIL/WARN
#
# 退出码：0 = 全过（可能有 WARN）；1 = 有 FAIL。适合当发布门禁。
#
# 也可指向别的部署（默认是当前目录的 .env / compose.yml）：
#   DATAARK_ENV_FILE=/data/dataark/src/.env \
#   DATAARK_COMPOSE_FILE=/data/dataark/src/deploy/compose/compose.images.yml \
#   bash smoke.sh
# =============================================================================
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${DATAARK_ENV_FILE:-$HERE/.env}"
COMPOSE_FILE="${DATAARK_COMPOSE_FILE:-$HERE/compose.yml}"

VERBOSE=0
QUIET=0
for a in "$@"; do
  case "$a" in
    --verbose|-v) VERBOSE=1 ;;
    --quiet|-q)   QUIET=1 ;;
    -h|--help)    sed -n '2,25p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "未知参数：$a（--help 查看用法）" >&2; exit 2 ;;
  esac
done

PASS=0; FAIL=0; WARN=0; SKIP=0
FAILED_ITEMS=()

ok()   { PASS=$((PASS + 1)); [ "$QUIET" -eq 1 ] || printf '  \033[32m[PASS]\033[0m %s\n' "$*"; }
bad()  { FAIL=$((FAIL + 1)); FAILED_ITEMS+=("$*"); printf '  \033[31m[FAIL]\033[0m %s\n' "$*"; }
warn() { WARN=$((WARN + 1)); printf '  \033[33m[WARN]\033[0m %s\n' "$*"; }
skip() { SKIP=$((SKIP + 1)); [ "$QUIET" -eq 1 ] || printf '  \033[90m[SKIP]\033[0m %s\n' "$*"; }
sect() { [ "$QUIET" -eq 1 ] || printf '\n\033[1m%s\033[0m\n' "$*"; }

# 跑一条命令；--verbose 时打印原始输出
run() {
  local out
  out="$(eval "$1" 2>&1)" || true
  if [ "$VERBOSE" -eq 1 ]; then
    printf '    $ %s\n' "$1"
    printf '%s\n' "$out" | sed 's/^/      /' | head -20
  fi
  printf '%s' "$out"
}

env_get() {
  [ -f "$ENV_FILE" ] || { printf ''; return 0; }
  { grep -E "^$1=" "$ENV_FILE" 2>/dev/null || true; } | head -1 | cut -d= -f2- || true
}

bare_port() { printf '%s' "${1##*:}"; }

# ---------------------------------------------------------------- 0. 前置
sect "0. 前置检查"

if [ ! -f "$ENV_FILE" ]; then
  bad "找不到配置文件 $ENV_FILE（还没安装？先执行 bash install.sh）"
  echo; echo "自检中止：没有配置就没有可检查的对象"; exit 1
fi
ok "配置文件存在：$ENV_FILE"

command -v docker >/dev/null 2>&1 || { bad "找不到 docker"; echo; exit 1; }
docker info >/dev/null 2>&1 || { bad "docker 未运行或当前用户无权限"; echo; exit 1; }
ok "docker 可用（$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')）"

if docker compose version >/dev/null 2>&1; then DC=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then DC=(docker-compose)
else bad "缺少 docker compose"; echo; exit 1; fi
ok "docker compose 可用"

PROJECT="$(env_get DATAARK_COMPOSE_PROJECT)"; PROJECT="${PROJECT:-dataark}"
WEB_VAL="$(env_get DATAARK_COMPOSE_WEB_PORT)"; WEB_VAL="${WEB_VAL:-8080}"
API_VAL="$(env_get DATAARK_COMPOSE_SERVER_PORT)"; API_VAL="${API_VAL:-8081}"
FLINK_VAL="$(env_get DATAARK_COMPOSE_FLINK_UI_PORT)"; FLINK_VAL="${FLINK_VAL:-127.0.0.1:18083}"
SLOTS_WANT="$(env_get DATAARK_FLINK_TASK_SLOTS)"; SLOTS_WANT="${SLOTS_WANT:-2}"
# 兜底默认值用 Flink 对 TM 的官方默认 1728m（JobManager 才是 1600m）
TM_MEM_WANT="$(env_get DATAARK_FLINK_TM_MEMORY)"; TM_MEM_WANT="${TM_MEM_WANT:-1728m}"

WEB_PORT="$(bare_port "$WEB_VAL")"
API_PORT="$(bare_port "$API_VAL")"
FLINK_PORT="$(bare_port "$FLINK_VAL")"

[ "$QUIET" -eq 1 ] || printf '\n  项目=%s  页面端口=%s  后端端口=%s  FlinkUI=%s\n  slot/TM=%s  TM内存=%s\n' \
  "$PROJECT" "$WEB_PORT" "$API_PORT" "$FLINK_PORT" "$SLOTS_WANT" "$TM_MEM_WANT"

# ---------------------------------------------------------------- 1. 容器
sect "1. 容器是否都在跑"
for svc in dataark-server dataark-web flink-jobmanager flink-taskmanager; do
  ctr="${PROJECT}-${svc}-1"
  st="$(run "docker inspect --format '{{.State.Status}}' $ctr 2>/dev/null")"
  case "$st" in
    running) ok "容器 $svc 运行中" ;;
    "")      bad "容器 $ctr 不存在（漏了 --profile cdc？或项目名不对）" ;;
    *)       bad "容器 $svc 状态异常：$st" ;;
  esac
done

# ---------------------------------------------------------------- 2. 端口
sect "2. 端口映射与连通性"

check_port_map() {
  local svc="$1" want="$2" label="$3" ctr got
  ctr="${PROJECT}-${svc}-1"
  got="$(run "docker port $ctr 2>/dev/null")"
  if [ -z "$got" ]; then
    # TM 没有端口映射是正常的，只有 web/server/JM 有
    skip "$label 无端口映射（正常）"
    return
  fi
  # docker port 输出形如 "80/tcp -> 0.0.0.0:18098"
  if printf '%s' "$got" | grep -q ":${want}\$"; then
    ok "$label 映射到 $want"
  else
    bad "$label 映射与 .env 不符：期望 $want，实际 $(printf '%s' "$got" | tr '\n' ' ')"
  fi
}

check_port_map dataark-web  "$WEB_PORT"   "页面端口"
check_port_map dataark-server "$API_PORT" "后端端口"
check_port_map flink-jobmanager "$FLINK_PORT" "Flink UI 端口"

# 端口是否真的在监听
for spec in "$WEB_PORT:页面" "$API_PORT:后端" "$FLINK_PORT:FlinkUI"; do
  p="${spec%%:*}"; name="${spec##*:}"
  if ss -ltn 2>/dev/null | awk '{print $4}' | grep -qE "[:.]${p}\$"; then
    ok "$name 端口 $p 正在监听"
  else
    bad "$name 端口 $p 没有监听（容器起来了但端口没绑上？）"
  fi
done

# 页面与反向代理（这是用户唯一真正会用的入口）
code="$(run "curl -s -o /dev/null -w '%{http_code}' --max-time 10 http://127.0.0.1:${WEB_PORT}/")"
[ "$code" = "200" ] && ok "页面 http://127.0.0.1:${WEB_PORT}/ 返回 200" \
                     || bad "页面 http://127.0.0.1:${WEB_PORT}/ 返回 $code（期望 200）"

code="$(run "curl -s -o /dev/null -w '%{http_code}' --max-time 10 http://127.0.0.1:${WEB_PORT}/api/v1/health")"
[ "$code" = "200" ] && ok "nginx 反向代理 /api/v1/health 返回 200（容器内 8080 不必对外）" \
                     || bad "nginx 反向代理 /api/v1/health 返回 $code（后端没就绪或反代配置坏了）"

health="$(run "curl -s --max-time 10 http://127.0.0.1:${API_PORT}/api/v1/health")"
if printf '%s' "$health" | grep -q '"status":"UP"'; then
  ver="$(printf '%s' "$health" | sed -n 's/.*"version":"\([^"]*\)".*/\1/p')"
  ok "后端健康检查 UP（版本 ${ver:-?}）"
else
  bad "后端 /api/v1/health 异常：$(printf '%s' "$health" | head -c 120)"
fi

# ---------------------------------------------------------------- 3. 容量
sect "3. 容量（slot 与内存）是否与 .env 一致"

JM="${PROJECT}-flink-jobmanager-1"
TM="${PROJECT}-flink-taskmanager-1"

overview="$(run "docker exec $JM sh -c 'curl -s --max-time 5 http://localhost:8081/overview'")"
if printf '%s' "$overview" | grep -q '"slots-total"'; then
  tm_count="$(printf '%s' "$overview" | sed -n 's/.*"taskmanagers":\([0-9]*\).*/\1/p')"
  slots_total="$(printf '%s' "$overview" | sed -n 's/.*"slots-total":\([0-9]*\).*/\1/p')"
  slots_avail="$(printf '%s' "$overview" | sed -n 's/.*"slots-available":\([0-9]*\).*/\1/p')"
  # TM 数为 0 是"集群里没有 TaskManager"，绝不能算通过：
  # 否则 0 × N = 期望 0 == 实际 0，会得出"容量正确"的结论（实测踩过，
  # TM 刚重建还没注册到 JM 的那几秒就是这个状态）。
  if [ "${tm_count:-0}" -eq 0 ]; then
    bad "Flink 里没有 TaskManager（slots-total=0）。作业无法运行：看 docker logs ${TM} --tail 50"
  else
    expect=$(( ${tm_count:-0} * ${SLOTS_WANT:-0} ))
    ok "Flink 报容量：TM ${tm_count} 个 × ${SLOTS_WANT} slot = 期望 ${expect}，实际 slots-total=${slots_total}，空闲 ${slots_avail}"
    if [ "${slots_total:-0}" -eq "$expect" ]; then
      ok "总 slot 与 .env 声明一致（$slots_total）"
    else
      bad "总 slot 不一致：.env 期望 ${expect}，Flink 实际 ${slots_total}（改完没重建 TM？）"
    fi
  fi
else
  bad "取不到 Flink /overview（JM 没起或 REST 不通）：$(printf '%s' "$overview" | head -c 120)"
fi

# TM 容器内实际生效的配置（这是"改完到底有没有生效"的唯一可信来源）
tm_cfg="$(run "docker exec $TM sh -c 'cat /opt/flink/conf/config.yaml 2>/dev/null'")"
if [ -n "$tm_cfg" ]; then
  slots_eff="$(printf '%s' "$tm_cfg" | sed -n "s/.*numberOfTaskSlots: *'\{0,1\}\([0-9]*\)'\{0,1\}.*/\1/p" | head -1)"
  # 必须限定在 taskmanager: 段内取 memory.process.size。
  # config.yaml 里 jobmanager 段也有 memory.process.size（Flink 默认 1728m），
  # 不加限定会抓到 JM 的值，然后误报"TM 内存和 .env 不一致"（实测踩过）。
  mem_eff="$(printf '%s' "$tm_cfg" | awk '
      /^taskmanager:/   { in_tm=1; next }
      in_tm && /^[A-Za-z]/ { in_tm=0 }
      in_tm && /process:/  { in_proc=1; next }
      in_tm && in_proc && /size:/ { print $2; exit }
  ')"
  # 取不到时退回旧逻辑（至少比不检查好），但会打上标记
  if [ -z "${mem_eff:-}" ]; then
    mem_eff="$(printf '%s' "$tm_cfg" | awk '/process:/{f=1} f&&/size:/{print $2; exit}')"
    warn "无法精确定位 taskmanager 段的内存配置，退化为全文取值（可能是 JM 的值）"
  fi
  [ "${slots_eff:-}" = "$SLOTS_WANT" ] \
    && ok "TM 容器内 numberOfTaskSlots=$slots_eff（与 .env 一致）" \
    || bad "TM 容器内 numberOfTaskSlots=${slots_eff:-?}，但 .env 是 $SLOTS_WANT（未重建 TM？）"
  [ -n "${mem_eff:-}" ] && [ "$mem_eff" = "$TM_MEM_WANT" ] \
    && ok "TM 容器内 memory.process.size=$mem_eff（与 .env 一致）" \
    || bad "TM 容器内 memory.process.size=${mem_eff:-?}，但 .env 是 $TM_MEM_WANT（未重建 TM？）"
else
  skip "读不到 TM 容器内 config.yaml，跳过生效值核对"
fi

# 内存余量 vs 准入门槛（最容易踩：slot 空着却说内存不足）
tms="$(run "docker exec $JM sh -c 'curl -s --max-time 5 http://localhost:8081/taskmanagers'")"
if printf '%s' "$tms" | grep -q '"freeMemory"'; then
  free_mb="$(printf '%s' "$tms" | sed -n 's/.*"freeMemory":\([0-9]*\).*/\1/p' | head -1)"
  if [ -n "$free_mb" ]; then
    free_mb=$(( free_mb / 1048576 ))
    ok "集群未分配内存约 ${free_mb} MiB"
    # 平台默认门槛 512 MiB；这里只提示，不改配置（门槛是平台设置项）
    if [ "$free_mb" -lt 600 ]; then
      warn "内存余量 ${free_mb} MiB 已接近准入门槛（默认 512 MiB）：再降一点，提交会被判「内存余量不足」而排队。"
      warn "  处理：运维中心把「内存余量下限」调到 256，或调大 DATAARK_FLINK_TM_MEMORY 后重建 TM（见手册 3.6）"
    fi
  fi
else
  skip "读不到 /taskmanagers，跳过内存余量检查"
fi

# checkpoint / 保存点目录必须 flink 用户可写，否则作业跑起来 checkpoint 全失败
for d in /data/dataark/checkpoints /data/dataark/savepoints; do
  if run "docker exec -u flink $JM sh -c 'test -w $d'" >/dev/null 2>&1; then
    ok "$d 对 flink 用户可写"
  else
    bad "$d 对 flink 用户不可写（checkpoint/保存点会全部失败，见手册 5.3）"
  fi
done

# ---------------------------------------------------------------- 汇总
echo
if [ "$FAIL" -eq 0 ]; then
  printf '\033[32m================ 自检通过 ================\033[0m\n'
else
  printf '\033[31m================ 自检未通过 ================\033[0m\n'
fi
printf 'PASS %d   WARN %d   FAIL %d   SKIP %d\n' "$PASS" "$WARN" "$FAIL" "$SKIP"
if [ "$FAIL" -gt 0 ]; then
  printf '\n需要处理的问题：\n'
  for it in "${FAILED_ITEMS[@]}"; do printf '  - %s\n' "$it"; done
  printf '\n对应手册章节：容量 → 3.6，端口 → 3.7，排障 → 8\n'
fi
echo

[ "$FAIL" -eq 0 ] || exit 1
