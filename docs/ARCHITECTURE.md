# 载数方舟（DataArk）架构说明（V1.0）

> 目标读者：后续接手的开发 Agent 与工程师。本文描述 **组件职责边界**、**目录与工程标识映射**、
> **版本锁定** 与 **实际落地的调用链**。未实现的部分一律显式标注里程碑，不写成"已有能力"。
>
> 各里程碑与能力的交付状态、验证证据与未验证边界，统一维护在
> [DEVELOPMENT-PROGRESS.md](DEVELOPMENT-PROGRESS.md)；本文不重复记录。
>
> 逐条验收口径与决策见 [PRD §6](PRD.md) 与 [ADR](ADR/)。

## 1. 组件与数据流

```text
                       ┌───────────────────────────────┐
浏览器 (dataark-web)    │ Vue 3 + TS + Element Plus      │
Vite dev / Nginx       └──────────────┬────────────────┘
                                      │ HTTP /api/v1/*（同源）
                                      ▼
                       ┌───────────────────────────────┐
                       │ dataark-server (Spring Boot 3) │
                       │ 数据源 / 任务 / 核对 / 审计 API  │
                       │ SQLite 元数据（T002 起）        │
                       └───┬───────────────┬───────────┘
                           │ 受控 CLI       │ JDBC + Stream Load
                           ▼               ▼
              ┌────────────────────┐  ┌────────────────────┐
              │ Flink CDC 3.7      │  │ 历史补数执行器       │
              │ Pipeline（YAML）    │  │ (dataark-engine)    │
              └─────────┬──────────┘  └─────────┬──────────┘
                        │                       │
                        └──────────┬────────────┘
                                   ▼
                          MySQL  ─────────▶  Apache Doris
```

**隔离原则**

1. 管理 API 不承载大批量同步数据；只保存配置、状态与审计。
2. CDC 与补数运行在独立进程/容器，通过数据源 ID + 不可变任务版本快照 + 受控凭据服务取连接。
3. 前端永远拿不到数据库凭据；密码仅在服务端解密后注入运行时配置。
4. Flink CDC YAML 由匹配版本的 CLI 编译提交；Flink REST 只用于查询状态/checkpoint，不用于直接提交 YAML。

## 2. 工程标识与目录映射

| 工程标识 | 目录 | 语言/技术 | 里程碑 |
|---|---|---|---|
| `dataark-web` | `frontend/`（样式入口 `src/styles/base.css`） | Vue 3 + TS + Vite + Element Plus | T001 起 |
| `dataark-server` | `backend/dataark-server/` | Spring Boot 3 + Java 21 + Maven | T002 数据源；T003 元数据；T005 任务与版本 |
| `dataark-engine` | `backend/dataark-engine/` | Java 21（无 Spring） | T004 引擎核心：TaskSpec / YAML 生成 / CLI 与 REST 适配 |
| `dataark-migrator` | `backend/dataark-migrator/`（待建） | Java（KJB/KTR 只读解析） | T009 |

**为什么只落地有真实代码的模块**：`dataark-engine` 在 T004 落地（引擎核心已有代码与测试）；
`dataark-migrator` 仍无真实代码，按约定到 T009 再创建。
先建空模块会产生“编译通过但没有任何行为”的伪结构，容易让人误判进度。
两者在拿到真实需求与测试样例（隔离表 / 脱敏 KTR）时，作为 Maven 模块加入 `backend/pom.xml`，
同时在本表与 ADR-0001 更新。工程标识本身已固定在镜像名、`spring.application.name`、
`package.json#name` 与文档中，后续改名成本为零。

仓库根目录名为 `DataArk`（宿主工作区既存），代码与制品统一使用 `dataark` 前缀。

## 3. 技术基线（锁定版本）

| 层次 | 版本 | 说明 |
|---|---|---|
| JDK | 21（Temurin 21.0.11 验证） | `maven.compiler.release=21` |
| 管理后端 | Spring Boot 3.5.16 | 仅 `starter-web` + `starter-test`，不提前引入持久层 |
| 构建 | Maven 3.8.8 | 聚合工程 `backend/pom.xml` |
| 前端框架 | Vue 3.5.13 / vue-router 4.5.0 | Composition API + `<script setup>` |
| 构建/测试 | Vite 5.4.11 / Vitest 2.1.8 / vue-tsc 2.2.0 / TypeScript 5.7.2 | Node ≥ 20.19，pnpm 11.7.0 |
| UI | Element Plus 2.9.1 | 中文 locale；`unplugin-vue-components` 28.8.0 编译期按需引入（ADR-0005） |
| 样式体系 | `frontend/src/styles/base.css` | 设计 token（石墨 · 暖白 · 琥珀）+ EP 变量映射 + 布局原语；
页面只写布局，跨页样式集中在此；
落地约定见 [UI-GUIDELINES](UI-GUIDELINES.md)（[ADR-0059](ADR/ADR-0059-visual-design-system.md) 是决策依据） |
| CDC 引擎 | Flink CDC 3.7.0 + Flink 1.20.x | T004 起验证，见 ADR-0002 |
| 元数据 | SQLite（单节点） | T002 起引入 |

依赖一律精确版本（前端 `package.json` 不带 `^`，Maven 由 Boot BOM 管理），升级需单独 ADR + 回归。

## 4. T001 实际请求链路（已实现）

```text
GET http://127.0.0.1:5173/            → Vite dev server 返回 index.html
GET http://127.0.0.1:5173/api/v1/health
        → Vite proxy（/api → http://127.0.0.1:8080）
        → TraceIdFilter：复用/生成 traceId，写 MDC 与响应头
        → HealthController → HealthService（只读进程信息）
        → ApiResponse{code,message,data,traceId}
        → 前端 fetchHealth() 做契约校验 → HealthPanel 渲染加载/成功/失败三态
```

**健康检查语义**：`status=UP` 只表示管理端进程可处理请求（liveness）。
MySQL/Doris/Flink 的连通性属于数据源测试（T002 已实现）与 T004 的分级探测，
不得把外部依赖未验证的进程标记为“系统健康”。

## 4.1 T002 数据源链路（已实现）

```text
POST /api/v1/datasources
  → @Valid 参数校验（字段级错误码 VALIDATION_FAILED）
  → ConnectionTargetGuard：主机形态、端口范围、库名、云元数据地址、可选白名单
  → SecretCipher：AES-256-GCM + AAD(dataark:datasource:<id>) 加密密码
  → DataSourceRepository：sync_datasource + sync_datasource_secret（同一事务）
  → AuditLogRepository：写入 sync_audit_log（actor 取 ActorContext：请求线程为登录用户，
    后台线程为 system，见 ADR-0021）
  → DataSourceView（无密码字段）

POST /api/v1/datasources/{id}/test
  → 解密已保存密码（或使用请求中的临时覆盖值，不写库）
  → ConnectionTestService：
        MySQL: TCP → JDBC(SELECT 1, 读版本)
        Doris: TCP → JDBC(SELECT 1, 读版本) → FE HTTP /api/health
  → 任一步失败即停，其余步骤 SKIPPED
  → 刷新 status(UP/DOWN) 与 lastCheckedAt
```

存储模型见 `db/migration/V001__datasource.sql`：`sync_datasource` 只存非敏感信息，
密码密文单独在 `sync_datasource_secret`，删除数据源时级联删除密文。
迁移由自研 `SchemaMigrator` 执行（版本 + 校验和 + 事务），原因见 ADR-0004。

**同源策略**：开发期走 Vite 代理，生产期由 Nginx 同源反代 `/api`，因此后端不启用 CORS，
也不存在跨域 Cookie 策略问题（ADR-0003）。

## 4.2 T004 CDC 引擎链路（已实现，真实集群验证）

```text
TaskSpec（不可变、密码脱敏 toString）
  → TaskSpecValidator：并行度/端口/标识符/server-id/fenode/route 一次校验完
  → FlinkCdcYamlGenerator：确定性 YAML（source/sink/pipeline/route），
                            generateRedacted() 用于日志与展示
  → FlinkCdcCli：flink-cdc.sh -f <abs path>（YAML 只能走 CLI 提交）
  → FlinkRestClient：GET /jobs/{id}、GET /jobs/overview、
                     PATCH /jobs/{id}?mode=cancel|stop
```

边界：引擎模块不依赖 Spring，装配留在 `dataark-server`（T005 起）；密码只存在于内存与受限临时文件。

## 4.4 T005 任务与版本链路（已实现）

```text
POST /api/v1/tasks             → 校验（引擎 TaskSpecValidator + 任务级规则）
                               → 写 sync_task（current_version=1）
                               → 追加 sync_task_version（spec_json 无凭据 + checksum + 脱敏 YAML）
PUT  /api/v1/tasks/{id}        → 同上，版本号 +1；历史版本只读（数据库触发器兜底）
POST /api/v1/tasks/validate    → 草稿试校验：不落库，返回全部问题 + 脱敏 YAML
```

边界：任务快照**不含密码**，提交（T006）时再解密数据源密文组装引擎 TaskSpec。
详见 ADR-0008。

## 4.5 T006 运行链路（已实现）

```text
POST /api/v1/tasks/{id}/submit
  → 校验：引擎已配置 / 无活跃 run / server-id 不与其它任务冲突
  → 解密数据源密码 → 组装 TaskSpec → 生成完整 YAML
  → 写权限 600 临时文件 → flink-cdc.sh <yaml> --flink-home … -t remote [--jar …] [-s savepoint]
  → 解析 "Job ID" → 落 sync_task_run(RUNNING) → finally 删除临时文件
  → 失败也落 run(FAILED) + 脱敏 message

POST /api/v1/runs/{runId}/refresh → GET /jobs/{id} → 映射状态并落库（终态不再查询）
POST /api/v1/runs/{runId}/stop    → POST /jobs/{id}/stop（drain）→ STOPPING
POST /api/v1/runs/{runId}/cancel  → PATCH /jobs/{id}?mode=cancel → STOPPING
```

约束：同一任务最多一个活跃 run（服务检查 + 部分唯一索引）；密码不落库、不进日志。详见 ADR-0009。

## 4.6 路线 3 Flink SQL 流式任务链路（已实现，独立于 S 与 CDC）

独立任务类型：**同一个 MySQL 数据源的两张表 INNER JOIN → 人工预建的 Doris UNIQUE KEY 表**。
首期规格见 [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)，决策见
[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)；该通道不复用批次 S 的 SQL/表达式解析与渲染器，
也不复用现有 CDC pipeline/YAML 提交路径。

```text
GET  /api/v1/flink-sql/capabilities
  → FlinkSqlCapabilities（类型/函数/运算符/投影/禁止项/限制/引擎版本的唯一服务端真源）

POST /api/v1/flink-sql/validate
  → 只读元数据：MySQL 左表/右表 + Doris 目标表（TableSchema）
  → FlinkSqlDraftCompiler：受限解析 → 静态校验（表达式类型/WHERE/JOIN 键/目标键/覆盖/类型）
  → 规范化 FlinkSqlQuery（投影表达式 AST + 可选 WHERE）→ 脱敏 SQL 预览
  → FlinkSqlL4Validator：锁定版本 Flink 1.20.1 + CDC 3.7.0-1.20 连接器离线编译（不提交/不连库）

POST /api/v1/flink-sql/tasks（或 PUT 追加版本）
  → 服务端重验 PASSED → flink_sql_task + 不可变 flink_sql_task_version（queryModel/preview，无凭据）

POST /api/v1/flink-sql/tasks/{id}/runs
  → 启动前复核：活跃运行/开关/元数据/指纹/L4/目标表独占/server-id/专属集群容量
  → 申请每运行专属 Flink 集群 → 运行期解密凭据并渲染执行 SQL（0600 临时文件）
  → sql-client.sh embedded -f 提交 → flink_sql_run(RUNNING)；失败落 FAILED 并释放集群/清理文件
POST /api/v1/flink-sql/runs/{id}/stop → 专属集群 REST cancel → 终态收敛 → 专属集群 DESTROYED
```

边界与责任：

- `dataark-engine/.../flinksql`（`FlinkSqlParser`/`FlinkSqlExpression`/`FlinkSqlExpressionAnalyzer`/
  `FlinkSqlDraftCompiler`/`FlinkSqlRenderer`/`FlinkSqlL4Validator`）是独立的受限 Flink SQL 引擎门面：
  只依赖 JDK 与 Flink 类路径，不依赖 Spring；查询模型是执行 SQL 的真源，用户原文只用于展示/审计。
- `dataark-server/.../task/flinksql` 负责 API、不可变版本/结构指纹、目标表独占、server-id、运行生命周期、
  专属集群申请/巡检/回收、审计与脱敏；使用独立表 `flink_sql_task` / `flink_sql_task_version` /
  `flink_sql_run`，不改 `sync_task*` 与既有 CDC/ETL 任务模型。
- 凭据只在提交路径解密并渲染到 0600 临时 SQL，提交后删除；版本/API/运行/审计/日志只保留脱敏内容。
- 安全默认：功能开关默认 `false`（关闭时入口隐藏、API 403；管理员可在运维中心 → 功能开关运行时开启，ADR-0066）；Flink SQL 只走每运行专属集群，不排队、
  不降级共享集群；目标表必须人工预建且独占，平台不执行物理 DDL；函数白名单初始为空；不支持的类型与
  表达式在静态校验/L4 拒绝。
- 前端 `FlinkSqlWorkbench` / `FlinkSqlSnapshotView` / `FlinkSqlTasksPanel` 及运行/版本弹窗复用现有
  `SqlEditor` 与设计 token，不新增顶部导航；功能关闭时任务类型页签不渲染。
- R3-T06 为首期发布前验收，不新增 SQL 能力；能力清单阶段仍为 `R3-T05`。
- 后续切片：**单任务多表**（一个任务 N 个表同步单元、一个 Statement Set 作业）已按
  [ADR-0068](ADR/ADR-0068-single-task-multi-table.md) 独立立项，规格见
  [ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)；
  **PoC 未开始、未实现**，本节单查询链路不变。

## 5. 部署拓扑

提供两种本地形态：

1. **开发者本机直跑**：`mvn spring-boot:run`/`java -jar` + `pnpm dev`（见 README）。
2. **Compose**：`dataark-server` 容器 + `dataark-web`（Nginx 托管静态产物并反代 `/api`）。

容器化要点（ADR-0005）：

- `dataark-server` 用 jlink 定制运行时（59 MB）+ Alpine 基础镜像，镜像 193 MB，非 root 运行；
- `dataark-web` 由 Nginx 托管 `dist`（Element Plus 按需引入后入口 JS 209 kB）；
- server 带 HEALTHCHECK，web 通过 `depends_on: service_healthy` 等待后端就绪；
- 元数据库落在命名卷 `dataark-data`（容器内 `/var/lib/dataark`），容器重建不丢配置；
- Flink 的状态目录是两个命名卷 `dataark-savepoints` / `dataark-checkpoints`，**平台与 JM 都要挂**：
  `file://` 的保存点/checkpoint 在**提交端**就要能读到（Flink CLI 要读 `_metadata` 构造 JobGraph），
  平台侧只挂不写。只挂 savepoints 时从 checkpoint 恢复会失败（2026-12-08 实测，ADR-0057）；
- Compose 命令必须使用 `deploy/scripts/compose.sh`（或 `--env-file .env`），
  否则根目录 `.env` 不会被读取，`DATAARK_MASTER_KEY` 为空。

后续里程碑在同一 Compose 中按资源占用拆分 profile 加入 MySQL（隔离测试库）、Doris、Flink，
**不在此阶段预置空服务**。生产部署（单机/独立 Flink 集群）与备份恢复见 RUNBOOK。

## 6. 安全与数据一致性设计约束

| 约束 | 落地方式 |
|---|---|
| 凭据不落明文 | 服务端 AES-256-GCM + 外部主密钥（T002），`.env` 只放占位符 |
| 生产库零自动变更 | 禁止自动 `DROP/TRUNCATE`/建表/大范围覆盖，写操作需确认与审计 |
| KJB/KTR 不执行 | 只读 XML 解析，禁用 XXE/Zip Slip，未知组件标记 `UNSUPPORTED`（T009） |
| 写成功必须有证据 | 校验 Doris Stream Load 返回的过滤行与错误 URL，禁止默认成功（T007） |
| 幂等 | `runId + bounds` 唯一，启动/补数接口带幂等键（T005/T007） |
| 版本不可变 | 任务版本快照 + spec hash，运行实例绑定版本（T005） |
| 核对可解释 | 数量、缺失键、多余键、字段差异分开报告（T008） |

## 6.1 T003 元数据只读链路（已实现）

```text
GET /api/v1/datasources/{id}/tables
GET /api/v1/datasources/{id}/schema?table=xxx
  → MetadataService：取数据源 → 解密密码 → ConnectionTargetGuard
  → JdbcMetadataReader（只读、固定 SQL、表名白名单）
        information_schema.tables / columns / statistics
        Doris 额外：SHOW CREATE TABLE → DorisDefinitionParser（Key 模型/分桶/副本）
  → TableSchema / TableInfo（不缓存，不写库）
```

约束：库名只取数据源配置（接口不接受 database 参数）；列数上限 500；
远端失败映射 502 `METADATA_READ_FAILED` 且原因脱敏；Doris 路径尚未在真实实例验证（ADR-0006）。

## 7. 扩展点与边界

| 扩展点 | 位置 | 里程碑 |
|---|---|---|
| 数据源连接策略（MySQL/Doris 分级探测） | `com.dataark.server.datasource` | T002 |
| TaskSpec 生成与校验 | `com.dataark.server.task` | T005（任务头 + 不可变版本 + 试校验） |
| CDC 适配（YAML 生成 / CLI 提交 / Flink REST 状态与停止） | `dataark-engine` | T004 |
| 运行编排（提交/恢复/停止、run 记录、状态收敛、保存点） | `com.dataark.server.task.run` | T006 + B02/B03 |
| 补数分片与 Stream Load | `com.dataark.server.backfill`（`BackfillPlanner` + `DorisStreamLoadClient`） | T007 |
| 数据核对与表结构对比 | `com.dataark.server.reconcile`（`ReconcileService` + `SchemaComparator`） | T008 + B21/B22 |
| Kettle 解析与迁移报告 | `dataark-migrator` + `com.dataark.server.migration` | T009 |
| 编排（暂停实时 → 补数 → 恢复） | `com.dataark.server.orchestration` | B18 |
| 统一错误码、鉴权与审计 | `com.dataark.server.common` / `auth` | B11/B12/B41/B42 |
| Flink SQL 流式任务（独立解析/渲染/L4/专属集群运行） | `dataark-engine/.../flinksql` + `com.dataark.server.task.flinksql` | R3-T01–R3-T06 |

补充：核对的**分片执行**在 `reconcile/ReconcileService`（片是结果单元，作业数字由片汇总，
可断点续跑，ADR-0023）；审计的**写入**在 `common/audit/AuditLogRepository`，操作者由 `ActorContext` 提供
（ADR-0021）；**查询**为 `GET /api/v1/audit-logs`（仅 ADMIN，ADR-0022），
时间统一用固定宽度格式（`AuditTimestamps`）以保证字典序 == 时间序。

## 8. 验证状态

各里程碑与能力的交付状态、验证证据、未验证边界，统一维护在
[DEVELOPMENT-PROGRESS.md](DEVELOPMENT-PROGRESS.md)；本文不重复记录。
