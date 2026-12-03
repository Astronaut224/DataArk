#!/usr/bin/env bash
#
# 假的 Flink CDC CLI —— **仅供浏览器 E2E 使用**，不代表真实 Flink 行为。
#
# 为什么需要它：平台通过 `bin/flink-cdc.sh` 提交作业并从输出里解析 `Job ID: <32位十六进制>`。
# 没有集群时，浏览器 E2E 只能证明"界面 + 平台状态机"这一段，作业本身是假的。
# 真实提交/运行必须在真实 Flink 上验证（见 PRD §8 的未验证项）。
#
# 与 stub REST 的协作：这里把 jobId 写进共享状态目录（容器内 /stub-state，宿主同目录），
# stub REST 读取同一目录来决定 /jobs/{id} 返回什么状态。
set -euo pipefail

STATE_DIR="${STUB_STATE_DIR:-/stub-state}"
mkdir -p "$STATE_DIR/jobs"

# 32 位十六进制，与真实 Flink jobId 形态一致（平台的正则是 [0-9a-f]{32}）
JOB_ID="$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')"

# 记录作业已提交：stub REST 看到这个文件就认为作业存在且 RUNNING
printf 'RUNNING\n' > "$STATE_DIR/jobs/$JOB_ID.state"

# 平台用如下格式解析；多打印几行模拟 CLI 的真实输出尾巴（平台会取尾部做消息）
echo "Pipeline has been submitted to the cluster."
echo "Job ID: $JOB_ID"
echo ""
exit 0
