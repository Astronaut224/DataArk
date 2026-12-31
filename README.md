# 载数方舟（DataArk）

轻量级 **MySQL → Apache Doris** 数据同步管理平台。目标是在网页上完成
“选源 → 选表 → 建任务 → 启动 → 监控 → 核对 → 恢复”的闭环：
实时同步使用 **Apache Flink CDC**，历史范围补数使用独立执行器；
KJB/KTR 只做配置解析并转换为平台 TaskSpec，**不在平台内运行 Kettle**。

## 功能概览

| 工程标识 | 目录 | 技术栈 | 能力 |
|---|---|---|---|
| `dataark-web` | `frontend/` | Vue 3.5 + TypeScript + Vite 5 + Element Plus 2.9 | 数据源、任务、迁移、数据浏览、运行总览、运维中心、审计页面与登录 |
| `dataark-server` | `backend/dataark-server/` | Spring Boot 3.5 + Java 21 + SQLite | 数据源/任务/运行/补数/核对/迁移/审计等管理 API |
| `dataark-engine` | `backend/dataark-engine/` | Java 21（无 Spring） | TaskSpec、CDC YAML 生成、Flink CLI/REST 适配 |
| `dataark-migrator` | `backend/dataark-migrator/` | Java 21 | KJB/KTR/ZIP 只读解析（不运行 Kettle） |

核心能力：

- 数据源管理：MySQL/Doris 连接配置、AES-256-GCM 凭据加密、分级连接探测。
- 元数据只读：库表字段、索引、Doris Key 模型与分桶。
- 同步任务：TaskSpec、字段映射、版本不可变、server-id 唯一、提交准入与排队。
- CDC 运行：Flink CDC YAML 生成、CLI 提交、状态/停止/恢复、保存点与 checkpoint 指标。
- 历史补数：时间/主键分片、Doris Stream Load、label 幂等、断点续跑。
- 数据核对：月/日计数、组合键缺失/多余/字段差异、分片核对、表结构对比、差异直接补数。
- 编排与治理：暂停实时 → 补数 → 恢复、配置升级「先起后停」、多余键修复、三角色鉴权与审计。
- Flink SQL 流式任务（路线 3，**默认关闭**）：同一 MySQL 数据源两表 INNER JOIN → 人工预建的 Doris
  UNIQUE KEY 表；受控 SELECT（表达式/WHERE/BIGINT）、不可变版本、L4 离线校验、每运行专属 Flink 集群、
  **管理员可在运维中心 → 功能开关运行时开启/关闭（立即生效、无需重启，ADR-0066）**；
  TM 丢失后 checkpoint 自动恢复。开启前置、操作与限制见 [RUNBOOK §6.18](docs/RUNBOOK.md)。
- 界面与设计体系：一套设计 token（石墨 · 暖白 · 琥珀）驱动全站与深色主题，
  布局原语与组件皮肤集中在 `frontend/src/styles/base.css`；决策见
  [ADR-0059](docs/ADR/ADR-0059-visual-design-system.md)，实景截图见 [docs/ui-upgrade/](docs/ui-upgrade/README.md)。

## 目录结构

```text
dataark/
├─ AGENTS.md                      # Agent 入口（指向开发标准与进度文档）
├─ README.md                      # 本文件：产品说明、启动、配置、排错
├─ .env.example                   # Compose / 本地环境变量样例（无真实凭据）
├─ .github/workflows/ci.yml       # CI：后端 verify + 前端 typecheck/test/build
├─ backend/
│  ├─ pom.xml                     # Maven 聚合工程（dataark-backend）
│  ├─ dataark-engine/             # TaskSpec / CDC YAML / Flink CLI+REST 适配（无 Spring）
│  ├─ dataark-migrator/           # KJB/KTR/ZIP 只读解析（不运行 Kettle）
│  └─ dataark-server/             # Spring Boot 管理 API
├─ frontend/                      # dataark-web（Vue 3 + TS + Element Plus）
├─ deploy/
│  ├─ compose/                    # 开发 / 镜像 / 本地全栈 compose
│  ├─ docker/                     # 镜像构建（上下文为仓库根目录）
│  ├─ cross-net/                  # 跨网测试环境的构建与上传脚本
│  ├─ onsite/                     # 现场离线交付包与安装脚本
│  ├─ scripts/                    # compose 包装、备份/恢复、审计保留期清理
│  └─ config/maven-settings.example.xml  # 国内网络下的 Maven 镜像样例
├─ docs/
│  ├─ PRD.md                      # 产品需求与验收口径
│  ├─ ARCHITECTURE.md             # 组件边界、目录映射、版本基线、请求链路
│  ├─ DEVELOPMENT-PROGRESS.md     # 开发标准、交付进度、遗留台账与验证记录（唯一）
│  ├─ API.md / openapi/           # 接口契约（同源维护）
│  ├─ RUNBOOK.md                  # 启停、排错、运维
│  ├─ SIZING*.md / PERF.md        # 容量标准与性能基线
│  ├─ DEPLOY-CROSS-NET.md         # 跨网部署手册
│  ├─ DEPLOY-ONSITE.md            # 现场离线部署手册
│  └─ ADR/                        # 架构决策记录
└─ tests/
   ├─ ci/                         # 仓库完整性门禁 + 干净克隆构建
   ├─ smoke/                      # 黑盒冒烟（健康检查）
   ├─ auth-smoke/                 # 真实进程鉴权/审计冒烟
   ├─ backup-restore/             # 备份恢复与脱敏演练
   ├─ e2e/                        # 真实 MySQL→Doris 补数/核对 E2E
   ├─ e2e-browser/                # 浏览器 E2E（真实浏览器 + 假引擎）
   └─ perf/                       # 补数/核对压测与环境盘点
```

## 环境要求

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | `JAVA_HOME` 必须指向 21（`mvn -v` 会显示运行时版本） |
| Maven | ≥ 3.6.3 | 验证版本 3.8.8 |
| Node.js | ≥ 20.19 | CI 使用 22 |
| pnpm | 11.7.0 | 由 `frontend/package.json#packageManager` 固定 |
| Docker + Compose | 可选 | 容器化联调 |

**生产机器规格怎么定？** 见 [docs/SIZING.md](docs/SIZING.md)：
按「最大表行数 ÷ 2774 行/秒」估算补数时间、按「单次核对 ≤ 50 万键」设计切分方案；
三档规格（最小 / 推荐 / 高吞吐）都给出具体数字与来源。

## 快速开始

### 1. 构建并测试后端

```bash
# 仓库根目录执行
mvn -f backend/pom.xml -B clean verify
```

国内网络无法直连 Maven Central 时：

```bash
mvn -s deploy/config/maven-settings.example.xml -f backend/pom.xml -B clean verify
```

产物：`backend/dataark-server/target/dataark-server.jar`（可执行 JAR）。

### 2. 启动后端（默认 8080）

数据源密码需要加密主密钥；未配置时服务仍可启动，但保存数据源会返回 `MASTER_KEY_MISSING`：

```bash
# 生成 32 字节 Base64 主密钥（PowerShell: [Convert]::ToBase64String((1..32 | % { Get-Random -Max 256 })) )
export DATAARK_MASTER_KEY="$(openssl rand -base64 32)"
java -jar backend/dataark-server/target/dataark-server.jar
# 或改端口
java -jar backend/dataark-server/target/dataark-server.jar --server.port=8081
```

SQLite 元数据库默认写入 `./data/dataark.db`（已忽略提交），可用 `DATAARK_STORAGE_PATH` 覆盖。

验证：

```bash
curl -s http://127.0.0.1:8080/api/v1/health
```

期望输出（版本、时间、traceId 随构建与请求变化）：

```json
{"code":"OK","message":"ok","data":{"status":"UP","application":"dataark-server","version":"0.3.0","commit":"3594e67","buildTime":"2026-12-08T02:30:00Z","profile":"default","javaVersion":"21.0.11","startedAt":"2026-11-23T11:00:00Z","uptimeSeconds":12},"traceId":"…"}
```

`version` 是发布标签（交付包 `--tag`），`commit` 是 git 提交短 SHA（工作区不干净时带 `+dirty`），
`buildTime` 是构建时间（UTC）；未经打包脚本构建时两者均为 `unknown`。
现场排查「这台机器装的是哪个包」看这三个字段即可，详见 [docs/RUNBOOK.md §10.11](docs/RUNBOOK.md)。

### 3. 启动前端（默认 5173）

```bash
cd frontend
cp .env.example .env     # 可选；默认值即本机开发配置
pnpm install
pnpm dev
```

浏览器访问 <http://127.0.0.1:5173/>，用管理员账号登录后默认进入**运行总览**；
后端健康信息在「运维中心 → 运行环境」，应显示 `UP`、后端版本、profile、Java 版本与本次请求的 traceId，
后端未启动时显示失败原因与重试按钮。

前端通过 Vite 代理把 `/api` 转发到 `DATAARK_WEB_PROXY_TARGET`（默认 `http://127.0.0.1:8080`），
因此后端不需要开启 CORS。

### 4. 冒烟（已部署实例）

```bash
bash tests/smoke/health-smoke.sh http://127.0.0.1:8080
# SMOKE OK: application=dataark-server version=0.3.0 commit=3594e67 profile=default java=21.0.11 uptime=…s traceId=…
```

脚本校验 HTTP 200、统一响应包装、`status=UP`、版本号格式，以及 `X-Trace-Id` 与响应体 `traceId` 一致。

## 配置

| 变量 | 作用 | 默认 |
|---|---|---|
| `DATAARK_SERVER_PORT` | 后端端口 | `8080` |
| `DATAARK_SERVER_LOG_LEVEL` | 后端日志级别 | `INFO` |
| `DATAARK_STORAGE_PATH` | SQLite 元数据库文件 | `./data/dataark.db` |
| `DATAARK_MASTER_KEY` | 数据源密码加密主密钥（Base64 32 字节） | 空（未启用加密） |
| `DATAARK_MASTER_KEY_ID` | 主密钥标识，写入密文记录 | `k1` |
| `DATAARK_ALLOWED_HOSTS` | 可选主机白名单（逗号分隔） | 空（不限制） |
| `DATAARK_WEB_PORT` | Vite 开发端口 | `5173` |
| `DATAARK_WEB_PROXY_TARGET` | Vite `/api` 代理目标 | `http://127.0.0.1:8080` |
| `VITE_API_BASE_URL` | 浏览器访问 API 前缀 | `/api` |
| `DATAARK_COMPOSE_SERVER_PORT` | Compose 后端直连端口 | `8081` |
| `DATAARK_COMPOSE_WEB_PORT` | Compose Web 端口 | `8080` |

样例见根目录 `.env.example` 与 `frontend/.env.example`。
**禁止把真实 IP、账号、密码、Token 写入任何提交文件。**

## 测试

| 检查 | 命令 |
|---|---|
| 后端测试 + 打包 | `mvn -f backend/pom.xml -B clean verify` |
| 前端类型检查 | `cd frontend && pnpm typecheck` |
| 前端单元测试 | `cd frontend && pnpm test` |
| 前端生产构建 | `cd frontend && pnpm build` |
| 契约一致性 | `mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test` |
| 仓库完整性 | `bash tests/ci/check-repo-completeness.sh` |
| 干净克隆构建 | `bash tests/ci/clean-clone-build.sh` |
| 黑盒冒烟 | `bash tests/smoke/health-smoke.sh` |
| 鉴权冒烟 | `bash tests/auth-smoke/run.sh` |
| 备份恢复演练 | `bash tests/backup-restore/run.sh` |
| 浏览器 E2E | `bash tests/e2e-browser/run.sh`（需 Docker） |
| 真实 E2E | `bash tests/e2e/run.sh`（需 Doris） |
| 压测 | `bash tests/perf/run.sh 200000`（需 Doris） |

CI（`.github/workflows/ci.yml`）在 push / PR 时执行后端 verify 与前端 typecheck/test/build，
并用 `clean-clone` job 显式 `git clone` 到临时目录后重建，验证**提交内容**而非本地工作区。

各项检查的通过证据、验证环境与未验证边界统一记录在
[docs/DEVELOPMENT-PROGRESS.md](docs/DEVELOPMENT-PROGRESS.md)。

## Docker Compose

> **部署形态：仅支持单实例。** 登录会话保存在后端**进程内存**，且排队推进/运行巡检由
> 进程内定时器驱动——起两个以上 `dataark-server` 会出现「随机掉登录」与「重复推进同一批队列」。
> 单后端 + Nginx + 一个 SQLite 元数据库是当前唯一支持的形态，详见
> [docs/RUNBOOK.md](docs/RUNBOOK.md) §10.0。重启后端 = 所有人需重新登录。

```bash
bash deploy/scripts/compose.sh up -d --build   # 自动使用仓库根 .env
bash deploy/scripts/compose.sh ps
curl -s http://127.0.0.1:8080/api/v1/health   # 经 dataark-web(Nginx) 反代
bash deploy/scripts/compose.sh down
```

> 直接 `docker compose -f deploy/compose/compose.dev.yml ...` **不会读取仓库根 `.env`**
> （Compose 以 compose 文件目录为项目目录），会导致 `DATAARK_MASTER_KEY` 为空。
> 请使用上述脚本，或显式追加 `--env-file .env`。

若构建阶段报无法连接 `registry-1.docker.io`，按 [docs/RUNBOOK.md](docs/RUNBOOK.md) §6
用可用镜像源拉取基础镜像并重命名本地 tag 后重试（Dockerfile 无需改动）。

### 本机跑通「MySQL → Flink CDC → Doris」完整闭环

上面的 compose 只起平台与前端（接你自己的库）。要连数据库、CDC 引擎一起跑，
用自带的全栈脚本（含 slot 规划）：

```bash
mvn -f backend/pom.xml -B -DskipTests package
bash deploy/scripts/loop-stack.sh up --slots 8 --seed   # 8 slot = 2 TaskManager × 4
bash deploy/scripts/loop-stack.sh up --web               # 顺带起前端容器(:8080)
bash deploy/scripts/loop-stack.sh down                   # 停止；--purge 连数据一起删
```

slot 怎么定、各档位对应什么规模，见 [docs/RUNBOOK.md](docs/RUNBOOK.md) §6.16
与 [docs/SIZING-onepage.md](docs/SIZING-onepage.md) §Flink。

## 常见问题

| 现象 | 处理 |
|---|---|
| 页面提示“无法连接后端服务” | 先 `curl http://127.0.0.1:8080/api/v1/health`；核对后端端口与 `DATAARK_WEB_PROXY_TARGET` |
| 端口被占用 | 换端口启动后端并同步修改前端代理目标 |
| Maven 长时间无响应 / 连接超时 | 使用 `-s deploy/config/maven-settings.example.xml`（只镜像 central） |
| `pnpm install` 报 `ERR_PNPM_IGNORED_BUILDS` | 依赖安装脚本被阻止；确认 `frontend/pnpm-workspace.yaml` 的 `allowBuilds` 包含所需依赖 |
| 健康接口 `version` 显示 `@dataark.build.version@` | 用 IDE 直接运行未经过 Maven 资源过滤；改用 `mvn package` 后 `java -jar` |
| `mvn` 报发行版本不支持 | `JAVA_HOME` 未指向 JDK 21 |

更多排错与运维步骤见 [docs/RUNBOOK.md](docs/RUNBOOK.md)。

## 安全规范

- 未获明确授权，禁止连接/修改/清空生产数据库；仓库内不得出现真实 IP、账号、密码、Token。
- 禁止执行上传 KJB/KTR 中的 SQL、Shell、JavaScript、Java 代码；解析需防 XXE、Zip Slip 与压缩炸弹。
- 未经备份与批准，禁止 `DROP`/`TRUNCATE`/自动建表/大范围覆盖。
- 数据一致性优先于页面显示的“成功”：Doris 过滤行、目标不可达必须显式失败。

完整的开发标准、安全红线、交付格式与遗留台账见
[docs/DEVELOPMENT-PROGRESS.md](docs/DEVELOPMENT-PROGRESS.md)。

## 文档索引

- [docs/PRD.md](docs/PRD.md) — 产品定位、功能范围、验收口径
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — 组件边界、目录映射、版本基线、请求链路
- [docs/DEVELOPMENT-PROGRESS.md](docs/DEVELOPMENT-PROGRESS.md) — **开发标准、交付进度、遗留台账、验证记录**
- [docs/API.md](docs/API.md) — 响应包装、traceId、健康接口契约、审计查询
- [docs/UI-GUIDELINES.md](docs/UI-GUIDELINES.md) — **前端界面规范**：设计 token、布局原语、
  组件状态、密度与反模式（改 UI 必读）
- [docs/openapi/dataark-api-v1.yaml](docs/openapi/dataark-api-v1.yaml) — OpenAPI 契约
- [docs/RUNBOOK.md](docs/RUNBOOK.md) — 启停、测试、排错、部署形态、审计保留期
- [docs/SIZING.md](docs/SIZING.md) — 系统配置标准：三档规格、容量公式、Doris/Flink/MySQL 要求
- [docs/SIZING-onepage.md](docs/SIZING-onepage.md) — 配置标准单页版
- [docs/PERF.md](docs/PERF.md) — 性能基线与实测数据
- [docs/DEPLOY-CROSS-NET.md](docs/DEPLOY-CROSS-NET.md) — 跨网测试环境部署手册
- [docs/DEPLOY-ONSITE.md](docs/DEPLOY-ONSITE.md) — 现场离线部署手册
- [docs/ADR/](docs/ADR/) — 架构决策记录（视觉体系见 [ADR-0059](docs/ADR/ADR-0059-visual-design-system.md)）
- [docs/ETL-FLINK-SQL-STREAMING-SPEC.md](docs/ETL-FLINK-SQL-STREAMING-SPEC.md) — 路线 3 Flink SQL 流式任务首期规格
  （默认关闭；决策见 [ADR-0065](docs/ADR/ADR-0065-flink-sql-streaming-task.md)，开启/限制见 [RUNBOOK §6.18](docs/RUNBOOK.md)）
- [docs/evidence/](docs/evidence/README.md) — 真机验收证据台账（含 T03–T06 原始输出与边界）
- [docs/ui-upgrade/](docs/ui-upgrade/README.md) — 视觉升级证据：生产镜像 + 真实后端截图、前后对比

## 许可证

本项目采用 [Apache License 2.0](LICENSE)。
