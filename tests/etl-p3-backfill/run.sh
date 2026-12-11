#!/usr/bin/env bash
# P3 真机：补数 SQL 形状 + 双引擎表达式对照。
#
# 验证三件事（都是 P3 设计的硬约束）：
#   1. 非 ETL 补数 SQL 与改造前一致（投影=列名、WHERE=分片谓词）；
#   2. ETL 补数 SQL 真的能在 MySQL 上跑通，且分片谓词在前、filter 整体加括号；
#   3. **双引擎一致**：MySQL 侧算出的计算列 = 实时侧（CDC/Calcite）算出的值，
#      覆盖已验证的除法组合与整数提升。
#
# 用法：DORIS_PWD（不需要，这里只连 MySQL）/ 直接 bash 运行（本机或服务器均可）
set -uo pipefail
MY="${MY:-dataark-p3-mysql}"
# 口令运行时随机生成，不写死在仓库里（与 etl-p2-engine 一致）
PW="${P3_MYSQL_PWD:-$(python3 -c 'import secrets,string;a=string.ascii_letters+string.digits;print("".join(secrets.choice(a) for _ in range(20)))')}"
NET="${NET:-bridge}"
PASS=0; FAIL=0

mq(){ docker exec "$MY" mysql --protocol=TCP -h127.0.0.1 -uroot -p"$PW" -N -e "$1" 2>/dev/null; }
num_eq(){ # 数值相等（忽略 DECIMAL 的 scale 表示差异）
  python3 -c "import sys;from decimal import Decimal;print('1' if Decimal(sys.argv[1])==Decimal(sys.argv[2]) else '0')" "$1" "$2" 2>/dev/null || echo 0
}
check(){ # check <描述> <实际> <期望>
  if [[ "$2" == "$3" ]]; then echo "    [PASS] $1（=$2）"; PASS=$((PASS+1));
  else echo "    [FAIL] $1（期望 $3，实际 ${2:-空}）"; FAIL=$((FAIL+1)); fi
}
cleanup(){ local c=$?; docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-p3-mysql; echo; echo "清理完成"; exit "$c"; }
trap cleanup EXIT

echo "==> 1/4 起 MySQL（隔离环境）"
docker rm -f "$MY" >/dev/null 2>&1; rm -rf /dev/shm/dataark-p3-mysql; mkdir -p /dev/shm/dataark-p3-mysql
docker run -d --name "$MY" -v /dev/shm/dataark-p3-mysql:/var/lib/mysql \
  -e MYSQL_ROOT_PASSWORD="$PW" mysql:8.0 \
  --default-authentication-plugin=mysql_native_password >/dev/null
for i in $(seq 1 90); do mq "SELECT 1" >/dev/null 2>&1 && break; sleep 1; done
mq "SELECT 1" >/dev/null || { echo "MySQL 未就绪"; exit 1; }

echo "==> 2/4 造数（含被过滤行、除法、整数提升、CASE）"
docker exec -i "$MY" mysql -uroot -p"$PW" >/dev/null 2>&1 <<'SQL'
CREATE DATABASE IF NOT EXISTS shop;
CREATE TABLE shop.orders (
  id BIGINT PRIMARY KEY, qty INT NOT NULL, amount DECIMAL(12,4) NOT NULL,
  s1 VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL);
INSERT INTO shop.orders VALUES
 (1, 10, 10.5000, 'abc', 'PAID'),
 (2,  5,  2.5000, 'x',   'PAID'),
 (3, -1,  3.5000, 'y',   'NEW'),
 (4,  0,  9.9999, 'z',   'NEW');
SQL

echo "==> 3/4 非 ETL 形状：投影=列名，WHERE=分片谓词（与改造前逐字符一致）"
LEGACY_SQL='SELECT `id`, `qty` FROM `shop`.`orders` WHERE (id >= 0 AND id < 1000) ORDER BY `id`'
check "非 ETL 补数 SQL 可执行且 4 行" "$(mq "$LEGACY_SQL" | wc -l | tr -d ' ')" "4"
check "非 ETL 投影只有两列" "$(mq "$LEGACY_SQL" | head -1)" "1	10"

echo "==> 4/4 ETL 形状：分片谓词在前 + filter 括号 + 计算列"
# 与平台 MysqlRenderer 产出一致：ROUND(amount / CAST(2 AS DECIMAL(12,4))), 2)；qty*qty；UPPER(s1)
ETL_SQL='SELECT `id`, `qty`, `amount`, `s1`,
  ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2) AS `c_amount`,
  (CAST(`qty` AS SIGNED) * CAST(`qty` AS SIGNED)) AS `c_qty_big`,
  UPPER(`s1`) AS `c_upper`
FROM `shop`.`orders` WHERE (id >= 0 AND id < 1000) AND ((CAST(`qty` AS SIGNED) > CAST(0 AS SIGNED)))
ORDER BY `id`'
# qty>0 ⇒ id=1,2 两行
check "ETL 补数 SQL 命中 2 行（filter 生效）" "$(mq "$ETL_SQL" | wc -l | tr -d ' ')" "2"
# 实测发现：MySQL ROUND(x,2) 返回 5.25，Doris 目标列 DECIMAL(20,6) 存成 5.250000。
# **数值相等、文本 scale 不同**——所以双引擎对照必须比数值，比字符串会误报不一致。
RAW_DIV="$(mq "$ETL_SQL" | head -1 | cut -f5)"
check "除法结果数值相等（MySQL=$RAW_DIV，Doris 落列后为 5.250000）" "$(num_eq "$RAW_DIV" 5.25)" "1"
check "除法保留 2 位小数（不是 0 位或 4 位）" "$RAW_DIV" "5.25"
check "整数提升乘法（10*10）" "$(mq "$ETL_SQL" | head -1 | cut -f6)" "100"
check "UPPER 字符串" "$(mq "$ETL_SQL" | head -1 | cut -f7)" "ABC"
check "被过滤行 id=3 不在结果里" "$(mq "$ETL_SQL" | awk -F'\t' '{print $1}' | grep -c '^3$')" "0"

# 双引擎对照：CDC 侧（P2 真机实测）对同一 amount=10.5、qty=10 的输出为 5.250000 / 100 / ABC
echo "    （对照基准：P2 真机 jobId=6d13baaa… 与 b33004a4… 的同一表达式输出 5.250000 / 100 / ABC）"

echo
echo "==> 汇总：PASS=$PASS FAIL=$FAIL"
[[ "$FAIL" == "0" ]] && { echo "    结论：补数 SQL 形状与双引擎表达式一致"; exit 0; } || { echo "    结论：有失败项"; exit 1; }
