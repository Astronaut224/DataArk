#!/usr/bin/env bash
# 批次 S（受限 SQL 表输入）离线 PoC：SQL -> 现有 AST -> 双渲染 -> 真实 L4 离线编译。
#
# 不提交任何 Flink 作业，不改生产默认，不改现有任务行为。
# 用法：
#   DATAARK_ENGINE_FLINK_CDC_HOME=/path/to/flink-cdc-3.7.0-1.20 \
#   DATAARK_ENGINE_FLINK_HOME=/path/to/flink-1.20.1 \
#   bash tests/etl-sql-poc/run.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${DATAARK_ENGINE_FLINK_CDC_HOME:?需要 DATAARK_ENGINE_FLINK_CDC_HOME（Flink CDC 发行包目录）}"
: "${DATAARK_ENGINE_FLINK_HOME:?需要 DATAARK_ENGINE_FLINK_HOME（Flink 发行包目录）}"

cd "$ROOT_DIR"
mvn -o -B -f backend/pom.xml -pl dataark-engine -am \
  -Dtest=SqlTableInputCompilerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
