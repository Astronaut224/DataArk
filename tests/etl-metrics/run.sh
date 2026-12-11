#!/usr/bin/env bash
# R3 实时侧指标探针（P0/R3）：
#   1) 枚举 sink 算子的全部指标，确认 Doris 专有计数器（过滤行/加载行）是否存在；
#   2) 用 ?get= 读通用计数器的真实取值；
#   3) 注入一条坏数据，验证它是否被静默跳过、目标行数是否变化、checkpoint 是否失败。
#
# 用法：DORIS_PWD=<口令> bash tests/etl-metrics/run.sh
# 依赖：docker、宿主 python3；自建 MySQL 容器与 Doris 库，跑完全删。
set -uo pipefail
DORIS_PWD="${DORIS_PWD:?}"; DP=9030; DHP=8030; DU=root
DB=r3v_verify; MY=dataark-r3v-mysql; CLI=dataark-r3v-cli
PLATFORM="${PLATFORM:-$(docker ps --format '{{.Names}}' | grep 'dataark-server' | head -1)}"
NET="$(docker inspect "$PLATFORM" --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')"
GW="$(docker network inspect "$NET" --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}')"
MP="$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(20)))')"
JID=""
dq(){ docker exec "$CLI" mysql --protocol=TCP -h127.0.0.1 -P"$DP" -u"$DU" -N -e "$1" 2>/dev/null; }
mq(){ docker exec "$MY" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$MP" -N -e "$1" 2>/dev/null; }
flink(){ docker exec "$PLATFORM" curl -s "$@"; }
state(){ flink "http://flink-jobmanager:8081/jobs/$1" | python3 -c 'import sys,json;print(json.load(sys.stdin)["state"])' 2>/dev/null || echo "?"; }
cleanup(){
  local code=$?
  [[ -n "$JID" ]] && flink -X PATCH "http://flink-jobmanager:8081/jobs/$JID?mode=cancel" >/dev/null 2>&1
  docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
    mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "DROP DATABASE IF EXISTS $DB;" >/dev/null 2>&1
  docker rm -f "$MY" "$CLI" >/dev/null 2>&1; rm -rf /dev/shm/dataark-r3v-mysql
  docker exec "$PLATFORM" rm -f /tmp/r3v.yaml >/dev/null 2>&1
  echo; echo "清理完成"; exit "$code"
}
trap cleanup EXIT
docker run -d --name "$CLI" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-r3v-mysql; mkdir -p /dev/shm/dataark-r3v-mysql
docker run -d --name "$MY" --network "$NET" -v /dev/shm/dataark-r3v-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MP" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=229300 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && break; sleep 1; done
docker exec -i "$MY" mysql -h127.0.0.1 -uroot -p"$MP" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.t_q (id BIGINT PRIMARY KEY, name VARCHAR(64) NOT NULL, amount VARCHAR(64) NOT NULL);
INSERT INTO $DB.t_q VALUES (1,'ok-1','1.00');
SQL
docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
  mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.t_q (id BIGINT, name VARCHAR(8), amount DECIMAL(6,2))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null
docker exec -i "$PLATFORM" sh -c 'cat > /tmp/r3v.yaml' <<YAML
source:
  type: mysql
  hostname: $MY
  port: 3306
  username: root
  password: "$MP"
  tables: $DB.t_q
  server-id: 229301-229304
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$GW:$DHP"
  username: "$DU"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: r3v-metrics
  parallelism: 1
  schema.change.behavior: lenient
route:
  - source-table: $DB.t_q
    sink-table: $DB.t_q
YAML
OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/r3v.yaml --flink-home /opt/flink -t remote \
  -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
  -Dexecution.checkpointing.interval=20s -Dexecution.checkpointing.min-pause=5s \
  -Dexecution.checkpointing.timeout=10min \
  -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
  -Dstate.savepoints.dir=file:///data/dataark/savepoints \
  --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1)
JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
if [[ -z "$JID" ]]; then
  echo "首次提交失败，20s 后重试。输出末尾 20 行："
  printf '%s\n' "$OUT" | tail -20
  sleep 20
  OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/r3v.yaml --flink-home /opt/flink -t remote \
    -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
    -Dexecution.checkpointing.interval=20s -Dexecution.checkpointing.min-pause=5s \
    -Dexecution.checkpointing.timeout=10min \
    -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
    -Dstate.savepoints.dir=file:///data/dataark/savepoints \
    --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1)
  JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
fi
[[ -n "$JID" ]] || { echo "重试仍失败："; printf '%s\n' "$OUT" | tail -20; exit 1; }
echo "jobId=$JID"
for i in $(seq 1 40); do s=$(state "$JID"); [[ "$s" == "RUNNING" ]] && break; sleep 3; done
for i in $(seq 1 40); do c=$(dq "SELECT COUNT(*) FROM $DB.t_q;"); [[ "$c" == "1" ]] && break; sleep 3; done
SVID=$(flink "http://flink-jobmanager:8081/jobs/$JID" | python3 -c "
import sys,json
d=json.load(sys.stdin)
for v in d.get('vertices',[]):
    if 'Sink' in v['name']: print(v['id']); break
")
echo "sink vertex=$SVID 快照行数=$c"

read_metrics(){
  flink "http://flink-jobmanager:8081/jobs/$JID/vertices/$SVID/metrics?get=0.Sink_Writer__Flink_CDC_Event_Sink__doris.numRecordsIn,0.Sink_Writer__Flink_CDC_Event_Sink__doris.numRecordsSend,0.Sink_Writer__Flink_CDC_Event_Sink__doris.numRecordsSendErrors,0.Sink_Writer__Flink_CDC_Event_Sink__doris.numBytesSend" \
  | python3 -c "
import sys,json
try: d=json.load(sys.stdin)
except Exception: print('    (非JSON)'); raise SystemExit
for m in (d if isinstance(d,list) else []):
    print('    %-70s %s' % (m.get('id'), m.get('value')))
"
}
echo
echo "=== 枚举 sink 全部指标（找 Doris 专有计数器）==="
flink "http://flink-jobmanager:8081/jobs/$JID/vertices/$SVID/metrics" | python3 -c "
import sys,json
try: d=json.load(sys.stdin)
except Exception: print('  (非 JSON)'); raise SystemExit
ms=d if isinstance(d,list) else d.get('metrics',[])
ids=[str(m.get('id','')) for m in ms]
proprietary=[i for i in ids if any(k in i.lower() for k in
   ('filtered','loadedrows','totaltrows','totalrows','flushloaded','unselected','streamload'))]
print('  指标总数=%d' % len(ms))
print('  Doris 专有计数器命中=%d %s' % (len(proprietary), proprietary[:5]))
if proprietary:
    print('  ** 结论：存在专有计数器，平台可直接采集（请更新 docs/ETL-PLAN.md §6.12）')
else:
    print('  ** 结论：不存在专有计数器（过滤行/加载行不可采集），只能用通用指标 + checkpoint 失败 + ErrorURL')
"

echo
echo "=== 健康态（1 行已落库）==="; read_metrics
echo "  目标行数=$(dq "SELECT COUNT(*) FROM $DB.t_q;")"

echo
echo "=== 注入 1 行坏数据（name 超长）后 ==="
mq "INSERT INTO $DB.t_q VALUES (2,'this-name-is-way-too-long','2.00');" >/dev/null
sleep 30
read_metrics
echo "  作业状态=$(state "$JID") 目标行数=$(dq "SELECT COUNT(*) FROM $DB.t_q;")"
echo "  checkpoint：$(flink "http://flink-jobmanager:8081/jobs/$JID/checkpoints" | python3 -c "
import sys,json
d=json.load(sys.stdin); c=d.get('counts',{})
print('total=%s completed=%s failed=%s restored=%s' % (c.get('total'),c.get('completed'),c.get('failed'),c.get('restored')))
" 2>/dev/null)"

echo
echo "=== 再注入 1 行正常数据（坏行仍在源端）==="
mq "INSERT INTO $DB.t_q VALUES (3,'ok-3','3.00');" >/dev/null
sleep 30
read_metrics
echo "  作业状态=$(state "$JID") 目标行数=$(dq "SELECT COUNT(*) FROM $DB.t_q;") ids=$(dq "SELECT GROUP_CONCAT(id ORDER BY id) FROM $DB.t_q;")"
