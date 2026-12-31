#!/usr/bin/env bash
#
# 真实 MySQL 多库授权验证（#31 / T03）。
#
# 启动一次性 MySQL 8.0.46 容器，由平台预检生成完整授权脚本，root 只执行一次，
# 再用同一受限账号验证库可见性、跨库 SELECT、复制权限与 RELOAD。
# 不读取任何生产地址/口令；容器与合成账号在退出时清理。
#
set -euo pipefail

IMAGE="${DATAARK_GRANT_TEST_MYSQL_IMAGE:-mysql:8.0.46}"
CONTAINER="dataark-grant-$$-$RANDOM"
ROOT_PASSWORD="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"
APP_USER="dataark_grant_probe"
APP_PASSWORD="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"

cleanup() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "[INFO] 启动一次性 MySQL 容器（image=$IMAGE）"
docker run -d --name "$CONTAINER" \
  -p 127.0.0.1::3306 \
  -e MYSQL_ROOT_PASSWORD="$ROOT_PASSWORD" \
  -e MYSQL_ROOT_HOST=% \
  "$IMAGE" \
  --server-id=1 \
  --log-bin=mysql-bin \
  --binlog-format=ROW \
  --binlog-row-image=FULL \
  >/dev/null

PORT="$(docker port "$CONTAINER" 3306/tcp | head -1 | sed 's/.*://')"
if [ -z "$PORT" ]; then
  echo "[FAIL] 未能取得容器映射端口" >&2
  exit 1
fi

echo "[INFO] 等待 MySQL 就绪（127.0.0.1:$PORT）"
for _ in $(seq 1 60); do
  if docker exec "$CONTAINER" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping -h127.0.0.1 -uroot --silent' >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
if ! docker exec "$CONTAINER" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping -h127.0.0.1 -uroot --silent' >/dev/null 2>&1; then
  echo "[FAIL] MySQL 未在 60 秒内就绪" >&2
  docker logs "$CONTAINER" >&2 || true
  exit 1
fi
echo "[PASS] MySQL 已就绪"

export DATAARK_GRANT_TEST_HOST=127.0.0.1
export DATAARK_GRANT_TEST_PORT="$PORT"
export DATAARK_GRANT_TEST_ROOT_USER=root
export DATAARK_GRANT_TEST_ROOT_PASSWORD="$ROOT_PASSWORD"
export DATAARK_GRANT_TEST_APP_USER="$APP_USER"
export DATAARK_GRANT_TEST_APP_PASSWORD="$APP_PASSWORD"

echo "[INFO] 运行真实授权验证（环境变量仅在当前进程内）"
mvn -f backend/pom.xml -B -pl dataark-server -am \
  -Dtest=MysqlGrantScriptLiveTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  test
