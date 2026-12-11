# 测试专用派生镜像：给 Flink 容器补上 JDK 工具（jcmd/jmap/jstat）
#
# 为什么需要：Flink 官方镜像自带的是 **JRE**，没有 jcmd/jmap/jstat，
# 于是 S1（JM/TM Metaspace 持续增长）无法在不重启的前提下确认 classloader 个数
# （REST 只暴露 Metaspace 用量与已加载/已卸载类数，不暴露 loader 计数）。
# 详见 docs/S1-METASPACE-ANALYSIS.md §5.2/§5.3。
#
# 用法（只在 loop/测试栈；**生产发布仍用原始镜像**）：
#   docker build -t flink-jcmd:1.20.1-java17 deploy/docker/flink-jcmd
#   # compose.loop.yml 里把 flink-jm / taskmanager 的 image 换成 flink-jcmd:1.20.1-java17
#   docker exec -u flink flink-jobmanager jcmd 1 VM.metaspace
#
# 做法：从 JDK 镜像拷一份 JDK 到 /opt/jdk17，**不改 JAVA_HOME**，
# 只把它的 bin 放进 PATH —— Flink 仍用原来的 JRE 启动，行为与不加工具时一致。
# 这样不依赖 apt 源，也不改变基础发行版。
#
# 未验证（换环境前先确认）：
#   1) 目标 flink 镜像与 JDK 镜像是否同发行版（glibc 要匹配）：
#        docker run --rm flink:1.20.1-scala_2.12-java17 cat /etc/os-release
#        docker run --rm eclipse-temurin:17-jdk-jammy cat /etc/os-release
#   2) jcmd 能否 attach 到 PID 1（Flink entrypoint 用 exec 收尾，java 就是 PID 1）：
#        docker exec -u flink flink-jobmanager jcmd 1 VM.version
#   3) jdk.attach 在目标 JVM 上可用（temurin JRE 一般带；若报错则改用 JDK 作为运行用 JVM）

ARG FLINK_IMAGE=flink:1.20.1-scala_2.12-java17
ARG JDK_IMAGE=eclipse-temurin:17-jdk-jammy

FROM ${JDK_IMAGE} AS jdk

FROM ${FLINK_IMAGE}

USER root
COPY --from=jdk /opt/java/openjdk /opt/jdk17
# 只补工具，不动 JAVA_HOME：Flink 依旧用镜像自带的 JRE 运行
ENV PATH="/opt/jdk17/bin:${PATH}"
USER flink

# 自检（构建期就失败，避免上机才发现）
RUN jcmd -h >/dev/null 2>&1 || (echo "jcmd 不可用" && exit 1)
