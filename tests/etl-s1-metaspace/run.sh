#!/usr/bin/env bash
# S1：Flink JM/TM Metaspace 的**受控**测量（提交→取消 的类增长到底是不是泄漏）。
#
# 背景：2026-12-11 真机验收时 TM 在约第 6 次提交后直接
#   java.lang.OutOfMemoryError: Metaspace
# 并 shutdown（TM RestartCount=0、OOMKilled=false，是 JVM 自己因为 Metaspace 满退出）。
# 这既是 P3 验收的阻塞点，也是 S1 硬门禁本身。
#
# 本脚本只做一件事：把「类增长」与「能否被 full GC 回收」分开量出来，避免又用
# "卸不卸载" 直接下"永久泄漏"的结论（HANDOFF §7 明确禁止这种推断）。
#
# 判定口径（先看这四条再解读数字）：
#   1) 基线 → GC×2 → 再测：应基本不变（对照组，证明测量本身稳定）；
#   2) N 轮提交/取消后：Metaspace 与 classes 应上升（预期）；
#   3) **GC×2 后**：若回落到接近基线 → 类是**可回收的**，问题是"没触发 full GC"；
#      若几乎不回落 → 才是真正的滞留（classloader 被强引用），要按 S1 §4 继续查；
#   4) 全程记录进程标识（RestartCount / StartedAt / pid），重启前后的数字**不得**混算。
#
# 用法：
#   bash tests/etl-s1-metaspace/run.sh                 # 默认 3 轮，plain CDC
#   S1_ROUNDS=5 S1_KIND=etl bash tests/etl-s1-metaspace/run.sh
#
# 前置：loop 栈已起（deploy/scripts/loop-stack.sh up），且 JM/TM 用带 JDK 的镜像
#      （deploy/docker/flink-jcmd）——否则没有 jcmd，取不到 loader 数。
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
STATE="${DATAARK_LOOP_STATE:-$ROOT_DIR/.loop}"
JM_C="${S1_JM_CONTAINER:-dataark-loop-flink-jm-1}"
TM_C="${S1_TM_CONTAINER:-dataark-loop-taskmanager-1}"
API="${S1_API:-http://127.0.0.1:8081}"
FLINK="${S1_FLINK:-http://127.0.0.1:18081}"
MY_C="${S1_MYSQL_CONTAINER:-dataark-loop-mysql-1}"
ROUNDS="${S1_ROUNDS:-3}"
KIND="${S1_KIND:-plain}"          # plain | etl
OUT="${S1_OUT:-$STATE/s1-metaspace-$(date +%Y%m%d-%H%M%S).csv}"
DB=s1_probe

say() { printf '\n\033[1;36m[s1] %s\033[0m\n' "$*"; }
row() { printf '%s\n' "$*" >>"$OUT"; }

# 读一次容器进程标识：RestartCount / StartedAt / pid 之一变化即说明是**新进程**
ident() {
  docker inspect "$1" --format '{{.RestartCount}}|{{.State.StartedAt}}' 2>/dev/null
}

# jcmd 采样（只读）：loaders / classes / metaspace used
sample() {
  local c="$1"
  docker exec -u flink "$c" sh -c '
    jcmd 1 VM.metaspace 2>/dev/null | awk "
      /^Total Usage/ {
        for (i=1;i<=NF;i++) { if (\$i ~ /loaders,/) { l=\$(i-1) } if (\$i ~ /classes/) { c=\$(i-1) } }
      }
      /Non-Class:.*used/ {
        for (i=1;i<=NF;i++) if (\$i == \"MB\") { nc=\$(i-1) }
      }
      END { printf \"%s|%s|%s\", l, c, nc }"
  ' 2>/dev/null
}

flink_rest() {
  docker exec "$JM_C" curl -s "http://127.0.0.1:8081$1" 2>/dev/null
}

rest_metric() {
  # $1=jobmanager|taskmanagers/<id>  $2=metric 名
  local body
  body=$(flink_rest "/$1/metrics?get=$2" 2>/dev/null)
  printf '%s' "$body" | python3 -c 'import sys,json;
try:
    d=json.load(sys.stdin)
    print(d[0]["value"] if d else "")
except Exception:
    print("")' 2>/dev/null
}

gc_twice() {
  docker exec -u flink "$JM_C" sh -c 'jcmd 1 GC.run' >/dev/null 2>&1
  docker exec -u flink "$TM_C" sh -c 'jcmd 1 GC.run' >/dev/null 2>&1
  sleep 3
  docker exec -u flink "$JM_C" sh -c 'jcmd 1 GC.run' >/dev/null 2>&1
  docker exec -u flink "$TM_C" sh -c 'jcmd 1 GC.run' >/dev/null 2>&1
  sleep 3
}

snapshot() { # snapshot <label>
  local label="$1"
  local jm_id tm_id jm tm
  jm_id=$(ident "$JM_C"); tm_id=$(ident "$TM_C")
  jm=$(sample "$JM_C"); tm=$(sample "$TM_C")
  row "$(date -Iseconds),$label,$KIND,$jm_id,$tm_id,$jm,$tm,$(rest_metric jobmanager Status.JVM.Memory.Metaspace.Used),$(rest_metric jobmanager Status.JVM.ClassLoader.ClassesLoaded),$(rest_metric jobmanager Status.JVM.ClassLoader.ClassesUnloaded)"
  printf '  %-14s JM loaders/classes/nonclass=%s  TM %s\n' "$label" "${jm:-?}" "${tm:-?}"
}

api() { # api <METHOD> <path> [body]
  local m="$1" p="$2" b="${3:-}"
  if [[ -n "$b" ]]; then
    curl -s -X "$m" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d "$b" "$API$p"
  else
    curl -s -X "$m" -H "Authorization: Bearer $TOKEN" "$API$p"
  fi
}

json_get() { python3 -c "import sys,json;d=json.load(sys.stdin);print(eval('d'+sys.argv[1]))" "$1" 2>/dev/null; }

cleanup() {
  local code=$?
  if [[ -n "${TASK_ID:-}" ]]; then
    for r in $(api GET "/api/v1/tasks/$TASK_ID/runs" | python3 -c 'import sys,json
try:
    d=json.load(sys.stdin)["data"]
    print(" ".join(x["id"] for x in d if x["status"] in ("RUNNING","RESTARTING","QUEUED","SUBMITTING","STOPPING")))
except Exception: pass'); do
      api POST "/api/v1/runs/$r/cancel" >/dev/null
    done
    sleep 3
    api DELETE "/api/v1/tasks/$TASK_ID" >/dev/null
  fi
  say "采样已写入：$OUT"
  exit "$code"
}
trap cleanup EXIT

say "前置检查"
command -v docker >/dev/null || { echo "需要 docker"; exit 1; }
curl -fsS -m 3 "$API/api/v1/health" >/dev/null || { echo "平台未就绪：$API"; exit 1; }
docker exec -u flink "$TM_C" sh -c 'jcmd 1 VM.version' >/dev/null 2>&1 \
  || { echo "TM 没有 jcmd：请用 deploy/docker/flink-jcmd 派生镜像启动 Flink"; exit 1; }

ADMIN_PWD=$(cat "$STATE/data/initial-admin-password.txt")
TOKEN=$(curl -s -X POST "$API/api/v1/auth/login" -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PWD\"}" | json_get "['data']['token']")
[[ -n "$TOKEN" ]] || { echo "登录失败"; exit 1; }

MYPW=$(grep '^DATAARK_LOOP_MYSQL_PASSWORD=' "$STATE/secrets.env" | cut -d= -f2-)
MYSQL_APP_PW=$(grep '^DATAARK_LOOP_MYSQL_APP_PASSWORD=' "$STATE/secrets.env" | cut -d= -f2-)
DORIS_PW=$(grep '^DATAARK_LOOP_DORIS_PASSWORD=' "$STATE/secrets.env" | cut -d= -f2-)

say "准备探针库表（${DB}）"
docker exec -i "$MY_C" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$MYPW" >/dev/null 2>&1 <<SQL
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.t (id BIGINT PRIMARY KEY, note VARCHAR(32) NOT NULL);
INSERT INTO $DB.t VALUES (1,'a'),(2,'b');
GRANT ALL PRIVILEGES ON $DB.* TO 'dataark'@'%'; FLUSH PRIVILEGES;
SQL
docker exec dataark-loop-doris-fe-1 sh -c "mysql -h127.0.0.1 -P9030 -uroot -e \"
  DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
  CREATE TABLE $DB.t (id BIGINT, note VARCHAR(32)) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
    PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');\"" >/dev/null 2>&1

SRC_ID=$(api GET /api/v1/datasources | python3 -c 'import sys,json
d=json.load(sys.stdin)["data"]
print(next((x["id"] for x in d if x["name"]=="s1-src"), ""))')
if [[ -z "$SRC_ID" ]]; then
  SRC_ID=$(api POST /api/v1/datasources "{\"name\":\"s1-src\",\"type\":\"MYSQL\",\"host\":\"mysql\",\"port\":3306,\"database\":\"$DB\",\"username\":\"dataark\",\"password\":\"$MYSQL_APP_PW\"}" | json_get "['data']['id']")
fi
SINK_ID=$(api GET /api/v1/datasources | python3 -c 'import sys,json
d=json.load(sys.stdin)["data"]
print(next((x["id"] for x in d if x["name"]=="s1-sink"), ""))')
if [[ -z "$SINK_ID" ]]; then
  SINK_ID=$(api POST /api/v1/datasources "{\"name\":\"s1-sink\",\"type\":\"DORIS\",\"host\":\"doris-fe\",\"port\":9030,\"httpPort\":8030,\"database\":\"$DB\",\"username\":\"dataark\",\"password\":\"$DORIS_PW\"}" | json_get "['data']['id']")
fi

TASK_ID=$(api GET /api/v1/tasks | python3 -c 'import sys,json
d=json.load(sys.stdin)["data"]
print(next((x["id"] for x in d if x["name"]=="s1-metaspace-probe"), ""))')
if [[ -z "$TASK_ID" ]]; then
  TASK_ID=$(api POST /api/v1/tasks "{\"name\":\"s1-metaspace-probe\",\"sourceDatasourceId\":\"$SRC_ID\",\"sinkDatasourceId\":\"$SINK_ID\",\"serverId\":\"23901-23904\",\"tables\":[{\"sourceTable\":\"$DB.t\",\"sinkTable\":\"$DB.t\",\"columns\":[]}]}" | json_get "['data']['id']")
fi
[[ -n "$TASK_ID" ]] || { echo "创建探针任务失败"; exit 1; }

row "time,label,kind,jm_ident,tm_ident,jm_loaders_classes_nonclassMB,tm_loaders_classes_nonclassMB,jm_metaspace_used,jm_classes_loaded,jm_classes_unloaded"
say "对照组：基线 → GC×2（两者应基本一致，否则测量本身不稳定）"
snapshot "baseline"
gc_twice
snapshot "baseline-gc2"

say "提交/取消 ${ROUNDS} 轮（kind=$KIND，每轮：提交 → 等 RUNNING/收敛 → 取消 → 采样）"
for i in $(seq 1 "$ROUNDS"); do
  RUN_ID=$(api POST "/api/v1/tasks/$TASK_ID/submit" '{}' | json_get "['data']['id']")
  [[ -n "$RUN_ID" ]] || { echo "第 $i 轮提交失败"; break; }
  for _ in $(seq 1 40); do
    st=$(api GET "/api/v1/runs/$RUN_ID" | json_get "['data']['status']")
    [[ "$st" == "RUNNING" || "$st" == "FAILED" ]] && break
    sleep 3
  done
  printf '  第 %s 轮：run=%s status=%s\n' "$i" "$RUN_ID" "${st:-?}"
  api POST "/api/v1/runs/$RUN_ID/cancel" >/dev/null
  for _ in $(seq 1 20); do
    st=$(api GET "/api/v1/runs/$RUN_ID" | json_get "['data']['status']")
    [[ "$st" == "CANCELED" || "$st" == "FAILED" || "$st" == "STOPPED" ]] && break
    sleep 2
  done
  sleep 2
  snapshot "after-$i"
done

say "关键判定：GC×2 后是否回落"
gc_twice
snapshot "after-gc2"

say "结论判定提示"
cat <<'EOF'
  对照 baseline 与 after-gc2 的 TM/JM loaders、classes、Metaspace.Used：
    * 回落接近基线  → 类**可回收**，先查"为何没有 full GC / metaspace 预算是否够"，
                      不要把"卸不掉"当结论；
    * 几乎不回落    → 真正滞留，按 docs/S1-METASPACE-ANALYSIS.md §4 的假设逐条证伪；
    * 进程标识变化  → 期间重启过，丢弃该段增量，不得混算。
EOF
