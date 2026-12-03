#!/usr/bin/env bash
#
# Docker Compose 统一入口。
#
# 为什么需要它：`docker compose -f deploy/compose/compose.dev.yml` 会把 compose 文件所在目录
# 当作项目目录，默认只读取 deploy/compose/.env；仓库根目录的 .env 不会被加载，
# 导致 DATAARK_MASTER_KEY 等变量悄悄变成空值（表现为 MASTER_KEY_MISSING）。
# 本脚本始终显式传 --env-file 指向仓库根 .env。
#
# 用法（仓库根目录或任意位置均可）：
#   bash deploy/scripts/compose.sh up -d --build
#   bash deploy/scripts/compose.sh ps
#   bash deploy/scripts/compose.sh logs -f dataark-server
#   bash deploy/scripts/compose.sh down
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ENV_FILE="$ROOT_DIR/.env"
COMPOSE_FILE="$ROOT_DIR/deploy/compose/compose.dev.yml"

if [ ! -f "$ENV_FILE" ]; then
  cp "$ROOT_DIR/.env.example" "$ENV_FILE"
  echo "[dataark] 已从 .env.example 创建 .env；如需保存数据源密码，请填写 DATAARK_MASTER_KEY" >&2
fi

exec docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "$@"
