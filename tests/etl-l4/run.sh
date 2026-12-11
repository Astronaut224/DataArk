#!/usr/bin/env bash
# L4 校验可行性探针的跑法（P0 / R1）：验证「不提交作业也能判定表达式能否被 CDC 编译」。
#
# 为什么需要它：实测（docs/ETL-PLAN.md §5.1.1）证明 MySQL 能算 ≠ Flink 能编译——
# ROUND(price * qty, 2) 在 MySQL 合法，在 CDC 3.7 运行期才崩。平台必须在提交前拦住，
# 本脚本就是那个能力的可行性证据。
#
# 前置：
#   - 一台有 JDK 21 的机器（仅用于把探针编译成 .class；容器里只有 JRE，无 javac）
#   - 一个装了 Flink CDC 3.7 的容器（平台镜像即可，内含 /opt/flink-cdc/lib 与 /opt/flink/lib）
#
# 用法：
#   export E2E_ENGINE_SOURCE_CONTAINER=<平台容器名>
#   export JAVA_HOME_DIR=<本机 JDK 目录>        # 例如 .../temurin21-jdk/current
#   bash tests/etl-l4/run.sh
#
# 说明：探针用**反射**调用 CDC 的公开入口，因此编译期不需要 CDC jar；
#       平台侧正式落地应改为编译期依赖 + 单元测试（P1）。
set -uo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
: "${E2E_ENGINE_SOURCE_CONTAINER:?需要 E2E_ENGINE_SOURCE_CONTAINER（装了 Flink CDC 3.7 的容器）}"
JAVA_HOME_DIR="${JAVA_HOME_DIR:-${JAVA_HOME:-}}"
# E2E_L4_CLASS：跳过本机编译，直接用已编译好的 .class（用于没有 javac 的机器，例如服务器）
E2E_L4_CLASS="${E2E_L4_CLASS:-}"
command -v docker >/dev/null || { echo "需要 docker"; exit 1; }
if [[ -z "$E2E_L4_CLASS" ]]; then
  [[ -n "$JAVA_HOME_DIR" && -x "$JAVA_HOME_DIR/bin/javac" ]] \
    || { echo "需要 JAVA_HOME_DIR 指向带 javac 的 JDK；或设 E2E_L4_CLASS=<已编译 .class>"; exit 1; }
fi

OUT_DIR="$(mktemp -d)"
trap 'rm -rf "$OUT_DIR"' EXIT

if [[ -n "$E2E_L4_CLASS" ]]; then
  echo "==> 使用已编译探针：$E2E_L4_CLASS"
  cp "$E2E_L4_CLASS" "$OUT_DIR/L4Probe.class" || exit 1
else
  echo "==> 编译探针（本机 javac，反射调用，无编译期依赖）"
  "$JAVA_HOME_DIR/bin/javac" -d "$OUT_DIR" "$ROOT_DIR/tests/etl-l4/L4Probe.java" || exit 1
fi

echo "==> 拷进容器并运行"
docker exec "$E2E_ENGINE_SOURCE_CONTAINER" mkdir -p /tmp/etl-l4 >/dev/null 2>&1
docker cp "$OUT_DIR/L4Probe.class" "$E2E_ENGINE_SOURCE_CONTAINER:/tmp/etl-l4/L4Probe.class" >/dev/null || exit 1

docker exec "$E2E_ENGINE_SOURCE_CONTAINER" sh -c \
  "java -cp '/tmp/etl-l4:/opt/flink-cdc/lib/*:/opt/flink/lib/*' L4Probe"
RC=$?

docker exec "$E2E_ENGINE_SOURCE_CONTAINER" rm -rf /tmp/etl-l4 >/dev/null 2>&1
exit "$RC"
