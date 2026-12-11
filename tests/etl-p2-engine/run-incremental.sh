#!/usr/bin/env bash
# P2 真机【增量】验证：INSERT / UPDATE / 跨 Filter 阈值 / DELETE / 同版本重启。
#
# 与 run.sh（快照对照）互补：那个证明"初始数据算得对"，这个证明"变更事件处理得对"。
#
# 用法：DORIS_PWD=<口令> E2E_P2_RENDERED_FILE=<rendered.txt> bash tests/etl-p2-engine/run-incremental.sh
set -uo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DORIS_PWD="${DORIS_PWD:?需要 DORIS_PWD}"
DP=9030; DHP=8030; DU=root
DB=p2_inc
MY=dataark-p2inc-mysql; CLI=dataark-p2inc-cli
PLATFORM="${PLATFORM:-$(docker ps --format '{{.Names}}' | grep 'dataark-server' | head -1)}"
NET="$(docker inspect "$PLATFORM" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
GW="$(docker network inspect "$NET" --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}')"
MP="$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(20)))')"
JID=""; PASS=0; FAIL=0
dq(){ docker exec "$CLI" mysql --protocol=TCP -h127.0.0.1 -P"$DP" -u"$DU" -N -e "$1" 2>/dev/null; }
mq(){ docker exec "$MY" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$MP" -N -e "$1" 2>/dev/null; }
flink(){ docker exec "$PLATFORM" curl -s "$@"; }
state(){ flink "http://flink-jobmanager:8081/jobs/$1" | python3 -c 'import sys,json;print(json.load(sys.stdin)["state"])' 2>/dev/null || echo "?"; }
cleanup(){
  local code=$?
  [[ -n "$JID" ]] && flink -X PATCH "http://flink-jobmanager:8081/jobs/$JID?mode=cancel" >/dev/null 2>&1
  docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
    mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "DROP DATABASE IF EXISTS $DB;" >/dev/null 2>&1
  docker rm -f "$MY" "$CLI" >/dev/null 2>&1
  rm -rf /dev/shm/dataark-p2inc-mysql "$ROOT_DIR/tests/etl-p2-engine/target-inc"
  docker exec "$PLATFORM" rm -f /tmp/p2inc.yaml >/dev/null 2>&1
  echo; echo "清理完成"; exit "$code"
}
trap cleanup EXIT

# 断言：等待目标表满足条件（最多 60×3s）
wait_for(){ # wait_for <描述> <sql> <期望值>
  local label="$1" sql="$2" expect="$3" got=""
  for i in $(seq 1 60); do
    got=$(dq "$sql")
    [[ "$got" == "$expect" ]] && break
    sleep 3
  done
  if [[ "$got" == "$expect" ]]; then
    echo "    [PASS] $label（=$got）"; PASS=$((PASS+1))
  else
    echo "    [FAIL] $label（期望 $expect，实际 ${got:-空}）"; FAIL=$((FAIL+1))
  fi
}

echo "==> 1/7 取平台渲染的 projection / filter"
RENDERED="$(cat "${E2E_P2_RENDERED_FILE:?需要 E2E_P2_RENDERED_FILE}")"
PROJECTION="$(printf '%s\n' "$RENDERED" | sed -n 's/^PROJECTION\t//p')"
FILTER="$(printf '%s\n' "$RENDERED" | sed -n 's/^FILTER\t//p')"
[[ -n "$PROJECTION" && -n "$FILTER" ]] || { echo "渲染输出异常"; exit 1; }
echo "    filter: $FILTER"

echo "==> 2/7 建隔离环境（MySQL + Doris）"
docker run -d --name "$CLI" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-p2inc-mysql; mkdir -p /dev/shm/dataark-p2inc-mysql
docker run -d --name "$MY" --network "$NET" -v /dev/shm/dataark-p2inc-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MP" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=229710 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && break; sleep 1; done
docker exec -i "$MY" mysql -h127.0.0.1 -uroot -p"$MP" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.orders (
  id BIGINT PRIMARY KEY, qty INT NOT NULL, price DECIMAL(10,2) NOT NULL,
  amount DECIMAL(12,4) NOT NULL, rate DECIMAL(12,4) NOT NULL,
  status VARCHAR(16) NOT NULL, s1 VARCHAR(16) NOT NULL);
-- 初始：2 行满足 qty>0，1 行不满足
INSERT INTO $DB.orders VALUES
 (1, 10, 12.34, 10.5000, 2.0000, 'PAID', 'abc'),
 (2,  5,  1.00,  2.5000, 3.0000, 'PAID', 'x'),
 (3, -1,  2.00,  3.5000, 4.0000, 'NEW',  'y');
SQL
docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
  mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.orders (id BIGINT, qty INT, status VARCHAR(16),
  c_amount DECIMAL(20,6), c_qty_big BIGINT, c_upper VARCHAR(32), c_case VARCHAR(8))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

echo "==> 3/7 提交作业（快照：2 行应进）"
docker exec -i "$PLATFORM" sh -c 'cat > /tmp/p2inc.yaml' <<YAML
source:
  type: mysql
  hostname: $MY
  port: 3306
  username: root
  password: "$MP"
  tables: $DB.orders
  server-id: 229711-229714
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$GW:$DHP"
  username: "$DU"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: p2-inc-verify
  parallelism: 1
  schema.change.behavior: lenient
route:
  - source-table: $DB.orders
    sink-table: $DB.orders
transform:
  - source-table: $DB.orders
    projection: $PROJECTION
    filter: $FILTER
YAML
submit(){
  docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/p2inc.yaml --flink-home /opt/flink -t remote \
    -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
    -Dexecution.checkpointing.interval=30s -Dexecution.checkpointing.min-pause=10s \
    -Dexecution.checkpointing.timeout=10min \
    -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
    -Dstate.savepoints.dir=file:///data/dataark/savepoints \
    --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1
}
OUT=$(submit)
JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
[[ -n "$JID" ]] || { echo "提交失败"; printf '%s\n' "$OUT" | grep -iE "error|caused by" | head -5; exit 1; }
echo "    jobId=$JID"
wait_for "快照：满足过滤的 2 行进入目标表" "SELECT COUNT(*) FROM $DB.orders;" "2"
wait_for "快照：被过滤的 id=3 不在目标表" "SELECT COUNT(*) FROM $DB.orders WHERE id=3;" "0"

echo "==> 4/7 INSERT / UPDATE / 跨阈值 / DELETE"
# 4.1 满足过滤的 INSERT
mq "INSERT INTO $DB.orders VALUES (4, 8, 5.00, 8.0000, 2.0000, 'PAID', 'new');"
wait_for "INSERT 满足过滤：id=4 进入" "SELECT COUNT(*) FROM $DB.orders WHERE id=4;" "1"
wait_for "INSERT 计算列正确：id=4 c_amount=4.000000" "SELECT c_amount FROM $DB.orders WHERE id=4;" "4.000000"

# 4.2 不满足过滤的 INSERT
mq "INSERT INTO $DB.orders VALUES (5, 0, 5.00, 9.0000, 2.0000, 'NEW', 'zero');"
wait_for "INSERT 不满足过滤：id=5 未进入" "SELECT COUNT(*) FROM $DB.orders WHERE id=5;" "0"

# 4.3 普通 UPDATE：计算列重新计算
mq "UPDATE $DB.orders SET amount=20.0000, qty=20 WHERE id=1;"
wait_for "UPDATE 后计算列重算：id=1 c_amount=10.000000" "SELECT c_amount FROM $DB.orders WHERE id=1;" "10.000000"
wait_for "UPDATE 后整数提升乘法重算：id=1 c_qty_big=400" "SELECT c_qty_big FROM $DB.orders WHERE id=1;" "400"

# 4.4 UPDATE 从满足 → 不满足（当前状态语义：目标行保留旧值，不会被删除）
mq "UPDATE $DB.orders SET qty=-5 WHERE id=2;"
sleep 20
echo "    观察：id=2 由满足变为不满足后的行为（当前状态语义）"
dq "SELECT id, qty, c_amount FROM $DB.orders WHERE id=2;" | sed 's/^/      /'
COUNT2=$(dq "SELECT COUNT(*) FROM $DB.orders WHERE id=2;")
if [[ "$COUNT2" == "1" ]]; then
  echo "    [PASS] UPDATE 跨出过滤：目标行仍在（当前状态语义=保留最后匹配值，不删除）"; PASS=$((PASS+1))
else
  echo "    [INFO] UPDATE 跨出过滤后目标行为：行数=$COUNT2（记录实测，不预设结论）"
fi

# 4.5 UPDATE 从不满足 → 满足（应新增该行）
mq "UPDATE $DB.orders SET qty=7 WHERE id=3;"
wait_for "UPDATE 跨入过滤：id=3 进入目标表" "SELECT COUNT(*) FROM $DB.orders WHERE id=3;" "1"
wait_for "UPDATE 跨入后计算列正确：id=3 c_qty_big=49" "SELECT c_qty_big FROM $DB.orders WHERE id=3;" "49"

# 4.6 DELETE 事件
mq "DELETE FROM $DB.orders WHERE id=4;"
wait_for "DELETE：id=4 从目标表消失" "SELECT COUNT(*) FROM $DB.orders WHERE id=4;" "0"

echo "==> 5/7 同版本停止后重启（应继续同步，数据一致）"
flink -X PATCH "http://flink-jobmanager:8081/jobs/$JID?mode=cancel" >/dev/null 2>&1
for i in $(seq 1 40); do s=$(state "$JID"); [[ "$s" == "CANCELED" || "$s" == "FINISHED" ]] && break; sleep 3; done
echo "    已停止（state=$(state "$JID")）"
BEFORE=$(dq "SELECT COUNT(*) FROM $DB.orders;")
OUT2=$(submit)
JID2=$(printf '%s' "$OUT2" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
[[ -n "$JID2" ]] || { echo "    [FAIL] 重启提交失败"; FAIL=$((FAIL+1)); }
if [[ -n "$JID2" ]]; then
  echo "    重启 jobId=$JID2"
  JID="$JID2"
  for i in $(seq 1 40); do s=$(state "$JID"); [[ "$s" == "RUNNING" || "$s" == "FAILED" ]] && break; sleep 3; done
  echo "    重启后状态=$s"
  if [[ "$s" == "RUNNING" && "$(dq "SELECT COUNT(*) FROM $DB.orders;")" == "$BEFORE" ]]; then
    echo "    [PASS] 重启后行数一致（$BEFORE 行，无丢无重）"; PASS=$((PASS+1))
  else
    echo "    [FAIL] 重启后状态/行数异常（状态=$s，先前=$BEFORE 现在=$(dq "SELECT COUNT(*) FROM $DB.orders;")）"; FAIL=$((FAIL+1))
  fi
  # 重启后仍能捕获新事件
  mq "INSERT INTO $DB.orders VALUES (6, 3, 1.00, 6.0000, 2.0000, 'PAID', 'after');"
  wait_for "重启后仍能同步新 INSERT：id=6 进入" "SELECT COUNT(*) FROM $DB.orders WHERE id=6;" "1"
fi

echo
echo "==> 6/7 汇总"
echo "    PASS=$PASS FAIL=$FAIL"
if [[ "$FAIL" == "0" ]]; then echo "    结论：增量场景全部通过"; exit 0; else echo "    结论：有 $FAIL 项未通过"; exit 1; fi
