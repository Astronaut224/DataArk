#!/usr/bin/env bash
# P1 真实引擎验证：用**平台渲染器**产出的表达式跑真实 Flink CDC，并与 MySQL 逐列对照。
#
# 覆盖的白名单能力：列直通、同型算术（含整数提升）、CAST、ROUND、除法（ROUND 包裹）、UPPER、CASE。
# 判定：目标端每一列都必须与 MySQL 用**同一份渲染文本**算出的值一致。
#
# 用法：DORIS_PWD=<口令> [JAVA_HOME_DIR=<带 javac 的 JDK>] bash tests/etl-p1-engine/run.sh
# 依赖：docker、宿主 python3、JDK（编译 RenderRunner）、已构建的 dataark-engine 类
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DORIS_PWD="${DORIS_PWD:?需要 DORIS_PWD（Doris root 口令）}"
DP=9030; DHP=8030; DU=root
DB=p1_verify
MY=dataark-p1-mysql; CLI=dataark-p1-cli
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
  rm -rf /dev/shm/dataark-p1-mysql "$ROOT_DIR/tests/etl-p1-engine/target"
  docker exec "$PLATFORM" rm -f /tmp/p1.yaml >/dev/null 2>&1
  echo; echo "清理完成"; exit "$code"
}
trap cleanup EXIT

command -v docker >/dev/null || { echo "需要 docker"; exit 1; }

echo "==> 1/6 用平台渲染器生成投影（CDC 与 MySQL 两侧）"
# 两种模式：
#   A) 本机有 JDK：直接编译并运行 RenderRunner（开发机）
#   B) 本机无 JDK（服务器）：用 E2E_P1_RENDERED_FILE 指向**已由平台代码渲染**的结果文件
#      （渲染方式见 README：把引擎 jar 与 RenderRunner.class 拷进容器，用容器里的 JRE 跑）
# 两种模式的共同点：投影文本一定来自 com.dataark.engine.etl.ExpressionCompiler，不是手抄的
if [[ -n "${E2E_P1_RENDERED_FILE:-}" ]]; then
  [[ -f "$E2E_P1_RENDERED_FILE" ]] || { echo "找不到渲染结果文件：$E2E_P1_RENDERED_FILE"; exit 1; }
  RENDERED="$(cat "$E2E_P1_RENDERED_FILE")"
  echo "    使用预渲染结果：$E2E_P1_RENDERED_FILE"
else
  [[ -n "$JAVA_HOME_DIR" && -x "$JAVA_HOME_DIR/bin/javac" ]] \
    || { echo "需要 JAVA_HOME_DIR 指向带 javac 的 JDK，或设置 E2E_P1_RENDERED_FILE"; exit 1; }
  ENGINE_CLASSES="$ROOT_DIR/backend/dataark-engine/target/classes"
  [[ -d "$ENGINE_CLASSES" ]] || { echo "先构建引擎：cd backend && mvn -o -q -pl dataark-engine compile"; exit 1; }
  OUT_DIR="$ROOT_DIR/tests/etl-p1-engine/target"
  mkdir -p "$OUT_DIR"
  "$JAVA_HOME_DIR/bin/javac" -cp "$ENGINE_CLASSES" -d "$OUT_DIR" \
    "$ROOT_DIR/tests/etl-p1-engine/RenderRunner.java" || exit 1
  RENDERED="$("$JAVA_HOME_DIR/bin/java" -cp "$ENGINE_CLASSES:$OUT_DIR" RenderRunner)" || {
    echo "渲染失败（见上）"; exit 1; }
fi
CDC_PROJECTION="$(printf '%s\n' "$RENDERED" | sed -n 's/^CDC\t//p')"
MYSQL_SELECT="$(printf '%s\n' "$RENDERED" | sed -n 's/^MYSQL\t//p')"
[[ -n "$CDC_PROJECTION" && -n "$MYSQL_SELECT" ]] || { echo "渲染输出格式异常"; exit 1; }
echo "    CDC  : $CDC_PROJECTION"
echo "    MySQL: $MYSQL_SELECT"

echo "==> 2/6 建隔离 MySQL 与数据"
docker run -d --name "$CLI" --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 sleep 3600 >/dev/null
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-p1-mysql; mkdir -p /dev/shm/dataark-p1-mysql
docker run -d --name "$MY" --network "$NET" -v /dev/shm/dataark-p1-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$MP" -e MYSQL_ROOT_HOST=% mysql:8.0 \
  --server-id=229600 --log-bin=mysql-bin --binlog-format=ROW --binlog-row-image=FULL \
  --default-authentication-plugin=mysql_native_password --sync-binlog=0 \
  --innodb-buffer-pool-size=128M --innodb-redo-log-capacity=67108864 >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && { echo "    MySQL 就绪（${i}s）"; break; }; sleep 1; done
docker exec -i "$MY" mysql -h127.0.0.1 -uroot -p"$MP" >/dev/null 2>&1 <<SQL
CREATE DATABASE IF NOT EXISTS $DB;
CREATE TABLE $DB.t_e (id BIGINT PRIMARY KEY,
  i1 INT NOT NULL, i2 INT NOT NULL,
  d1 DECIMAL(12,4) NOT NULL, d2 DECIMAL(12,4) NOT NULL,
  s1 VARCHAR(16) NOT NULL);
INSERT INTO $DB.t_e VALUES
 (1,  10,      3,   10.5000, 2.0000, 'abc'),
 (2,   7,      2,    2.5000, 3.0000, 'x'),
 (3,  -7,      2,    3.5000, 4.0000, 'y'),
 (4,   0,      5,   -2.5000, 6.0000, 'z'),
 (5, 100,    100,   99.9900, 99.9900,'q'),
 (6,   1,      1,    1.0000, 3.0000, 'w'),
 (9, 2000000000, 2,  0.0100, 0.0300, 'big');
SQL
echo "    源端 $(mq "SELECT COUNT(*) FROM $DB.t_e;") 行（含 2000000000 这类溢出边界）"

echo "==> 3/6 建 Doris 目标表（预建，宽类型，只做验证用）"
docker run --rm --network host -e MYSQL_PWD="$DORIS_PWD" mysql:8.0 \
  mysql --protocol=TCP -h 127.0.0.1 -P "$DP" -u "$DU" -N -e "
DROP DATABASE IF EXISTS $DB; CREATE DATABASE $DB;
CREATE TABLE $DB.t_e_out (
  id BIGINT, c_add BIGINT, c_mul BIGINT, c_cast DECIMAL(20,4),
  c_dadd DECIMAL(30,10), c_dmul DECIMAL(38,10), c_round DECIMAL(20,10),
  c_div DECIMAL(20,10), c_upper VARCHAR(32), c_case VARCHAR(8))
  UNIQUE KEY(id) DISTRIBUTED BY HASH(id) BUCKETS 1
  PROPERTIES('replication_num'='1','enable_unique_key_merge_on_write'='true');" >/dev/null

echo "==> 4/6 提交真实 CDC 作业"
docker exec -i "$PLATFORM" sh -c 'cat > /tmp/p1.yaml' <<YAML
source:
  type: mysql
  hostname: $MY
  port: 3306
  username: root
  password: "$MP"
  tables: $DB.t_e
  server-id: 229601-229604
  server-time-zone: UTC
sink:
  type: doris
  fenodes: "$GW:$DHP"
  username: "$DU"
  password: "$DORIS_PWD"
  table.create.properties.light_schema_change: true
  table.create.properties.replication_num: 1
pipeline:
  name: p1-engine-verify
  parallelism: 1
  schema.change.behavior: lenient
route:
  - source-table: $DB.t_e
    sink-table: $DB.t_e_out
transform:
  - source-table: $DB.t_e
    projection: $CDC_PROJECTION
YAML
OUT=$(docker exec "$PLATFORM" /opt/flink-cdc/bin/flink-cdc.sh /tmp/p1.yaml --flink-home /opt/flink -t remote \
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
for i in $(seq 1 60); do c=$(dq "SELECT COUNT(*) FROM $DB.t_e_out;"); [[ "$c" == "7" ]] && break; sleep 3; done
echo "    状态=$(state "$JID") 目标行数=$c（期望 7）"
if [[ "$(state "$JID")" != "RUNNING" || "$c" != "7" ]]; then
  echo "    !! 作业未达预期"
  flink "http://flink-jobmanager:8081/jobs/$JID/exceptions?maxExceptions=1" | python3 -c "
import sys,json
try: e=json.load(sys.stdin).get('root-exception') or ''
except Exception: e=''
print('    ' + '\n    '.join([l.strip() for l in e.split('\n') if 'Caused by' in l][:3]))
"
  exit 1
fi

echo "==> 5/6 逐列对照（Doris 实际值 vs MySQL 用同一份渲染文本算出的值）"
PYTHONUTF8=1 python3 - "$DP" "$DORIS_PWD" "$MP" "$DB" "$MYSQL_SELECT" <<'PY'
import subprocess, sys, decimal

dp, dpwd, mypwd, db, mysql_select = sys.argv[1:6]
COLS = ["id","c_add","c_mul","c_cast","c_dadd","c_dmul","c_round","c_div","c_upper","c_case"]

def q(container, pw, sql, port=None):
    args = ["docker","exec","-e","MYSQL_PWD="+pw, container,
            "mysql","--protocol=TCP","-h127.0.0.1"]
    if port: args += ["-P", port]
    args += ["-u","root","-N","-e", sql]
    p = subprocess.run(args, capture_output=True, text=True)
    if p.returncode != 0:
        # 查询失败必须让整轮失败：空结果集会让下面的循环"零行通过"，变成假绿
        print("    !! SQL 失败：", p.stderr.strip()[:300])
        sys.exit(1)
    return p.stdout.strip()

doris = q("dataark-p1-cli", dpwd, "SELECT %s FROM %s.t_e_out ORDER BY id" % (",".join(COLS), db), dp)
mysql = q("dataark-p1-mysql", mypwd, "SELECT %s FROM %s.t_e ORDER BY id" % (mysql_select, db))

drows = {r.split("\t")[0]: r.split("\t") for r in doris.split("\n") if r.strip()}
mrows = {r.split("\t")[0]: r.split("\t") for r in mysql.split("\n") if r.strip()}

if not drows or not mrows:
    print("    !! 两侧都应有数据（Doris=%d 行，MySQL=%d 行）——空结果集不得判为通过" % (len(drows), len(mrows)))
    sys.exit(1)
if len(drows) != len(mrows):
    print("    !! 行数不一致：Doris=%d / MySQL=%d" % (len(drows), len(mrows)))
    sys.exit(1)
print("    %-3s %-8s %-24s %-24s %s" % ("id","列","Doris(CDC)","MySQL","结果"))
bad = 0
for rid in sorted(mrows, key=int):
    for i, col in enumerate(COLS):
        dv = drows.get(rid, [None]*len(COLS))[i] if rid in drows else None
        mv = mrows[rid][i]
        if dv is None:
            verdict = "缺失"
            bad += 1
        elif dv.upper() == mv.upper():
            verdict = "一致"
        else:
            try:
                same = decimal.Decimal(dv) == decimal.Decimal(mv)
            except Exception:
                same = dv == mv
            verdict = "一致" if same else "**不一致**"
            if not same: bad += 1
        print("    %-3s %-8s %-24s %-24s %s" % (rid, col, dv, mv, verdict))
print()
if bad == 0:
    print("    结论：全部一致（%d 行 × %d 列）" % (len(mrows), len(COLS)))
else:
    print("    结论：%d 处不一致" % bad)
sys.exit(0 if bad == 0 else 1)
PY
RC=$?

echo "==> 6/6 清理"
exit "$RC"
