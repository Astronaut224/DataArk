# 载数方舟管理后端镜像（dataark-server）
#
# 构建上下文必须为仓库根目录：
#   docker build -f deploy/docker/server/Dockerfile -t dataark/dataark-server:0.3.0 \
#     --build-arg VERSION=0.3.0 --build-arg COMMIT=$(git rev-parse --short HEAD) \
#     --build-arg BUILD_TIME=$(date -u +%Y-%m-%dT%H:%M:%SZ) .
#
# 体积策略（560MB → 193MB，实测数据见 docs/RUNBOOK.md）：
#   1. 构建阶段挂载 BuildKit 缓存保存 Maven 依赖，重复构建不重复下载；
#   2. 用 jlink 从 JDK 生成只含所需模块的定制运行时（--strip-debug、压缩）；
#   3. 运行镜像只含 alpine base + 定制 JRE + 应用 jar，用 COPY --chown 避免额外 chown 层；
#   4. 运行镜像内不安装 apk 包，构建无需访问 Alpine 源。
#
# 模块清单说明：Spring Boot(Tomcat/Jackson) + HikariCP + sqlite-jdbc + MySQL Connector/J
# 所需的最小集合；java.desktop 是 Spring 通过 java.beans.Introspector 做 bean 内省所需。
# sqlite-jdbc 3.49 自带 Linux-Musl 原生库，可直接在 Alpine(musl) 上运行（已验证）。

FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /workspace

# 可选：Maven 镜像源。国内直连中央仓库实测约 94 KB/s，走阿里云约 4.2 MB/s（差 45 倍），
# 全量依赖下载时间会从「一小时」降到「几分钟」。构建时用
#   --build-arg MAVEN_MIRROR=https://maven.aliyun.com/repository/public
# 传入；留空表示使用默认中央仓库。
ARG MAVEN_MIRROR=""

# 构建可追溯性（2026-12-08）：版本/提交/构建时间必须由**打包入口**传进来，
# 在 Dockerfile 里写死会立刻过时（此前 LABEL 写死 0.2.0，0.2.9 的包仍自称 0.2.0）。
# 三个值同时进 jar（健康接口与启动日志）和镜像 label，靠 build-arg 保证同源。
# VERSION=dev 表示「没注入发布标签」（本地 compose.dev 直接构建的情形）：
# 这时不覆盖 Maven 版本，健康接口回落到 project.version，而不是假装自己是个发布包。
ARG VERSION=dev
ARG COMMIT=unknown
ARG BUILD_TIME=unknown

# 必须复制整个 backend/：
# dataark-server 依赖 dataark-engine 与 dataark-migrator 两个同级模块，
# 只复制 dataark-server 会让 Maven 在解析父 pom 的 <modules> 时直接失败
# （Child module ... does not exist）。target/ 由 .dockerignore 的 **/target 排除。
COPY backend/ backend/

RUN --mount=type=cache,target=/root/.m2 \
    set -e; \
    VERSION_ARGS=""; \
    if [ "$VERSION" != "dev" ]; then \
      VERSION_ARGS="-Ddataark.build.version=$VERSION"; \
    fi; \
    MVN_ARGS="-B -f backend/pom.xml -pl dataark-server -am -DskipTests \
      $VERSION_ARGS \
      -Ddataark.build.commit=$COMMIT \
      -Ddataark.build.time=$BUILD_TIME \
      package"; \
    if [ -n "$MAVEN_MIRROR" ]; then \
      mkdir -p /tmp/mvn-args && \
      printf '%s' "<settings><mirrors><mirror><id>dataark-mirror</id><mirrorOf>*</mirrorOf><url>${MAVEN_MIRROR}</url></mirror></mirrors></settings>" > /tmp/maven-settings.xml && \
      MVN_ARGS="-s /tmp/maven-settings.xml ${MVN_ARGS}"; \
    fi; \
    echo "mvn ${MVN_ARGS}"; \
    mvn ${MVN_ARGS}

FROM eclipse-temurin:21-jdk-alpine AS runtime-image

RUN jlink \
      --add-modules java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,java.xml.crypto,jdk.crypto.ec,jdk.unsupported,jdk.zipfs \
      --strip-debug \
      --no-man-pages \
      --no-header-files \
      --compress=zip-6 \
      --output /opt/jre

FROM alpine:3.21

# 这些 ARG 必须在这里重新声明：构建阶段的 ARG 不会跨 FROM 传递
ARG VERSION=dev
ARG COMMIT=unknown
ARG BUILD_TIME=unknown

LABEL org.opencontainers.image.title="dataark-server" \
      org.opencontainers.image.description="载数方舟（DataArk）管理后端" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${COMMIT}" \
      org.opencontainers.image.created="${BUILD_TIME}" \
      com.dataark.build.version="${VERSION}" \
      com.dataark.build.commit="${COMMIT}"

RUN addgroup -S -g 10001 dataark \
    && adduser -S -D -H -u 10001 -G dataark dataark \
    && install -d -o dataark -g dataark -m 750 /var/lib/dataark

# 数据目录（SQLite 元数据库）独立于 /app，便于挂载卷；容器内默认写这里
ENV DATAARK_STORAGE_PATH=/var/lib/dataark/dataark.db \
    JAVA_HOME=/opt/jre \
    PATH=/opt/jre/bin:$PATH \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"

# 复用 JDK 镜像内的 CA 证书，避免运行镜像联网安装
COPY --from=runtime-image /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY --from=runtime-image /opt/jre /opt/jre

WORKDIR /app

COPY --chown=dataark:dataark --from=build /workspace/backend/dataark-server/target/dataark-server.jar /app/dataark-server.jar

USER dataark

EXPOSE 8080

# 探针只读健康接口（业务语义见 docs/API.md），失败不重启，交由编排层决定
HEALTHCHECK --interval=30s --timeout=3s --start-period=25s --retries=3 \
    CMD wget -q -O - "http://127.0.0.1:${DATAARK_SERVER_PORT:-8080}/api/v1/health" > /dev/null || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/dataark-server.jar"]
