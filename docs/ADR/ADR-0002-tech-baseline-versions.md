# ADR-0002：技术基线版本锁定

- 状态：已接受
- 日期：2026-11-23
- 关联：`docs/ARCHITECTURE.md` §3

## 背景

指导文档要求“版本固定，而非自动追新”，并明确禁止把 Flink CDC `3.8-SNAPSHOT` 当作稳定依赖。
T001 需要一套可复现、可在国内网络构建的版本组合。

## 决策

| 组件 | 锁定版本 | 选择依据 |
|---|---|---|
| JDK | 21（本机 Temurin 21.0.11 验证） | 指导文档要求 Java 21；`release=21` |
| Spring Boot | 3.5.16 | 3.5 线最新补丁，含安全修复；满足 Boot 3.x 基线 |
| Maven | 3.8.8（本机） | Boot 3.5 要求 ≥ 3.6.3，3.8.8 满足 |
| Vue | 3.5.13 | 与 Element Plus 2.9.x、vue-tsc 2.2 兼容的稳定组合 |
| vue-router | 4.5.0 | Vue 3 对应主版本 |
| Element Plus | 2.9.1 | 与 Vue 3.5 兼容；中文 locale 内置 |
| Vite | 5.4.11 | 稳定大版本，Node ≥ 18；避免同期 8.x 新大版本的插件适配风险 |
| Vitest | 2.1.8 | 与 Vite 5 匹配 |
| vue-tsc | 2.2.0 | 与 TS 5.7 兼容 |
| TypeScript | 5.7.2 | 稳定版本；不使用 7.x 预览/新大版本 |
| Node | ≥ 20.19（本机 24.15.0） | Vite 5 要求 Node 18+，pnpm 11 要求较新 Node |
| pnpm | 11.7.0（`packageManager` 固定） | 与锁文件、`allowBuilds` 语义一致 |
| Flink CDC | 3.7.0 | 指导文档指定；T004 起验证 |
| Flink | 1.20.x | Flink CDC 3.7 官方支持组合 |

**规则**

1. 前端依赖写精确版本（无 `^`/`~`），提交 `pnpm-lock.yaml`；CI 使用 `--frozen-lockfile`。
2. Maven 依赖版本由 `spring-boot-starter-parent` BOM 统一，不在子模块重复声明版本。
3. 任何升级需：单独 ADR + 兼容性矩阵 + 全量回归（后端 `verify`、前端 `typecheck/test/build`）。
4. pnpm 11 的依赖构建白名单放在 `frontend/pnpm-workspace.yaml` 的 `allowBuilds`，
   仅允许 `esbuild`、`vue-demi` 执行安装脚本，其余默认禁止。

## 后果

- 国内网络下 Maven Central 不可直连时，使用 `deploy/config/maven-settings.example.xml`
  通过阿里云镜像构建（只镜像 central，不影响私有仓库）。
- Node 版本不足 20.19 时构建失败并给出明确提示；README 与 CI 固定 Node 22。
- 升级 Flink CDC 需要同时评估 Flink 运行时版本，禁止跨大版本混用。
