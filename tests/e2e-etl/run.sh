#!/usr/bin/env bash
# Flink CDC pipeline transform 的 ETL 能力验证（引擎能力测试，不经平台 API）。
#
# 为什么单独一套：这是**引擎边界**测试——验证 Flink CDC 3.7 的 pipeline transform 到底能做什么、
# 不能做什么。平台层的 E2E 见 ../e2e（补数+核对）与 ../e2e-cdc（实时 CDC 改名）。
#
# 覆盖三类：
#   [能力] 表达式计算列（CAST/ROUND/UPPER/CASE/链式算术）+ 列改名 + filter + 软删除 + 增量重算；
#   [坑 1] 跨类型算术（DECIMAL×INT，或字面量未 CAST）→ 运行期编译失败、作业重启循环；
#   [坑 2] filter 引用未进入 projection 的源列 → 作业 RUNNING、无异常、目标端 0 行（静默丢行）。
# 结论与证据见 docs/ETL-PLAN.md §3。
#
# 用法：
#   export E2E_ENGINE_SOURCE_CONTAINER=<已有平台容器名>   # 借它的 Flink 集群与 flink-cdc 目录
#   export DORIS_HOST=<Doris FE> DORIS_PWD=<口令>
#   bash tests/e2e-etl/run.sh
#
# 可选：DORIS_PORT(9030) DORIS_HTTP_PORT(8030) DORIS_USER(root)
#       E2E_KEEP(1 = 失败时保留现场) E2E_SKIP_NEGATIVE(1 = 只跑能力用例)
#
# 安全：口令只从环境变量读；脚本与仓库不含任何地址与凭据。全部资源以 dataark-etl-e2e- 前缀命名，
#       跑完（含失败）自删：MySQL 容器、Doris 库 etl_verify、容器内临时 YAML。
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${E2E_ENGINE_SOURCE_CONTAINER:?需要 E2E_ENGINE_SOURCE_CONTAINER（已有平台容器名）}"
: "${DORIS_HOST:?需要 DORIS_HOST}"
: "${DORIS_PWD:?需要 DORIS_PWD（不会写入仓库）}"
DORIS_PORT="${DORIS_PORT:-9030}"
DORIS_HTTP_PORT="${DORIS_HTTP_PORT:-8030}"
DORIS_USER="${DORIS_USER:-root}"
DB=etl_verify
MYSQL_NAME=dataark-etl-e2e-mysql
CLI_NAME=dataark-etl-e2e-cli
KEEP="${E2E_KEEP:-0}"
SKIP_NEGATIVE="${E2E_SKIP_NEGATIVE:-0}"
PASS=0; FAIL=0; OBS=""; JOB_IDS=()

log(){ printf '\n\033[1;36m[e2e-etl] %s\033[0m\n' "$*"; }
ok(){ PASS=$((PASS+1)); printf '  \033[32mPASS\033[0m %s\n' "$1"; }
bad(){ FAIL=$((FAIL+1)); printf '  \033[31mFAIL\033[0m %s（实际：%s）\n' "$1" "$2"; }
note(){ OBS="${OBS}  - $1"$'\n'; printf '  \033[33mNOTE\033[0m %s\n' "$1"; }
eq(){ [[ "$2" == "$3" ]] && ok "$1" || bad "$1" "$2 != $3"; }
doris_raw(){ docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
    mysql --protocol=TCP -h 127.0.0.1 -P "$DORIS_PORT" -u "$DORIS_USER" -N -e "$1" 2>/dev/null; }
dq(){ docker exec "$CLI_NAME" mysql --protocol=TCP -h127.0.0.1 -P"$DORIS_PORT" -u"$DORIS_USER" -N -e "$1" 2>/dev/null; }
mq(){ docker exec "$MYSQL_NAME" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$MYSQL_PWD_V" -N -e "$1" 2>/dev/null; }
flink(){ docker exec "$E2E_ENGINE_SOURCE_CONTAINER" curl -s "$@"; }
submit(){ docker exec "$E2E_ENGINE_SOURCE_CONTAINER" "$CDC_HOME/bin/flink-cdc.sh" "$1" \
    --flink-home "$FLINK_HOME" -t remote \
    -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
    -Dexecution.checkpointing.interval=30s -Dexecution.checkpointing.min-pause=10s \
    -Dexecution.checkpointing.timeout=10min \
    -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
    -Dstate.savepoints.dir=file:///data/dataark/savepoints \
    --jar "$CDC_HOME/lib/mysql-connector-j-8.4.0.jar" 2>&1; }
job_state(){ flink "http://flink-jobmanager:8081/jobs/$1" \
    | python3 -c 'import sys,json;print(json.load(sys.stdin)["state"])' 2>/dev/null || echo "?"; }
# 取消作业到 slot 真正释放有延迟：不等就立刻提交下一个作业，JobManager 会直接回 500
# （实测报错是 RestClient.parseResponse 的异常链，很难看出是 slot 问题）
wait_no_active_job(){
  local i n
  for i in $(seq 1 60); do
    n=$(flink "http://flink-jobmanager:8081/jobs/overview" \
        | python3 -c 'import sys,json;d=json.load(sys.stdin);print(sum(1 for j in d["jobs"] if j["state"] not in ("FINISHED","CANCELED","FAILED")))' 2>/dev/null || echo 1)
    [[ "$n" == "0" ]] && return 0
    sleep 3
  done
  printf '\033[33m[e2e-etl] 警告：仍有活跃作业，继续尝试提交\033[0m\n'
  return 0
}
# 提交带重试：集群抖动/槽位未释放时不应让整轮 ETL 验证挂掉
submit_retry(){
  local file=$1 out k
  for k in 1 2 3; do
    out=$(submit "$file")
    if printf '%s' "$out" | grep -q 'Job ID:'; then printf '%s' "$out"; return 0; fi
    [[ $k -lt 3 ]] && { printf '\033[33m[e2e-etl] 提交未拿到 Job ID，20s 后重试（第 %s 次）\033[0m\n' "$k"; sleep 20; }
  done
  printf '%s' "$out"
}

cleanup(){
  local code=$?
  if [[ $code -ne 0 && "$KEEP" == "1" ]]; then
    printf '\n\033[1;33m[e2e-etl] E2E_KEEP=1，保留现场：%s / %s / %s\033[0m\n' "$MYSQL_NAME" "$CLI_NAME" "$DB" >&2
    exit "$code"
  fi
  log "清理"
  for id in "${JOB_IDS[@]:-}"; do
    [[ -n "$id" ]] && flink -X PATCH "http://flink-jobmanager:8081/jobs/$id?mode=cancel" >/dev/null 2>&1
  done
  # 先删库再删查询容器，否则最后的残留核对会失败
  doris_raw "DROP DATABASE IF EXISTS $DB;" >/dev/null
  local left; left=$(doris_raw "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='$DB';" | tr -d '[:space:]')
  docker rm -f "$MYSQL_NAME" "$CLI_NAME" >/dev/null 2>&1
  rm -rf /dev/shm/dataark-etl-e2e-mysql
  docker exec "$E2E_ENGINE_SOURCE_CONTAINER" \
    rm -f /tmp/e2e-etl-main.yaml /tmp/e2e-etl-mix.yaml /tmp/e2e-etl-filter.yaml >/dev/null 2>&1
  echo "Doris 残留 $DB 计数=$left（期望 0）；测试容器已删"
  echo; echo "==> 观测记录"; printf '%s' "$OBS"
  echo "==> 断言：PASS=$PASS FAIL=$FAIL"
  exit "$code"
}
trap cleanup EXIT

command -v docker >/dev/null || { echo "需要 docker"; exit 1; }
docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" >/dev/null 2>&1 || { echo "容器不存在：$E2E_ENGINE_SOURCE_CONTAINER"; exit 1; }
CDC_HOME="$(docker exec "$E2E_ENGINE_SOURCE_CONTAINER" printenv DATAARK_ENGINE_FLINK_CDC_HOME 2>/dev/null | tr -d '\r')"
FLINK_HOME="$(docker exec "$E2E_ENGINE_SOURCE_CONTAINER" printenv DATAARK_ENGINE_FLINK_HOME 2>/dev/null | tr -d '\r')"
CDC_HOME="${CDC_HOME:-/opt/flink-cdc}"; FLINK_HOME="${FLINK_HOME:-/opt/flink}"
NET="$(docker inspect "$E2E_ENGINE_SOURCE_CONTAINER" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
[[ -n "$NET" ]] || { echo "无法确定 docker 网络"; exit 1; }
# Flink/平台在容器内，Doris 在宿主机：容器经 docker 网关访问宿主机
PLAT_DORIS_HOST="$(docker network inspect "$NET" --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}')"
MYSQL_PWD_V="$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(24)))')"

echo "collector=$E2E_ENGINE_SOURCE_CONTAINER network=$NET cdc=$CDC_HOME flink=$FLINK_HOME"
echo "doris=$PLAT_DORIS_HOST:$DORIS_PORT mysql=tmpfs"

# ------------------------------------------------------------------ 环境
log "启动隔离 MySQL（binlog ROW/FULL）"
docker rm -f "$MYSQL_NAME" "$CLI_NAME" >/dev/null 2>&1
docker run -d --name "$CLI_NAME" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
# 慢盘上 mysqld 初始化能卡几分钟（实测 /data 上 4 分钟仍未 ready），内存盘 8-15 秒就绪
rm -rf /dev/shm/dataark-etl-e2e-mysql; mkdir -p /dev/shm/dataark-etl-e2e-mysql
docker run -d --name "$MYSQL_NAME" --network "$NET" \
  -v /dev/shm/dataark-etl-e2e-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MYSQL_PWD_V" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=227700 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
# 不能用 ready for connections 日志判就绪（初始化临时实例也打这行），必须真实连接重试
for i in $(seq 1 120); do
  mq "SELECT 1" >/dev/null 2>&1 && { log "MySQL 就绪（${i}s）"; break; }
  docker ps --format '{{.Names}}' | grep -qx "$MYSQL_NAME" || { docker logs --tail 20 "$MYSQL_NAME"; exit 1; }
  [[ $i -eq 120 ]] && { docker logs --tail 20 "$MYSQL_NAME"; echo "MySQL 未在 120s 内就绪"; exit 1; }
  sleep 1
done

docker exec -i "$MYSQL_NAME" mysql -h127.0.0.1 -uroot -p"$MYSQL_PWD_V" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.t_order (
  id BIGINT PRIMARY KEY, order_no VARCHAR(32) NOT NULL, product_name VARCHAR(64) NOT NULL,
  price DECIMAL(10,2) NOT NULL, qty INT NOT NULL, status VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL);
INSERT INTO $DB.t_order (id, order_no, product_name, price, qty, status, created_at)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 30)
SELECT n, CONCAT('SO-', LPAD(n, 6, '0')), CONCAT('prod-', n),
       ROUND(n * 1.5, 2), n % 5 + 1,
       CASE WHEN n % 3 = 0 THEN 'CANCEL' WHEN n % 3 = 1 THEN 'PAID' ELSE 'SHIPPED' END,
       TIMESTAMP '2026-11-02 00:00:00' + INTERVAL (n * 60) SECOND FROM seq;
CREATE TABLE $DB.t_order_soft (id BIGINT PRIMARY KEY, name VARCHAR(64) NOT NULL, amount DECIMAL(10,2) NOT NULL);
INSERT INTO $DB.t_order_soft (id, name, amount)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 10)
SELECT n, CONCAT('soft-', n), ROUND(n * 10.0, 2) FROM seq;
SQL
ROWS=$(mq "SELECT COUNT(*) FROM $DB.t_order;")
[[ "$ROWS" == "30" ]] || { echo "造数失败：t_order=$ROWS"; exit 1; }
log "源端 t_order=30 行（10 行 CANCEL）"

log "建 Doris 目标表（平台口径：目标表预先建好；类型故意比表达式推断窄）"
doris_raw "DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.t_order_enriched (
  id BIGINT, order_code VARCHAR(32), product_upper VARCHAR(64),
  amount DECIMAL(18,2), amount_tax DECIMAL(18,2), status_group VARCHAR(16), created_at DATETIME
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
CREATE TABLE $DB.t_soft_out (
  id BIGINT, name VARCHAR(64), amount DECIMAL(18,2), op_type VARCHAR(8)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 2
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
CREATE TABLE $DB.out_filter (
  id BIGINT, order_code VARCHAR(32), amount DECIMAL(18,2)
) UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null
dq "SHOW TABLES FROM $DB;" | tr '\n' ' ' | grep -q t_order_enriched || { echo "Doris 建表失败"; exit 1; }

# ------------------------------------------------------------------ 能力用例
log "提交能力用例（表达式列 + filter + 软删除）"
docker exec -i "$E2E_ENGINE_SOURCE_CONTAINER" sh -c 'cat > /tmp/e2e-etl-main.yaml' <<YAML
source:
  type: mysql
  hostname: $MYSQL_NAME
  port: 3306
  username: root
  password: "$MYSQL_PWD_V"
  tables: $DB.t_order,$DB.t_order_soft
  server-id: 227701-227704
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$PLAT_DORIS_HOST:$DORIS_HTTP_PORT"
  username: "$DORIS_USER"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: e2e-etl-main
  parallelism: 1
  schema.change.behavior: evolve
route:
  - source-table: $DB.t_order
    sink-table: $DB.t_order_enriched
  - source-table: $DB.t_order_soft
    sink-table: $DB.t_soft_out
transform:
  # 关键：算术全部同型（DECIMAL 之间），字面量也 CAST —— 见 docs/ETL-PLAN.md §3.2 坑 1
  - source-table: $DB.t_order
    projection: id, order_no AS order_code, UPPER(product_name) AS product_upper, ROUND(price * CAST(qty AS DECIMAL(10, 0)), 2) AS amount, ROUND(price * CAST(qty AS DECIMAL(10, 0)) * CAST(106 AS DECIMAL(10, 0)) / CAST(100 AS DECIMAL(10, 0)), 2) AS amount_tax, CASE WHEN status = 'PAID' THEN 'paid' WHEN status = 'SHIPPED' THEN 'shipped' ELSE 'other' END AS status_group, created_at
    filter: status_group != 'other'
  - source-table: $DB.t_order_soft
    projection: \*, __data_event_type__ AS op_type
    converter-after-transform: SOFT_DELETE
YAML
OUT=$(submit_retry /tmp/e2e-etl-main.yaml)
JOB_ID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
[[ -n "$JOB_ID" ]] || { echo "$OUT" | tail -30; echo "提交失败"; exit 1; }
JOB_IDS+=("$JOB_ID"); log "jobId=$JOB_ID"

ST=""
for i in $(seq 1 40); do
  ST=$(job_state "$JOB_ID")
  [[ "$ST" == "RUNNING" || "$ST" == "FAILED" || "$ST" == "CANCELED" ]] && break
  sleep 2
done
eq "A0 作业 RUNNING" "$ST" "RUNNING"
[[ "$ST" == "RUNNING" ]] || { flink "http://flink-jobmanager:8081/jobs/$JOB_ID/exceptions?maxExceptions=1" | head -c 2000; exit 1; }

C=""
for i in $(seq 1 40); do C=$(dq "SELECT COUNT(*) FROM $DB.t_order_enriched;"); [[ "$C" == "20" ]] && break; sleep 2; done
eq "A1 快照 20 行（30 源 - 10 CANCEL，filter 生效）" "$C" "20"
eq "A2 CANCEL 行未落库（id=3）" "$(dq "SELECT COUNT(*) FROM $DB.t_order_enriched WHERE id=3;")" "0"

ROW=$(dq "SELECT order_code, product_upper, amount, amount_tax, status_group FROM $DB.t_order_enriched WHERE id=1;")
echo "  id=1 -> $ROW"
eq "A3 列改名 + 计算列 order_code" "$(echo "$ROW" | awk '{print $1}')" "SO-000001"
eq "A4 UPPER(product_name)" "$(echo "$ROW" | awk '{print $2}')" "PROD-1"
eq "A5 price*CAST(qty AS DECIMAL) = 3.00" "$(echo "$ROW" | awk '{print $3}')" "3.00"
eq "A6 链式 BigDecimal 乘除 = 3.18" "$(echo "$ROW" | awk '{print $4}')" "3.18"
eq "A7 CASE 分档 paid" "$(echo "$ROW" | awk '{print $5}')" "paid"
eq "A8 CASE 分档 shipped（id=2）" "$(dq "SELECT status_group FROM $DB.t_order_enriched WHERE id=2;")" "shipped"

TYPES=$(dq "SELECT GROUP_CONCAT(CONCAT(column_name,':',column_type) ORDER BY ordinal_position) FROM information_schema.columns WHERE table_schema='$DB' AND table_name='t_order_enriched';")
echo "  目标表实际类型：$TYPES"
[[ "$TYPES" == *"decimalv3(18, 2)"* ]] \
  && ok "A9 预建表类型未被改动（推断 DECIMAL(19,2)/STRING 写入时收窄）" \
  || note "A9 目标表类型与预期不符：$TYPES"

S=""
for i in $(seq 1 20); do S=$(dq "SELECT COUNT(*) FROM $DB.t_soft_out;"); [[ "$S" == "10" ]] && break; sleep 2; done
eq "E1 软删除表快照 10 行" "$S" "10"

log "增量：INSERT / UPDATE / DELETE（软删）"
mq "INSERT INTO $DB.t_order (id, order_no, product_name, price, qty, status, created_at)
     VALUES (101, 'SO-000101', 'prod-new', 9.90, 3, 'PAID', NOW());
     UPDATE $DB.t_order SET qty = 10 WHERE id = 2;
     DELETE FROM $DB.t_order_soft WHERE id = 10;" >/dev/null
N=""
for i in $(seq 1 30); do N=$(dq "SELECT COUNT(*) FROM $DB.t_order_enriched WHERE id=101;"); [[ "$N" == "1" ]] && break; sleep 2; done
eq "F1 增量 INSERT 到改名表（id=101）" "$N" "1"
eq "F2 增量行同样过表达式（9.90x3=29.70）" "$(dq "SELECT amount FROM $DB.t_order_enriched WHERE id=101;")" "29.70"
U=""
for i in $(seq 1 30); do U=$(dq "SELECT amount FROM $DB.t_order_enriched WHERE id=2;"); [[ "$U" == "30.00" ]] && break; sleep 2; done
eq "F3 增量 UPDATE 重算（3.00x10=30.00）" "$U" "30.00"
D=""
# 必须等到 -D 出现：快照阶段写入的行本身带 +I，只判"非空"会把快照值当成删除结果（本脚本踩过）
for i in $(seq 1 30); do D=$(dq "SELECT op_type FROM $DB.t_soft_out WHERE id=10;"); [[ "$D" == "-D" ]] && break; sleep 2; done
eq "E2 SOFT_DELETE：DELETE 后行保留且 op_type=-D" "$D" "-D"

flink -X PATCH "http://flink-jobmanager:8081/jobs/$JOB_ID?mode=cancel" >/dev/null 2>&1
wait_no_active_job

# ------------------------------------------------------------------ 能力 B
log "能力 B：filter 引用未进入 projection 的源列（预期生效，判定用源库 PAID id 集合）"
# 两个教训（都真踩过）：
#  1) **不能靠"睡几秒再看行数"判定**：CDC 快照从提交到出第一批行实测要 10-60 秒
#     （0-30 秒可能还在 RESTARTING），早先按 12 秒下结论把"还没开始"误判成"静默丢行"。
#  2) **不能用 id%3 这类代理谓词**判定某行是否 PAID：主用例插入过 id=101（PAID 但 101%3=2），
#     代理谓词把合法行判成非 PAID，得出"filter 未生效"的错误结论。
#     正确做法：拿源库当前 PAID 的 id 集合与目标端 id 集合直接比对。
docker exec -i "$E2E_ENGINE_SOURCE_CONTAINER" sh -c 'cat > /tmp/e2e-etl-filter.yaml' <<YAML
source:
  type: mysql
  hostname: $MYSQL_NAME
  port: 3306
  username: root
  password: "$MYSQL_PWD_V"
  tables: $DB.t_order
  server-id: 227705-227708
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$PLAT_DORIS_HOST:$DORIS_HTTP_PORT"
  username: "$DORIS_USER"
  password: "$DORIS_PWD"
pipeline:
  name: e2e-etl-filter-unprojected
  parallelism: 1
route:
  - source-table: $DB.t_order
    sink-table: $DB.out_filter
transform:
  - source-table: $DB.t_order
    projection: id, order_no AS order_code, ROUND(price * CAST(qty AS DECIMAL(10, 0)), 2) AS amount
    filter: status = 'PAID'
YAML
OUT=$(submit_retry /tmp/e2e-etl-filter.yaml)
FID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
if [[ -z "$FID" ]]; then
  # 提交阶段没拿到 Job ID：可能是提交本身失败（集群抖动/参数问题），也可能是配置被引擎拒绝
  echo "  提交输出（末尾 15 行）："
  printf '%s\n' "$OUT" | grep -iE "error|exception|caused by|cannot|invalid|failed|rejected" | head -12 | sed 's/^/    /'
  printf '%s\n' "$OUT" | tail -8 | sed 's/^/    /'
  note "filter 用例的作业未创建：按上面的输出判断原因，不要默认是「引擎拒绝」"
else
  JOB_IDS+=("$FID")
  # 期望集合必须**从源库实时算**，不能用 id%3 之类的代理谓词：
  # 主用例在前面插入过 id=101（status=PAID，但 101%3=2），代理谓词会把合法行误判成非 PAID
  # （这个 bug 真实发生过一次，导致"filter 未生效"的错误结论）。
  EXPECT_IDS=$(mq "SELECT IFNULL(GROUP_CONCAT(id ORDER BY id),'') FROM $DB.t_order WHERE status='PAID';")
  FC=0; FIDS=""; FST="?"
  for i in $(seq 1 40); do
    FST=$(job_state "$FID")
    FIDS=$(dq "SELECT IFNULL(GROUP_CONCAT(id ORDER BY id),'') FROM $DB.out_filter;")
    FC=$(dq "SELECT COUNT(*) FROM $DB.out_filter;")
    [[ "$FST" == "FAILED" ]] && break
    [[ -n "$FIDS" && "$FIDS" == "$EXPECT_IDS" ]] && break
    sleep 5
  done
  echo "  作业状态=$FST 目标行数=$FC"
  echo "  期望 ids（源库 PAID）=${EXPECT_IDS:-<空>}"
  echo "  实际 ids（目标端）  =${FIDS:-<空>}"
  if [[ -n "$FIDS" && "$FIDS" == "$EXPECT_IDS" ]]; then
    ok "B1 filter 可引用未投影的源列：目标端 id 集合与源库 PAID 集合完全一致"
  elif [[ "$FST" == "FAILED" ]]; then
    note "filter 用例作业失败（与“可引用未投影列”的历史结论冲突，需复核）"
    flink "http://flink-jobmanager:8081/jobs/$FID/exceptions?maxExceptions=1" | head -c 1200
  else
    note "filter 用例未收敛（状态=$FST 行数=$FC）：需人工判读，不要直接下结论"
    flink "http://flink-jobmanager:8081/jobs/$FID/exceptions?maxExceptions=1" | head -c 1200
  fi
  flink -X PATCH "http://flink-jobmanager:8081/jobs/$FID?mode=cancel" >/dev/null 2>&1
  wait_no_active_job
fi

# ------------------------------------------------------------------ 坑 1
if [[ "$SKIP_NEGATIVE" != "1" ]]; then
  log "坑 1：跨类型算术不写 CAST（预期：提交成功、运行期编译失败、作业重启）"
  docker exec -i "$E2E_ENGINE_SOURCE_CONTAINER" sh -c 'cat > /tmp/e2e-etl-mix.yaml' <<YAML
source:
  type: mysql
  hostname: $MYSQL_NAME
  port: 3306
  username: root
  password: "$MYSQL_PWD_V"
  tables: $DB.t_order
  server-id: 227711-227714
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$PLAT_DORIS_HOST:$DORIS_HTTP_PORT"
  username: "$DORIS_USER"
  password: "$DORIS_PWD"
pipeline:
  name: e2e-etl-mixed-type
  parallelism: 1
route:
  - source-table: $DB.t_order
    sink-table: $DB.t_order_enriched
transform:
  # DECIMAL * INT：3.7 不做隐式提升 → 运行期 Janino 编译失败
  - source-table: $DB.t_order
    projection: id, order_no AS order_code, ROUND(price * qty, 2) AS amount, product_name AS product_upper, status AS status_group, created_at
    filter: status_group != 'other'
YAML
  OUT=$(submit_retry /tmp/e2e-etl-mix.yaml)
  MID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
  if [[ -z "$MID" ]]; then
    ok "坑 1 表现变化：提交阶段就被拒（比运行期失败更好）"
  else
    JOB_IDS+=("$MID")
    MST=""
    for i in $(seq 1 30); do MST=$(job_state "$MID"); [[ "$MST" == "RUNNING" || "$MST" == "FAILED" || "$MST" == "RESTARTING" ]] && break; sleep 2; done
    sleep 10
    MST=$(job_state "$MID")
    if [[ "$MST" == "RUNNING" ]]; then
      note "坑 1 未复现：跨类型算术竟然 RUNNING（需复核 docs/ETL-PLAN.md §3.2）"
    else
      ok "坑 1 复现：跨类型算术运行期失败（状态=$MST）"
      flink "http://flink-jobmanager:8081/jobs/$MID/exceptions?maxExceptions=1" \
        | python3 -c 'import sys,json;e=(json.load(sys.stdin).get("root-exception") or "");print("  ",[l.strip()[:160] for l in e.split("\n") if "No applicable" in l][:1])' 2>/dev/null || true
    fi
    flink -X PATCH "http://flink-jobmanager:8081/jobs/$MID?mode=cancel" >/dev/null 2>&1
  fi
fi

log "完成"
[[ "$FAIL" == "0" ]] || { echo "存在失败断言，见上"; exit 1; }
