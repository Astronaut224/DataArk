#!/usr/bin/env bash
# R4 数值语义矩阵（P0/R4）：同一批边界数据同时喂给 CDC 与 MySQL，逐格比对。
#
# 源数据**不含** NULL 行与除零行——它们在 CDC 上会直接抛异常打死作业
# （实测：NULL+2 → NPE；x/0 → ArithmeticException），那样就拿不到矩阵。
# 这两类语义见 docs/ETL-PLAN.md §6.13（已单独实测）。
#
# 用法：DORIS_PWD=<口令> bash tests/etl-numeric-semantics/run.sh
# 依赖：docker、宿主 python3；会自建 MySQL 容器与 Doris 库，跑完全删。
set -uo pipefail
DORIS_PWD="${DORIS_PWD:?}"; DP=9030; DHP=8030; DU=root
DB=r4a_verify; MY=dataark-r4a-mysql; CLI=dataark-r4a-cli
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
  docker rm -f "$MY" "$CLI" >/dev/null 2>&1; rm -rf /dev/shm/dataark-r4a-mysql
  docker exec "$PLATFORM" rm -f /tmp/r4a.yaml >/dev/null 2>&1
  echo; echo "清理完成"; exit "$code"
}
trap cleanup EXIT
docker run -d --name "$CLI" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-r4a-mysql; mkdir -p /dev/shm/dataark-r4a-mysql
docker run -d --name "$MY" --network "$NET" -v /dev/shm/dataark-r4a-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MP" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=229400 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && { echo "MySQL 就绪（${i}s）"; break; }; sleep 1; done
docker exec -i "$MY" mysql -h127.0.0.1 -uroot -p"$MP" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.t_e (id BIGINT PRIMARY KEY, i1 INT NULL, i2 INT NULL,
  d1 DECIMAL(12,4) NULL, d2 DECIMAL(12,4) NULL, s1 VARCHAR(16) NULL);
INSERT INTO $DB.t_e VALUES
 (1,  10, 3,   10.5000, 2.0000, 'abc'),
 (2,   7, 2,    2.5000, 3.0000, 'x'),
 (3,  -7, 2,    3.5000, 4.0000, 'y'),
 (4,   0, 5,   -2.5000, 6.0000, 'z'),
 (5, 100,100,  99.9900, 99.9900,'q'),
 (6,   1, 1,    1.0000, 3.0000, 'w'),
 (9, 2000000000, 2, 0.0100, 0.0300, 'big');
SQL
docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
  mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.t_e_out (id BIGINT,
  c_i_add BIGINT, c_i_mul BIGINT, c_i_div DECIMAL(30,10),
  c_d_add DECIMAL(38,10), c_d_mul DECIMAL(38,10), c_d_div DECIMAL(38,10),
  c_round0 DECIMAL(38,10), c_round2 DECIMAL(38,10),
  c_cast DECIMAL(20,4), c_case VARCHAR(16))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

PROJ="id, i1 + i2 AS c_i_add, i1 * i2 AS c_i_mul, CAST(i1 AS DECIMAL(30,10)) / CAST(i2 AS DECIMAL(30,10)) AS c_i_div, d1 + d2 AS c_d_add, d1 * d2 AS c_d_mul, d1 / d2 AS c_d_div, ROUND(d1, 0) AS c_round0, ROUND(d1 / d2, 2) AS c_round2, CAST(i1 AS DECIMAL(20,4)) AS c_cast, CASE WHEN i1 > 0 THEN 'pos' WHEN i1 = 0 THEN 'zero' ELSE 'neg' END AS c_case"
docker exec -i "$PLATFORM" sh -c 'cat > /tmp/r4a.yaml' <<YAML
source:
  type: mysql
  hostname: $MY
  port: 3306
  username: root
  password: "$MP"
  tables: $DB.t_e
  server-id: 229401-229404
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$GW:$DHP"
  username: "$DU"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: r4a-semantics
  parallelism: 1
  schema.change.behavior: lenient
route:
  - source-table: $DB.t_e
    sink-table: $DB.t_e_out
transform:
  - source-table: $DB.t_e
    projection: $PROJ
YAML
OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/r4a.yaml --flink-home /opt/flink -t remote \
  -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
  -Dexecution.checkpointing.interval=30s -Dexecution.checkpointing.min-pause=10s \
  -Dexecution.checkpointing.timeout=10min \
  -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
  -Dstate.savepoints.dir=file:///data/dataark/savepoints \
  --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1)
JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
[[ -n "$JID" ]] || { echo "$OUT" | tail -15; exit 1; }
echo "jobId=$JID"
for i in $(seq 1 40); do s=$(state "$JID"); [[ "$s" == "RUNNING" || "$s" == "FAILED" ]] && break; sleep 3; done
for i in $(seq 1 60); do c=$(dq "SELECT COUNT(*) FROM $DB.t_e_out;"); [[ "$c" == "7" ]] && break; sleep 3; done
echo "状态=$(state "$JID") 目标行数=$c（期望 7，源数据已去掉 NULL 行与除零行）"
if [[ "$(state "$JID")" != "RUNNING" ]]; then
  flink "http://flink-jobmanager:8081/jobs/$JID/exceptions?maxExceptions=1" | python3 -c "
import sys,json
try: e=json.load(sys.stdin).get('root-exception') or ''
except Exception: e=''
print('  ' + '\n  '.join([l.strip() for l in e.split('\n') if 'Caused by' in l][:4]))
"
fi

echo
echo "======== 比对：Doris(CDC) vs MySQL 自己算的 ========"
PYTHONUTF8=1 python3 - "$DP" "$DORIS_PWD" "$MP" "$DB" <<'PY'
import subprocess, sys, decimal
dp,dpwd,mypwd,db = sys.argv[1:5]
def run(args, pw):
    p=subprocess.run(args, capture_output=True, text=True)
    return p.stdout.strip()
doris=run(["docker","exec","dataark-r4a-cli","mysql","--protocol=TCP","-h127.0.0.1","-P",dp,
           "-u","root","-N","-e",
           "SELECT id,c_i_add,c_i_mul,c_i_div,c_d_add,c_d_mul,c_d_div,c_round0,c_round2,c_cast,c_case FROM %s.t_e_out ORDER BY id"%db], dpwd)
mysql=run(["docker","exec","dataark-r4a-mysql","mysql","--protocol=TCP","-h127.0.0.1","-u","root",
           "-p"+mypwd,"-N","-e",
           "SELECT id,i1+i2,i1*i2,i1/i2,d1+d2,d1*d2,d1/d2,ROUND(d1,0),ROUND(d1/d2,2),CAST(i1 AS DECIMAL(20,4)),CASE WHEN i1>0 THEN 'pos' WHEN i1=0 THEN 'zero' ELSE 'neg' END FROM %s.t_e ORDER BY id"%db], None)
cols=["i_add","i_mul","i_div","d_add","d_mul","d_div","round0","round2","cast","case"]
dm={r.split("\t")[0]: r.split("\t") for r in doris.split("\n") if r.strip()}
mm={r.split("\t")[0]: r.split("\t") for r in mysql.split("\n") if r.strip()}
diffs=0
print("%-3s %-8s %-26s %-26s %s" % ("id","列","Doris(CDC)","MySQL","判定"))
for rid in sorted(mm, key=int):
    for i,c in enumerate(cols, start=1):
        dv=dm.get(rid,[None]*11)[i] if rid in dm else None
        mv=mm[rid][i]
        if dv in (None,"NULL") and mv=="NULL": verdict="都NULL"
        elif dv in (None,"NULL") or mv=="NULL": verdict="**不同**"; diffs+=1
        else:
            try: same = decimal.Decimal(dv)==decimal.Decimal(mv)
            except Exception: same = dv==mv
            verdict="一致" if same else "**不同**"
            if not same: diffs+=1
        print("%-3s %-8s %-26s %-26s %s" % (rid,c,dv,mv,verdict))
print("\n差异格数=%d" % diffs)
PY

echo
echo "======== 每列的 Doris 实际类型（看 scale 是否被扩/缩） ========"
dq "SELECT GROUP_CONCAT(CONCAT(column_name,':',column_type) ORDER BY ordinal_position) FROM information_schema.columns WHERE table_schema='$DB' AND table_name='t_e_out';"
echo
echo "MySQL 侧结果类型（对照 scale）："
mq "SELECT d1*d2, d1/d2, i1/i2 FROM $DB.t_e WHERE id=1;"
