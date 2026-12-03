# 载数方舟——**本地全栈联调**用的平台镜像（不是生产镜像）
#
# 为什么不复用 deploy/docker/server/Dockerfile：
#   那个镜像为了体积（193MB）用 alpine + jlink 定制运行时，**没有 bash**；
#   而 CDC 提交要由平台进程执行 flink-cdc.sh（参见 ADR-0007/ADR-0041），
#   没有 bash 就必然 "无法执行 Flink CDC CLI"。生产环境由运维在宿主机上装好
#   flink-cdc + flink 并配 dataark.engine.*，不需要把发行版塞进镜像。
#
# 所以这里刻意用标准 JRE 基础镜像 + 把 Flink 发行版从官方镜像里多阶段拷进来：
#   * 不在宿主机解 500MB 的 Flink 包，也不依赖宿主机路径；
#   * 构建上下文仍是仓库根目录（与其它 Dockerfile 一致）。
#
# 构建（脚本会自动做）：
#   docker build -f deploy/docker/loop-server/Dockerfile -t dataark/loop-server:0.2.0 .
#
# 注意：镜像里**不打 jar**。jar 由 loop-stack.sh 挂载到 /app/app.jar，
# 这样改完代码只需重新 mvn package + 重启容器，不必重建镜像；
# 而且仓库的 .dockerignore 排除了 **/target，打 jar 进镜像本身也做不到。

FROM flink:1.20.1-scala_2.12-java17@sha256:d51a693da76581f2483d3f83d5997d3226b076a9f990a7f7d1eed144434b8e1e AS flink-dist

# 基础镜像按 digest 锁定：`eclipse-temurin:21-jre` 这个 tag 会漂移
# （2026-11-30 实测从 Ubuntu 24.04 跳到 26.04，导致 Flink 的 config.sh 找不到 rev 而提交失败）。
FROM eclipse-temurin:21-jre@sha256:d77e090ae1f6970c047b443c6f0a6c1358b0426d44432bb5a7753408cd43de0d

# Flink 的 bin/config.sh 用 rev 做版本比较；基础镜像不保证带它，
# 缺了就会报 `rev: command not found` + `arithmetic syntax error`，表现为 CDC 提交失败。
# 注意：Ubuntu 24.04+ 里 rev 不在 coreutils/util-linux 包，而在 bsdextrautils（2026-11-30 实测）。
RUN apt-get update \
    && apt-get install -y --no-install-recommends bsdextrautils \
    && rm -rf /var/lib/apt/lists/* \
    && rev --version | head -1

# 平台进程（java -jar）要执行 $FLINK_HOME/bin/flink 与 flink-cdc.sh，两者都是 bash 脚本；
# eclipse-temurin 基础镜像带 /bin/bash，flink 官方镜像不带 JRE21 —— 正好互补。
COPY --from=flink-dist /opt/flink /opt/flink-1.20.1

EXPOSE 8080

# MaxRAMPercentage 与 compose 里的容器内存限制配合；本地联调不需要 -Xmx 硬编码
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]
