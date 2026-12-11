#!/usr/bin/env bash
# P2 真机验证：用**平台渲染器**产出的 projection + filter 跑真实 Flink CDC 3.7.0，与 MySQL 对照。
#
# 验证点：
#   1) transform 里的计算列（ROUND 除法 / 整数提升乘法 / UPPER / CASE）真实落库且值正确；
#   2) transform.filter 真实生效（qty > 0 的行才进），且不报错；
#   3) 无 ETL 的同库另一张表仍能正常同步（不串扰）。
#
# 用法：DORIS_PWD=<口令> [JAVA_HOME_DIR=<JDK>] [E2E_P2_RENDERED_FILE=<文件>] bash tests/etl-p2-engine/run.sh
set -uo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DORIS_PWD="${DORIS_PWD:?需要 DORIS_PWD}"
DP=9030; DHP=8030; DU=root
DB=p2_verify
MY=dataark-p2-mysql; CLI=dataark-p2-cli
PLATFORM="${PLATFORM:-$(docker ps --format '{{.Names}}' | grep 'dataark-server' | head -1)}"
JAVA_HOME_DIR="${JAVA_HOME_DIR:-${JAVA_HOME:-}}"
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
  docker rm -f "$MY" "$CLI" >/dev/null 2>&1
  rm -rf /dev/shm/dataark-p2-mysql "$ROOT_DIR/tests/etl-p2-engine/target"
  docker exec "$PLATFORM" rm -f /tmp/p2.yaml >/dev/null 2>&1
  echo; echo "清理完成"; exit "$code"
}
trap cleanup EXIT

echo "==> 1/6 用平台渲染器生成 projection / filter"
if [[ -n "${E2E_P2_RENDERED_FILE:-}" ]]; then
  RENDERED="$(cat "$E2E_P2_RENDERED_FILE")"
else
  [[ -n "$JAVA_HOME_DIR" && -x "$JAVA_HOME_DIR/bin/javac" ]] || { echo "需要 JDK 或 E2E_P2_RENDERED_FILE"; exit 1; }
  ENGINE_CLASSES="$ROOT_DIR/backend/dataark-engine/target/classes"
  OUT="$ROOT_DIR/tests/etl-p2-engine/target"; mkdir -p "$OUT"
  "$JAVA_HOME_DIR/bin/javac" -cp "$ENGINE_CLASSES" -d "$OUT" "$ROOT_DIR/tests/etl-p2-engine/EtlRunner.java" || exit 1
  RENDERED="$("$JAVA_HOME_DIR/bin/java" -cp "$ENGINE_CLASSES:$OUT" EtlRunner)" || { echo "渲染失败"; exit 1; }
fi
PROJECTION="$(printf '%s\n' "$RENDERED" | sed -n 's/^PROJECTION\t//p')"
FILTER="$(printf '%s\n' "$RENDERED" | sed -n 's/^FILTER\t//p')"
MYSQL_SELECT="$(printf '%s\n' "$RENDERED" | sed -n 's/^MYSQL\t//p')"
[[ -n "$PROJECTION" && -n "$FILTER" ]] || { echo "渲染输出格式异常"; exit 1; }
echo "    projection: $PROJECTION"
echo "    filter    : $FILTER"

echo "==> 2/6 建隔离 MySQL 与数据"
docker run -d --name "$CLI" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-p2-mysql; mkdir -p /dev/shm/dataark-p2-mysql
docker run -d --name "$MY" --network "$NET" -v /dev/shm/dataark-p2-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MP" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=229700 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && { echo "    MySQL 就绪（${i}s）"; break; }; sleep 1; done
docker exec -i "$MY" mysql -h127.0.0.1 -uroot -p"$MP" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.orders (
  id BIGINT PRIMARY KEY, qty INT NOT NULL, price DECIMAL(10,2) NOT NULL,
  amount DECIMAL(12,4) NOT NULL, rate DECIMAL(12,4) NOT NULL,
  status VARCHAR(16) NOT NULL, s1 VARCHAR(16) NOT NULL);
INSERT INTO $DB.orders VALUES
 (1, 10, 12.34, 10.5000, 2.0000, 'PAID', 'abc'),
 (2,  7, 1.00,   2.5000, 3.0000, 'PAID', 'x'),
 (3, -7, 2.00,   3.5000, 4.0000, 'NEW',  'y'),
 (4,  0, 3.00,  -2.5000, 6.0000, 'NEW',  'z'),
 (5,100, 9.99,  99.9900, 99.9900,'PAID', 'q'),
 (6,  1, 0.01,   1.0000, 3.0000, 'NEW',  'w');
-- 无 ETL 的对照表
CREATE TABLE $DB.plain (id BIGINT PRIMARY KEY, note VARCHAR(32) NOT NULL);
INSERT INTO $DB.plain VALUES (1,'a'),(2,'b');
SQL

echo "==> 3/6 建 Doris 目标表（预建；计算列必须已存在）"
docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
  mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.orders (id BIGINT, qty INT, status VARCHAR(16),
  c_amount DECIMAL(20,6), c_qty_big BIGINT, c_upper VARCHAR(32), c_case VARCHAR(8))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');
CREATE TABLE $DB.plain (id BIGINT, note VARCHAR(32))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

echo "==> 4/6 提交真实作业（ETL 表 + 无 ETL 对照表）"
docker exec -i "$PLATFORM" sh -c 'cat > /tmp/p2.yaml' <<YAML
source:
  type: mysql
  hostname: $MY
  port: 3306
  username: root
  password: "$MP"
  tables: $DB.orders,$DB.plain
  server-id: 229701-229704
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$GW:$DHP"
  username: "$DU"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: p2-etl-verify
  parallelism: 1
  schema.change.behavior: lenient
route:
  - source-table: $DB.orders
    sink-table: $DB.orders
  - source-table: $DB.plain
    sink-table: $DB.plain
transform:
  - source-table: $DB.orders
    projection: $PROJECTION
    filter: $FILTER
YAML
OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/p2.yaml --flink-home /opt/flink -t remote \
  -Drest.address=flink-jobmanager -Djobmanager.rpc.address=flink-jobmanager \
  -Dexecution.checkpointing.interval=30s -Dexecution.checkpointing.min-pause=10s \
  -Dexecution.checkpointing.timeout=10min \
  -Dstate.checkpoints.dir=file:///data/dataark/checkpoints \
  -Dstate.savepoints.dir=file:///data/dataark/savepoints \
  --jar /opt/flink-cdc/lib/mysql-connector-j-8.4.0.jar 2>&1)
JID=$(printf '%s' "$OUT" | grep -oE 'Job ID: [0-9a-f]{32}' | head -1 | awk '{print $3}')
[[ -n "$JID" ]] || { echo "提交失败："; printf '%s\n' "$OUT" | grep -iE "error|caused by" | head -5; exit 1; }
echo "    jobId=$JID"
for i in $(seq 1 40); do s=$(state "$JID"); [[ "$s" == "RUNNING" || "$s" == "FAILED" ]] && break; sleep 3; done
# 过滤后只剩 qty>0 的 4 行（id=1,2,5,6）
for i in $(seq 1 60); do c=$(dq "SELECT COUNT(*) FROM $DB.orders;"); [[ "$c" == "4" ]] && break; sleep 3; done
echo "    状态=$(state "$JID") ETL 表行数=$c（期望 4：qty>0）"
if [[ "$(state "$JID")" != "RUNNING" || "$c" != "4" ]]; then
  echo "    !! 未达预期"
  flink "http://flink-jobmanager:8081/jobs/$JID/exceptions?maxExceptions=1" | python3 -c "
import sys,json
try: e=json.load(sys.stdin).get('root-exception') or ''
except Exception: e=''
print('    ' + '\n    '.join([l.strip() for l in e.split('\n') if 'Caused by' in l][:3]))
"
  exit 1
fi
# 对照表要单独等收敛：快照是按表推进的，orders 到 4 行时 plain 可能还没开始
for i in $(seq 1 60); do plain=$(dq "SELECT COUNT(*) FROM $DB.plain;"); [[ "$plain" == "2" ]] && break; sleep 3; done
echo "    对照表（无 ETL）行数=$plain（期望 2）"
if [[ "$plain" != "2" ]]; then
  echo "    !! 无 ETL 的对照表没有同步完整（可能被 ETL 配置影响）"
  exit 1
fi

echo "==> 5/6 逐列对照 + 过滤语义"
PYTHONUTF8=1 python3 - "$DP" "$DORIS_PWD" "$MP" "$DB" "$MYSQL_SELECT" <<'PY'
import subprocess, sys, decimal
dp, dpwd, mypwd, db, mysql_select = sys.argv[1:6]
COLS = ["id","qty","status","c_amount","c_qty_big","c_upper","c_case"]

def q(container, pw, sql, port=None):
    args = ["docker","exec","-e","MYSQL_PWD="+pw, container, "mysql","--protocol=TCP","-h127.0.0.1"]
    if port: args += ["-P", port]
    args += ["-u","root","-N","-e", sql]
    p = subprocess.run(args, capture_output=True, text=True)
    if p.returncode != 0:
        print("    !! SQL 失败：", p.stderr.strip()[:300]); sys.exit(1)
    return p.stdout.strip()

doris = q("dataark-p2-cli", dpwd, "SELECT %s FROM %s.orders ORDER BY id" % (",".join(COLS), db), dp)
# MySQL 侧：只对 qty>0 的行算（与 filter 一致）
mysql = q("dataark-p2-mysql", mypwd,
          "SELECT id, qty, status, %s FROM %s.orders WHERE qty > 0 ORDER BY id" % (mysql_select, db))

drows = {r.split("\t")[0]: r.split("\t") for r in doris.split("\n") if r.strip()}
mrows = {r.split("\t")[0]: r.split("\t") for r in mysql.split("\n") if r.strip()}
if not drows or not mrows:
    print("    !! 空结果集不得判为通过（doris=%d, mysql=%d）" % (len(drows), len(mrows))); sys.exit(1)

print("    %-3s %-10s %-26s %-26s %s" % ("id","列","Doris(CDC)","MySQL","结果"))
bad = 0
for rid in sorted(mrows, key=int):
    for i, col in enumerate(COLS):
        dv = drows.get(rid, [None]*len(COLS))[i] if rid in drows else None
        mv = mrows[rid][i]
        if dv is None:
            verdict = "缺失"; bad += 1
        elif dv.upper() == mv.upper():
            verdict = "一致"
        else:
            try:
                same = decimal.Decimal(dv) == decimal.Decimal(mv)
            except Exception:
                same = dv == mv
            verdict = "一致" if same else "**不一致**"
            if not same: bad += 1
        print("    %-3s %-10s %-26s %-26s %s" % (rid, col, dv, mv, verdict))

# 过滤语义：被过滤掉的行（qty<=0）不得出现在目标表
filtered = {r.split("\t")[0] for r in doris.split("\n") if r.strip()}
for expect_absent in ("3", "4"):
    if expect_absent in filtered:
        print("    !! 被过滤的行 %s 出现在目标表（filter 未生效）" % expect_absent); bad += 1
print()
print("    结论：%s" % ("全部一致，且过滤生效" if bad == 0 else "%d 处不一致" % bad))
sys.exit(0 if bad == 0 else 1)
PY
RC=$?

echo "==> 6/6 清理"
exit "$RC"
