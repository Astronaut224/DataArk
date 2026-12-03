#!/bin/sh
# 载数方舟「带 CDC 引擎」镜像的统一入口。
#
# 一个镜像三个角色：
#   <image>                → 平台服务（java -jar dataark-server.jar）
#   <image> jobmanager     → Flink JobManager（交给官方入口处理）
#   <image> taskmanager    → Flink TaskManager（交给官方入口处理）
#   <image> sh             → 进 shell 排障
#
# 关于集群角色为什么复用 Flink 官方 /docker-entrypoint.sh（而不是自己写）：
#   Flink 1.20 的配置是 conf/config.yaml（嵌套 YAML），默认值里有 jobmanager.memory.process.size
#   等关键项。实测自己生成一个 "flink-conf.yaml" 会让这些默认值失效，JobManager 直接报
#   "Either ... jobmanager.memory.process.size ... need to be configured explicitly"。
#   官方入口用 config-parser-utils.sh 正确合并配置，所以这里只补它缺的两个命令
#   （envsubst 与 gosu，见 Dockerfile.engine），其余原样交给它。
set -e

case "${1:-}" in
  jobmanager|taskmanager|standalone-job|history-server)
    # 保存点/检查点目录是可写卷，但卷默认属主是 root:root，而官方入口会用 gosu 切到
    # flink(uid 9999) 运行。不修属主就会报（实测）：
    #   IOException: Failed to create savepoint directory at file:/data/dataark/savepoints
    #   CheckpointException: ... IO-problem detected
    # 结果是 checkpoint 一直 0、保存点永远失败——表现为"作业能跑但没有恢复能力"。
    if [ "$(id -u)" = "0" ]; then
      for d in /data/dataark/savepoints /data/dataark/checkpoints; do
        if [ -d "$d" ]; then
          chown -R flink:flink "$d" 2>/dev/null || true
        fi
      done
    fi
    exec /docker-entrypoint.sh "$@"
    ;;
  sh|bash|/bin/sh|/bin/bash|ash|/bin/ash)
    # 排障用：docker run --rm <image> sh 必须能进 shell，不能被当成"启动平台"
    exec "$@"
    ;;
  *)
    exec java ${JAVA_OPTS:--XX:MaxRAMPercentage=70} -jar /app/dataark-server.jar "$@"
    ;;
esac
