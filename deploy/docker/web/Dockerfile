# 载数方舟前端镜像（dataark-web：Nginx 托管静态产物 + 同源反代 /api）
#
# 构建上下文必须为仓库根目录：
#   docker build -f deploy/docker/web/Dockerfile -t dataark/dataark-web:0.3.0 \
#     --build-arg VERSION=0.3.0 --build-arg COMMIT=<sha> --build-arg BUILD_TIME=<utc> .
#
# 说明：
#   * 容器内构建只依赖 frontend/ 目录；pnpm 版本由 package.json#packageManager 固定；
#   * 使用 BuildKit 缓存挂载保存 pnpm store，重复构建不必重新下载依赖；
#   * 锁文件必须一并复制，保证与本地/CI 一致。

FROM node:22-alpine AS build

# npm 镜像源：容器内直连 registry.npmjs.org 在国内网络常被 reset（实测 ECONNRESET）。
# 默认用 npmmirror；需要内网私服时 --build-arg NPM_REGISTRY=... 覆盖。
ARG NPM_REGISTRY=https://registry.npmmirror.com
ENV NPM_CONFIG_REGISTRY=${NPM_REGISTRY} \
    COREPACK_NPM_REGISTRY=${NPM_REGISTRY}

WORKDIR /app

# 只设 env 不够：实测 pnpm 仍会直连 registry.npmjs.org（1644 次 ECONNRESET）。
# 必须落成 .npmrc —— npm/pnpm/corepack 都读这个文件。
RUN corepack enable \
 && printf 'registry=%s\n' "$NPM_REGISTRY" > /root/.npmrc \
 && pnpm config set registry "$NPM_REGISTRY" --global

COPY frontend/package.json frontend/pnpm-lock.yaml frontend/pnpm-workspace.yaml ./
RUN --mount=type=cache,target=/root/.local/share/pnpm/store \
    pnpm install --frozen-lockfile

COPY frontend/ ./
RUN pnpm build

FROM nginx:1.27-alpine

# 构建可追溯性：版本/提交/构建时间由打包入口传入（web 镜像不跑 Java，只有 label 可查）
ARG VERSION=dev
ARG COMMIT=unknown
ARG BUILD_TIME=unknown

LABEL org.opencontainers.image.title="dataark-web" \
      org.opencontainers.image.description="载数方舟（DataArk）Web 管理端" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${COMMIT}" \
      org.opencontainers.image.created="${BUILD_TIME}" \
      com.dataark.build.version="${VERSION}" \
      com.dataark.build.commit="${COMMIT}"

COPY deploy/docker/web/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html

EXPOSE 80
