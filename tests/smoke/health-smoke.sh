#!/usr/bin/env bash
#
# 载数方舟（DataArk）T001 健康检查冒烟脚本。
#
# 用法：
#   bash tests/smoke/health-smoke.sh [baseUrl]
#   bash tests/smoke/health-smoke.sh http://127.0.0.1:8080
#
# 校验项：
#   1. HTTP 200 且响应为 JSON
#   2. code=OK、data.status=UP、data.application=dataark-server
#   3. data.version 为数字版本号（不是未过滤的 @project.version@）
#   4. 响应头 X-Trace-Id 与响应体 traceId 一致，且沿用了调用方传入的追踪号
#
# 依赖：curl、node（解析 JSON；项目中已有 Node 工具链）。
set -euo pipefail

BASE_URL="${1:-http://127.0.0.1:8080}"
TRACE_ID="smoke-$(date +%s)-$$"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

BODY_FILE="$TMP_DIR/body.json"
HEADER_FILE="$TMP_DIR/headers.txt"

echo "==> 探测 ${BASE_URL}/api/v1/health (traceId=${TRACE_ID})"

http_code="$(curl -sS --max-time 10 \
  -H "X-Trace-Id: ${TRACE_ID}" \
  -D "$HEADER_FILE" \
  -o "$BODY_FILE" \
  -w '%{http_code}' \
  "${BASE_URL}/api/v1/health")"

if [ "$http_code" != "200" ]; then
  echo "FAIL: HTTP ${http_code}" >&2
  cat "$BODY_FILE" >&2 || true
  exit 1
fi

node - "$BODY_FILE" "$HEADER_FILE" "$TRACE_ID" <<'NODE'
const fs = require('node:fs')

const [bodyFile, headerFile, expectedTraceId] = process.argv.slice(2)

const fail = (message) => {
  console.error(`FAIL: ${message}`)
  process.exit(1)
}

let body
try {
  body = JSON.parse(fs.readFileSync(bodyFile, 'utf8'))
} catch (error) {
  fail(`响应不是合法 JSON：${error.message}`)
}

if (body.code !== 'OK') fail(`code 期望 OK，实际 ${body.code}`)
if (!body.data) fail('缺少 data 字段')
if (body.data.status !== 'UP') fail(`data.status 期望 UP，实际 ${body.data.status}`)
if (body.data.application !== 'dataark-server') fail(`data.application 期望 dataark-server，实际 ${body.data.application}`)
if (!/^\d+\.\d+\.\d+([-.][A-Za-z0-9]+)*$/.test(body.data.version ?? '')) {
  fail(`data.version 非法（可能是 Maven 资源过滤未生效）：${body.data.version}`)
}
// 构建可追溯性（2026-12-08）：commit/buildTime 必须存在且不是未替换的占位符。
// unknown 是允许的（本地直构），但 "@dataark.build.commit@" 这类说明过滤没生效。
if (typeof body.data.commit !== 'string' || body.data.commit === '') {
  fail('缺少 data.commit（构建标识未接入）')
}
if (/^@|@$/.test(body.data.commit)) {
  fail(`data.commit 是未替换的占位符：${body.data.commit}（Maven 资源过滤未生效）`)
}
if (typeof body.data.buildTime !== 'string' || /^@|@$/.test(body.data.buildTime)) {
  fail(`data.buildTime 缺失或是未替换的占位符：${body.data.buildTime}`)
}
if (!Number.isInteger(body.data.uptimeSeconds) || body.data.uptimeSeconds < 0) {
  fail(`data.uptimeSeconds 非法：${body.data.uptimeSeconds}`)
}

const headers = fs.readFileSync(headerFile, 'utf8')
const traceHeader = headers
  .split(/\r?\n/)
  .find((line) => line.toLowerCase().startsWith('x-trace-id:'))
  ?.split(':')
  .slice(1)
  .join(':')
  .trim()

if (!traceHeader) fail('响应缺少 X-Trace-Id 头')
if (traceHeader !== expectedTraceId) fail(`X-Trace-Id 未沿用调用方值：${traceHeader}`)
if (body.traceId !== traceHeader) fail(`响应体 traceId(${body.traceId}) 与响应头(${traceHeader}) 不一致`)

console.log(
  `SMOKE OK: application=${body.data.application} version=${body.data.version} commit=${body.data.commit} ` +
    `profile=${body.data.profile} java=${body.data.javaVersion} uptime=${body.data.uptimeSeconds}s traceId=${body.traceId}`,
)
NODE
