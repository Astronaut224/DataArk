# 载数方舟（DataArk）项目开发进度

> 本文件是仓库内**唯一**维护以下内容的文档：开发指导标准、交付进度、质量门禁证据、
> 遗留与未验证项、变更记录。
>
> 其他文档（README / PRD / ARCHITECTURE / RUNBOOK / API / DEPLOY-* / ADR）只描述
> 产品需求、架构设计、操作步骤与决策依据，**不再重复维护进度与交付状态**；
> 若与本文档冲突，以本文档为准。
>
> 最后更新：2026-12-31

## 1. 文档约定

- **新增进度信息只写这里**：完成情况、测试数量、里程碑关闭、发布计划、验证记录、遗留项。
- 产品范围与验收口径写在 `docs/PRD.md`；架构与模块边界写在 `docs/ARCHITECTURE.md`；
  决策理由写在 `docs/ADR/`；运维步骤写在 `docs/RUNBOOK.md` 与 `deploy/`。
- 遗留项使用 `B`/`H`/`M` 等编号，编号一旦分配不再复用；关闭时保留记录并标注关闭日期。
- 结论必须有证据：命令、输出摘要、环境说明。**未验证不等于通过**，禁止把"没测出问题"写成"已验证"。

## 2. 开发指导标准

### 2.1 角色与范围

Java 21 / Spring Boot 3 + Vue 3 / TypeScript + Flink CDC 3.7 + Apache Doris 工程。
产品中文名 **载数方舟**，英文名 **DataArk**，仓库与工程统一使用 `dataark` 前缀。
产品目标是轻量 Web 管理平台：底层实时同步使用 Flink CDC，历史范围补数使用独立批量执行器；
KJB/KTR 仅做安全解析并生成 TaskSpec，**不在平台内运行 Kettle**。

### 2.2 执行顺序（强制）

1. 先读 `docs/PRD.md`、`docs/ARCHITECTURE.md`、本文档与当前任务说明，再读已有代码；
   缺文件按阶段补充，不凭空假定存在。
2. 一次只完成一个任务编号。开始前说明目标、拟修改文件、实现步骤与验收命令；
   结束必须运行测试并给出真实证据。
3. 先做后端契约与测试，再做 UI；不能只产出页面就宣称功能完成。
4. 关键决策写入 `docs/ADR/`；版本锁定，不擅自升级依赖。
5. 遇到未知环境或连接器行为时，先查锁定版本的官方文档；
   不使用未经验证的 SNAPSHOT 特性。

### 2.3 安全红线

- 禁止未经用户明确授权读写生产库；集成测试只能使用隔离/脱敏数据库。
- 禁止提交、打印、回显明文密码、Token、真实主机地址与账号；
  仓库只保留 `.env.example` 与占位符，真实值走环境变量或密钥服务。
- 禁止执行上传 KJB/KTR 中的 SQL、Shell、JavaScript、Java 代码；
  解析必须防 XXE、Zip Slip、压缩炸弹与 SSRF。
- 禁止未经备份与批准执行 `DROP`、`TRUNCATE`、自动建表、覆盖或大范围重写。
- 禁止以 `MAX(业务时间)` 的简单查询替代可靠 CDC 并宣称不漏数。
- 禁止吞异常、虚报成功、无条件重试非幂等写入、忽略 Doris Stream Load 过滤行。
- 禁止把真实 IP、账号、密码、截图中的环境信息写入任何提交文件（含文档与测试脚本）。

### 2.4 正确性原则

- Flink CDC YAML 先经官方 CLI 编译提交；Flink REST 只用于作业状态、checkpoint 等查询，
  不能把 YAML 当 JAR 直接提交。
- 每个任务版本不可变，记录 `runId`/`jobId`；状态变化可追踪，启动与补数请求应可幂等。
- CDC 全量快照与 binlog 交接必须通过故障恢复与逐键一致性测试。
- Doris Unique Key 可能因乱序 Upsert 覆盖新值，必须确认版本策略。
- 数据核对必须区分：数量差异、缺失键、多余键、字段差异。

### 2.5 统一交付格式

每轮输出：本轮目标；修改文件；关键实现；测试命令及结果；风险/未完成项；下一轮任务。
无法运行或缺少环境时写"未验证"，严禁宣称通过。

### 2.6 工程命名契约

| 项 | 约定 |
|---|---|
| 产品名 | 载数方舟 / DataArk |
| 仓库前缀 | `dataark` |
| 模块 | `dataark-server`、`dataark-web`、`dataark-engine`、`dataark-migrator` |
| 旧名 | 不再使用 `mysql-doris-sync` |

### 2.7 目录契约

`frontend/` 前端；`backend/` 后端；`docs/` 需求/架构/ADR/API/运维；`deploy/` 部署；
`tests/` 集成与性能；`examples/` 安全示例。前后端契约由 OpenAPI 维护。

### 2.8 版本与依赖基线

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 21 | 构建与运行统一 21，`mvn -v` 的运行时版本必须是 21 |
| Spring Boot | 3.5.x | 后端管理 API |
| Vue / TypeScript / Vite | 3.5 / 5.x / 5.x | 前端与构建 |
| Element Plus | 2.9.x | UI 组件库 |
| Flink CDC | 3.7 | 与 Flink 1.20.x 配套，锁定版本 |
| Apache Doris | 3.x | 目标库，Unique Key 模型 |
| 元数据库 | SQLite | 单实例部署；放在数据目录 |

依赖版本锁定，不擅自升级；确需升级必须单独提交并附兼容性证据。

### 2.9 文档与契约纪律

- `docs/API.md` 与 `docs/openapi/dataark-api-v1.yaml` 同源维护，
  由 `OpenApiContractTest` 双向校验"控制器有 → 契约必须有"。
- 新增接口必须同时更新 API 文档与 OpenAPI，否则构建失败。
- 每次变更同步更新对应 ADR、运行手册与本文档的进度记录。

### 2.10 前端界面纪律（改 UI 必读）

界面层的具体约定统一维护在 [docs/UI-GUIDELINES.md](UI-GUIDELINES.md)；**必须阅读并遵守的场景**：
新增页面/弹窗、改造现有页面、修 UI 缺陷、调整设计 token 或组件皮肤。

可机检的红线（写死十六进制颜色、EP 覆盖优先级、五项顶部导航、唯一全局样式入口、
`--da-*` 改名/删除）由 `bash tests/ci/check-ui-guardrails.sh` 执行（CI 已跑）。
其余属判断项：组件皮肤复用、真实浏览器里自检一次「1280 宽度无横向溢出 + 深色模式主色仍为琥珀 + 弹窗不超视口」。

**提交前**：`pnpm typecheck` / `pnpm test` / `pnpm build` 全绿（CI 同跑）。

## 3. 进度总览

### 3.1 里程碑状态（截至 2026-12-11）

| 模块 | 核心能力 | 里程碑 | 状态 |
|---|---|---|---|
| 工程基线 | Monorepo、健康检查、最小首页、CI、测试框架 | T001 | 已交付 |
| 数据源 CRUD | MySQL/Doris 新增编辑删除、AES-GCM 凭据加密、分级连接测试 | T002 | 已交付 |
| 数据源元数据 | MySQL/Doris 库表字段、索引、Doris Key 模型与分桶（只读） | T003 | 已交付 |
| 同步任务 | TaskSpec、字段映射、**表级映射（目标表从 Doris 清单选、可改名，ADR-0060）**、合法性校验、版本不可变、server-id 唯一 | T005 | 已交付 |
| CDC 编排 | Flink CDC 3.7 YAML 生成、CLI 提交、状态/停止/恢复 | T004–T006 | 已交付（真实集群验证） |
| 历史补数 | 时间/主键分片、Stream Load、重试、断点续跑 | T007 | 已交付（真实 E2E） |
| 数据核对 | 月/日计数、组合键差异、字段差异、分片与表结构对比 | T008 | 已交付 |
| Kettle 迁移 | KJB/KTR/ZIP 只读解析、迁移报告、TaskSpec 草稿 | T009 | 已交付 |
| 管理页面 | 数据源、任务、监控、核对、迁移、审计页面 | T010 | 已交付 |
| 交付 | 压测、脱敏、备份恢复、上线手册 | T011 | 已交付（L1 压测闭环，L2 待上线后） |
| 运行治理 | 状态自动收敛、保存点管理、跨文件系统恢复 | B02/B03/B14 | 已交付（HDFS/S3 端到端未验证） |
| 作业恢复 | JM 重建后被 Flink 弄丢的作业：标记、候选、恢复会话、单线程提交、运维界面、失效降级 | B69（ADR-0057） | 已交付 A1+A2+A3 + B1 实测 + B2 降级（真实 CDC 作业上的全链路未跑过，见 §5.1） |
| 调度与容量 | 提交准入（slot + 内存）、排队、超时、显式序号 | B01/B06/B16 | 已交付 |
| 编排 | 暂停实时 → 补数 → 恢复（失败补偿 + 界面入口） | B18/B62 | 已交付 |
| 升级切换 | 先起后停双跑、settle 窗口、失败回退、界面入口 | B04/B64 | 已交付（真实双跑未验证） |
| 多余键修复 | 两步确认、执行前复核、删除前快照、审计、界面入口 | B29/B64 | 已交付（真实 DELETE 2026-12-08 已实测语法/影响行数/分块上限，B68 修复统计口径；删除与实时写入并发未验证） |
| 鉴权与审计 | 三角色最小授权、审计查询、越权拒绝留痕 | B11/B12/B41/B42 | 已交付 |
| 统一登录与用户管理 | 票据免登（白名单放行）、自动建只读账号、用户管理页、最后一个管理员护栏 | B70/B71（ADR-0058） | 已交付；**2026-12-09 真机联调通过**（真实身份源，见 §3.1 该日记录） |

当前已形成的闭环：数据源（AES-256-GCM 加密 + 分级探测）→ 元数据只读 → 任务与不可变版本 →
CDC 提交/状态/停止/恢复（保存点管理、状态自动收敛）→ 提交准入与排队 →
历史补数（分片 / Stream Load / label 幂等 / 断点续跑）→ 数据核对（四类差异 / 分片 / 表结构对比）→
差异直接补数 → Kettle 迁移（只读解析 + 草稿建任务）→「暂停实时 → 补数 → 恢复」编排 →
配置升级「先起后停」切换 → 多余键修复 → 鉴权与审计 → 运行总览与运维中心 →
作业恢复（JM 重建后一键批量拉起）。

### 3.2 用例规模

| 范围 | 数量 | 说明 |
|---|---|---|
| 后端 | 825 | 以当次 `mvn -f backend/pom.xml -B clean verify` 输出为准 |
| 前端 | 326（35 个文件） | Vitest 组件与工具函数用例 |
| 浏览器 E2E | 8 条断言 | 真实浏览器 + 真实后端 + 假引擎（不证明真实同步） |
| 鉴权冒烟 | 45 项断言 | 真实进程；含 20 项 SSO 断言（假身份源） |
| 真实 MySQL→Doris E2E | 95 项断言 | 需 Doris 环境（含表级映射 12 项） |
| 真实 CDC E2E（改名） | 19 项断言 | 需 Flink CDC 集群 + Doris；[tests/e2e-cdc](../tests/e2e-cdc/README.md) |

> 用例数量随迭代变化，以当次 `mvn verify` / `pnpm test` 输出为准。

## 4. 质量门禁与验证证据

> **结论口径**：任何"能不能跑/兼容不兼容"的结论都按 **已验证 / 未验证 / 推断** 三级表述，
> 规则见 [AGENTS.md](../AGENTS.md)「铁律：结论必须来自实测」——手册推断不能代替实测。

| 检查 | 命令 | 结果 |
|---|---|---|
| 后端测试 + 打包 | `mvn -f backend/pom.xml -B clean verify` | BUILD SUCCESS，`Tests run: 737, Failures: 0`（server 650 / engine 52 / migrator 35） |
| 前端类型检查 | `cd frontend && pnpm typecheck` | 通过（无错误输出） |
| 前端单元测试 | `cd frontend && pnpm test` | 31 个文件 / 296 个用例通过（本轮用 node 22 直跑 `vitest run`，见 §7 2026-12-10 表级映射） |
| 前端生产构建 | `cd frontend && pnpm build` | 通过 |
| 浏览器 E2E | `bash tests/e2e-browser/run.sh` | 登录→启动→RUNNING→停止→STOPPED + 截图（需 Docker） |
| 鉴权冒烟 | `bash tests/auth-smoke/run.sh` | 45 项断言（含 20 项 SSO：假身份源 + 真实出站 HTTP） |
| 契约一致性 | `mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test` | 双向零漂移 |
| 仓库完整性 | `bash tests/ci/check-repo-completeness.sh` | 未跟踪/被忽略源码 + `.gitignore` 裸目录规则 |
| Spring 构造器门禁 | `bash tests/ci/check-spring-constructors.sh` | 多构造器必须 `@Autowired`；当前扫描 99 个 Spring 组件 / 306 个源文件 → `[SPRING-CTOR] OK` |
| 完整上下文启动 | `mvn -f backend/pom.xml -B -pl dataark-server -am -Dtest=FullContextStartupTest -Dsurefire.failIfNoSpecifiedTests=false test` | `Tests run: 1, Failures: 0`（整个 ApplicationContext 启动 + 关键 bean 装配非 null） |
| 干净克隆构建 | `bash tests/ci/clean-clone-build.sh` | 克隆到临时目录后跑后端 verify + 前端 typecheck/test/build |
| 备份恢复演练 | `bash tests/backup-restore/run.sh` | 18 项断言 |
| 压测 | `bash tests/perf/run.sh 200000` | 需 Doris；结论见 `docs/PERF.md` |
| 真实 E2E | `bash tests/e2e/run.sh` | 需 Doris；95 项断言（本轮实跑全绿） |
| 真实 CDC E2E | `bash tests/e2e-cdc/run.sh` | 需 Flink+Doris；19 项断言（2026-12-10 真实集群全绿） |
| 黑盒冒烟 | `bash tests/smoke/health-smoke.sh` | `SMOKE OK` |

CI（`.github/workflows/ci.yml`）在 push / PR 时执行后端 verify、前端 typecheck/test/build，
并额外跑 `clean-clone` job：显式 `git clone` 到临时目录后重建，
证明**提交内容**（而非本地工作区）可构建。

### 4.1 新增/修改 Spring 组件的必做回归

本仓库已**两次**因为 Spring 组件有多个构造器却没标 `@Autowired`，导致真实
ApplicationContext 整体启动失败（`TaskSpecAssembler`、`BackfillService`，见 §7 与
[ETL-HANDOFF](ETL-HANDOFF.md) §9 第 8 条）。两次的共同点是：直接 `new` 对象的单元测试全绿，
故障只在真实上下文启动/调用时暴露。所以**新增 Spring 组件、或给既有组件加构造器**时，
提交前必做这两条（一条事前静态拦，一条事后装配验证）：

| 检查 | 命令 | 期望 |
|---|---|---|
| 静态门禁 | `bash tests/ci/check-spring-constructors.sh` | `[SPRING-CTOR] OK`；违规则逐条 `[SPRING-CTOR] FAIL <文件>: N constructors (lines ...), none annotated @Autowired` 并以退出码 1 失败 |
| 完整上下文 | `cd backend && mvn -o -B -pl dataark-server -am -Dtest=FullContextStartupTest -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test` | `Tests run: 1, Failures: 0` |

说明：

- `FullContextStartupTest` 用 `@SpringBootTest` + `@ActiveProfiles("test")` 加载**完整**上下文
  （临时 SQLite，不连真实 MySQL/Doris/Flink），不 mock 任何业务 bean；断言
  `TaskService`、`BackfillService`、`OrchestrationService`、`EtlGate`、`EtlValidateService`、
  `TaskSpecAssembler` 能从容器取到，且它们的 `final` 字段（构造器注入的依赖）非 null。
  后半条专抓「Spring 静默选中无参构造、依赖全 null」这种**启动不报错**的形态。
- `-Dsurefire.failIfNoSpecifiedTests=false` 是必需的：`-am` 会顺带跑 `dataark-engine` 模块的
  surefire，而该模块没有名为 `FullContextStartupTest` 的用例，surefire 3.5.x 会直接判失败
  （旧属性名 `-DfailIfNoTests=false` 已不生效）。
- 判定口径：**多个构造器时必须在真正用于注入的那个构造器上标 `@Autowired`**（只标字段上的
  字段注入不算通过：它救不了「选错构造器」）；只有一个构造器则安全（Spring 4.3+ 自动采用）。
- 两条门禁都实测过有效性：临时插入一个「双构造器且无 `@Autowired`」的组件 → 静态脚本 FAIL
  （退出码 1）；临时移除 `TaskSpecAssembler` 的 `@Autowired` → `FullContextStartupTest` 报
  `TaskSpecAssembler#etlConfigValidator ... 为 null` 而红。删掉/恢复后两者重新变绿。

容器化验证（2026-11-24）：两镜像构建、容器启动、Nginx `/api` 反代、SPA 路由回落、
traceId 透传、非 root 运行、健康检查门控、命名卷持久化、容器内真实 JDBC 连接测试均通过。
镜像体积：`dataark-server` 193 MB、`dataark-web` 74 MB。

数据源加密验证（T002，隔离环境）：真实 MySQL 8.4.13 容器 → 数据源创建 → 保存的密码解密 →
`TCP`/`JDBC` 两步 `PASS`、`status=UP`；断开容器后同一数据源返回 `FAIL + SKIPPED` 并置 `DOWN`；
SQLite 文件检索确认不含明文密码。

## 5. 遗留与未闭环

> 完整台账见附录 A。这里只列会影响交付判断的项。

### 5.1 未闭环项与风险

| 类别 | 项 | 影响 | 出口条件 |
|---|---|---|---|
| P1 | **B34** 500 万行压测 | L1 已闭环（本机 5M 实测，见 `docs/PERF.md` §5.9）；L2 属上线后工作 | L1（上线前）：一台独占小机或本机 Docker，只验平台侧；L2（上线后）：生产规格集群 + 低峰窗口 |
| 未验证 | **AH10** 浏览器 E2E 进 CI | 本地可跑，CI 需引入 Playwright（新依赖决策） | 本地门禁 + QA 阶段人工触发 |
| 未验证 | **B69 全链路（真实 CDC 作业）** | 平台自身的「创建计划 → 启动 → 从 checkpoint/保存点恢复」只跑过单元与 API 测试；B1 的手工实测用的是 Flink 自带示例作业，**不是**平台提交的 MySQL→Doris CDC 作业 | 真实 MySQL + Doris + Flink：提交 CDC 作业 → 重建 JM → 用「作业恢复」页一键拉起 → 核对数据追平 |
| 部分验证 | **AF15** 多余键真实删除 | 2026-12-08 已在真实 Doris 3.1.4 上验证语法/影响行数/分块上限（见 §7 与 B68）；**删除与实时写入并发**仍未验证 | 隔离环境持续写入的同时执行修复，逐键核对 |
| 未验证 | **AE14** 切换双跑端到端 | 状态机/回退/索引有覆盖，「真实双跑无空窗无回退」未在集群上证明 | 真实 Flink + Doris，双跑期间持续写入并逐键核对 |
| 未验证 | **Z8** HDFS/S3 保存点端到端 | 跨文件系统恢复只有平台侧契约验证 | 真实 Flink + HDFS/S3 环境 |
| 未验证 | **M12** 真实 Kettle 样本覆盖率 | 解析只在自造样本上验证过 | 3–5 组脱敏 KJB/KTR 样本 |
| 未验证 | **H12** 真实单 slot 集群排队 | 排队逻辑只用假引擎覆盖决策路径 | 隔离 Flink 集群（单 slot） |
| 约束 | **B37** 仅支持单实例 | 会话/排队推进/巡检都在进程内，多实例会掉登录 + 重复推进 | 多实例前换共享会话 + 分布式锁 |
| P3 | **补数端到端未验证**（编排停→补→恢复、并发、删除竞争、续跑） | 核心链路已实现并通过 686 例回归 + 真机 SQL/双引擎 8 断言，但端到端一致性与并发时序**没有真机证据** | 真实集群执行 ETL-HANDOFF §8 任务 3–5，逐主键核对并留证据 |
| **P1 硬门禁** | **S1 Flink JM/TM Metaspace 持续增长与进程重启**（详见 §5.3） | 作业反复提交后 JM/TM 类滞留，Metaspace 触顶 → 进程退出重启；**未解决** | 无持续增长（24h 波动 ≤5%）+ 连续提交 20 次增量 ≤10%，见 ETL-PLAN G4 |
| **P1 硬门禁** | **S2 DataArk 平台内存稳定性**（详见 §5.5 / [S2-MEMORY-ANALYSIS](../docs/S2-MEMORY-ANALYSIS.md)） | 曾观察到 48 个核对作业后 RSS 322 MiB → 7.9 GiB 不回落。**已定性为"一次性加载 + 堆无上限 + 空闲不归还"，不是泄漏**；已做流式改造（存活集峰值 −73%）并给出容量准入与资源保护方案 | 生产部署必须落实容器内存上限 + 空闲期 GC + 核对并发/键数预算（§5.5 已给公式）；长稳期间 `GC 后 used` 不得单调上升 |
| 已闭环 | **并行度 > 1 静默丢增量**（2026-12-12 登记为阻断级） | 根因是**作业级 checkpoint 未开启**（Flink CDC 3.7 在并行度 > 1 时必须等一次完成的 checkpoint 才放行 binlog split）。已修复为所有集群统一注入 checkpoint | 已闭环：矩阵 A–F（1/2/3/4 并行度）全过 + 深层验收（快照/增删改/主键变更/TM kill 恢复/并发互不串写）；护栏放开到已验证范围 1~4 |
| 已闭环 | **区间上界被当开区间导致静默漏行** | 补数/核对每段上界少一行；且 `end+1` 在 `Long.MAX_VALUE` 溢出会误报非法 | 已闭环：语义统一为双闭区间 + BigInteger 算术；边界矩阵 8 例回归 |
| 已知限制 | 任务列表未分页 | 任务上千后响应体变大（语句数已恒定） | 列表分页（前后端一起改） |

> **未验证不等于通过**。上表中的"未验证"项有实现、有单元/契约测试，但没有在真实环境闭环。

### 5.3 S1：Flink JM/TM Metaspace 稳定性专项（**未解决，生产发布硬门禁**）

**登记**：2026-12-11。专项编号 **S1**，纳入 §5.1 与 ETL G 门禁（G4 资源上限 / G1 长稳）。

**已取得的实测证据**（`tests/etl-p2-engine/metaspace-baseline.sh`，指标
`Status.JVM.Memory.Metaspace.Used` / `Status.JVM.ClassLoader.Classes{Loaded,Unloaded}`，
端点 `/jobmanager/metrics` 与 `/taskmanagers/{id}/metrics`）：

| 时点 | JM | TM |
|---|---|---|
| 基线 | 226.4 MB / 39,370 类 / 卸载 573 | 167.7 MB / 29,749 / 401 |
| 第 1 轮后 | 246.7 MB / 42,695 / 573 | 187.2 MB / 33,235 / 895 |
| 第 2 轮（提交失败） | 0.0 MB / 8,845（**进程重启**） | 187.6 MB / 33,359 / 895 |
| 第 3 轮后 | 79.6 MB / 15,380 / 0 | 210.3 MB / 37,222 / 895 |

- 每轮提交+取消：JM/TM 各 **+20 MB / +3.4k 类**；上限仅 **256 MB**，JM 基线已 88%；
- TM `ClassesUnloaded` 稳定在 895 不涨（Loaded 29,749 → 37,222）；
- 测量期间 JM `restarts` 4 → 5（`OOMKilled=false`，与 `ExitOnOutOfMemoryError` 吻合）。

**明确不下的结论**：`ClassesUnloaded` 未增长**不等于**已定位到永久性泄漏根因。
仍须区分四类成因：
(a) 动态类加载的正常成本；(b) GC 尚未触发的待卸载；(c) 真实引用残留；
(d) 仅是容量不足（256 MB 上限偏低）。

**重启后的数据不得与重启前当作同一进程的连续增长**（上表第 2 行就是重启，只作"发生过重启"的证据）。

**待办（按序）**：
1. 普通 CDC 任务 vs ETL CDC 任务**对照**（ETL 是否额外加载表达式引擎相关类）；
2. `LibraryCacheManager` / `JobClassLoader` 生命周期（作业终态是否释放）；
3. Flink CDC / Janino / JDBC 驱动 / 静态缓存 / 后台线程的引用残留；
4. CLI 提交方式（`flink-cdc.sh` 每次新起 client JVM）与动态类加载的关系；
5. 作业终止 + 显式 GC 后的类卸载验证（`jcmd GC.class_histogram` 需 JDK，当前镜像只有 JRE）；
6. 结合容器内存与 Flink 内存模型评估 `jobmanager.memory.jvm-metaspace.size`；
7. 每次测试记录：进程标识、运行时长、类加载数、Metaspace、GC、重启次数。

**禁止**：以"调大 Metaspace"或"定期重启"作为最终解决方案；在风险受控前**不扩大**
重复提交、故障注入、长稳与千万级压测规模。诊断配置的临时调整必须如实记录。

#### 5.3.1 2026-12-11 增补：已定位到"每作业残留一个 ChildFirstClassLoader"

工具：`tests/etl-s1-metaspace/run.sh`（受控提交/取消 + `jcmd` 采样 + 重启分段），
Flink 侧用 `deploy/docker/flink-jcmd/Dockerfile`（给官方镜像补 JDK 工具，**生产不用**）。

实测（同一进程内，CSV 见 `.loop/s1-metaspace-*.csv`）：

| 时点 | JM loaders / classes / Non-Class | TM loaders / classes / Non-Class |
|---|---|---|
| 基线 | 177 / 9,069 / 37.8 MB | 170 / 7,860 / 32.1 MB |
| 3 次提交+取消 | 629 / 20,669 / 93.0 MB | 589 / 12,675 / 55.3 MB |
| **GC×2 后** | **627 / 20,677 / 93.0 MB（几乎不回落）** | **387 / 9,782 / 40.4 MB（回落约 2/3）** |

结论（分三级，措辞不混）：

- **已验证**：JM 每提交一次约 **+150 loaders / +3.9k classes / +18 MB**，且 **full GC 后不回落**
  → 属于"可达的引用残留"（§5.3 的 (c) 类），不是"GC 还没触发"。
- **已验证**：`jmap -clstats` 显示 3 次提交后 JM 里**正好 3 个
  `org.apache.flink.util.ChildFirstClassLoader`**，每个 2,817–2,821 类 / ~2.25 MB；
  `GC.class_histogram` 里同一 ANTLR 类出现 3 份同名条目（三个 loader 各一份）互相印证。
  → **一个提交残留一个用户代码类加载器**。
- **已验证（证伪了一条假设）**：开启作业归档 `jobmanager.archive.fs.dir` **无效**
  （3 轮后 JM 175→661，GC 后 655，与不归档一致）。
- **已验证**：TM 的类增长**大部分可回收**（589→387），与 JM 不同 → 两边不能用同一结论覆盖。
- **已验证（故障复现）**：第 6 次左右提交后 TM 抛
  `java.lang.OutOfMemoryError: Metaspace … The task executor has to be shutdown`，
  TM 进程退出（`RestartCount=0`、`OOMKilled=false`）。
- **未验证**：究竟是哪条引用链持有这些 loader（下一步需 heap dump + 引用链分析）；
  plain CDC 每轮同样 +18 MB，故**与 ETL 表达式无关**，按普通 CDC 方向修。

**当前处置**：P3 真机验收期间把 JM/TM `jvm-metaspace.size` 临时调到 512m
（`DATAARK_LOOP_JM_METASPACE_MB`/`DATAARK_LOOP_TM_METASPACE_MB`）。
**这是测试手段，不是 S1 的修复**，G 门禁仍然未通过。

### 5.5 S2：DataArk 平台内存稳定性专项（**已定性并整改，纳入生产硬门禁**）

**登记**：2026-12-12（长稳期间观察到 48 个核对作业后平台 RSS 322 MiB → 7.9 GiB 不回落）。
**定性完成**：2026-12-13。**与 S1 分别管理**：S1 是 Flink 进程的 Metaspace（运行期类永不卸载），
S2 是平台进程的堆/提交内存，两者根因、观测对象、修复手段都不同。

**判据（关键方法论）**：RSS 单独不能定性，要看**一次 GC 结束后的堆 used（存活集）**。
为此先给平台镜像补诊断能力（`Dockerfile.diag`：同一份 jar、同一 JVM 参数，只补 jcmd 等工具），
再注入 `-Xlog:gc*` + NMT + JFR + `-XX:G1PeriodicGCInterval=30000`。

**实测结论**（2 并发 × 50 万键 × 2 轮）：

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 运行期峰值 RSS | 2678 MiB | **1794 MiB** |
| GC 后**存活集峰值** | 1372 MiB | **372 MiB（−73%）** |
| 静默末期 RSS / 存活集 | 852 MiB / 49 MiB | **552 MiB / 48 MiB** |

⇒ 存活集回落到基线 = **没有泄漏**；RSS 不回落是"已提交堆不归还 + 空闲不触发 GC"。
**根因三件事叠加**：①核对把两侧全量行（含全部列值）装进内存（∝ maxKeys × 列数）；
②容器无内存上限 ⇒ `MaxRAMPercentage=70` 按整机算，堆可涨到 10.8 GiB 而没有任何一层会拒绝；
③没有空闲期 GC，已提交堆不归还。

**整改**：核对改流式（`StreamingComparison` + `CompactKeyIndex` + `setFetchSize(MIN_VALUE)`），
单作业常驻 1.4 KiB/键 → 0.39 KiB/键；两条路径（流式/兼容）由等价性单测守住。

**容量准入公式（实测常量）**：

```
单作业峰值 ≈ 键数 × 0.39 KiB
建议并发核对作业数 = min(2, JVM 堆上限 × 0.5 ÷ 单作业峰值)
```

**生产必须落实**（否则 S2 不算受控）：容器内存上限（建议 3 GiB，堆按其 70%）+
`-XX:G1PeriodicGCInterval=30000 -XX:+G1PeriodicGCInvokesConcurrent` + 核对并发 2 +
单次键数预算；**不允许**用"调大 Xmx / 加内存 / 定期重启"当结论。

### 5.4 P3 验收（部分通过，2026-12-11）

真机环境：本机 Docker Desktop 上的隔离全栈（Flink 1.20.1 + CDC 3.7 + MySQL 8.0 + Doris 3.1.4）。
脚本：`tests/etl-p3-orchestration/driver.py`（说明见同目录 README）。

| 场景 | 覆盖 | 结果 |
|---|---|---|
| s1 | 编排端到端：停实时（savepoint）→ 补数 → 恢复 → 追平，期间 INSERT/UPDATE/DELETE，恢复后继续增量；逐主键逐字段核对 | **PASS 14/14** |
| s2 | 无可靠版本列的 ETL 任务（即使无 Filter）实时与补数并发必须被拒；反方向同样拒；取消后可提交 | **PASS 6/6** |
| s3 | 有 sequence 时实时与补数并发，终值 = 最新源值 | **PASS 5/5** |
| s4 | DELETE 与补数竞争：已删行不复活 | **PASS 4/4** |
| s5 | 执行/续跑使用**原始任务版本**：改配置到 v2 后 v1 作业仍按 v1 写、新作业按 v2 写 | **PASS 12/12** |
| s6 | 同一 job 重试幂等、新 job 合法重补、行数守恒 | **PASS 6/6** |
| s7 | 编排进行中重启平台：编排继续成功、数据一致、写入互斥仍生效 | **PASS 3/3** |
| s8 | 跨 Filter 边界（跨出删除/跨入出现）+ filter 任务禁止并发补数 | **PASS 6/6** |

未覆盖/待加强（不计入通过）：真中断（cancel 中途）后的续跑变体、"Stream Load 超时但已提交"注入、
DELETE/补数长时序大批量压力变体、双引擎矩阵扩展、无索引 filter 的 `EXPLAIN` 抽检。

本轮真机暴露并修复的缺陷（每条都有单测或真机回归，详见 `tests/etl-p3-orchestration/README.md`）：

1. **冗余投影裁剪吞掉 ETL**（最严重）：`TaskRunService.pruneRedundantTransforms` 只看列映射，
   把"全列 + 不改列 + 计算列"的 transform 整条删除 → 作业 RUNNING、Doris 照常写、**计算列恒 NULL**、
   平台无任何报错。修复：新增 `isPureIdentityProjection`，仅"无计算列且无 filter"才允许裁剪。
2. Doris 3.x 的 `decimalv3(20, 6)` 无法映射 → 计算列被误判"目标列不存在"，且文案误导。修复：`SqlTypeMapper` 认 `decimalv3/decimalv2`；文案区分"不存在"与"类型不支持"。
3. L4 只读 `FLINK_HOME`，容器只配 `DATAARK_ENGINE_FLINK_HOME` 时报
   `NoClassDefFoundError: org/apache/flink/api/common/io/ParseException`（看着像版本不兼容）。
   修复：优先读平台自己的变量，再回退 `FLINK_HOME`。
4. 核对器：`Timestamp` 亚毫秒被计算两次（`.123999` → `.124`，`.999999` 跨秒）、
   `Float` 被扩宽成 `double`（`0.1f` ≠ `0.1d`）。修复后补 20 例语义测试。
5. **sequence 表完全写不进去**：生成器只写 `table.create.properties.function_column.sequence_col`
   （只对"sink 自己建表"生效），预建表上 Doris 直接拒绝
   `[ANALYSIS_ERROR] Table xxx has sequence column, need to specify the sequence column`；
   补数的 Stream Load 客户端同样没有该头。→ 作业 RUNNING、一行写不进、平台无失败提示。
   修复：YAML 增加 `sink.properties.function_column.sequence_col`；补数 `LoadRequest` 增加
   `sequenceColumn` 并在 HTTP 头带上（取**绑定版本**的配置）。
6. **拒绝文案误导**：filter 任务与实时并发时，先被"配 sequence 就能并发"的通用提示拦住，
   而 filter 任务即使有 sequence 也不允许并发。修复：`BackfillService.create` 把 ETL 专用判定
   排在通用实时判定之前，让可执行的提示优先。

### 5.2 B34 的出口条件分级

**先纠正一个误用**：B34 原来的出口条件是「3BE + replica3 + 空闲主机」。
那条条件本来是给**对外承诺吞吐**用的，却被当成了**上线门禁**，导致上线判断被
"要等生产规格空闲集群"卡住。两件事必须拆开：

| 级别 | 要回答的问题 | 环境要求 | 结论能说明什么 | 时机 |
|---|---|---|---|---|
| L1 平台侧能力（2026-11-26 达成） | 5M 规模下平台会不会崩/假死/内存失控？吞吐下限是多少？ | 任意一台独占机器（本机 Docker 即可）；Doris 允许单 BE、`replication_num=1` | 「平台能扛住 5M，下限约 X 行/秒」——不可对外承诺 | 上线前 |
| L2 对外产能承诺 | 按什么吞吐/SLA 对客户承诺？多 BE 是否线性？ | 与交付同版本、≥3 BE、`replication_num=3`、无其它负载、同机房、SSD | 可写进合同/SLA 的数字 | 上线后低峰窗口 |

L1 验收口径（不要求 3BE）：跑完造数/补数/核对全流程；产出补数吞吐（行/秒）、
核对吞吐（键/秒）、平台 JVM 内存峰值；写明环境（单 BE / replica=1 / 是否共享 / 磁盘类型）；
期间不得因平台自身原因中断。L1 结果：5M 跑通，77,182 行/秒、145,298 键/秒、内存峰值 1,732 MiB。
L2 未完成时，对外只能说"已按 L1 验证平台侧能力"，不得给出产能数字。

## 6. 路线图

> 2026-12-09 重排：B69 已全部完成（原列在 P1），把「发版验证」提到最前——
> 代码线已是 0.3.0，但**从未打过 0.3.0 交付包**（最后一次实际交付是 0.2.9），
> 而本轮改动（平台挂 checkpoints 卷、retention、num-retained）只有装到真机上才能证明。

| 优先级 | 事项 | 说明 | 验收口径 |
|---|---|---|---|
| **P0** | **0.3.0 打包与发版验证** | 跑完整 `build-bundle.sh`（含 `docker build`，此前只有 `--check`）；离线包在一台干净机器装一次 | 交付包 MANIFEST 版本/提交与 `git rev-parse` 一致；装完后 `/api/v1/health` 返回 0.3.0 + commit；`smoke.sh` 通过 |
| **P0** | **B69 全链路真实验收** | 平台的作业恢复只在单元/API 层验证过；B1 的手工实测用的是 Flink 示例作业 | 真实 MySQL + Doris：提交 CDC 作业 → 重建 JM → 「作业恢复」一键拉起 → 核对追平；**顺带验证本轮新增的挂卷/retention 真的生效** |
| **P0 进行中** | **受限 ETL V1.1（P0–P5 + 门禁 G）** | D1–D6 + Q1–Q3 已决策（[ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)）；P0 已完成 R1（离线 L4 可行 6/6）、filter 未投影列复测、[函数白名单 v1](ETL-FUNCTION-WHITELIST.md)；待 R3/R4 | 门禁 GL1–GL12 全过（含故障注入不丢不重、千万级压测、既有功能零回归）才允许打开功能开关；见 [ETL-PLAN](ETL-PLAN.md) §9 |
| P1 | AF15 删除与实时写入并发 | 真实 Doris 上的语法/影响行数/分块已实测，并发未测 | 持续写入的同时执行多余键修复，逐键核对无丢数 |
| P1 | AE14 切换真实双跑 | 状态机有覆盖，"无空窗无回退"未在集群上证明 | 双跑期间持续写入，切换后逐键核对 |
| P1 | B34-L2 产能承诺 | 上线后在低峰窗口用生产规格集群补测 | 3BE + replica3 下的吞吐/SLA 数字（未达成前不得对外承诺产能） |
| P2 | **单任务多表（Flink SQL 流式任务）** | 一个任务/一个 Flink 作业同步 N 张表；已立项（ADR-0068 + 规格），**PoC 未开始** | 先做 3–5 表真实 PoC（一个 Job ID、checkpoint 恢复）；通过后再排开发；生产开关默认关闭 |
| 约束 | B37 多实例支持 | 会话/排队推进/巡检都在进程内 | 需先做共享会话 + 分布式调度锁，否则不要多实例部署 |
| P2 | 未验证项补齐（其余） | Z8 跨文件系统保存点、M12 真实 Kettle 样本、H12 真实单 slot 排队、AH10 E2E 进 CI | 各自见 §5.1 出口条件 |
| P2 | 任务列表分页 | 语句数已是常数，但响应体随任务数增长 | 前后端一起改，`LIMIT/OFFSET` + 总数 |
| P2 | 体验小项 | B67 多标签页容量查询叠加、B38 token 续期、B39 强制改初始密码、B40 会话管理界面 | 见附录 A 对应条目 |

**已从路线图移除**：B69（2026-12-08 完成）、原 P2 行里列的 B13/B15/B17/B19/B26/B28/B30–B36 等编号
——这些条目在台账中已关闭或不存在，继续列着会让人以为还有一堆历史债。

## 7. 变更记录

> **交接摘要（2026-12-11 10:30）**：分支 `main`，HEAD `2a62a4b`，**134 个文件已暂存未提交**。
> P0/P1/P2 功能已验收；P2 生产稳定性未通过；**P3 开发中、不进行阶段验收**；S1 未解决。
> 完整状态、测试命令、环境恢复与下一步见 **[ETL-HANDOFF](ETL-HANDOFF.md)**。

### 2026-12-30 单任务多表（Flink SQL 流式任务）独立立项

#### 一、立项结论

- 目标：**1 个任务 = N 个表同步单元 = 1 个 Flink 作业**（Statement Set 多条 INSERT），首期 N 默认上限 5。
- 对象：**Flink SQL 流式任务通道**；现有 CDC pipeline 任务已支持一个任务多表
  （`TaskSpec.tables` / `FlinkCdcYamlGenerator` 多路由 / `TaskEditDialog.vue` 多选表），不在本项目范围。
- 依据与交付：[ADR-0068](ADR/ADR-0068-single-task-multi-table.md)、
  [ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)。
- 状态：**立项文档已落库；PoC 未开始、未进入实现**；生产开关默认关闭。

#### 二、现状核对（来自代码，不是推断）

| 项 | 现状 | 影响 |
|---|---|---|
| Flink SQL 任务模型 | `FlinkSqlTaskSpecDocument` 只有 `leftTable/rightTable/sinkTable` 与一对 server-id | 一个任务只能一条查询、一个目标 |
| Flink SQL 方言 | 首期只接受双表 INNER JOIN（`FlinkSqlParser` 明确拒绝缺 JOIN 与第三张表） | “5 张表各自同步”无法表达，需新增单表直连 |
| 目标声明 | `FlinkSqlTargetClaimService.reconcileForTask(taskId, Map<...>)` 已接受目标集合；任务服务目前只传单目标 | 声明表可复用，首期零 DDL |
| server-id | `FlinkSqlServerIdAllocator`：每任务固定 10 个号、900 槽位 | 5 单元任务至少需 25–50 个号，必须扩容/改批量分配 |
| 运行记录 | `flink_sql_run` 一作业一行 | 多单元仍一条运行记录，作业级状态 |

#### 三、首期范围与关键决策

- 单元模式：`SINGLE_TABLE`（新增，单表直连）或 `INNER_JOIN`（沿用 ADR-0065 首期）；
  单元间独立，不做跨单元 JOIN/聚合/窗口。
- 首期限制：同一对源/目标数据源；同任务源表/目标表不重复；N 默认上限 5；并行度固定 1。
- 执行形态：共享 SET + 各单元 CREATE TABLE + 一个 `EXECUTE STATEMENT SET`；
  **未验证**，先做 3–5 表真实 PoC。
- 治理：目标表一次性声明、任一冲突整体失败；server-id 批量分配；
  专属集群/checkpoint/停止回收/审计/凭据隔离沿用。
- 开关：新增 `dataark.flink-sql.multi-table.enabled`，默认 `false`。

#### 四、待确认（开工前）

1. 通道是否确为 Flink SQL 流式任务；
2. 首期是否包含单表直连；
3. 是否接受同源/同目标数据源、源表不重复、上限 5；
4. 是否先 PoC 再排开发。

本轮仅写立项文档（ADR + 规格 + 计划/进度台账），**未改任何生产代码、未运行测试、未做 PoC**。

### 2026-12-11（同日三续）P3 正式开发：补数接入 ETL

#### 一、表达式与规则版本同源

| 项 | 实现 |
|---|---|
| 同源 | 补数表达式一律走 `ExpressionCompiler`（与实时同一个类），只取 `mysqlText`；无第二套转换逻辑 |
| 绑定 | 新表 `sync_backfill_job_etl`：`task_version` + `rules_version` + `snapshot_hash` + `projection_json` + `filter_sql` |
| 不可变 | 绑定只在创建时写入（**无 update 方法**）；执行/续跑只读它，运行中改配置不影响在跑作业 |
| 修掉的老缺陷 | `columnsOf(job)` 原用 `currentDocument`（续跑读当前配置）→ 改为 `documentOfVersion(job.taskVersion())` |

#### 二、补数 SQL 形状

- 读取器新增 `computedColumns` + `filterText`；
- 投影：`SELECT 源列, <mysqlText> AS 目标列`（表达式文本来自固化快照，执行期不重算）；
- 谓词：`(分片谓词) AND (filter)`——分片条件在最前保证走索引，filter 整体加括号避免优先级歧义；
- 兼容构造器保证非 ETL 请求**逐字符**与改造前一致（有金样测试）。

#### 三、并发与禁止项护栏（服务端，覆盖创建/启动/重试）

`EtlBackfillGuard`（纯函数，8 例单测）：

| 场景 | 行为 |
|---|---|
| ETL 任务临时选择部分输出字段 | 拒绝，并说明"未选的列会保留旧值" |
| ETL + `partial_columns` | 拒绝（列归属无法确定） |
| ETL + 共享目标表 | 拒绝，给出"改用独占目标表"出路 |
| 行过滤 + 实时正在跑 | 拒绝，指向受控编排（停实时→补数→恢复） |
| 非 ETL 旧任务 | **一条都不拦**（保留原有部分列补数能力） |

受控编排复用既有 `OrchestrationService`：`runService.stop()`（stop-with-savepoint）→ 补数 → `runService.resume(savepoint)`，符合决策一。

#### 四、真机验证（PASS=8 / FAIL=0）

`tests/etl-p3-backfill/run.sh`：非 ETL 形状、ETL 形状、filter 生效、除法/乘法/UPPER 数值、
被过滤行不出现。**关键发现**：MySQL `ROUND(x,2)` 返回 `5.25`，Doris `DECIMAL(20,6)` 落库 `5.250000`
——数值相等、文本 scale 不同，双引擎对照必须比数值（已写进 README 与断言）。

#### 五、测试规模

| 项 | 结果 |
|---|---|
| 后端 | **686 例全绿**（671 + 15：护栏 8 / SQL 形状 3 / 渲染器 4） |
| 迁移指纹 | V035 已加入 `SchemaMigratorTest` 指纹（34 → 35），防止"迁移没打进包" |

顺带第二次修掉**同一类注入隐患**：`BackfillService` 加构造器后 Spring 无法选择，
导致 350 例上下文失败——已加 `@Autowired`（与 `TaskSpecAssembler` 同类问题，值得在评审里注意）。

#### 六、P3 未完成（明确留待，不冒充完成）

| 项 | 状态 |
|---|---|
| 编排端到端（真实停→补→恢复追平，逐主键核对） | **未验证**（需真实集群；S1 风险受控前不扩大提交） |
| 并发补数与实时同跑（有版本列放行场景） | 未验证（设计已给矩阵与禁止项） |
| DELETE 竞争不复活 | 未验证（设计已给边界） |
| 断点续跑用绑定版本的端到端 | 逻辑已改，缺真机证据 |
| ETL 部分列补数未来开放 | 本期禁止（设计见 P3 §12.4） |


### 2026-12-11（同日二续）P2 补充收尾 + S1 登记 + P3 设计提交

#### 一、Filter 护栏前移到启动/恢复（不只保存期）

| 项 | 实现 |
|---|---|
| 判定规则 | 同一目标表被两个任务写、且**任一侧**启用行过滤 → 冲突（删除是整行的，与列是否重叠无关） |
| 保存期 | 早期反馈（400） |
| **提交/恢复/切换/排队推进** | `TaskRunService#doSubmit` → `TaskService#assertEtlSafeToLaunch`，**409 硬拦** |
| 为什么必须在提交期 | 两条并发保存可能各自"看起来没问题"；提交是真正占资源的动作，在那里判定才能保证不安全作业跑不起来 |

顺带修掉一个**会影响真实运行的注入 bug**：`TaskSpecAssembler` 有两个构造器且没标注，
Spring 在某些上下文会选中无参构造 → ETL 装配直接 500。已加 `@Autowired` 并有用例覆盖
（此问题只有跑完整 Spring 上下文才暴露，之前的直连单测覆盖不到）。

用例：`EtlLaunchGuardTest`（提交期硬拦 + 无过滤任务仍可共享表并正常提交）。

#### 二、真实浏览器验证（真实 Chromium + 桩 API）

工具：`ego-browser`（真实 Chromium）；后端用 `frontend/tests/e2e/stub-api.mjs` 桩
（**如实标注**：ETL 校验需要真实 MySQL/Doris，本机没有；后端语义由 669 例 + 真机脚本保证）。

| 场景 | 结果 |
|---|---|
| 创建 ETL 任务（选源/目标/表、开 ETL） | 通过 |
| 配置计算列（ROUND(amount/2)）+ 行过滤（qty>0） | 通过 |
| 校验 | 「校验通过」+ 静态/编译两阶段 + 渲染预览 `ROUND((amount / 2), 2)` / `DECIMAL(20,2)` |
| 样本试算 | 2 行，`保留` / `被过滤` 标注 + 提示语 |
| 保存后重开 | AST 完整恢复（目标列 `c_amount`、嵌套表达式、过滤、风险提示） |
| 非法配置（裸除法） | 「校验未通过」+ `E120 c_amount` + 原因 + **可执行建议** |
| L4 不可用 | 「未验证（缺少引擎编译校验）」+ 「这不等于通过，保存会被拒绝」 |
| ETL 关闭 | 开关与面板均不出现；新建/取消/列表行为不变 |
| 关闭再启用（同会话） | 配置保留（`c_amount` 仍在） |

**跨保存的语义（需记住）**：关闭 ETL 后保存 → 该版本不含 ETL 配置（重新打开需重配）；
同一编辑会话内开关来回切换不会丢配置。

#### 三、S1 专项登记（Metaspace，未解决）

见 §5.3。要点：指标名此前用错导致"拿不到数据"的结论是错的；
现在每轮提交+取消 JM/TM 各 +20 MB/+3.4k 类，上限 256 MB，JM 基线 88%，测量期间 JM 重启一次。
**不因 `ClassesUnloaded` 未增长就认定已定位永久泄漏根因**，待办 7 项已列。

#### 四、P3 设计提交

[ETL-P3-DESIGN](ETL-P3-DESIGN.md)：12 项齐全；三条前置结论（双引擎算表达式、WHERE/filter 条件等价、
filter+共享表补数同样禁止）、并发冲突矩阵、Label 幂等边界、软删除边界、量化门禁与 11.5 人日估算。


### 2026-12-11 P2 收尾：试算接口、前端面板、增量真机验证、Metaspace 基线

#### 一、ETL 校验/试算接口（后端）

| 接口 | 说明 |
|---|---|
| `GET /api/v1/etl/capabilities` | 函数白名单/类型/限制/禁止项的**唯一真源**，前端不再维护第二套 |
| `POST /api/v1/etl/validate` | 三段式：静态（`ExpressionCompiler`）→ L4 离线编译 → 可选样本试算 |

- 结论**四态不可折叠**：`PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED`；
  `L4_UNAVAILABLE` 必须显示"未验证"（有专门用例锁住）。
- 问题结构化：`code` + `field` + `message` + `suggestion`（可执行建议）。
- 样本试算复用只读查询通道（同一套并发闸门/超时/限行/审计/单元格截断），
  只回显**被引用的源列**，逐行标注 `filterPassed`，`truncated` 如实标注。
- **不提交 Flink 作业**：静态与 L4 都在服务端离线完成，前端频繁校验不会堆作业。
- 两个接口都受 `dataark.etl.enabled` 控制，关闭时 **403 + ETL_DISABLED**（有用例）。

#### 二、前端配置面板

- `EtlConfigPanel.vue`：计算列（结构化构建 + 目标字段 + 渲染预览 + 推断类型）、行过滤、
  校验/试算、四态状态、问题码+建议、试算结果表（标出"保留/被过滤"）。
- `ExpressionBuilder.vue`：**没有 SQL 输入框**，只能选字段/运算/白名单函数/CAST；
  函数列表来自服务端能力清单。
- `TaskEditDialog.vue`：任务级 ETL 开关 + 每表面板；**ETL 关闭时 payload 完全不带 ETL 字段**
  （抽成纯函数 `etlPayloadOf` 并有单测），旧任务保存行为不变。
- 门禁：typecheck 0 错、**303 例全绿**（296 + 7 新）、build 通过、硬编码颜色 0 命中。

#### 三、增量真机验证（12/12 通过）

`tests/etl-p2-engine/run-incremental.sh`（真实 CDC 3.7.0 + Doris）：

| 场景 | 结果 |
|---|---|
| 快照：满足过滤 2 行进、被过滤 id=3 不进 | PASS |
| INSERT 满足 / 不满足过滤 | 进 / 不进 |
| UPDATE 后计算列重算（`c_amount`、`c_qty_big`） | PASS |
| **UPDATE 跨出过滤** | 目标行被**删除**（行数 1→0） |
| UPDATE 跨入过滤 | 行出现，`c_qty_big=49` |
| DELETE | 目标行消失 |
| 同版本停止→重启 | RUNNING，行数一致，重启后新 INSERT 仍被捕获 |

**重要语义纠正**：行跨越过滤条件时是**删除**而不是"保留最后匹配值"。
由此新增服务端拦截：**行过滤 + 共享目标表 → 拒绝保存**（`guardFilterOnSharedTable`），
避免删除其它任务写入的行；Filter 变更护栏（目标表非空即拒）保留，平台永不自动 TRUNCATE。

#### 四、JM/TM Metaspace 基线（**未解决**，但已量化）

指标名用错导致此前认为"拿不到数据"：正确的是 `Status.JVM.Memory.Metaspace.Used` 与
`Status.JVM.ClassLoader.Classes{Loaded,Unloaded}`（`/jobmanager/metrics`、`/taskmanagers/{id}/metrics`）。

| 时点 | JM | TM |
|---|---|---|
| 基线 | 226.4 MB / 39,370 类 / 卸载 573 | 167.7 MB / 29,749 / 401 |
| 第 1 轮后 | 246.7 MB / 42,695 / 573 | 187.2 MB / 33,235 / 895 |
| 第 2 轮（提交失败） | **0.0 MB / 8,845（JM 重启）** | 187.6 MB / 33,359 / 895 |
| 第 3 轮后 | 79.6 MB / 15,380 | 210.3 MB / 37,222 / 895 |

- 每轮提交+取消：JM/TM 各 **+20 MB、+3.4k 类**；
- **TM `ClassesUnloaded` 始终 895 不涨** → 作业取消后用户代码类未及时卸载，**是真滞留**；
- 两者 Metaspace 上限 **256 MB**，JM 基线已 88%，测量期间 JM 重启一次
  （`restarts` 4→5，`OOMKilled=false`，符合 `ExitOnOutOfMemoryError`）。
- **未解决**；下一步查 Flink CDC `LibraryCacheManager`/静态缓存与 CLI 提交方式，
  禁止用"加大 Metaspace/定期重启"掩盖。


### 2026-12-10（同日八续）P2 实时 ETL 接入：模型 / 校验 / 渲染 / 真机验证

按评审通过的设计实现，**未改既有任务语义**；ETL 关闭时路径与原版本完全一致。

#### 已完成（有测试与真机证据）

| 项 | 实现 | 证据 |
|---|---|---|
| spec_json 扩展 | `etlEnabled`、`etlRulesVersion`、`routes[].etl`（计算列/过滤/AST 版本） | 旧 7/10 参构造器全部保留，650 既有用例不改即绿 |
| AST JSON 契约 | `ExpressionJson`（白名单驱动、节点/深度上限、版本不匹配拒绝） | 13 个用例 |
| 双渲染 + 计算列 | `TableTransform` 增 `computedColumns`/`filter`；新增 `TransformRenderer` 专职映射 CDC 原生属性 | 7 个 YAML 用例（含"无 ETL 逐字节不变"） |
| 保存期校验 | `EtlConfigValidator`：源表结构→类型校验+L4→目标表存在/容量/键列→过滤只引用源列 | 10 个用例 |
| 功能开关 | `dataark.etl.enabled` 默认 false；`EtlGate` 服务端闸门（非前端隐藏） | 开关关闭时 `requireEnabled` 抛 403 |
| Filter 变更护栏 | 过滤条件变化且目标表已有行 → **拒绝发布**并说明不自动清理；永不 TRUNCATE | `countRows` 只读固定 SQL |
| 真机验证 | ETL 表 4 行（过滤生效）、计算列 4×7 逐格与 MySQL 一致、无 ETL 表 2 行不串扰 | `tests/etl-p2-engine` |

#### 未完成（明确留待下一步，不冒充已完成）

| 项 | 状态 | 说明 |
|---|---|---|
| `POST /api/v1/etl/validate` 试算接口 | **未实现** | 后端校验能力已具备（`EtlConfigValidator` 单测覆盖），仅差 Controller 暴露 |
| 前端配置面板 | **未实现** | 后端 DTO 已就绪；UI 需按 UI-GUIDELINES 实现 |
| Savepoint 跨 transform 实验 | 未做（按决策 1 **本期保持禁止**） | 后续实验验证后再决定是否放开 |
| JM/TM Metaspace 基线 | 未完成 | 镜像无 JDK 工具、`/metrics` 不可用；计划见 ETL-P2-DESIGN §10.3 |

#### 本轮新发现的实现缺陷（已修）

`EtlConfigValidator` 最初"表里任何一列类型不支持就拒绝整表"——真实表常带 `text/json` 列，
会让整张表无法配置 ETL。改为**只在表达式引用到该列时**才拒绝，并给出该列的具体原因。


### 2026-12-10（同日七续）P2 设计提交 + P1 遗留：类加载器泄漏定位并修复

P1 验收通过后按"先设计、再开发"的要求，**未改任何生产集成代码**，只做排查、修一个 P1 遗留缺陷、出设计。

#### 一、类加载器泄漏：实测定位 → 修复 → 复测

| 阶段 | Metaspace | 已加载类 | 卸载类 |
|---|---|---|---|
| 基线 | 0.6 MB | 884 | 0 |
| 修复前：每轮新建 validator × 25 | **477.7 MB** | **78,659** | **0** |
| 修复前：复用同一 validator × 25 | 496.7 MB（持平） | 78,715（持平） | 0 |
| 修复后：每轮新建 validator × 25 | **25.5 MB（持平）** | **5,353（持平）** | 0 |

- 根因：L4 适配器原本"每实例一个 `URLClassLoader` 且从不关闭"；CDC/Janino 的静态缓存持有 loader，
  `System.gc()` 也回收不掉（`unloadedClasses=0`）。
- 修复：`CdcClassLoaderCache` 按「CDC 目录 + Flink 目录」进程级复用，失败结果也缓存。
- 回归：`CdcClassLoaderCacheTest` 5 例；引擎测试 130 → **135 全绿**。
- 测量脚本：[tests/etl-l4/LoaderProbe.java](../tests/etl-l4/LoaderProbe.java)（只做编译校验，不提交作业）。

#### 二、Flink JM/TM 的 Metaspace OOM：另一类问题，未验证

- 跨进程：L4 在 server 进程，不可能造成 JM/TM 泄漏（已用测量反驳"是本次 loader 引起"）；
- 该部署 JM/TM 只有 `JAVA_OPTS=-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError`，
  **无 `MaxMetaspaceSize`**，OOM 后直接退出（与 `restarts=4` 吻合）；
- **未验证**的是"作业终态后 loader 是否释放"：镜像只有 JRE（无 jcmd/jstat/jmap），
  REST `/metrics` 在本部署返回 `Unable to load requested file /metrics`，拿不到数值；
- 处理计划（不靠加大 metaspace 掩盖）见 [ETL-P2-DESIGN](ETL-P2-DESIGN.md) §10.3；
  在完成基线测量前，**不扩大**反复提交作业的测试规模（P2 真机验证每轮 ≤ 5 个作业）。

#### 三、P2 设计交付

[ETL-P2-DESIGN.md](ETL-P2-DESIGN.md)：任务模型扩展（AST JSON 入 `spec_json`、**不加表列**）、
**零 DDL** 的迁移结论、旧任务默认关闭与 YAML 逐字节兼容、API/前端结构、YAML 集成与执行顺序、
生命周期与 savepoint 约束、功能开关与生产隔离、测试与验收、工作量 11 人日（区间 8–12）、
**G 门禁量化定义（G1–G5）**。另按你的要求给函数白名单补了 §9「界面文案与操作手册约束」。

**待确认 3 点**：savepoint 跨 transform 默认禁止恢复；filter 引用计算列本期拒绝；
是否允许在测试环境为 JM/TM 打开可观测性（否则永远无法区分资源不足与真泄漏）。


### 2026-12-10（同日六续）P1 交付：受限表达式引擎（AST / TypeChecker / 双渲染 / L4）

P0 验收通过后按 [ETL-PLAN](ETL-PLAN.md) §6.14 启动 P1，**未改既有 spec/模型、未引入新依赖**。
代码集中在 `backend/dataark-engine/src/main/java/com/dataark/engine/etl/`（13 个类）。

#### 交付内容

| 能力 | 实现 |
|---|---|
| 表达式 AST | `Expression`（sealed，6 类节点；新增节点会编译失败强制补齐） |
| 受限解析 | `RestrictedExpressionParser`（IN/子查询/注释/分号在语法层拒绝） |
| 类型系统 | `SqlType`（只加宽不缩窄，超 38 位报错） |
| 类型校验 | `TypeChecker`（逐层推断、自动 CAST、整数提升、NULL/除零/容量拦截） |
| 函数白名单 | `FunctionRegistry`（V1 仅 ROUND / UPPER） |
| 除法闸门 | `DivisionSupport`（只放行实测一致的组合） |
| 双渲染 | `CdcRenderer` / `MysqlRenderer`（类型名按方言映射） |
| L4 | `CdcClasspathL4Validator`（运行时加载 CDC jar，反射编译；不可用=未校验） |
| 门面 | `ExpressionCompiler`（解析→校验→渲染→L4） |

#### 真机验证抓到的两个产品缺陷（都已修 + 加回归）

1. **MySQL CAST 方言**：MySQL 不认 `CAST(x AS BIGINT)`，报 `ERROR 1064`；只认 `SIGNED`/`CHAR(n)`。
   → `MysqlRenderer` 单独映射类型名。
2. **校验通过但渲染用了未规范化 AST**：`ROUND(amount / 2, 2)` 渲染成 `(amount / 2)`，
   插入的 CAST 被丢弃，CDC 报 `divides(BigDecimal, int)` 无匹配。
   → `TypeChecker` 改为用规范化参数重建 `Call` 节点。

这两条**只有真引擎能发现**，正是 P1 验收第 6/7 条存在的意义。

#### 验收证据

| 项 | 结果 |
|---|---|
| 引擎模块单测 | **130 个全绿**（新增 68 个：SqlType/Parser/TypeChecker/Renderer/矩阵/门面） |
| P0 70 格矩阵回归 | `P0MatrixRegressionTest`：10 形态各有确定结论（8 放行 / 2 明确拒绝） |
| L4 真机（适配器） | `tests/etl-l4/L4Check` **11/11**：可加载、可编译、能拒坑 1 与未知列 |
| 真机结果比对 | `tests/etl-p1-engine`：**7 行 × 10 列全部一致**，含 `2000000000*2 = 4000000000` |
| 向下兼容 | 未改 task/model/spec；原有 62 个用例仍绿 |
| 资源清理 | 服务器 0 残留库/容器/作业；平台健康 200 |

#### 环境事故（如实记录）

今天反复提交验证作业，导致 **Flink JobManager 与 TaskManager 先后 `OutOfMemoryError: Metaspace`**
（JM `restarts=4`）。Flink 的提示是"多次作业重提交后的类加载泄漏"。已重启恢复，
最终状态 `jm=running / tm=running`、2 slot 可用、平台 200。
**运维建议**：现场应调大 `jobmanager.memory.jvm-metaspace.size` /
`taskmanager.memory.jvm-metaspace.size`，或定期滚动重启；这也是 G 阶段长稳压测要覆盖的项。

#### 已知边界（P1 不覆盖）

- 除法仅 `DECIMAL(12,4) + ROUND(_,2)` 放行，其他组合拒绝（待真机矩阵扩充，不许推断加）；
- 可空列算术/比较默认拒绝（开关=用户确认风险，不改变引擎会抛异常的事实）；
- 数值↔字符串 CAST 不支持（格式化规则未验证）；
- 未接 YAML 生成 / 任务模型（P2）、补数 SQL（P3）、核对期望值（P4）。


### 2026-12-10（同日五续）P0 收尾：R3 指标探明、R4 数值语义量清

用户确认 R3/R4 并允许写验证脚本与最小 PoC。**未进入 P1 功能开发**，只做验证与文档。

#### R3：实时侧指标——结论是"拿不到专有指标，但找得到可靠替代"

| 实测 | 结果 |
|---|---|
| sink 算子指标枚举 | 94 个全是**通用 Flink 指标**，**没有任何 doris 专有计数器** |
| `DorisWriteMetrics`（`totalFlushFilteredRows` 等） | 属 writer 路径；pipeline 走 **batch** 路径（`DorisBatchStreamLoad`），未注册 |
| `numRecordsSend` / `numBytesSend` | **恒为 0**，即使行已成功落库（2PC 在 checkpoint 提交） |
| `numRecordsSendErrors` | Doris 以 `DATA_QUALITY_ERROR` 拒绝、checkpoint `failed=1` 时**仍为 0** |
| 计数器 | **随重启重置**（`numRecordsIn` 3 → 2） |
| 坏数据行为 | **不静默跳过**：目标端一行未增（含同批正常行），作业对外仍 `RUNNING`，实际在 failed→restore 循环 |
| 可用替代方案 | 异常文本里的 `DATA_QUALITY_ERROR` + **Doris ErrorURL**（坏值明细地址）；`SHOW LOAD` 查不到（stream load 2PC） |

→ 写进 [ETL-PLAN](ETL-PLAN.md) §6.12 的"三不得"：不得把不可获取显示为 0、不得把 RUNNING 当数据完整、
不得把 `numRecordsIn` 当目标记录数；并区分四类"没进去"。PRD 新增 §6.37.9（O1–O8）。

#### R4：数值语义——**不能套用 SQL 规则，实测有五处分歧**

70 格对照（同批边界数据同时喂 CDC 与 MySQL）中 **8 格不一致**，三个根因：

| 场景 | CDC | MySQL |
|---|---|---|
| `DECIMAL(30,10)/(30,10)`，`10/3` | `3.0000000000` | `3.3333` |
| `DECIMAL(12,4)/(12,4)`，`2.5/3` | `0.8333000000` | `0.83333333` |
| `2000000000 * 2` | `-294967296`（int 回绕） | `4000000000` |
| `x / 0` | `ArithmeticException` → **作业死** | `NULL` |
| `NULL + 2` | `NullPointerException` → **作业死** | `NULL` |

**一致的**：同型加减、`DECIMAL*DECIMAL`、`ROUND`、`CAST`、`CASE`、比较；`ROUND(a/b,n)` 全部一致。

→ 规则表进 [ETL-PLAN](ETL-PLAN.md) §6.13.2：裸除法禁止（必须 `ROUND(a/b,n)`）、整数算术必须提升、
含 NULL 列算术禁止（先 `COALESCE`）、分母为 0 禁止未保护、`IN/NOT IN` 字面量列表禁止。
白名单同步收窄，PRD 新增 §6.37.10（N1–N8）。

**另一个重要发现**：`filter: id <> 7 AND id <> 8` 生效了，但 **projection 先于 filter 求值**——
被过滤行的除零/空值照样打死作业。所以**不能用 filter 规避表达式坏值**，界面文案也不得暗示。

#### 过程中的两次自伤（如实记录）

1. `id NOT IN (7,8)` 作为 filter 直接编译失败（`notIn(Long,int,int)` 无匹配）——顺手变成一个白名单禁止项；
2. 反复提交作业把 **TaskManager Metaspace 打爆**（`OutOfMemoryError: Metaspace`），
   重启 TM 后恢复（平台健康 200、2 slot 可用）。之后改为"一个作业一件事"，避免连续提交。

#### 新增测试资产

| 目录 | 作用 |
|---|---|
| [tests/etl-l4](../tests/etl-l4/README.md) | 表达式离线编译可行性（6 项断言，已跑通） |
| [tests/etl-metrics](../tests/etl-metrics/README.md) | 实时侧指标探针（枚举 + 坏数据注入） |
| [tests/etl-numeric-semantics](../tests/etl-numeric-semantics/README.md) | CDC vs MySQL 数值语义矩阵 |

#### P0 状态

R1/R3/R4 与 filter 复测**全部结案**，白名单 V1 定稿，ADR-0061 现有 14 条决策。
**P0 可提交验收**；P1 待启动（按 [ETL-PLAN](ETL-PLAN.md) §7 的顺序）。


### 2026-12-10（同日四续）P0 启动：两个悬空问题当场结案，一个方案落定

用户确认 Q1/Q2/Q3 并批准启动 P0。本轮交付 P0 的两项实测 + 三处决策回写，**未动产品代码**。

**P0-a：`filter` 引用未投影的源列——已定论（可以）**

受控复测三次（A1 未投影列过滤、A2 同配置重复、B 把列投影进去做对照），
判定改用**精确 id 集合**（源库 PAID 的 id 与目标端 id 全等）：

```
[A1] rows=10 ids=1,4,7,10,13,16,19,22,25,28   MATCH
[A2] rows=10 ids=1,4,7,10,13,16,19,22,25,28   MATCH
[B ] rows=10 ids=1,4,7,10,13,16,19,22,25,28   MATCH
```

**上一轮那个"两次观测冲突"的真因是我的测试缺陷**：判定谓词用 `id % 3 <> 1` 当"非 PAID"的代理，
而主用例前面插入过 `id=101`（status=PAID，但 `101%3=2`），于是把一条合法 PAID 行误判成非 PAID。
引擎行为一直是确定的。教训写进脚本注释：**判定"某行是否满足条件"必须用源库实算集合，
不能用 id 取模之类的代理谓词**；仓库脚本 `tests/e2e-etl` 的能力 B 已同步改为集合比对。

**P0-b：R1（表达式 L4 校验）——已验证可行，方案落定为"离线编译"**

思路：既然坑 1 是**运行期** Janino 编译失败，就复用 CDC 自己的解析器与编译器，
在**提交前**跑一遍同样的编译——不启动作业。

环境限制与绕法（都是真卡点）：容器镜像只有 `jlink` 裁剪的 JRE（无 `javac`、无 `jdk.compiler`，
单文件源码模式报 `Module jdk.compiler not in boot Layer`）→ 改为**本机 javac 编译反射探针**、
只上传 `.class`，在容器里 `java -cp '/tmp/probe:/opt/flink-cdc/lib/*:/opt/flink/lib/*'` 运行。

摸清的公开入口（`flink-cdc-dist-3.7.0-1.20.jar` 内）：

| 入口 | 作用 |
|---|---|
| `TransformParser.generateProjectionColumns(String, List<Column>, List<String>, SupportedMetadataColumn[])` | Calcite 解析 + 列校验 + 重写成 Janino 脚本 |
| `TransformExpressionCompiler.compileExpression(TransformExpressionKey, List)` | Janino 真实编译 |
| `TransformExpressionKey.of(expr, scriptExpr, argNames, argClasses, retClass, columnNameMap)` | 键构造；**关键约定**：`argNames` 是 `[$0,$1,…,__time_zone__,$__epoch_time__]`，末尾两个固定参数不能省 |

实测结果（[tests/etl-l4](../tests/etl-l4/run.sh)，6/6 PASS）：

| 表达式 | 结果 |
|---|---|
| `ROUND(price * qty, 2)`（DECIMAL×INT） | **被拒**：`No applicable ... times(BigDecimal, Integer)` |
| `ROUND(... * 1.06, 2)`（double 字面量） | **被拒**：`times(BigDecimal, double)` |
| `UPPER(no_such_col)` | **被拒**：`Column 'no_such_col' not found in any table`（Calcite 阶段） |
| 全 BigDecimal / `UPPER`+`CASE` / 列改名 | **通过** |

→ 结论：**坑 1 类问题可以在提交前拦住**，不需要"影子迷你作业"（省掉作业槽位与 20–40s 开销）。
P1 的落地要求：把 `flink-cdc-dist` 作为**编译期依赖**（探针为通用性用了反射），并纳入单测。

**三处决策回写**：Q1（软删除只做运行期 DELETE 捕获，明确不承诺历史重建，且"不做重建"≠"允许删除事件丢"→ 新门禁 GL13）、
Q2（四策略 + **默认「暂不发布」**，并写明"不能用发布时间推断行级口径"）、
Q3（基准+8 类对照，损耗门槛由实测确定，新增门禁 GL14）。

**仍未验证**：端到端 Exactly-Once 与故障恢复、sequence×部分列×删除组合、`filter`×`SOFT_DELETE` 组合、
实时侧质量指标可得性（R3）、自动 CAST 精度策略（R4）、函数白名单逐项语义矩阵（P1）、
Flink SQL 真实作业（P6 预研）。


### 2026-12-10（同日三续）ETL 计划评审修订：把"能算列"改成"数据可信"

用户对 v1 计划提出 8 条架构要求 + 6 项决策确认，核心是**不许把正确性问题推到后面**。
本轮不改产品代码，只做"复核工程现状 → 修订计划/PRD/ADR"。

**复核后有三个发现，改变了计划写法**：

| 发现 | 证据 | 影响 |
|---|---|---|
| 有些要求**已经做到了**，不必重做 | 补数 `strict_mode=true` 且 `NumberFilteredRows>0` 即判失败（`HttpDorisStreamLoadClient#parse`，PRD §6.14 O4/O5）；label = `dataark_bf_{jobId}_{分片}_{批次}`，重试复用、重跑换新（重试/重跑天然可区分）；无 sequence 时双向拦截并发写（`WriteConcurrency`，PRD §6.10 K1–K9 有真实 Doris 实测） | D1 的一半要求是"复用 + 暴露"，不是"新建" |
| 但有一个**真空白** | Flink CDC 的 doris sink 在作业内部，平台**看不到**它的过滤行与坏值明细；补数看得见、实时看不见 | 新增 R3 预研 + 门禁 GL6（"不可观测"必须显式标注），否则"部分失败判成功"的风险仍在实时侧 |
| 还有一处**文档过期** | PRD §6.10 注着"暂停实时→补数→恢复的自动编排未实现（登记 B18）"，实际 B18 已交付（`OrchestrationStatus` 状态机 + §6.28 AC1–AC10） | 已修正该注，避免以过期文档为前提做设计 |

**本轮新增的两个预防性判断**：

1. **`MySQL 能算 ≠ Flink 能编译`**：v1 已实测 `ROUND(price*qty,2)` 在 MySQL 合法、在 CDC 3.7 运行期崩。
   因此四层验证里的 L4（Flink 侧真实编译）不能省，且 **L3 通过不得当作 L4 通过**；
   L4 的落地方式（离线调用 CDC 编译器 / 影子迷你作业）列为 P0 预研 R1，未定前功能开关保持关闭。
2. **`UNIQUE KEY 幂等 ≠ 端到端 Exactly-Once`**：写进 PRD §5 第 8 条验收原则与门禁 GL4/GL11，
   报告必须分别陈述四种"一致性"，禁止混称。

**产物**：重写 [ETL-PLAN.md](ETL-PLAN.md)（v2：六决策落点、并发/规则版本/软删除/核对六维度/
四层验证/生产保护/兼容矩阵/SQL 与维表边界、P0–P5 + 门禁 G 的阶段与人日、测试矩阵、GL1–GL12 上线门禁、
R-1–R-12 风险登记、已验证/未验证/需预研三清单）；新增
[ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)；PRD 改 §3.1（分阶段范围表）、
§5（+2 条原则）、新增 §6.37（六组共 42 条 ETL 验收）、修正 §6.10 过期注。

**工作量如实上调**：P0–P5 从 29–43 人日升到 **50–72**，加门禁 G（8–12）与 P6 预研（4–6），
本轮合计 **62–90 人日**。涨的不是功能而是正确性成本（规则版本、核对六维度、四层验证、可靠性门禁）。
若预算必须压缩，砍 P5 交互精致度与 P6 预研，**不砍 P4 与 G**。

**仍未验证（本轮没有装样子去"补验证"）**：端到端 Exactly-Once 与故障恢复、sequence×部分列×删除组合、
`filter`×`SOFT_DELETE` 组合、实时侧质量指标可得性、MySQL→Flink SQL→Doris 真实作业、
UDF 维表、千万级规模、「filter 引用未投影列」的冲突观测（待受控复测）。

### 2026-12-10（同日续）ETL 可行性分析与开发计划：先量清引擎边界，再谈功能

用户提出「项目已到需要 ETL 的阶段」，引用官方 Streaming ETL 教程，要求分析代码能否支持并给出计划。
产出：[docs/ETL-PLAN.md](ETL-PLAN.md)（草案，含 6 个待决策项）+ 新测试资产
[tests/e2e-etl](../tests/e2e-etl/README.md)。**本轮只做分析与验证，未改任何产品代码。**

**先纠正一个提法**：用户引用的官方教程是 **Flink SQL**（`CREATE TABLE ... WITH ('connector'='mysql-cdc')`
+ `INSERT INTO ... SELECT ... JOIN`），不是本项目在用的 **pipeline YAML**。这两条通道能力完全不同，
"加个 ETL 功能"在本项目里等于**两条执行路径**，不是给表单加输入框。

**代码盘点（三条通路都被同一个假设绑住）**：实时（`FlinkCdcYamlGenerator` 只会渲染 `projection`）、
补数（`JdbcBackfillSourceReader` 直接 `SELECT 源列`）、核对（`SchemaComparator` 要求「映射的源列必须
存在于源表」并比对两侧同名列的值）——都默认**目标列值 = 源端同名列值**。ETL 一进来，三条通路同时失效，
而它们是三套独立实现。所以成本不在 YAML，在**口径统一**。

**真实集群实测**（公司测试服既有部署：Flink 1.20.1 + flink-cdc 3.7.0 + Doris 3.x + MySQL 8.0；
自建 `etl_verify*` 库，跑完全部 DROP，未触碰既有库，平台健康检查 200）：

| 项 | 结果 |
|---|---|
| 表达式计算列（`CAST`/`ROUND`/`UPPER`/`CASE`/链式算术）+ 列改名 | **已验证**：`3.00` / `3.18` / `paid` 逐列算对（15 项断言全绿，`jobId=aee26c47…`） |
| `filter` 按投影列（含计算列）过滤 | **已验证**：30 源 → 20 行，CANCEL 行不落库 |
| `SOFT_DELETE` 转换器 | **已验证**：DELETE 后行保留且 `op_type=-D`（快照与增量都验） |
| 增量 INSERT/UPDATE 是否走同一套表达式 | **已验证**：是的（9.90×3=29.70、3.00×10=30.00） |
| 预建目标表类型是否被 `evolve` 改掉 | **实测未改**：仍是 `decimalv3(18, 2)`/`varchar(16)`，推断出的 `DECIMAL(19,2)`/`STRING` 写入时收窄 |
| 多表 JOIN / 聚合 / 窗口 | **不能**（pipeline 只有一个 `source:` 块、transform 无 join 语义）；属结构性判断，**未做否定实测** |

**踩到并固化的两个坑（都是"提交成功、运行期才炸"）**：

1. **数值完全不做隐式提升，连字面量都要 CAST**：`ROUND(price * qty, 2)`（DECIMAL×INT）运行期 Janino
   报 `No applicable ... times(BigDecimal, Integer)`；改成 `* 1.06`（字面量编成 `double`）同样报
   `times(BigDecimal, double)`。两次都把作业打进 RESTARTING 循环。→ 平台必须**自动包 CAST**，
   并且在提交前拦（见计划 P1/P2）。
2. **表达式零校验 → 提交成功、运行期才炸**：`ROUND(price * qty, 2)`（DECIMAL×INT）运行期 Janino
   报 `No applicable ... times(BigDecimal, Integer)`；改成 `* 1.06`（字面量编成 `double`）同样报
   `times(BigDecimal, double)`。两次都把作业打进 RESTARTING 循环。子查询表达式也是提交不报错、
   运行期 `TransformException`。→ 平台必须在**提交前**做类型规则校验 + 干跑（计划 P1/P2）。

3. **一个被我判错两次、最终定性为"未定论"的点**：`filter` 引用未投影的源列。
   先按"等 12 秒看到 0 行"记成**静默丢行**并写进风险表；轮询 150 秒重测又变成"只进 10 行 PAID、
   过滤完全生效"，据此改了文档；再合并进 E2E 脚本跑，又出现**11 行含 1 行非 PAID**。
   三次互相矛盾，只能确定两件事：**①CDC 快照从提交到出第一批行要 10–60 秒**
   （`t≈10–30s` 还可能 RESTARTING），任何行数断言必须轮询到收敛；
   **②这一细分的语义目前不可断言**，计划里按保守口径处理——P2 校验要求 filter 引用的列出现在
   projection 里（多写一列的代价几乎为零）。**没定论的事就不要写成结论**。

**意外收获（影响 SQL 任务的成本估算）**：镜像里的 `flink-cdc-pipeline-connector-doris.jar`
**已包含** `DorisDynamicTableFactory` 并注册了 Flink `table.factories.Factory`，mysql 侧 jar 同样含
`MySqlTableSourceFactory`。所以 Flink SQL 通道的前提从"补 2 个 jar"降级为"把已有 jar 放进 classpath
并实测"——**但真实 SQL 作业仍未验证**，不得据此承诺可用。

**仍未验证（已写进计划 §9）**：JOIN 的否定实测、目标表不存在时是否自动建表、`exactly-once`
（写入中 kill TM）、UDF 通路、大表吞吐与 checkpoint 大小。

**这一步的结论对排期的意义**：受限 ETL（P0–P5）估算 29–43 人日，JOIN/聚合（P6）再 15–25 人日；
且必须先做「表达式 AST 双渲染 + 三条通路同口径」，否则上线即"实时对、补数错、核对全红"。

### 2026-12-10（同日续）CDC 改名端到端验证：真实 Flink CDC 跑通 `t_busiform` → `t_order_master`

上一轮用补数 + 核对验证了改名，但 **CDC 侧只有 YAML 断言**（`route.sink-table` 指向改名表）。
本轮把它跑成真实作业：Debezium 快照 + binlog 增量 → Flink CDC → Doris Stream Load，
目标是「目标表名与源表名不同、列也改名」这条链路全部生效。

**环境**：公司测试服上已有的 DataArk + Flink 部署（平台 0.3.0-sso 镜像、Flink JM/TM 1.20.1、
`/opt/flink-cdc` 3.7）；**缺 MySQL 源库**，因此自建隔离容器。做法是"复用 Flink、其余全部隔离"：

| 组件 | 做法 |
|---|---|
| MySQL 源 | 新建隔离容器（`binlog_format=ROW`、`ROW_IMAGE=FULL`、独立 server-id），加入既有 docker 网络，让 Flink TM 能连 |
| Doris | 宿主机上的测试集群，独立库 `cdc_verify`，**只建** `t_order_master`（故意不建同名表） |
| 平台 | 同镜像再起一个实例：独立 SQLite 卷、独立管理员、只监听 `127.0.0.1:18199`，引擎 env 从既有容器拷贝 → 复用同一 Flink |
| 清理 | 跑完删容器/卷/DROP 库；既有 18098/18099 与 Flink 作业未受影响（复核 API 200、无残留） |

**结果：19 项断言一次通过。**

| 观测 | 结果 |
|---|---|
| 引擎 YAML | `route: sink-table: "cdc_verify.t_order_master"`；`projection: "id, busi_name AS order_name, amount, created_at"` |
| 作业 | `jobId=c0d515fd2ff62aa373b30ba25a8752c5`（首次手工验证那一次），提交后进入 RUNNING；随后用入库的 `tests/e2e-cdc/run.sh` 独立复跑一次，同样 19 项全绿 |
| 快照 | 200 行全部落到改名表；`busi_name → order_name` 值正确 |
| 反证 | Doris 里**没有**同名 `t_busiform`（`SHOW TABLES` 只有 `t_order_master`） |
| 增量 | INSERT（id=1001）秒级到达；UPDATE（amount=8888.00）生效；改名列 UPDATE（order_name=BUSI-UPDATED）生效；DELETE（id=6）在目标端消失 |
| 停止 | `POST /runs/{id}/stop` → `STOPPED` + 保存点 `savepoint-c0d515-…` |

**三个实测坑（都不是从文档推的，已写进脚本注释与 README）**

1. **慢盘上 MySQL 初始化会卡住**：数据目录放在 `/data` 时 `mysqld` 4 分钟仍未 ready、
   日志无报错；改放 `/dev/shm`（内存盘）后 8 秒就绪。
2. **不能用 `ready for connections` 判断就绪**：官方镜像的初始化临时实例也打这一行，
   随后容器重启真实实例，此刻连接仍被拒（6 秒看到标记、紧接着 `ERROR 2003`）→ 改为真实连接重试。
3. **`/runs/{id}/refresh` 是 POST**：脚本首版写成 GET 拿到 405，状态读成 `None`，
   被自己的断言抓出来（数据类断言全过、状态类两条失败 → 恰好证明断言不是摆设）。

**已入库为可复跑场景**：[`tests/e2e-cdc`](../tests/e2e-cdc/README.md)（`run.sh` + `verify.py` + README）。
参数化：`E2E_ENGINE_SOURCE_CONTAINER`（拷引擎 env 与网络）+ `DORIS_HOST/DORIS_PWD`，
可选 `E2E_ROWS`/`E2E_API_PORT`/`E2E_MYSQL_TMPFS`/`E2E_KEEP`。**仓库内不含任何地址与口令。**

**仍未验证（不得写成结论）**

- 多并行度、HDFS/S3 保存点、作业恢复（B69 全链路）、切换双跑——本用例只覆盖单并行度提交与优雅停止；
- 目标表**不存在**的场景（平台不建表是既定口径，本用例假定表已建好）；
- 真实业务规模（默认 200 行只为快速断言，大表见 `docs/PERF.md`）。

### 2026-12-10 表级映射：目标表从 Doris 真实清单里选（`t_busiform` → `t_order_master`）

用户问「不同表名同步能不能配」：源表 `t_busiform` 写到目标库的 `t_order_master`。
排查后确认**后端与引擎早就支持**（`tables[].sinkTable` 是自由 `db.table`，引擎已有
`sink-table: ods.dwd_orders` 用例，补数/核对也按同一个 `route.sinkTable()` 读写），
缺的只是界面入口——选表时目标表名被前端写死成「目标库.源表名」。
本轮只动前端 + E2E，后端与 OpenAPI 契约**零改动**。决策见 [ADR-0060](ADR/ADR-0060-target-table-name-mapping.md)。

| 项 | 改动 |
|---|---|
| 编辑态数据模型 | `EditableRoute` 由存 `db.table` 改为存**裸表名** `sinkTableName`；库名前缀由目标数据源推导，统一经 `qualifiedSink()` 出口（payload / 结构体检 / Key 模型读取三处同源） |
| 界面 | 每张表的折叠面板内新增「目标表」行：`库名（只读灰字前缀） + 目标表下拉 + 同名/改名标签`；**下拉选项来自 Doris 真实表清单**（`GET /datasources/{sinkId}/tables`，过滤 VIEW），默认仍与源表同名 |
| 下拉的边界 | 历史任务指向已删表时把当前值补进选项并标「不在目标库」（否则下拉显示空值、随手保存就改了配置）；读不到清单时提示原因 + 退回允许手输 + 可重试，不阻断配置 |
| 保存前守卫 | 非法标识符（空/含 `-`/空格/超 64，手输退化路径才会出现）、**同一任务内两张源表指向同一目标表**一律拦住且不发请求——这两种后端本来就 400 |
| 改名后的联动 | 重读目标表 Key 模型（决定「部分列更新」是否可用）；**清空**旧的结构体检与试校验结论（它们是针对旧表算的）；读不到新表结构时提示「平台不会自动建表」 |
| 顺带修掉 | 切换目标数据源时库前缀会自动跟随，不再留下过期的 `ods.` 字样（旧实现把库名烤进字符串，只在提交时纠正） |
| 顺带修掉 | 折叠标题行在长表名下横向溢出 35px（改名让目标表名可能比源表名长）：表名改为可收缩 + 省略号 + `title`，复测 0 |
| 用例 | 新增 `task-table-mapping.spec.ts` 12 例；既有 284 例**零改动通过**（未改名路径行为不变） |
| 真实 E2E | `tests/e2e` 增「表级映射」场景 12 项断言（`t_busiform → t_order_master` + 列改名 `busi_name → order_name`），断言总数 83 → **95** |
| 文档 | 新增 ADR-0060；PRD §6.4 增 E12；API.md §6.3.1 说明表级映射；e2e/README 补场景；本文档 §3.1/§3.2/§4 同步数字 |

**门禁证据（本轮实跑，2026-12-10）**

| 检查 | 命令 | 结果 |
|---|---|---|
| 类型检查 | `node node_modules/vue-tsc/bin/vue-tsc.js --noEmit` | 通过（exit 0，无输出） |
| 前端用例 | `node node_modules/vitest/vitest.mjs run` | **31 文件 / 296 例通过**（基线 30 / 284，+1 文件 +12 例） |
| 生产构建 | `node node_modules/vite/bin/vite.js build` | ✓ built in 7.36s |
| 硬编码颜色 | UI-GUIDELINES §15 的 grep | 0 命中（新增样式只用 `--da-*` token） |
| **真实浏览器几何/深色** | Chrome headless + `vite dev` + 临时假接口（harness 跑完已删，不入库），1280×800 | 页面溢出 **0**；弹窗 42/620/900 未超视口；「目标表」行溢出 `[0,0]`；折叠标题行 `[0,0]`；下拉宽 658px、弹出面板完整在视口内；VIEW 未出现在选项里；`--el-color-primary` 浅色 `#ad5508` / 深色 `#f0a04b` |
| **真实 MySQL→Doris E2E** | `DORIS_HOST=<测试 Doris> bash tests/e2e/run.sh`（隔离 MySQL 容器 + 真实 Doris 测试库） | **95 项断言全绿**（含新增 12 项表级映射）；结束复核 `dataark%` 库计数 0 |

> 本轮环境没有 pnpm（nvm 的 `nodejs` 软链指向 14，`pnpm` 不在 PATH），
> 所以用 nvm 的 **node v22.22.2** 直接执行仓库 `node_modules` 里的同一套二进制
> （vue-tsc / vitest / vite），跑的是同一份配置与同一批用例。

**浏览器自检量出来的一个真缺陷（已修）**：改名让目标表名可能比源表名更长，
第二条（长源表名 + 长目标表名）的折叠标题行横向溢出 **35px**。已给两个表名加
`min-width:0 + overflow:hidden + text-overflow:ellipsis`（`flex: 0 1 auto`）并补 `title`，
复测 `[0,0]`。这是"只跑 jsdom 用例永远发现不了"的那类问题——296 例全绿，布局仍会被长名字撑破。

**真实 E2E 的增量证据（不是重复计数）**：这一轮把「界面产出的配置」第一次送进真实 Doris。
12 项断言里最硬的两条是反证——Doris 里**没有**同名 `t_busiform` 表（说明数据真写进改名表），
以及核对按 `route.sinkTable` 找到 `t_order_master` 并 0 差异（若错用源表名会直接查不到表）。
脚本自建 `dataark_e2e` 库、跑完 DROP 并复核 `dataark%` 计数为 0，未触碰任何既有库。

**仍未验证（不得写成结论）**

- ~~改名表上的实时 CDC 未端到端验证~~ → **已由同日续的「CDC 改名端到端验证」闭环**
  （真实 Flink 1.20.1 + CDC 3.7，19 项断言，见上一条）。
- 浏览器自检用的是 dev server + 假接口，**不是生产镜像**；生产镜像的样式注入顺序由
  ADR-0059 的证据覆盖，本轮未在镜像里复跑。

**仍然不做**（都已写进 ADR-0060 与 API.md）：多源合并到同一张目标表（属 ETL，引擎会以
`route.sink-table 重复` 拒绝）；自动建表（目标表要预先在 Doris 建好）。

### 2026-12-10 界面规范沉淀：把本次升级的约定写成可执行标准

上一轮完成了视觉升级并留下 ADR，但**约定只存在于 ADR（决策）与 base.css（实现）里**，
没写成"下次改界面照着做"的清单。本轮补上，并纠正两处不该留在仓库里的内容。

| 项 | 内容 |
|---|---|
| 新增 | [docs/UI-GUIDELINES.md](UI-GUIDELINES.md)：设计语言、文件边界、token 铁律、EP 双类覆盖、布局原语表、四种页面骨架、组件六态、密度与表格、图表、深色与可达性、动效、品牌资产、**反模式清单**、新增页检查清单、提交前门禁 |
| 新增 | 本文档 §2.10「前端界面纪律」：规定何时必须读规范 + 四条红线 + 界面改动的提交门禁 |
| 新增 | [AGENTS.md](../AGENTS.md) 增加「界面改动先读规范，再动代码」铁律，并列入相关文档 |
| 更新 | `README.md` 文档索引、`docs/ARCHITECTURE.md` 样式体系行，均指向规范文件 |
| 纠正 | **删除"左侧竖向导航"建议**：那是初版 ADR 里误写的方案讨论，与产品方向无关。已在 ADR-0059「决策五」明确写为"顶栏五项就是目标形态，不需要改成侧边栏" |
| 清理 | 删掉 `base.css` 里未被引用的 `.da-enter` 与其 `da-fade-up` 动画（死代码，页面切换用的是 App.vue 的 `page-enter-active`） |

**反模式清单是本轮最有价值的部分**，五条都来自实际踩坑（不是理论）：卡片内表格负边距导致被裁切、
`preserveAspectRatio="none"` 把圆点拉成椭圆、两个 dev server 共用 `.vite` 缓存导致白屏、
假接口截图带私网 IP、token 改名静默失效。以后再遇到同类写法，先查这张表。

**顺带修掉的自我矛盾**：写规范时按「覆盖 EP 一律双类」这条去 grep，发现 `base.css` 自己还有
20 余处单类覆盖（`.el-dialog__header`、`.el-input__wrapper`、`.el-alert .el-alert__title` 之外的那些），
正是反模式 A1 描述的写法。已全部升为双类（`X.X` 或「父类 + 子类」，优先级 ≥ 0,2,0），
并用真实浏览器计算样式确认生效：

```
弹窗  radius 12px / 边框 rgb(229,224,215) / header padding 16px 24px + 下边线
      body overflow auto / max-height 875px（卡在视口内）
输入框 radius 8px / box-shadow「0 0 0 1px inset」发丝线
主色  浅色 #ad5508、深色 #f0a04b；导航 5 项；横向溢出 0
```

**验证**：文档内所有命令与类名均对照代码核过——`base.css` 现有类清单、token 前缀、
`pnpm` 门禁命令、`tests/ci/check-repo-completeness.sh` 路径全部存在；
`pnpm typecheck` 通过，`pnpm test` 30 文件 284 例通过，`pnpm build` 通过（删除死代码 + 优先级改造后回归）。


### 2026-12-10 产品级视觉升级：建立「石墨 · 暖白 · 琥珀」设计体系（前端全局）

**本轮目标**：不动业务逻辑、路由、权限、接口与数据结构，把界面从「逐页长出来的样式」
收敛成一套有品牌辨识度的视觉语言，并覆盖**全部现有页面**。设计决策与取舍见
[ADR-0059](ADR/ADR-0059-visual-design-system.md)。

**为什么做**：图标早就设计好了（石墨 + 琥珀），但界面一处都没用上——顶栏是一个
写着「DA」的蓝色方块，`index.html` 的 favicon 是 `data:,`（等于空），主色是与
任何后台模板都撞车的蓝 `#2f6bd8`。同时页头、卡片头、空态、键值列表各页各写一套，
同一语义在不同页面颜色不同；深色模式下 EP 自带的 `#409eff` 又让品牌变成两套颜色。

| # | 改动 | 位置 |
|---|---|---|
| ① | 设计 token：暖白纸面 `#F5F3EF`、石墨 `#24282E`、琥珀（图形 `#E7801A` / 文字 `#AD5508`）、间距/字号/圆角/阴影/动效 | `styles/base.css` §1 |
| ② | EP 变量整体映射到 token（含暗色块，**显式覆盖 `--el-color-primary`** 以消除 EP 蓝色） | §2 |
| ③ | 布局原语：`.da-page-head`/`.da-eyebrow`/`.da-panel`/`.da-toolbar`/`.da-metric`/`.da-empty`/`.da-kv`/`.da-chip`/`.da-dot` | §4 |
| ④ | EP 组件皮肤统一（按钮/输入/表格/卡片/弹窗/抽屉/页签/标签/分页/提示/下拉/进度…），一律双类选择器压过后注入的 EP 样式 | §5 |
| ⑤ | 品牌资产：图标裁切 + 暖白托盘（顶栏/登录页/SSO 落地页）+ favicon（32/64/ico/apple-touch）+ `theme-color` | `public/brand/`、`index.html` |
| ⑥ | 应用外壳：品牌 + 五项导航（下划线激活态）+ 用户区头像 + 页脚版本 + 页面切换过渡 | `App.vue` |
| ⑦ | 全站页面与弹窗改用原语与 token（总览/任务/任务详情/数据源/浏览/迁移/运维五页/引擎配置/登录/SSO） | 见下「改动文件」 |

**主色为什么不直接用图标的琥珀**：`#E7801A` 对白底只有 **2.8:1**，承载文字会不可读。
因此拆成两个角色——图形色（指示条/状态点/图表，2.8:1 足够）与文字色（`#AD5508`，**5.15:1** 过 AA）。
正文与操作文字一律石墨/墨色，琥珀只占一屏不到 2% 面积。

**验证（本轮实跑）**

| 门禁 | 命令 | 结果 |
|---|---|---|
| 前端类型检查 | `cd frontend && pnpm typecheck` | 通过（无输出，exit 0） |
| 前端单元测试 | `cd frontend && pnpm test` | **30 文件 / 284 例通过**（与升级前基线逐例一致，无新增失败） |
| 前端生产构建 | `cd frontend && pnpm build` | ✓ built in 7.78s |
| 真实浏览器几何体检 | ego-browser + 临时假接口（见 `docs/ui-upgrade/README.md`） | 12 个路由在 2048×994 与 1280×800 下**横向溢出 0**、无越界元素；5 个弹窗高度均 ≤ 视口且仅 body 滚动 |
| 深色主题 | 同上 | `--el-color-primary` = `#f0a04b`（未回落到 EP 蓝）、`--da-surface` = `#1a1d22` |
| 硬编码颜色扫描 | `grep -rn "#[0-9a-fA-F]\{3,8\}" --include=*.vue` | 除 token 定义处外**零命中** |
| **生产前端镜像** | `docker build -f deploy/docker/web/Dockerfile -t dataark/dataark-web:verify-ui .` | 构建成功（容器内 pnpm install + build + nginx 1.27.5） |
| **生产环境浏览器复核** | 上述镜像 + 真实后端 + 真实 MySQL，ego-browser | 12 路由无溢出；真实登录/数据源/元数据/任务/审计/数据浏览全部正常 |

对比截图（8 组前后 + 4 张深色/弹窗）见 [`docs/ui-upgrade/`](ui-upgrade/README.md)。

#### 2026-12-10（同日续）生产镜像 + 真实后端复核：A 级证据

第一轮证据只有 `vite dev` + 假接口，最该担心的两件事都没验：**打包产物里的样式注入顺序**、
**真实数据链路**。用户启动 Docker Desktop 后补做，结论如下（环境与逐条结果见
[`docs/ui-upgrade/README.md`](ui-upgrade/README.md) 的 A 级一节）。

| 项 | 做法 | 结果 |
|---|---|---|
| 生产前端镜像 | 走仓库真实 Dockerfile（容器内 `pnpm install --frozen-lockfile` + `pnpm build` → nginx 1.27.5） | 构建成功；`/api` 同源反代到后端；**缺失 chunk 返回真 404**（不是 200+HTML）；深链 `/ops/recovery` 200 |
| 生产后端 | `eclipse-temurin:21-jre` + **同一个 `dataark-server.jar`**（后端本轮零改动） | 启动 9.2s，迁移 V023→V034，`/health` = 0.3.0 / Java 21.0.13.1 |
| 登录鉴权 | 真实 BCrypt + 服务端会话 | 未登录被守卫带到登录页；真实密码登录成功（64 字符 token），页脚 `v0.3.0` |
| 数据源加密与探测 | 真实 MySQL 8.0.46（容器） | 建源 201 且密文入库；探测 `TCP→JDBC→CDC 权限→binlog 配置` 四级全 PASS，落库 `UP / jdbc:OK, cdc:OK` |
| 元数据 | 真实库读取 | 2 表；`t_order` 6 列 + `PRIMARY/idx_order_no` |
| 失败态 | Doris 指向不存在的主机 | 自动探测后 `status=DOWN`、能力 `NOT_TESTED`（**真实失败态**，不是造的） |
| 业务写入 | 建任务（5 列映射） | 201，`currentVersion=1`；任务详情/列表用真实数据渲染 |
| 数据浏览 | 真实 SELECT | 「数据」页签 5 行落表，审计 `table=t_order,rows=5,truncated=false`；「结构」页签 6 列 + 2 索引 |
| 审计 | 真实动作 | 7 条：登录成功（`a***n` 脱敏）、DATASOURCE_CREATE×2、DATASOURCE_TEST、TASK_CREATE、DATASOURCE_QUERY×3 |
| 布局/深色 | 生产镜像，2048×994 与 1280×800 | 12 个路由横向溢出 0、无越界；深色主色 `#f0a04b`；任务编辑弹窗 817px ≤ 视口 982px |

**一个容易误判的点（已核实）**：数据浏览「结构」页签在生产里没有 DDL 输出，
看起来像前端漏渲染。查接口：MySQL 场景 `/schema` 的返回**本来就没有 `ddl` 字段**
（该字段是 Doris 专属），前端条件渲染正确，不是缺陷。

**仍未验证（不得写成结论）**

- **没有 Doris 实例**：只验证了 Doris 侧的失败态。**真实同步 / 补数 / 核对 / 多余键修复的落数链路没跑**。
- **没有 Flink**：容量、checkpoint、吞吐趋势在生产复核里都是真实空态（这本身有效），
  但「有数据时的图表」只有假接口证据。
- 未覆盖 Firefox/Safari、系统缩放 125%、真实触控板滚动。

**刻意没动的两件事**

1. **导航结构不变**：仍是五项一级顶栏（运行总览 / 同步任务 / 数据源 / Kettle 迁移 / 运维中心），
   位置与顺序都不变，只改样式。顶栏五项就是目标形态，**不需要改成侧边栏**
   （初版 ADR 里的「左侧竖向导航」是误写的方案讨论，已删除）。
2. **交互语义零改动**：`data-test`、按钮文案、二次确认、破坏性操作的原因必填等
   全部保持原样；组件用例零改动即通过，是本轮"只动表现层"的直接证据。

**顺带修掉的一个真缺陷**：`HealthPanel` 的类型里没有 `commit` / `buildTime`，
而后端 `/health` 早已返回这两个字段（0.2.10 的「构建可追溯性」）——
运维页因此看不到「这台机器装的是哪个包」。已补可选字段并在有值时显示，
老后端不返回时整行省略（不渲染 `undefined`）。

**改动文件**：`styles/base.css`、`App.vue`、`index.html`、`public/brand/*`（新增）、
`views/` 11 个页面、`components/` 17 个组件、`types/health.ts`；
新增 `docs/ADR/ADR-0059-visual-design-system.md`、`docs/ui-upgrade/*`。

### 2026-12-09 修：升级后点菜单报 "Failed to fetch dynamically imported module"（0.3.0 现场问题）

**现场现象**：0.3.0 装上后点「运维中心」不跳转，控制台报
`Failed to fetch dynamically imported module: .../OpsEnvironmentView-3LjiGdNh.js`。

**取证**：该 hash 是 **0.2.9 镜像**里的 chunk 名（`docker run ... dataark-web:0.2.9` 可复现），
而 0.3.0 镜像里是 `OpsEnvironmentView-DoauS8f-.js`。所以浏览器执行的是**升级前的 index.html**，
它引用的旧 chunk 在新镜像里已不存在。

**两个叠加的缺陷**（都在 web 镜像的 nginx 配置里）：

1. **`index.html` 没有缓存控制**：只有 `/assets/` 设了长缓存，`/` 什么都没设。
   没有 `Cache-Control` 时浏览器按启发式规则直接复用缓存、不回来问，
   升级后就一直拿旧页面；而它引用的 chunk 已经没了。
2. **缺失的静态文件被 SPA 回落成 `index.html`**：`try_files $uri $uri/ /index.html` 让
   `/assets/xxx.js` 返回 200 + HTML，浏览器报的是 MIME 不符（"Failed to fetch ..."），
   看起来像前端 bug，实际是"这个 chunk 在本次构建里不存在"——排障方向会被带偏。

**修复**（`deploy/docker/web/nginx.conf`）：
- `location = /index.html` → `Cache-Control: no-store, must-revalidate`
- `location /assets/` → `try_files $uri =404`（缺失就真 404）
- 顺带去掉 `/assets/` 里重复的 `expires`（会和 `add_header` 一起发出两个 Cache-Control）
- 注释里写明 nginx 的坑：**子 location 只要写了 `add_header`，父级 server 块的就不再继承**，
  所以三条安全头在每个 location 都重复了一遍

**实测**（用新镜像 + 占位 `dataark-server` 起容器，curl 验证）：
`/index.html` → `no-store, must-revalidate`；存在的 chunk → `public, max-age=2592000, immutable`
且只有一个 Cache-Control；**旧 chunk → 404（不再是 200+HTML）**；
深链接 `/ops/recovery` → 200 + `text/html` + `no-store`（刷新/直连仍可用）。

**注意**：即使换上带修复的镜像，**升级前已缓存旧页面的浏览器仍需硬刷新一次**——
`no-store` 只管以后。已写进 README-ONSITE 排障表与 RUNBOOK §10.13。

### 2026-12-09 打包 0.3.0 时发现的两处升级缺陷（已修）

准备 0.3.0 交付包时走查升级路径，发现两个会让"升级完却没升级"的问题——都不报错，
属于现场最难查的那类。

**1. `upgrade.sh` 不替换 `compose.yml`。** 它一直用**当前目录**的编排（`-f "$HERE/compose.yml"`），
只把 `.env` 的 tag 改成新版本。而 0.3.0 的两处关键改动都在编排里：平台补挂
`dataark-checkpoints:ro`（B1 实测证明不挂则从 checkpoint 恢复必然失败）、Flink 的
`externalized-checkpoint-retention` 与 `state.checkpoints.num-retained: 3`。
照原流程升级，B69 的 checkpoint 恢复在现场**依然不可用**，且没人会怀疑到升级脚本。
→ 现在换镜像前一刻替换并打印 diff，旧文件留 `compose.yml.upgrade-backup`，`--rollback` 一并还原；
替换动作放在"导入新镜像之后"，避免在"停作业"中止时留下"新编排 + 旧容器"。

**2. 升级不备份元数据库。** 升级会在启动时自动应用迁移（0.3.0 是 V031/V032），
而脚本此前只备份 `.env`。迁移不可逆，出问题就只有运气。
→ 现在 ② 之后先 `compose stop dataark-server` 再 tar 整个 `dataark-data` 卷
（停容器是为了拿到一致的 SQLite 快照，直接 tar 带 WAL 的活库可能拷到写了一半的页），
备份落在包目录 `dataark-meta-pre-<版本>-<时间戳>.tar.gz`；失败不中止但会打印容器真实报错。

**顺带修掉的文档坑**：README/DEPLOY 里那条"元数据库备份"命令用 `alpine` 镜像——现场离线，
包里根本没有 alpine，会卡在 `docker pull`。已改成用平台自己的镜像，并写明"先停容器"的理由。

**打包证据**：`build-bundle.sh --tag 0.3.0` → `dist-bundle/dataark-offline-0.3.0-amd64.tar`，
864 MB，含 server/web/server-cdc 三个镜像（amd64 架构自检通过），MANIFEST 记录版本与提交。
**注意**：第一次打包时工作区在构建过程中被改动，MANIFEST 的 commit 与包内脚本实际内容不一致
（d628d3c vs c473fb9）——这正是"看着像发版包、其实夹着本地改动"的陷阱，已作废重打，
最终包的 MANIFEST 提交与 `git rev-parse HEAD` 一致。

### 2026-12-09 进度盘点：B69 闭环，路线图重排（发版验证提到最前）

按现状重读一遍文档与仓库，修掉三处过期表述，并把路线图按**现在真正缺的东西**重排。

**修掉的过期表述**：

1. §3.1「作业恢复」行还写着「A1+A2+A3 已交付，checkpoint 优先未实测」——B1/B2 已于 12-08 完成；
2. §5.1 仍把 **B69-B1（`external_path` 是否非空）** 列为未验证——已实测闭环（非空，
   且发现真正的坑是平台要挂 checkpoints 卷），该行已删除；
3. §6 路线图的 P2 行列着 B13/B15/B17/B19/B26/B28/B30–B36 等编号，核对台账后确认
   **这些条目已关闭或根本不存在**，继续列着会让人以为还有一堆历史债。

**新增的诚实缺口**（写进 §5.1）：**B69 全链路没在真实 CDC 作业上跑过**。B1 的手工实测用的是
Flink 自带示例作业，平台的「创建计划 → 启动 → 恢复」只有单元与 API 测试覆盖；
这是 B69 从"能用"到"敢用"之间唯一还缺的一步。

**路线图重排的结论**：把「0.3.0 打包与发版验证」提到 P0。理由是本轮改了部署（平台挂
`dataark-checkpoints:ro`、retention、`num-retained`），这些**只有装到真机上才能证明生效**；
而代码线 0.3.0 至今没有打过任何交付包（最后一次实际交付是 0.2.9，2026-12-04）。

**本轮门禁实测（2026-12-09 08:57）**：`mvn clean verify` → **699 例全绿**
（server 612 / engine 52 / migrator 35），与文档记录一致。
CI 状态本次未能确认（本机无 `gh` CLI），只知推送已触发。

### 2026-12-08 B2：恢复源失效自动降级（B69 收口）

B1 的实测留下一个坑：平台记录的 `external_path` 可能已被新 checkpoint 顶掉并删除，
这时提交会失败。B2 把它变成一条有顺序的降级，而不是一个 `FAILED`。

| 步骤 | 动作 |
|---|---|
| 1 | 提交**前**预检 `file://` 恢复源（目录 + `_metadata`，复用 `SavepointPaths.preflight`） |
| 2 | 失效且来源是 checkpoint → 自动改用**同版本保存点**重试，明细 `source` 改写为 `SAVEPOINT` |
| 3 | 保存点也没有/也失效 → `NEED_DECISION`（**不提交**，全量重扫要人确认） |
| 4 | 分布式路径 → 预检 `checked=false`，放行交给 Flink（不凭"看不到"否决） |
| 5 | 兜底：提交后仍报状态文件不存在 → `NEED_DECISION` 而非 `FAILED` |

**为什么用预检而不是匹配报错文案**：CLI 失败时平台只拿得到 `tail(output)` 的片段，
靠 "Cannot find checkpoint" 这种英文字符串做判定，换个 Flink 版本或话术就会失效。
平台现在挂了两个卷，能直接查文件——确定性判定优于文本匹配。文案匹配只保留为兜底网。

**证据**：新增 5 例（`RecoveryJobApiTest` 14 例）：失效→退保存点且 `source` 真的被改写、
都失效→`NEED_DECISION` 且 `engineClient.submit` **一次都没被调用**、两者同时失效直接决策、
保存点自己失效不再降级、本地有效路径（真建目录 + `_metadata`）不被误判。
`mvn clean verify` → **699 例全绿**。

**同时更新的文档**：ADR-0057 增加「降级实现」一节（含每步依据）；API.md §10.13.4 说明
`NEED_DECISION` 现在也覆盖"原恢复源已失效"；RUNBOOK §10.12 补一句"平台会自动兜住状态文件没了"。

### 2026-12-08 B1 实测：`external_path` 非空，但 checkpoint 恢复需要平台挂卷（两条推断被推翻）

用**部署同款镜像**（`dataark/dataark-server:0.2.9-cdc`，内置 Flink 1.20.1）起 JM+TM，
按部署的 `FLINK_PROPERTIES` 配好，提交有状态示例作业后逐项测量。结论与原来的推断不一致，
按仓库铁律以实测为准，并回头改了部署。

| # | 测量 | 结果 |
|---|---|---|
| 1 | 原部署配置（**未开** retention）下的 `external_path` | **非空**：`file:/data/dataark/checkpoints/<jid>/chk-N` |
| 2 | `docker kill` JM 后重建（卷保留） | `/jobs/overview` 空（B69 症状），卷里 checkpoint 文件仍在 |
| 3 | 提交端**挂**卷时从 checkpoint 恢复 | 成功，`counts.restored=1` |
| 4 | 提交端**不挂**卷（原部署拓扑）时恢复 | **失败**：`FileNotFoundException: Cannot find checkpoint or savepoint file/directory` |
| 5 | 未开 retention 时优雅取消 | checkpoint 文件**被删** |
| 6 | 开 `RETAIN_ON_CANCELLATION` 后取消 | 文件保留 |
| 7 | `num-retained` 用 `flink run -D` 传 | **不生效**（22 个仍只留 1 个）；写进 `FLINK_PROPERTIES` 后保留 3 个 |

**两条被推翻的推断**（都写进了 ADR，避免以后照着错的做设计）：

1. 不是「retention 关了就没有 `external_path`」——只要 checkpoint 落到持久目录，它就有值；
   retention 管的是"取消后文件还在不在"。
2. 不是「路径由 JobManager 解析、客户端无所谓」——`file://` 在**提交端**就要能读到
   （CLI 要读 `_metadata`）。所以平台不挂 checkpoints 卷不是"预检误报"，而是**功能直接失败**。

**由此改的三处部署**：`dataark-server` 挂 `dataark-checkpoints:/data/dataark/checkpoints:ro`；
Flink 加 `externalized-checkpoint-retention: RETAIN_ON_CANCELLATION`；
Flink 加 `state.checkpoints.num-retained: 3`（配 3 是因为平台每 30 秒轮询一次 `external_path`，
与 checkpoint 间隔相同，只留 1 个时记录的路径可能已被顶掉）。外部 Flink 集群由
`DATAARK_ENGINE_CLIENT_OPTIONS` 带 retention（`-D` 方式已实测有效），`num-retained` 需集群侧配。

**证据**：`docker compose config` 渲染确认平台侧 `read_only: true`、JM 侧读写；
`bash -n` 两个部署脚本通过。测试集群（容器/网络/卷）已全部清理。

**仍未验证**：全量重扫的真实代价（只有 5M 行约 65 秒）；保存点在"不挂卷"时是否同样失败；
路径失效的自动降级（B2 未做——记录路径被顶掉时当前记 `FAILED`，不会降级为「需人工决定」）。

### 2026-12-08 B69-A3：前端「作业恢复」面板（A1+A2+A3 收官）

把接口能力变成运维能用的界面：`运维中心 → 作业恢复`（第 4 个页签）。

| 文件 | 内容 |
|---|---|
| `views/OpsRecoveryView.vue` | 候选表（任务/丢失时间/版本差异/恢复源/说明）+ 会话区（状态摘要、进度、明细、操作） |
| `components/RecoveryConfirmDialog.vue` | 「确认全量重扫」弹窗：代价说明 + **原因必填**（与 `ExtraKeyRepairDialog` 同一取舍，单独成组件） |
| `api/recovery.ts`、`types/recovery.ts` | 6 个接口 + 状态/恢复源标签映射 |
| `router/index.ts`、`components/OpsTabs.vue` | 路由 `/ops/recovery` 与页签（放在运维中心，不塞顶栏） |

**界面守的三条**（都是防"误点造成更大问题"）：

1. 创建按钮文案就是「创建恢复计划（不提交作业）」，并在二次确认里再强调一次；
2. 启动/取消都二次确认且说明后果（启动=开始实时写；取消=已提交的不回滚）；
3. `NEED_DECISION` 不给"顺手点一下"的机会——必须开弹窗、看到"重读整张表、期间数据滞后"、写原因。

**证据**：`frontend/tests/ops-recovery.spec.ts` 9 例全过（核心断言是「创建只调 `createJob`、绝不调
`startJob`」）；前端 **27 文件 / 267 例**通过，`pnpm typecheck`、`pnpm build` 通过；
新页面被拆成独立懒加载 chunk（`OpsRecoveryView-*.js`），不拖慢首屏。

**两个实测发现**（都不是从文档推的）：`data-test` 会被 Element Plus 透传到内部 `<textarea>`
（选择器得写 `textarea[data-test=...]`，否则找不到）；`el-dialog` 不设 `append-to-body` 时
**就地渲染**，而仓库里既有那个修复弹窗是 teleport 到 body 的——取元素的写法不能照抄。

**仍未做**：B1（实测 `external_path` 是否非空）。也就是说「checkpoint 优先」这一级目前**没有被验证过
真的可用**，界面会在有 checkpoint 时显示为恢复源，但能否真接上要等实测。

### 2026-12-09 统一登录（SSO）+ 用户管理（B70/B71）：P0+P0b 交付

外部身份源（znws）的「外部系统接入」测的是**私有票据协议**：点入口 → 铸一次性 ticket →
浏览器 302 到本系统 → 本系统**后端**持 PSK 向身份源验票换 identity。分析与通用性评估见
[SSO-INTEGRATION-PLAN.md](SSO-INTEGRATION-PLAN.md)，实施清单见 [SSO-P0-TASKS.md](SSO-P0-TASKS.md)，
决策见 [ADR-0058](ADR/ADR-0058-sso-ticket-integration.md)。

**为什么没有照抄上游参照实现**（它用的 Cookie + 302）：本系统明确「不读 Cookie」（ADR-0020），
token 走 Bearer + sessionStorage。硬抄会推翻既有鉴权验收并重开 CSRF 面，因此改成
**前端落地路由 + 换票接口**：`/sso/landing` 取 ticket → `POST /api/v1/auth/sso/exchange`
→ 拿到与密码登录**同构**的 token → 立刻把票据从地址栏抹掉。

**最关键的一处设计**：上游参照实现按用户名匹配本地账号并**沿用其角色**。而两个系统的用户名是
两套命名空间——身份源里只要有个叫 `admin` 的账号（离职遗留/外包测试号），点一下就成管理员。
本系统写操作面比"只有管理员能写"宽（`canWrite()` 覆盖绝大多数写接口，`POST /repairs/{id}/confirm`
会删生产数据且无 ADMIN 门），所以"只禁止绑定 ADMIN"挡错了一半。改为**显式放行白名单**：
`sync_user.sso_login_allowed`，未放行一律 403 `SSO_LOGIN_NOT_ALLOWED`；自动建号只能建 `VIEWER`。

**连带补上的前提功能（B71）**：实施前发现本平台**没有用户管理页面**
（`listUsers`/`createUser` 前端从未调用，后端只有列表与新建），而白名单必须有个地方勾。
因此同轮交付 `PATCH /users/{id}`、`POST /users/{id}/password`、用户管理页，以及
**「最后一个可用 ADMIN 不能被停用/降级」**护栏（409）——否则一次误操作会让系统再也没人能管理用户。

**证据（本次实跑）**：

| 门禁 | 命令 | 结果 |
|---|---|---|
| 后端全量 | `mvn -f backend/pom.xml -B clean verify` | BUILD SUCCESS，server **640** 例（基线 612 + 28） |
| 契约 | `-Dtest=OpenApiContractTest` | 双向零漂移（新增 3 个 path，公开接口带 `security: []`） |
| 前端 | `pnpm typecheck` + `pnpm test` + `pnpm build` | 通过；**29 文件 / 277 例**（基线 267 + 10） |
| 鉴权冒烟 | `bash tests/auth-smoke/run.sh` | **全部断言通过**（25 项基线 + 20 项 SSO 新增，真实进程 + 真实出站 HTTP） |

SSO 专项用例 21 例（`SsoApiTest` 15 / `SsoDisabledTest` 4 / `SsoNoProvisionApiTest` 2），
用 JDK 自带 `com.sun.net.httpserver` 起真 HTTP 假身份源，覆盖 200/401/500/超时/无限流/白名单/
停用/保留字/大小写/落地页归一/审计脱敏。

**四个实测发现**（都不是从文档推的）：

1. `@Autowired` 必须显式标注：`ZnwsTicketVerifier` 有两个构造器时 Spring 报
   "No default constructor found"（误导性文案，实际是"选不出构造器"）；
2. 限流器是单例 Bean，**测试方法之间共享状态**——不 `reset()` 会让后续用例莫名 429，
   测试变成顺序相关；同理审计表不按用例清理，断言会随执行顺序漂移；
3. **匿名票据失败不写审计**是对的（公开接口被人刷会灌满表），与 `AuthFilter` 不记录匿名 401 一致；
   账号侧失败可归属，必须写；
4. 上游超时必须用 `HttpRequest.timeout`（整请求），只设连接超时会「浏览器已超时、会话已签发、
   票据已被消费」——冒烟里专门断言了耗时 < 6 秒。

**未验证**（不得写成结论）：

- **U1** 身份源 claims 的完整字段：本地身份源仓库（`D:\workspace\zproject\znws`）**不含该功能实现**
  （只有反方向的 `POST /api/sso/ticket`，`git log -S "api/sso/verify"` 为空），代码只在部署实例上；
- **U4** 票据是否绑定目标系统；**U5** 票据 TTL 与单次性——均按保守假设（单次、短时）实现；
- **真实身份源的端到端免登未联调**：本轮全部证据来自假身份源 + 接口/冒烟测试。

#### 2026-12-09（同日续）真机联调：U1/U3/U5 闭环，核心安全断言实测通过

环境：身份源 `<idp-host>:19119`；DataArk `0.3.0` 以容器跑在同一测试服
（`18100` 后端 + `18102` 前端静态与 `/api` 同源反代，独立数据目录），
**未触碰该机原有 `0.2.x` 部署**（`18098/18099`）。测试工具留在 `tests/sso-live/`。

**真实 claims（U1 闭环）**：

```json
{"claims":{"username":"admin","email":"admin@nous.local",
           "display_name":"Admin","role":"admin","user_id":"usr_admin"}}
```

**三条实测发现**（都改变了结论，不是复述设计）：

1. **claims 里没有 `landing_path`**。参照实现与本文初版都假设它存在；实测**不下发**。
   所以落地页只能走 `default-landing-path` 兜底——那个兜底是**唯一路径**，不是"以防万一"。
   条目界面上的「落地页」（`/tagging/dashboard`）在 ticket 模式下不随 claims 传给对方系统。
2. **身份源下发 `role: "admin"`（小写），且 `username` 就叫 `admin`**，与本地管理员同名。
   这不是构造的测试数据，是真实撞名。本实现忽略 `role`、只认本地角色 + 白名单，
   于是这条链路的结果是**被拒绝**，而不是"IdP 的 admin 直接变成平台管理员"。
3. **`user_id` 存在**（`usr_admin`）⇒ P1 的「主体绑定」有依据可行，不必一直靠用户名。

**白名单闸门实测（核心安全断言）**：

| 步骤 | 实测结果 |
|---|---|
| 未放行点入口 | 403，页面「该账号未开通统一登录…」 |
| 审计 | `SSO_LOGIN_FAILED / reason=NOT_ALLOWED`，`actor=admin`（可归属，非 `system`/匿名） |
| 放行 | `PATCH /auth/users/{id}` → `SSO_LOGIN_ALLOWED_CHANGED from=false,to=true` |
| 放行后再点 | **直接进入运行总览**（未输密码） |
| 审计 | `SSO_LOGIN_SUCCESS / role=ADMIN,path=existing`；`last_login_at` 刷新；`source` 仍 `password` |
| 同一票据重放 | 401 `invalid or expired ticket` → 单次性成立 |
| 错 PSK | 401，与票据无效**同一文案**（不泄漏"密钥对不对"） |
| 空 body | 400 `ticket required` |

**自动建号（换身份源的普通账号 `zhangsan` 再走一遍）**：直接进入，本系统自动建出
`role=VIEWER / source=sso / sso_login_allowed=1`，审计 `path=provisioned`。
至此**四条账号路径全部在真机验证**：未放行→403、已放行→原角色（ADMIN）、
无账号→自动建只读、无账号且关闭建号→403（仅接口测试与冒烟覆盖）。

**联调后已清理**：删容器、停两个 python 进程、删 `/opt/sso-live`；三端口释放；
该机原有 4 个服务（含 `0.2.x` 的 dataark 与 Flink）**未受任何影响**（复核仍 `Up 7 days`）。

#### 2026-12-10 部署到现场实例（`18098`/`18099`）：0.2.0 → 0.3.0

现场反馈「znws 点入口只跳到登录页」。核实到**两个独立原因**，都不是代码缺陷：

1. **现场跑的是 0.2.0 旧构建**：`dataark-web:0.2.0` 的前端产物里**没有** `SsoLandingView` 分块，
   后端也没有 `/api/v1/auth/sso/exchange`（未带 token 请求返回 `UNAUTHORIZED` 而非业务码）。
   所以即使回调路径填对，也只能落到登录页。
2. **回调路径填成了 `/overview`**：`ticket` 落在受保护路由上，前端守卫按未登录处理，
   变成 `/login?redirect=/overview?ticket=...`，票据随之丢失。

**处置**：用「薄镜像」升级——以现有 `dataark-server:0.2.0-cdc`（内含 Temurin 21 jlink，已确认有
`java.net.http`）与 `dataark-web:0.2.0` 为基座，只 `COPY` 新 jar 与新 dist，打 `0.3.0-sso` tag；
`.env` 改 `DATAARK_TAG` / `DATAARK_SERVER_IMAGE` 两行；`compose.images.yml` 补 SSO 变量透传；
`docker compose up -d --no-build`（同项目名同数据卷）。

**升级结果（已验证）**：

| 检查 | 结果 |
|---|---|
| 版本 | `0.3.0`，两个容器均 `0.3.0-sso`，healthy |
| 迁移 | 启动时依次应用 `V031` / `V032` / `V033`（现场库原停在 V030） |
| 前端路由 | `GET /sso/landing` → `200 text/html` |
| 公开白名单 | `POST /auth/sso/exchange` 无 token → `401 SSO_TICKET_INVALID`（旧版是 `UNAUTHORIZED`），说明请求真的打到了身份源 |
| 数据保留 | `sync_datasource=3`、`sync_task=1`、`sync_audit_log=146`、`sync_user=1`（admin，`sso_login_allowed=0`） |
| 回滚 | 旧镜像 tag 均未覆盖；`.env.bak-<ts>` / `compose.images.yml.bak-<ts>` 已留 |

**新增的部署硬约束**（已写入 RUNBOOK §6.17.2.2 第 3 条）：`compose.images.yml` 的 `environment:`
是白名单式的，**`.env` 里写 `DATAARK_SSO_*` 不会自动进容器**，必须在 compose 里显式透传——
否则症状是"升级成功但功能未启用"，很容易误判成代码没生效。

#### 2026-12-10（同日续）P1：统一登录配置搬上界面（B72）

现场提的："配置项做成 UI 上可配置的"。于是把原先只走环境变量的 5 个开关搬到
「运维中心 → 统一登录」：启用、验票地址、共享密钥、自动建号、默认落地页。保存即生效，不重启。

**最关键的一处设计**：判定"界面与环境变量谁说了算"的判据是 `sso_setting.ui_saved_at`
（界面是否保存过），**不是**"值是否等于默认值"。后者的坑很具体：`enabled` 默认 `false`，
管理员在界面点关闭写入的也是 `false`，若按"非默认值才落库"就会把该行删掉，
于是回落环境变量又把功能打开——**界面上的"关闭"变成假开关**。这也正是 `engine_setting`
那条「只存与默认值不同的项」约定不能照搬的原因。

| 决定 | 理由 |
|---|---|
| 非稀疏单行（固定 id `sso`，`ON CONFLICT DO UPDATE`） | 稀疏存法分不清"没配"与"配成默认值"；并发保存也不会长出第二行 |
| PSK 加密入库，与数据源密码同一主密钥、**不同 AAD scope** | 复用主密钥但阻止两种用途的密文互换；AAD 拼法对数据源逐字节不变，**线上既有密文无需迁移** |
| 密钥只写不读 | 视图只回 `pskConfigured`；审计只记 `set/rotated/kept/cleared` |
| 配置每次读库、不做缓存 | SQLite 单行查询的代价，远小于"缓存失效写错"的代价（后者表现为"保存了但没生效"，极难查） |
| 限流参数不进界面 | 防护参数不是业务配置，放进界面容易被调成不安全的值 |
| 密文解不开时（换了主密钥）→ 视为未启用（503） | 不拿空密钥去请求身份源，否则"密钥不可用"会被伪装成"票据无效"，带偏排障 |

**验证（本次实跑）**：

| 门禁 | 结果 |
|---|---|
| `SsoSettingApiTest`（新增 9 例） | 全过。含两条★：**环境变量开着 + 界面关掉 → 换票确实 503**；**改密钥后不重启、下一次换票即用新值** |
| `SsoApiTest` / `SsoNoProvisionApiTest` / `SsoDisabledTest` | 22 例回归全过（验票客户端改成按调用传配置，不再持有启动期常量） |
| `OpenApiContractTest` | 双向零漂移（新增 `/v1/auth/sso/setting` GET+PUT） |
| 前端 `sso-settings.spec.ts`（新增 7 例） | 全过。含"留空保存不提交 psk"（否则等于把密钥清掉）、"密钥永不回显" |

**踩到的测试坑**：Element Plus 把 `data-test` 透传到内部 `<input>`，选择器要写
`input[data-test="..."]`，写成 `[data-test="..."] input` 会拿到空包装器（B69 时踩过同款）。

**仍未验证**：U4（票据是否绑定目标系统，需两条独立 PSK 条目交叉试验）、U5 的 TTL
（反方向代码为 60 秒，属代码依据，未在实例上测过期边界）。

**部署期踩到并修掉的两个环境问题**（写进 RUNBOOK，免得下次再查）：

1. 镜像以 `dataark`（uid/gid 10001）运行，宿主数据目录必须 `chown 10001:10001`，
   否则启动即 `Failed to initialize pool: opening db ... Permission denied`；
2. 该服务器**没有 JDK**，但已有 `dataark/dataark-server` 镜像内含 Temurin 21 JRE，
   因此直接用 `-v <新jar>:/app/dataark-server.jar:ro` 覆盖 jar 即可，无需在宿主机装 Java。

### 2026-12-08 B69-A2：恢复会话 + 后台单线程提交（能一键恢复了）

A1 只能"看得见"。这一轮把"点一次、系统逐个提交"补上，仍然坚持三条底线：
创建不提交、无恢复源不提交、提交走既有入口（不搞特权通道）。

| 改动 | 内容 |
|---|---|
| 迁移 V032 | `sync_recovery_job`（会话）+ `sync_recovery_item`（明细）；单会话约束用**常量表达式部分唯一索引** `((1)) WHERE status IN ('PENDING','RUNNING')`，库层面挡住并发创建 |
| 服务 | `create()` 只落计划；`start()` 抢启动权后交给**单线程**执行器；`execute()` 逐条走 `runService.submit(taskId, path)`；`cancel()` 把未执行置 SKIPPED；`confirmFullRestart()` 对 `NEED_DECISION` 执行全量重扫（**reason 必填**） |
| 两条安全闸门 | 执行前**重校版本**（计划后被编辑 → SKIPPED，不拿旧恢复源套新映射）；**补数守卫**（`hasPendingRecovery` → 409，决策 5） |
| 重启收敛 | `RecoveryStartup` 把遗留 `RUNNING` 收成 `INTERRUPTED`；不收敛的话「单会话」约束会把人卡死 |
| 接口/契约 | 6 个端点 + `API.md §10.13.1–10.13.3`；契约 6 条 recovery 路径全覆盖 |

**证据**：新增 9 例（`RecoveryJobApiTest`）——「创建后 `engineClient.submit` 一次都没被调用」、
按计划路径提交（`-s` 参数被 ArgumentCaptor 断言）、无恢复源停在 NEED_DECISION 且不提交、
全量重扫必须带 reason 且不带 `-s`、第二个会话 409、取消后不提交、
计划后版本变化 → SKIPPED、等待恢复时建补数 409、重启收敛后可再次启动。
`mvn clean verify` → **694 例全绿**（server 607 / engine 52 / migrator 35）。

**一处写用例时又踩到的口径问题**：接口配置了 Jackson `non_null`，`runAfter` 为 null 时
**字段直接不出现**，不是 `null`。断言改成"字段不存在"才对——这类"看起来是 null 其实是缺字段"
的判断错误，在真实调用方（尤其是强类型客户端）身上同样会出现，值得记一笔。

**当时的边界**（A3 与 B1/B2 已于同日完成，见上面两条记录）：接口层面已可完成「创建 → 启动 →
看进度 → 按需确认全量重扫」，但没有界面，所以按 ADR 说的"人工一键"当时是"人工一次接口调用"。

### 2026-12-08 B69-A1：把「作业被 Flink 弄丢」落成结构化事实 + 候选查询接口

按 ADR-0057 开工的第一块。目标很窄：**先能看清有哪些、各自能怎么恢复**，一行作业都不提交。

| 改动 | 内容 |
|---|---|
| 迁移 V031 | 新表 `sync_run_lost(run_id PK, task_id, from_status, lost_at)`；独立表而非给 `sync_task_run` 加列，理由与 V023/V026 一致（不动 RunRecord 的 13 处构造点） |
| 标记 | 两处 LOST 产生点都写：巡检 404 → `RUNNING`；停止时作业已不存在 → `STOPPING`。`INSERT OR IGNORE` 幂等，重复巡检不覆盖首次时刻 |
| 查询 | `RunLostRepository#findRecoverable()` 一条 SQL 取全字段；五个过滤条件分别挡住「主动停止」「切换中」「旧丢失重复出现」「已有活跃 run」 |
| 恢复源 | 纯函数 `chooseSource()`：checkpoint → 同版本保存点 → NONE；NONE 时 `NEED_DECISION`，**平台不替人决定全量重扫** |
| 接口 | `GET /api/v1/recovery/candidates`（只读）；契约 + `API.md §10.13` 同步 |

**两处被测试/门禁抓到的真问题**（都是"改对了才敢发"的收获）：

1. 保存点匹配初版用的是**丢失 run 的 `task_version`**，而恢复实际按 `current_version` 提交。
   任务在丢失后被编辑过时，会拿到旧版本保存点按新映射恢复——被 `usesSavepointOnlyForSameVersion` 断言抓到，
   已改为对齐 `sync_task.current_version`。
2. 迁移指纹用例（`SchemaMigratorTest` 断言「数量 30 / 版本 030」）在全量 verify 里红了——
   这正是它存在的意义（防「迁移没打进包」），已同步为 31 / 031 并补了 `sync_run_lost` 的存在性断言。

**证据**：新增 14 例（`RecoverySourceChoiceTest` 6 + `RecoveryCandidateApiTest` 8）；
`mvn clean verify` → 685 例全绿（server 598 / engine 52 / migrator 35）；
契约测试做了负向验证（临时删 path → 精确报错，恢复后转绿）。

**未做**：A2（恢复会话 + 后台单线程提交 + 审计）、A3（前端面板）、B1（实测 `external_path` 是否非空）。
所以现在的能力是「**看得见，但还不能一键恢复**」——不要把它说成"已支持批量恢复"。

### 2026-12-08 定方案：JM 重建后的作业恢复（ADR-0057 + 台账 B69，未实施）

JM 重建后作业不回、只能逐个手工重提，这一轮只**定方案、不写代码**。三条业务决策已确认：

| 决策 | 结论 | 理由 |
|---|---|---|
| 自动化程度 | **人工一键**，不做自动自愈 | 源库权限回收、目标表被删这类不可自愈的失败，在自动模式下会变成每 30 秒一轮的重启风暴，把根因埋掉 |
| 无 checkpoint / 保存点 | **只报告，等人决定** | 全量重扫是几小时级、且期间数据滞后的决定，不该由系统替人做；界面必须同时摆出两条路的代价 |
| Flink HA | **本轮不上** | 单机 Docker 多一个 ZK 组件不划算；且 HA 覆盖不了「JM 被重建 + 卷被清」「HA 未配好」「作业被外部取消」 |

方案要点（详见 ADR）：三级恢复源 `external_path` → 同版本保存点 → 只报告；候选判定落库
（`sync_run_lost.from_status`，不靠文案）；排除主动停止与切换中的 run；恢复走既有 `launchInternal`
（准入/排队/审计一个都不跳过）；恢复期间禁建补数。

写方案前核过的既有事实（决定可行性，也避免重复造轮子）：提交路径**已支持** `-s` 保存点；
`sync_task_savepoint` 有登记表；**`sync_run_checkpoint.external_path` 已经在落库**；准入/排队/唯一活跃 run 都现成。
也就是说缺的只是「入口 + 恢复源策略 + 批量执行与幂等」。

**未验证（实施前必须补）**：`external_path` 在未开 externalized retention 时是否为空；
`-t remote` 下 checkpoint 路径由 JM 解析（推断）；上亿行表全量重扫的真实代价。

预计 4 天：A1 标记+候选 → A2 会话/执行/审计/接口 → A3 前端 → B1 实测 checkpoint → B2 三级降级。

### 2026-12-08 修复 B68：非 MoW / 轻量删除的表，删除行数不再写 0

上午在同一台 Doris 3.1.4 上实测到：`DELETE` 明明删掉了行，`affected rows` 却是 0。
两种表都会这样——**非 MoW**，以及 **MoW + `enable_mow_light_delete=true`**（后者是这次修复时补测出来的，
最初的台账只写了非 MoW）。平台正好拿这个返回值统计「修复删了几行」，于是审计里会写「删了 0 行」。

这一轮不是加个提示了事，而是把数字变成真的。完整台账（现象/影响/修复/证据/未做）见
[附录 A · B68](DEVELOPMENT-PROGRESS.md)，这里只记结论：

| 改动 | 要点 |
|---|---|
| `DorisKeyModel` | 新增 `mergeOnWrite` / `mowLightDelete`；`null` = 未知，**不退化成 false**；`deleteAffectedRowsReliable()` 只在「明确 MoW 且未开 light delete」时为真 |
| `DorisDefinitionParser` | 从 `SHOW CREATE TABLE` 的 PROPERTIES 解析这两个布尔值（实测 3.1.4 连默认值都会显式写出） |
| `JdbcDorisRowDeleter` | 每次修复做**一次** `SHOW CREATE TABLE` 判口径；不可信则「先计数再删」，计数与删除共用 `buildWhere`；DDL 读不到也走计数；`buildWhere` 增加「键列/键值为空即拒绝」 |
| `SchemaCompatibility` | 新增 WARN `SINK_DELETE_COUNT_UNRELIABLE`（不阻断同步，但让人看见） |
| 前端 | `DorisKeyModel` 类型补两个可选字段，语义与后端一致 |

**真实实例证据**（临时用例，跑完删除，不入库）：非 MoW 表删 4 行 → 平台返回 **4**（修复前 0），剩余 `1,6`；
light delete 表同样 4；MoW 普通表仍走影响行数（删 2 返 2）；删不存在的键返回 0。日志逐块可见
`匹配 2 行 / Doris 自报 0 行`。

```
后端：mvn -f backend/pom.xml -B clean verify → BUILD SUCCESS，584 / 52 / 35（合计 671），0 失败
      （新增 9 例：解析器 +2、删除器 +4、体检 +3）
前端：pnpm typecheck / test → exit 0 / 26 文件 258 例（类型只加了两个可选字段，行为未变）
```

> 口径：**已验证**的是「删除行数在三类表上都与实际删除数一致」；
> **仍未验证**的是「删除与实时写入并发时的相互影响」——那属 AF15 的另一半，仍挂在台账里。

### 2026-12-08 构建可追溯性 + 容器日志上限 + 真实 Doris 删除实测（AF15 部分闭环）

本轮三件事：把「现场到底装的是哪个包」变成接口能回答的事实；给容器日志加硬上限；
用真实 Doris 3.1.4 把「多余键修复的 DELETE 到底行不行」实测一遍。

#### 1) 版本可追溯：版本/提交/构建时间三件套

**问题（有证据）**：`backend/pom.xml` 是 `0.2.0`、`frontend/package.json` 是 `0.2.0`、
镜像 `LABEL` 写死 `0.2.0`，而交付包是 `0.2.9`——`0.2.9` 只存在于 `--tag` 参数里。
`/api/v1/health` 的 `version` 取 `@project.version@`，于是现场跑着 0.2.9 的包却自称 0.2.0，
既分不清 0.2.0 与 0.2.9，也对不上任何 commit。

| 改动 | 位置 | 说明 |
|---|---|---|
| Maven 版本 | `backend/pom.xml` + 3 个子模块 `<parent>` | `0.2.0` → `0.3.0`（0.2.9 已发出，内容已变，不再复用该标签） |
| 新增构建属性 | `backend/pom.xml` `<properties>` | `dataark.build.version`（默认 `${project.version}`）、`.commit`、`.time`（后两者默认 **unknown**，不伪造） |
| 资源过滤 | `application.yml` | 三个字段分别过滤，不再用 `@project.version@` 冒充发布标签 |
| 健康接口 | `HealthStatus` / `HealthService` | 新增 `commit`、`buildTime`；启动时打一行「构建标识：…」，容器日志里就能看到 |
| 镜像 label | 三份 Dockerfile | `ARG VERSION/COMMIT/BUILD_TIME` → OCI `version`/`revision`/`created` + `com.dataark.build.*`；`VERSION=dev` 表示未注入，**不覆盖 Maven 版本**（本地直构不假装是发布包） |
| 打包入口 | `deploy/onsite/build-bundle.sh` | `git rev-parse --short HEAD`（工作区不干净时 `+dirty`）+ UTC 构建时间，三处 `--build-arg` 同源注入；`MANIFEST.txt` 增「代码提交」一行 |
| 默认 tag 对齐 | build-bundle / cross-net / compose / install.sh / loop-stack | 全部 `0.2.0` → `0.3.0`（此前默认值与代码版本脱节，容易打出「标签旧、内容新」的包） |

判读口径（写进 `docs/RUNBOOK.md §10.11.2`）：`commit=unknown` = 不是打包脚本产的，不算可复现产物；
带 `+dirty` = 构建时工作区有未提交改动。

#### 2) 容器日志上限

**问题（有证据）**：三份 compose 与 onsite 脚本里**没有任何 `logging:` 配置**，
`RUNBOOK` 也没有相关章节。Docker 默认 `json-file` 驱动不轮转，现场长期运行 + 30 秒巡检会写满根分区，
表现为「数据库写入失败 / 进程被杀」，且没有任何前置告警。

改动：`compose.images.yml`（server / jobmanager / taskmanager / web）、`compose.dev.yml`（server / web）、
`compose.loop.yml`（7 个服务）统一用 `x-logging` 锚点设置 `max-size=50m`、`max-file=5`；
`RUNBOOK` 新增 §10.11（含「怎么确认生效」「怎么改采集驱动」「为什么不用 audit-retention.sh 顶替」），
上线检查清单加两行（日志上限 / 版本可追溯）。

#### 3) AF15：真实 Doris 3.1.4 上的 DELETE 实测（部分闭环）

环境：本机 Docker，`apache/doris:fe-3.1.4` + `apache/doris:be-3.1.4`（单 BE、`replication_num=1`），
用 `mysql` 客户端执行**平台代码实际生成的 SQL 形态**（见 `JdbcDorisRowDeleter#buildDelete`）。

| 形态 | 语句 | 实测结果 |
|---|---|---|
| 单键 `IN` | ``DELETE FROM `db`.`t` WHERE `id` IN (2, 4)`` | `2 rows affected`，剩余 `1,3,5` ✔ |
| 组合键 `OR` 展开 | ``... WHERE (`k1` = 1 AND `k2` = 2) OR (`k1` = 2 AND `k2` = 1)`` | `2 rows affected`，剩余 `1:1, 2:2` ✔ |
| 键不存在 | 同上，值取不存在的组合 | `0 rows affected`（不报错）✔ 平台的「删 0 行」会如实上报 |
| 单块 500 键 | 平台默认 `chunk-size=500` | `500 rows affected` ✔ |
| 单次 1000 键 | 平台 `repair.max-keys=1000` 上限 | `1000 rows affected` ✔（语句长度无问题） |

**新发现的真缺陷（非 MoW 表统计不可信）**：目标表是 `UNIQUE KEY` 但
`enable_unique_key_merge_on_write=false` 时，`DELETE` **确实删掉了行**（`SELECT` 已查不到），
但客户端返回 **`Query OK, 0 rows affected`**。平台的 `deletedRows` 就是累加这个返回值
（`JdbcDorisRowDeleter#deleteByKeys`），于是修复记录会写「删了 0 行」，而数据其实已经删了。
建表体检（`SchemaCompatibility`）只校验「必须是 UNIQUE KEY」，**没有校验 merge-on-write**，
所以这种表能通过体检、能正常同步，直到点「修复多余键」才在统计上骗人。
~~已登记为 **B68**~~ → **同日下午已修复并关闭**（删除改为按表口径取真值，见 §7 与附录 A · B68）。

口径：
- **已验证**（真实 Doris 3.1.4）：上表五种形态的语法、影响行数、剩余数据；
  MoW 表 `affected` 与实际删除数一致；非 MoW 表 `affected` 恒为 0。
- **未验证**：删除与实时写入并发时的相互影响（AF15 原文的一半）；带 `sequenceColumn` 的表删除行为；
  全平台两步确认流程在真实 Doris 上的端到端（API 层已有 16 例，但走的是 MockMvc + 假扫描器）。
- **AE14（切换双跑）本轮未复验**：需要 Flink 集群 + 持续写入 + 逐键核对，属「起整套 loop 栈」量级，
  不是快速验证；`compose.loop.yml` 已具备该环境（`loop-stack.sh up`），下次专门排一轮。

#### 证据

```
后端：JAVA_HOME=<jdk21> mvn -f backend/pom.xml -B clean verify
      → BUILD SUCCESS，Tests run: 575 / 52 / 35（server / engine / migrator，合计 662），0 失败
      （新增 HealthApiTest#buildIdentityIsNeverAnUnresolvedPlaceholder，5 例全绿）
前端：pnpm typecheck → exit 0；pnpm test → 26 文件 / 258 例通过；pnpm build → ✓
契约：OpenApiContractTest 2 例通过（改后的 openapi 能解析、双向无漂移）
compose：docker compose -f <三份> config --quiet → 全部通过；loop 有 7 个服务带 max-size: 50m
仓库门禁：tests/ci/check-repo-completeness.sh → OK（517 个源码文件全部已跟踪）
脚本语法：build-bundle / install / loop-stack / cross-net 两份 → bash -n 全部 OK
Dockerfile：docker build --check × 3 → 无告警
```

**注入链路的端到端证据**（不是在配置里写了就算）：

```
$ mvn -pl dataark-server -am -DskipTests -Ddataark.build.version=9.9.9 \
      -Ddataark.build.commit=abc1234 -Ddataark.build.time=2026-12-08T03:00:00Z package
$ java -jar dataark-server.jar   # 端口 18099，临时 SQLite
$ curl -s :18099/api/v1/health | …
{"version":"9.9.9","commit":"abc1234","buildTime":"2026-12-08T03:00:00Z", …}
启动日志：构建标识：application=dataark-server version=9.9.9 commit=abc1234 buildTime=2026-12-08T03:00:00Z
$ bash tests/smoke/health-smoke.sh http://127.0.0.1:18099
SMOKE OK: application=dataark-server version=9.9.9 commit=abc1234 profile=default …
```

`tests/smoke/health-smoke.sh` 同时加了两条断言：`commit` 必须存在、且不得是未替换的
`@dataark.build.commit@`（过滤失效时立刻红）；冒烟输出里也带上了 `commit`。

> 备注：`0.3.0` 这个版本号是本轮起的**代码线标识**；下一次出包用
> `bash deploy/onsite/build-bundle.sh --tag <新标签>`，健康接口会显示该标签 + 本次提交，
> 不必再改 pom。若坚持继续发 `0.2.10`，改 `--tag` 即可，pom 不用动。


### 2026-12-04 修复 CI 偶发失败：B09 轮询用例其实是「概率测试」

GitHub Actions（`e4a6b94`，run #14）`frontend` 与 `clean-clone` 两个 job 同时红，
注解指向同一条用例：

```
tests/task-list.spec.ts > B09：运行弹窗在存在活跃 run 时轮询刷新，状态收敛后停止轮询
AssertionError: expected 1 to be greater than 1   (frontend/tests/task-list.spec.ts#L636)
```

| 项 | 内容 |
|---|---|
| 根因 | `useAutoRefresh` 的轮询间隔带 **±15% 抖动**（多标签页不要同相位打后端，是刻意设计），3 秒的正常间隔实际落在 **2550~3450ms**；用例却固定只推进 **3100ms** → 约 (3450-3100)/900 ≈ **39%** 的概率"还没到点"，断言必挂 |
| 为什么一直没被当回事 | 本机并行跑全量时偶发、单独跑常绿，很容易被当成"机器慢"。本轮量化后才确认是**用例自身的概率性**：同一用例连跑 10 次失败 4 次（≈40%，与理论值吻合） |
| 修复 | 用例里 `vi.spyOn(Math, 'random').mockReturnValue(0.5)` 把抖动基准钉在区间正中 → 间隔精确 3000ms，推进 3100ms 必然触发；**生产代码的抖动逻辑一行未改**（改测试还是改实现，取决于哪边表达错了意图） |
| 为什么不改成推进 3600ms | 那只对"当前 15%"成立；抖动比例将来一调，用例又会悄悄变成概率测试。钉住随机数后，断言与抖动比例解耦 |
| 为什么不用 `vi.retry`/重跑兜底 | 重跑只会把概率问题藏起来；这类用例的价值就是确定性 |
| 证据 | 修复前：连跑 10 次 **失败 4 次**；修复后：连跑 20 次 **0 失败**；全量 26 文件 / 258 例通过，`pnpm typecheck` 通过 |

> 顺带说明 CI 上另一个 job：`clean-clone` 跑的是 `tests/ci/clean-clone-build.sh`，
> 里面同样有 `pnpm test`，所以两个红是**同一个根因**，修一处即同时恢复。
> 日志里的 `Node.js 20 is deprecated` 只是 actions 运行时的告警（已被强制跑在 Node 24），不是失败原因。

### 2026-12-04 打开「快照不加锁」后同步任务无法提交（配置校验把 NONE 判成非法）

现场升级 0.2.8 后，`hg_system` 任务点「启动」报：

```
提交失败：配置校验未通过: source.snapshot.locking.mode 只允许
extended / minimal / none / minimal_percona（留空表示用连接器默认值）
```

而数据源页面上「快照不加锁」明明是开着的，任务却再也起不来。

| 项 | 内容 |
|---|---|
| 根因 | **大小写边界没对齐**：平台规范值是 `NONE`（`DataSourceService#validatedSnapshotLockingMode` 返回它，前端开关、API 契约、DB 都按它），而 Debezium 的取值是小写 `none`；`TaskSpecValidator` 的白名单是 `Set.of("none","minimal","minimal_percona","extended")` 且**区分大小写**，`MySqlSource` 又原样透传 → 数据源上的合法开关被判成非法配置 |
| 影响 | 只要源数据源开了「快照不加锁」，该数据源下**所有任务**都无法提交（不是某一个任务的问题），且报错指向 YAML 字段，很难联想到是大小写 |
| 修复 | `MySqlSource` 紧凑构造器里归一化：`trim().toLowerCase(Locale.ROOT)`，空白归一为 `null`。这是送进引擎的**唯一入口**，校验与 YAML 生成同时被修正；平台内部仍用 `NONE`，不动 API/前端/DB，避免迁移与契约变更 |
| 引入点 | `e111ea4`（CDC 预检 + 快照不加锁）一次性引入「存 NONE」与「校验小写」两半，0.2.7 起就带着这个缺陷，只是现场此前没在该数据源上开过开关 |
| 测试缺口 | 两端各有用例（`DataSourceApiTest` 断言存 `NONE`、引擎用例都传小写），**没人测"数据源存的值组装进 TaskSpec"这一步**，所以能一路发版 |
| 证据 | 先红后绿：新增 `TaskSpecValidatorTest#acceptsUppercaseNoneSnapshotLockingMode`（修复前报错文本与现场逐字一致）、`FlinkCdcYamlGeneratorTest#normalizesUppercaseSnapshotLockingMode`、跨模块 `TaskSpecAssemblerSnapshotLockingTest`（数据源 `NONE` → 组装 → 校验通过 → YAML 为 `"none"`）；引擎 30 例、server 全量见下 |
| 交付 | 重新打包 `dist-bundle/dataark-offline-0.2.9-amd64.tar`（0.2.8 已含缺陷，需替换） |

> 现场临时绕过（无法立刻升级时）：数据源里关掉「快照不加锁」并保存，任务即可提交——但源库账号仍缺 `RELOAD` 时，
> 初始快照会失败。**正确做法是升级到 0.2.9**。

### 2026-12-04 弹窗里「测试连接」通过，列表状态却不变

现场在数据源列表点「编辑 → 测试连接」，结果面板显示通过，但列表的「状态与能力」「最后检测」没变，
看起来像测试没生效。

| 项 | 改动 |
|---|---|
| 根因① 未刷新 | 弹窗内测试**已保存**的数据源时走 `POST /datasources/{id}/test`，后端会把 `status` + `last_test_detail` 写回（并记审计），但前端测完**没有重新拉列表** → 界面停在旧状态（行内「调试」是刷新的，所以只有弹窗路径有问题） |
| 根因② 语义未说明 | 新建 / 改了密码时走 `POST /datasources/test`，这条**刻意不落库**（临时代理信息不该覆盖已保存数据源的状态）。界面没写清，用户自然以为"测过了列表该变" |
| 修复 | ①弹窗内测试已保存数据源后 `await reload()`，列表立即跟上；②给「临时测试」加显式说明（`data-test="ds-test-not-persisted"`）：*本次用表单里尚未保存的信息，不会写入列表状态，保存后会自动探测并记录*；③`testPersisted` 标记区分两种语义，行内测试同样标记为已落库 |
| 未改动 | 保存后的自动探测仍是**后台异步**（提交后触发）：保存瞬间刷新可能还是旧状态，1~2 秒后点「刷新」即可。这是刻意设计（探测不能拖慢保存），已在此记明 |
| 证据 | `datasource-list.spec.ts` 新增 2 例：*弹窗内测试已保存数据源 → 列表刷新且无"临时测试"提示*、*新建弹窗测试 → 不刷新列表且明确提示不写入*；14 例通过；前端 26 文件 / 258 例通过，`pnpm typecheck` / `pnpm build` 通过 |
| 顺带记录 | 全量套件有**既有抖动**：`task-list.spec.ts` B09（运行弹窗轮询，`advanceTimersByTimeAsync`）在并行负载下偶发 `expected 1 to be greater than 1`。已做对照：**stash 掉本轮全部改动、在 HEAD 上连跑 3 次，1 次复现同一用例失败**（确认与本轮改动无关）；根因与修复见上面「CI 偶发失败」条（抖动 2550~3450ms vs 固定推进 3100ms） |

> 若现场看到的是「CDC 失败」一直不变：那是**预检结论**，不是刷新问题——点行内「调试」看预检表格里缺哪项权限
> （`RELOAD` 是真缺时，打开「快照不加锁」可让它不再是阻断项）；另外表级授权误报的修复（同日 3b53d2e）
> **尚未随现场包发布**，升级后才会生效。

**交付包（2026-12-04 16:19，替换 0.2.8）**：`dist-bundle/dataark-offline-0.2.9-amd64.tar`，864 MB，
含 `dataark-server:0.2.9`(186MB) / `dataark-web:0.2.9`(72MB) / `dataark-server:0.2.9-cdc`(1822MB)；
外层 tar SHA256 `e1ab5b00…1e5e`，`images.tar` SHA256 `053a36d7…d494`。
产物实测：嵌套 `dataark-engine-0.2.0.jar` 内 `MySqlSource.class` 含 `toLowerCase`/`Locale`（即本次归一化修复已随包发出）；
`RepairService$PlanOutcome` 仍在；web 镜像 `proxy_read_timeout 180s`、前端含新文案；容器启动 `UP`、迁移到 V030。
**0.2.8 已废弃**（含「NONE 被判非法」缺陷，开过快照不加锁的数据源下所有任务无法提交），现场请直接用 0.2.9 覆盖升级。
本次无新增数据库迁移。

### 2026-12-04 「复核并生成计划」超时后被 409 堵死（多余键修复走不下去）

现场点「复核并生成计划（不删除）」提示后端超时；再点一次就报
`409 CONFLICT：该任务已有待确认的修复（rep_5428a35dce9845a0）；请先确认或取消它`，
而弹窗里既看不到那份计划、也没有确认/取消入口——只能调接口手动作业。

| 项 | 改动 |
|---|---|
| 根因① 超时 | 建计划要**重扫两侧全表取差集**（核对只存抽样差异，用抽样删等于"修一部分、假装修完"），现场 9.7 万行的表远超前端 8 秒全局超时。超时的是**前端**，后端仍在算，算完就把计划落成 `PENDING` |
| 根因② 冲突 | `RepairService#plan` 对 `findPending(taskId)` 一律 409——把"同一核对作业的重试"和"另一份计划占用中"混成一件事。而"同一任务只允许一条 PENDING"是刻意约束（`ux_sync_repair_job_pending`），不能取消 |
| 根因③ 死路 | 界面只认"这次请求"：弹窗打开时把 `plan` 清空，从不把服务端已有的计划载回来 → 409 之后无路可走 |
| 后端幂等 | 同一 `reconcileJobId` 的重复提交返回既有计划（**HTTP 200**，不重新复核、不新增记录、不重复审计）；只有**别的核对作业**发起的待确认计划才 409，且消息里带 `repairId` + `reconcileJobId`（控制器用 `200/201` 区分"复用/新建"） |
| 后端并发 | 复核耗时期间第二个请求可能先落库：插入前**再查一次**，并用 `ux_sync_repair_job_pending` 兜底——撞唯一索引时按幂等返回，不再 500 |
| 前端 | ①`planRepair` 单请求超时 8s→**120s**（`confirmRepair` 同样放宽：执行前那次复核也是全表重扫）；②超时走 `notifyInfo` 中性提示并自动尝试载入，不再报红色失败；③409 也先载入那份计划；④弹窗**打开即对齐服务端**（`reconcileJobId` 不一致时也载入并说明来自另一次核对）；⑤新增「载入待确认计划」按钮 + "大表要 1 分钟以上、重复点击不会生成第二份"的说明；⑥确认执行超时后按修复 id **回查真实状态**（新增「刷新状态」按钮）——"超时≠没删"，不能让人重复确认 |
| 部署 | Nginx `/api` 的 `proxy_read_timeout` 60s→**180s**（否则后端还在算就被 504；其余接口仍受前端 8 秒约束，不会变慢） |
| 证据 | 后端 `ExtraKeyRepairApiTest` **16 例**（新增：同作业重复提交 200、且**一次都不再扫表**、只 1 条记录 1 条审计；另一作业的待确认仍 409 并指明是哪一份）；前端 `extra-key-repair.spec.ts` **15 例**（新增：打开即载入、超时中性提示并载入、409 载入、一键恢复、确认超时回查状态）；`mvn clean verify` 661 例 / `pnpm typecheck` / `pnpm test` 258 例 / `pnpm build` 全通过 |
| 文档 | `API.md` §10.12、`openapi`（补 `200` 响应与幂等说明）、`RUNBOOK` §6.6.12 + 新增 §6.6.16 |

口径与未闭环：

- **已验证**：幂等返回、同作业不重复复核/不重复落库、并发唯一索引兜底（单元/API 级，MockMvc + 假扫描器）。
- **未验证**：现场实例上的复核真实耗时（9.7 万行到底要多久）未测；超时→载入的完整链路没有在真机点过一遍。
  升级后建议在现场对该表复跑一次「复核并生成计划」，确认 120s 内返回或按「载入待确认计划」能拿到计划。
- **保留的取舍**：仍不做异步任务化。计划本身必须给人看，异步化会引入新的中间状态（`PLANNING`）与表结构迁移，
  收益不如"幂等 + 可恢复"直接；若将来单次复核稳定超过 2 分钟，再按"创建即返回、后台复核、轮询载入"重做。

### 2026-12-04 修复 CDC 预检的权限误报（表级授权被判「缺少 SELECT / SHOW DATABASES」）

现场 `reporter@'%'` 的实际授权是：`REPLICATION SLAVE, REPLICATION CLIENT ON *.*` +
**逐表** `SELECT ON hg_data.t_xxx` / `hg_system.t_xxx`（覆盖两库全部表，查询完全正常），
但预检报「缺少 SELECT、SHOW DATABASES」。

| 项 | 改动 |
|---|---|
| 根因 | `MysqlCdcReadiness.parseScope` 只认 `*.*` 与 `db.*`，`db.table` 一律返回空作用域，注释还写着"表级授权不算整库授权" |
| SELECT | 表级授权现在算作对该库有效，并区分证据：全局 `ON *.*` / 库级 `ON db.*` / **仅表级（N 张表；新增表需补授权）** |
| SHOW DATABASES | 改为按 MySQL 语义判定：有全局授权或任意覆盖该库的库级/表级授权即可见（此前要求授权文本里出现 `SHOW DATABASES` 这一行，逐表授权必然不出现） |
| 提示 | 表级授权时追加 note：新增同步表前需补 GRANT，建议改库级 |
| 不变 | RELOAD 仍是真缺（全局权限，无法按库/表授予），阻断项只保留它 |
| 证据 | 新增用例「表级 SELECT 授权也算具备」；`MysqlCdcReadinessTest` 17 例通过 |

### 2026-12-04 修复核对分片遇 NULL 值抛 NPE（结论被判"不完整"）

现场 `t_order_recording_relation` 4 片核对：3 片完成且 0 差异，1 片失败并报
`NullPointerException`，整体结论被标成「部分分片未完成，结论不完整」。

| 项 | 改动 |
|---|---|
| 根因 | `JdbcReconcileRowSource` 组装扫描行时用 `List.copyOf(values)`；JDK 的 `List.copyOf` **拒绝 null 元素**，而可空列的 NULL 是正常取值（`ValueNormalizer.normalize(null)` 返回 null）→ 该片直接抛 NPE |
| 修复 | 新增 `toRow(...)` 用 `Collections.unmodifiableList(new ArrayList<>(values))`：不可变且允许 null；`keyText`/`hashOf` 本就对 null 安全 |
| 同类 | `ReconcileService#scanExtraKeys` 也用了 `List.copyOf(keyValues/values)`（修复多余键的键集），一并改掉。已核实 `QueryExecutionService` 的 `List.copyOf(rows)` 无此问题（外层元素非 null） |
| 证据 | `ReconcileNullValueTest` 4 例：复现旧实现必抛 NPE、含 NULL 行可组装、NULL 键可出键文本、两侧同为 NULL 不算差异而 NULL≠空串 |

### 2026-12-04 多余键一键导出 CSV + 启动超时改用中性提示

现场两条反馈：① 核对出的多余键只能在页面上看，几十上百个没法操作；② 点「启动」超过前端
8 秒超时后弹红色"请求超时"，但任务其实随后正常启动起来了。

| 项 | 改动 |
|---|---|
| 导出 | 核对弹窗新增「导出多余键 CSV」：按后端上限（1000）拉全量多余键，UTF-8 BOM + RFC4180 转义，文件名带表名与时间戳；达上限时提示可能不全 |
| 启动超时 | `submitTask` 单请求超时放宽到 60 秒（提交要读表结构/探测时区/让 Flink 接受，现场常超 8 秒）；仍超时的按 `isTimeoutError` 走 `notifyInfo` 并自动刷新，不再误报为红色失败 |
| 工具 | 新增 `utils/csv.ts`（`toCsv`/`downloadCsv`/`csvTimestamp`），纯函数便于单测 |
| 证据 | `tests/csv.spec.ts` 5 例（逗号/引号/换行/首尾空白转义、CRLF、时间戳）；「启动请求超时走中性提示」用例；前端 26 文件 / 251 例通过，`pnpm build` 通过 |

### 2026-12-04 修复「多余键」修复计划被 1000 卡死 + 核对中间态提示样式

现场按核对结果修复多余键时被拒：「复核时扫描达到上限（1000 个键）：键集合不完整，不能删」，
而该表只有 3.5 万行、多余键 19 个。

| 项 | 改动 |
|---|---|
| 根因 | `RepairService` 复核用**全局默认** `dataark.repair.max-keys`（1000）当扫描上限，而不是核对作业自己设的 260000 → 超 1000 行的表全部无法修复 |
| 修复 | 拆成两道闸：**扫描面**取 `max(job.maxKeys, 全局默认)`（保证键集完整）；**删除规模**仍受全局默认约束，超限报「超过单次修复上限 N 个，请分批」 |
| 附带 | 核对刚创建（PENDING/RUNNING）时改用中性提示 `notifyInfo`；此前走 `notifyError`，红色"执行中"让人以为失败 |
| 证据 | `RepairServiceRescanCapTest` 3 例 + 「多余键超过单次删除上限」API 用例；前端新增「执行中用中性提示」用例；repair 相关后端 18 例、前端 245 例通过 |

### 2026-12-04 数据核对支持按主键区间分片（界面缺陷修复）

现场用核对查「多余键」时，按 `id` 填整数区间被后端以「开始时间格式必须是 ISO」拒绝。
核查后确认：后端 `CreateReconcileRequest.rangeMode` 本就支持 `KEY / TIME`，
是 `ReconcileDialog.vue` 把 `rangeMode` 写死成 `TIME`，且界面没有选择器。

| 项 | 改动 |
|---|---|
| 界面 | 核对弹窗新增「分片方式」（主键区间 / 时间区间，默认主键区间），`rangeMode` 随选择提交 |
| 校验 | 按模式前置校验：多分片必须给范围列；时间区间必须显式填起止；主键区间只填一个会提示（避免被静默忽略） |
| 联动 | 「探测边界」按列类型自动切换分片方式（`NUMBER`→主键区间、`TIME`→时间区间） |
| 证据 | 新增前端用例断言 payload 为 `rangeMode=KEY` + 整数起止；`pnpm test` 25 文件 / 244 用例通过，`pnpm build` 通过 |

### 2026-12-04 MySQL 8.4 实测闭环：可以跑 CDC，此前的"不支持"判断作废

**这是今天关于 8.4 的最终结论，覆盖同日下面两条记录。**

用 MySQL **8.4.5**（Windows 归档包，端口 13307，`--log-bin --binlog-row-image=FULL --server-id=2`）
+ **官方未打补丁**的 `flink-cdc 3.7.0-1.20`（mysql source → values sink，`-t local`）实测：

| 检查项 | 结果 |
|---|---|
| `SHOW GLOBAL VARIABLES LIKE 'binlog_format'` | **`binlog_format = ROW`（变量仍然存在，没被移除）** |
| 连接器启动五个校验（version/binlogFormat/rowImage/rowValueOptions/timeZone） | 全部通过 |
| 全量快照 | 通过（`DataChangeEvent after=[1,10.00]`、`after=[2,20.00]`） |
| 增量 | 通过（作业运行中 `INSERT (3,33.33)`，秒级捕获） |
| binlog 位点 | `Connected ... at binlog.000001/1681 (sid:5601)` |

结论与改动：

- **MySQL 8.0.x 与 8.4.x 都支持**，8.4 不需要补丁、不需要 DBA 降版本；
- 删掉按版本的判定类（`MysqlSourceVersions` 及其测试）：它会把 8.4 误报为"CDC 不可用"，
  正是"把版本限制太死"的那个问题。判据改回**源库实际能力**：
  `binlog_format` 读得到且为 ROW 就通过；不是 ROW 就阻断并给 `SET GLOBAL` 语句；
  真的读不到这个变量才阻断，并给"升级连接器 / 本地补丁"两条出路；一个变量都读不到判 `UNKNOWN`。
- `deploy/patches/mysql84/` 曾作为"变量真被移除"时的逃生舱实现过，**已于同日按要求删除**
  （8.4.5 不需要，仓库不留厂商包分叉）；将来真要自救再按需重建；
- 文档全面纠正：`ADR-0056`（重写，含两次误判的过程）、`ADR-0007` 第 4 条（作废）、
  `ADR-0055`、`RUNBOOK` §6.5.1/§6.16.2、`DEPLOY-CROSS-NET` §9.6、`API.md`。

> 教训：这一轮先按 MySQL 手册认定"8.4 移除了 `binlog_format`"，又据此反编译"证明"连接器会崩，
> 推理自洽但前提是错的。**手册推断不能代替实测**——凡"某版本能不能跑"，必须拿真实实例跑一次。

### 2026-12-04 MySQL 8.4 CDC：提供本地连接器补丁（已被上面的实测推翻，仅存档）

> **后续结论**：8.4.5 实测不需要补丁。以下内容保留记录，
> 且其中的 `deploy/patches/mysql84/` 已按要求删除（仓库不留厂商包分叉）。

承接同日"8.4 被连接器校验器挡住"的结论，继续解决"能不能让 8.4 也跑 CDC"。

| 结论 | 依据 |
|---|---|
| 升级连接器**不能**解决 | 反编译 Maven Central 上四个版本（3.4.0 / 3.5.0 / 3.7.0-1.20 / 3.7.0-2.2）：`validate()` 顺序一致，`checkBinlogFormat` 均无空值保护 |
| 只能自带补丁 | 新增 `deploy/patches/mysql84/`（**同日已删除**）：只替换 `MySqlValidator.class`，空值时 INFO 后返回 |
| 补丁可信度 | 归一化字节码比对：除新增分支外指令序列一致，差异仅为局部变量槽位/跳转偏移 |
| 可复现 | `apply-patch.sh`：基线 sha256 校验 → `javac` 编译 → `jar uf` 单类替换 → 自检（类含补丁标记且与编译产物逐字节一致） |

产物与边界：

- 生成物默认落在 `build/patch/`（被 `.gitignore` 的 `*.jar` 覆盖），**不改变官方发行包**；
- 是否打进离线包需显式操作；打进前必须完成 ADR-0056 的四条验收；
- 仍未闭环：本机 Docker 守护进程无法启动，**没有**真实 8.4 端到端验证，文档一律不写"已验证"。

### 2026-12-04 修复混合大小写列名导致作业无法启动

现场 `t_order_process.plan_finish_Time`（源库不允许改名）使作业无限 `RESTARTING`：
`CalciteContextException: Column 'plan_finish_Time' not found in any table`。

| 项 | 改动 |
|---|---|
| 根因 | Flink CDC 3.7 `TransformParser` 用 `SqlParser.Config.withCaseSensitive(true)` 校验 projection，混合大小写列名匹配失败（两侧 `HEX(COLUMN_NAME)` 相同，已排除缺列/权限） |
| 修复 | 新增 `TableTransforms.isIdentityAndComplete`：**全列直通且不改名时不生成 `transform.projection`**，直接透传源表 schema，绕开 Calcite；部分列/改名仍保留投影 |
| 位置 | `TaskRunService#pruneRedundantTransforms`（提交路径；读不到源表结构时保持原样，不做猜测） |
| 证据 | `TableTransformsTest` 6 例（大小写不同不算同名、顺序不同不冗余、结构未知保守处理） |

### 2026-12-04 MySQL 8.4 源库：纠正错误结论，平台不再按版本设墙（已被同日实测再次推翻）

> **重要**：本条的"真正阻塞 = `binlog_format` 被移除"是**错的**。8.4.5 实测该变量仍在，
> 8.4 可以直接跑 CDC。最终结论见上面第一条记录与 ADR-0056。

现场反馈「平台只支持 8.0.x，8.4 语法不支持」。核查后确认**结论对、原因错**：
位点读取连接器早已兼容 8.4，真正的阻塞是连接器的启动校验。

| 项 | 结论 | 证据 |
|---|---|---|
| 位点读取 | 8.4 没问题 | `MySqlConnection.probeShowBinaryLogStatement`：先试 `SHOW BINARY LOG STATUS`，`SQLException` 后回落 `SHOW MASTER STATUS` |
| 真正阻塞 | `MySqlValidator.checkBinlogFormat` 执行 `SHOW GLOBAL VARIABLES LIKE 'binlog_format'` 并要求值为 `ROW`；8.4 起该变量被移除 → 抛 `ValidationException`（报错里变量值为空，容易被误读成“语法不支持”） | `javap` 反编译 + MySQL 8.4 手册（变量已移除） |
| 平台侧 | 无语法阻塞 | 预检已“新语法优先、失败回落”；`expire_logs_days`/`binlog_format` 缺失按未暴露处理 |

改动：

- 新增 `MysqlSourceVersions`：**按能力判定，不按版本白名单**。≥8.4/9.x 标为 CDC 不可用并写明原因与出路；
  版本识别不了（空/MariaDB/异常串）**放行**，不制造假限制；判定收敛到一个常量，升级连接器后改一处即放行；
- 连接测试把这条并入 `cdcReadiness.binlogChecks`（表格里一行「源库版本」）：连接仍算可用，CDC 能力标红，
  并注明「元数据/浏览/补数/核对在代码层面不依赖 8.4 移除的语法，但尚未真机验证」；
- 文档纠正：`RUNBOOK` §6.5.1/§6.16.2、`DEPLOY-CROSS-NET` §9.6 的“不能用 8.4”及错误原因；
  `ADR-0007` 第 4 条加修正标注；新增 `ADR-0056` 记录取证与解锁条件。

> 未闭环：8.4 上的连接测试/补数/核对**没有真机验证**（本机 Docker 守护进程未运行，起不了 8.4 实例）；
> 8.4 的 CDC 需升级连接器，属版本基线变更，须单独提交并按 ADR-0056 的四条验收口径闭环。

### 2026-12-04 任务列表「更多」菜单被下一行盖住（层叠修复）

现场截图：点开第 1 行的「更多」后，第 2 行的按钮/时间压在菜单上，菜单看起来"缺了一角"。

| 项 | 内容 |
|---|---|
| 根因 | 菜单虽是 `position: fixed` + `z-index: 3000`，但 DOM 挂在 `fixed="right"` 的单元格里；Element Plus 给**每个** `.el-table__cell` 都设了 `position: relative; z-index`（固定列再 +1），单元格自身就是层叠上下文，`fixed` 子元素无法超出它，于是后面行的同级单元格按 DOM 顺序盖了上来 |
| 修复 | 菜单移到表格之外渲染（仍在组件内），不再受表格内部层叠上下文影响；坐标仍由 `toggleMore()` 按触发按钮 `getBoundingClientRect()` 计算 |
| 顺带 | 增加滚动收起：页面滚动时 `fixed` 菜单会与按钮脱开，capture 监听 `scroll` 收起菜单 |
| 证据 | 前端 243 用例通过（新增：菜单不得出现在 `task-table` 内、滚动后菜单收起）；`pnpm typecheck` / `pnpm build` 通过 |

> 未做真机截图复验：本机没有可登录的完整栈。修复是结构性的（菜单不再位于任何表格单元格内），
> 但上线前建议在现场实例上点开首行/末行的「更多」各确认一次，并试一次表格内滚动。

### 2026-12-03 CDC 前置条件预检 +「快照不加锁」

现场反馈：DBA 只卡 `RELOAD` 一条；缺 `REPLICATION CLIENT` 时作业无限重启，而页面只显示“可用”。
三项优化合并为一次交付（ADR-0055）。

| # | 能力 | 实现 | 证据 |
|---|---|---|---|
| ① | 测试连接增加「CDC 权限预检」 | `SHOW GRANTS` 解析 + 实测 `SHOW MASTER STATUS`（8.4 语法自动回落）/`SHOW BINLOG EVENTS`，冲突以实测为准；缺项生成可执行 GRANT 语句（账号取自 `CURRENT_USER()`） | `MysqlCdcReadinessTest` 16 例 + `DefaultConnectionTestServiceTest` 新增 3 例 |
| ② | 测试连接增加「binlog 配置预检」 | `SHOW VARIABLES` 判 `log_bin`/`binlog_format`/`binlog_row_image`/`binlog_row_value_options`/保留期/库过滤；区分“需重启”与“动态生效” | 同上；阻断/建议分级用例 |
| ③ | 「快照不加锁」数据源开关 | `sync_datasource.snapshot_locking_mode`（V030）→ `debezium.snapshot.locking.mode: none`；RELOAD 从必需降为非必需 | `FlinkCdcYamlGeneratorTest` 2 例 + `TaskSpecValidatorTest` 2 例 + `DataSourceApiTest` 2 例 |

语义要点：

- 新增 `ProbeStatus.WARN`：**连得上但用不起来**。不短路后续步骤、不影响 `success`、不把数据源置 `DOWN`；
  “能不能 CDC”由 `capabilities.cdc` 单独回答（任一步 WARN 即 `FAILED`）；
- **绝不实测 `FLUSH TABLES WITH READ LOCK`**（会真的锁生产库），`RELOAD` 只依据授权文本，并接受 `FLUSH_TABLES` 等价；
- 读不到授权/变量时判 `UNKNOWN` 并写“无法判定”，不默认通过；
- `snapshot.locking.mode=none` 的代价（初始快照不保证时间点一致）写进界面、API 文档与 ADR，不当作零成本开关。

实测依据（本机 MySQL 8.0.46，一次性测试账号，已删除）：`SHOW GRANTS` 无需额外权限；
`SHOW MASTER STATUS` 需 `SUPER`/`REPLICATION CLIENT`；`SHOW BINLOG EVENTS` 需 `REPLICATION SLAVE`；
`FLUSH TABLES WITH READ LOCK` 需 `RELOAD` 或 `FLUSH_TABLES`；`SHOW BINARY LOG STATUS` 在 8.0 报 1064（必须回落）；
`GRANT REPLICATION REPLICA` 在 8.0.46 报 1064（统一用 `REPLICATION SLAVE`）。

同机还跑通了**真实采集链路**（临时用例，验证后删除，未入库）：root 账号得到
`capabilities={MASTER_STATUS=OK, BINLOG_EVENTS=OK}`、binlog 六项全 OK、RELOAD 因「快照不加锁」标为非必需；
仅 `SELECT, SHOW DATABASES` 的受限账号得到 `DENIED → MISSING`、两条阻断项，并生成
`GRANT REPLICATION CLIENT, REPLICATION SLAVE ON *.* TO \`ark_probe\`@\`%\`;`。

> 未验证：`snapshot.locking.mode=none` 尚未在真实 Flink + 源库上跑通「提交 → 快照 → RUNNING」；
> 连接器能力与 YAML 生成已验证，端到端需按 RUNBOOK §6.5 现场复跑后才能改判“已验证”。

### 2026-12-03 运行状态可诊断（重启中可见 / 根因上浮）

现场事故：源库账号缺 `REPLICATION CLIENT` → 作业无限 `RESTARTING`，而平台把 RESTARTING 归入
RUNNING，页面显示「运行中、无失败」，根因只在 JobManager 日志里。

| 项 | 改动 |
|---|---|
| 原始状态 | `sync_task_run` 增加 `flink_state`（V029）；平台状态机不变（避免重建受外键引用的表） |
| 根因 | 新增 `FlinkRestClient.jobRootCause`（`/jobs/{id}/exceptions` 取最内层 `Caused by`），重启/失败时写入 run.message |
| 界面 | 运行记录额外显示「重启中」标签；重启中直接给「强制取消」；轮询覆盖重启中 |
| 证据 | `RunStatusConvergenceTest.restartingSurfacesRootCause` + 前端 `task-list.spec.ts` 重启中用例（239 例） |

### 2026-12-03 补数排队（多表一次排好，自动接续）

现场反馈：补数按表串行，但一条任务只允许一条进行中的补数，多张表只能"跑完一张、再回来建下一张"。

| 项 | 改动 |
|---|---|
| 约束 | `ux_backfill_job_active`（task 唯一）→ `ux_backfill_job_running`（仅 `status='RUNNING'` 唯一），PLANNED 可多条（V028） |
| 队列 | 新增 `BackfillQueueScheduler`（3 秒一轮，`dataark.backfill.queue-enabled` 可关）调用 `drainQueue()`：每任务拉起最早的 PLANNED |
| 语义 | 同任务不同表可排队；**同表重复建仍 409**（避免同一段数据灌两遍）；手动 `start` 排队作业 409 并说明会自动开始；前一个失败不堵队列 |
| 前端 | 补数弹窗表选择改多选：一次建 N 个作业，第一个执行、其余排队；`PLANNED` 文案改为「排队中」 |
| 证据 | `BackfillQueueApiTest` 4 例（排队/推进/失败继续/并发启动 409）+ `BackfillApiTest` 10 例 + 迁移指纹 28 |

### 2026-12-03 现场易用性补强（结构体检 / 区间探测）

现场反馈：目标表是人工预建的，只能逐表去 MySQL 查是否"符合同步标准"；补数/核对的区间
还要去数据库写 SQL 查 `min(id)/max(id)`。两项都做成平台内一键操作。

| 项 | 能力 | 实现 | 证据 |
|---|---|---|---|
| 建任务前结构体检 | 「检查表结构」逐表比对源/目标：缺列、窄列/类型不兼容、非 UNIQUE KEY、Key 列 ≠ 源主键、源表无主键、目标多余非空列 | `SchemaCompatibility`（纯函数）+ `SchemaCheckService` + `POST /v1/tasks/schema-check`；前端任务弹窗展示分级问题 | `SchemaCompatibilityTest` 10 例 + 契约测试 |
| 区间一键探测 | 补数/核对弹窗「探测区间」：`SELECT MIN(col), MAX(col)`，按左闭右开回填（整数 +1、时间 +1 秒） | `TableBounds` + `BoundSuggestions`（纯函数）+ `POST /v1/datasources/{id}/bounds` | `BoundSuggestionsTest` 5 例 + 契约测试 |

> 目标表少列不等于绝对不能同步：取消该列映射 + 部分列更新也能跑，但那几列在 Doris 永远是默认值；
> 体检会把两种选择的后果都写清楚，而不是简单判死。

### 2026-12-03 现场事故修复（源库时区 / 强制取消 / Flink UI 可达性）

现场（内部部署机）反馈三件事：CDC 作业反复重启、平台卡在「停止中」只能去服务器取消、Flink UI 外部访问不到。
三者同源：`server-time-zone` 被写死成 `UTC`，源库是 `+08:00`，Debezium 强校验失败 → 作业启动即崩溃 →
保存点永远拿不到 → 平台 STOPPING 直到超时。

| 项 | 根因 | 修复 | 证据 |
|---|---|---|---|
| 作业 RESTARTING | `TaskSpecAssembler` 把 `server-time-zone` 硬编码为 `UTC`；源库 `+08:00` 时 Debezium 抛 `ValidationException` | 提交时从源库探测偏移（`SourceTimeZones`，输出 `GMT+08:00`）；**数据源页面新增「服务器时区」**（`sync_datasource.time_zone`，留空=探测，保存时校验并拒绝 `CST`）；`DATAARK_ENGINE_SOURCE_TIME_ZONE` 作兜底（ADR-0054） | `SourceTimeZonesTest` 6 例 + `DataSourceApiTest` 2 例 + `DataSourceRepositoryTest` 时区回读 + `mvn verify` |
| 卡 STOPPING | 保存点失败时作业仍在，平台按设计保持 STOPPING；`cancel` 在 STOPPING 被 409，只能等 10 分钟超时 | `POST /runs/{id}/cancel` 允许 STOPPING（强制取消，不生成保存点）；作业 404 时直接收敛 CANCELED；前端任务列表/详情/运行面板新增「强制取消」 | `RunStatusConvergenceTest` 新增 2 例 + 前端用例 |
| Flink UI 打不开 | 默认只绑 `127.0.0.1`（UI 无鉴权，属安全默认） | 新增显式开关：`install.sh --flink-ui-public` / `DATAARK_FLINK_UI_BIND=0.0.0.0`；默认行为不变 | RUNBOOK §6.6.7；`bash -n` 校验 |

> 未闭环：修复后的镜像尚未在现场源库（+08:00）上复跑“提交 → RUNNING → 停止 → CANCELED”。
> 需按 RUNBOOK §6.6.5 / §6.6.6 验证一次后，才能把本项从“未验证”改为“已验证”。

### V0.3.0 变更说明（运行总览与运维中心整合）

> 基线：V0.2.0（六个页面）　｜　范围：信息架构与页面体验，**不含同步引擎改造**
> 交付日期：2026-11-30　｜　分支：`main`（工作区改动，尚未提交）

#### 1. 本轮做了什么

| # | 内容 | 状态 |
|---|---|---|
| ① | 五项一级导航 + 旧路由兼容 | 完成 |
| ② | 运行总览（默认首页，真实聚合数据 + 明确空态） | 完成 |
| ③ | 运维中心整合（运行环境 / 运行日志 / 审计日志） | 完成 |
| ④ | 任务详情五标签页（运行/补数/核对/版本集中） | 完成 |
| ⑤ | 数据源能力状态、Kettle 迁移摘要、审计详情抽屉 | **部分完成**（见第 6 节） |
| — | 只读聚合 API（新增 2 个） | 完成 |

#### 2. 新增/修改文件

##### 后端（dataark-server）
```
新增 backend/dataark-server/src/main/java/com/dataark/server/overview/OverviewController.java
新增 backend/dataark-server/src/main/java/com/dataark/server/overview/OverviewService.java
新增 backend/dataark-server/src/main/java/com/dataark/server/overview/dto/OverviewSummary.java
新增 backend/dataark-server/src/test/java/com/dataark/server/overview/OverviewSummaryApiTest.java
修改 backend/dataark-server/src/main/java/com/dataark/server/task/run/RunRepository.java      （+findLatestPerTask/findRecent）
修改 backend/dataark-server/src/main/java/com/dataark/server/reconcile/ReconcileRepository.java（+findRecent/countFinishedSince）
修改 backend/dataark-server/src/main/java/com/dataark/server/backfill/BackfillRepository.java  （+findRecent/countActive/sumFailedShardsSince）
```

##### 前端（frontend）
```
新增 src/views/OverviewView.vue                运行总览
新增 src/views/OpsEnvironmentView.vue          运维中心 → 运行环境
新增 src/views/OpsLogsView.vue                 运维中心 → 运行日志
新增 src/views/TaskDetailView.vue              任务详情（5 标签页）
新增 src/components/OpsTabs.vue                运维中心子导航
新增 src/api/overview.ts                       聚合接口客户端
新增 src/types/overview.ts                     聚合接口类型
新增 tests/router-v030.spec.ts                 路由回归（8 用例）
新增 tests/overview-v030.spec.ts               总览组件回归（7 用例）
修改 src/router/index.ts                       五入口 + 旧路由重定向 + adminOnly 守卫
修改 src/App.vue                               顶栏五项导航 + 运维中心前缀激活 + 版本标签
修改 src/views/EngineSettingsView.vue          去掉重复 h2（作为运维中心子块复用）
修改 src/components/HealthPanel.vue            去掉 "GET /api/v1/health" 研发文案
```

#### 3. 接口清单

| 方法 | 路径 | 用途 | 鉴权 |
|---|---|---|---|
| GET | `/api/v1/overview/summary?window=24h` | 总览聚合（任务/异常/数据源/核对/补数/容量/未接入指标/最近列表） | 登录可读 |
| GET | `/api/v1/runs?limit=50&taskId=&status=` | 跨任务运行列表（运行日志页） | 登录可读 |

既有接口全部保留，响应结构未改动。指标口径见 `docs/metrics/overview-metrics.md`，路由映射见 `docs/architecture/dataark-v0.3-information-architecture.md`。

#### 4. 测试命令与结果（本机实测）

##### 后端
```
mvn -f backend/pom.xml -pl dataark-server -am test -Dtest=OverviewSummaryApiTest -Dsurefire.failIfNoSpecifiedTests=false
→ Tests run: 4, Failures: 0, Errors: 0, Skipped: 0 / BUILD SUCCESS

mvn -f backend/pom.xml -pl dataark-server -am test -Dtest=RunQueueApiTest -Dsurefire.failIfNoSpecifiedTests=false
→ Tests run: 5, Failures: 0, Errors: 0, Skipped: 0 / BUILD SUCCESS（既有队列回归未被破坏）
```

##### 前端
```
pnpm vue-tsc --noEmit                  → exit 0（无输出）
pnpm vitest run                        → Test Files 22 passed / Tests 189 passed
pnpm build                             → ✓ built（exit 0）
```

##### 部署后实测（Docker 本地全栈 `dataark-loop`）
- `GET /api/v1/overview/summary` 未登录 → **401**（鉴权生效）
- 登录后 `/` → 重定向 `/overview`，页面显示真实数据：任务 1（1 运行中）、数据源 2（MySQL 1 / Doris 1 / 可用 2）、容量 **7/8 slot**、处理量与延迟显示「未接入 + 原因」
- 顶栏恰为五项：运行总览 / 同步任务 / 数据源 / Kettle 迁移 / 运维中心

#### 5. 关键实现说明

1. **总览不用假数据**：`processedRows`、`cdcLagSeconds`、`throughputTrend` 在 `sync_task_run` 中无对应列，服务端一律返回 `value=null + NOT_AVAILABLE + reason`，界面渲染「未接入」。有用例 `reportsNotAvailableInsteadOfFakeNumbers` 兜底。
2. **异常口径单一**：`tasks.failed` 与 `abnormalTaskCount` 同源（每任务最新运行是否 FAILED），避免"异常 1 个但失败 2 个"的自相矛盾。
3. **最新运行用 `MAX(rowid)`**：时间以 `Instant.toString()` 存会省略末尾 0，字符串比较与真实时间不一致，沿用仓库既有教训。
4. **容量只查一次**：数值与状态同源，避免两次查询拿到不同 slot 快照导致"状态说有、数值说没有"。
5. **动作不重写**：任务详情的运行/补数/核对/版本仍打开 V0.2.0 的弹窗组件，权限判断、状态判定、二次确认与审计完全沿用。
6. **旧路由全兼容**：`/settings`→`/ops/environment`、`/audit`→`/ops/audit`、`/migrations`→`/migration`、`/`→`/overview`、未知路径→总览，均有路由用例。

#### 6. 已知偏差与未完成项（如实记录）

| 项 | 现状 | 原因 / 下一步 |
|---|---|---|
| 任务列表操作未收敛为「详情 + 启动/停止 + 更多」 | 仍保留全部按钮，并新增详情入口 | 现有 20+ 个用例直接点击 `task-runs/backfill/reconcile/edit/versions/validate/delete`；一次性改会造成大面积测试失效。计划单独一轮：新增 `更多` 下拉 + 统一改用例断言 |
| 数据源能力状态细分（JDBC/CDC/Stream Load 分项） | 未实现分项徽标 | 后端探测有 TCP→JDBC→FE HTTP 分级步骤，但**结果不持久化**，且无 binlog 权限探测；需先加持久化字段，否则只能靠"按需检测"弹窗 |
| Kettle 迁移摘要卡 / 问题清单 / 折叠映射 | 未实现 | 本轮聚焦 IA 与总览；现有列映射 chip 已在前一轮优化 |
| 审计列表摘要 + 详情抽屉 | 未实现（仍是表格内换行全文） | 同上，留待下一轮 |
| `HomeView.vue`（原环境自检） | 已不挂路由（保留文件与用例） | 内容已并入运维中心；文件待下一轮删除，避免同时改测试 |
| 指标接入（处理量/延迟/吞吐） | 未接入 | 需从 Flink metrics 或 Stream Load 回执落库，属 P2 |

#### 7. 回滚方式

```bash
# 前端/后端均在 git 工作区（未提交）
git checkout -- frontend backend        # 回到 V0.2.0 行为
# 重新部署
docker build -f deploy/docker/web/Dockerfile -t dataark/dataark-web:0.2.0 .
mvn -f backend/pom.xml -B -pl dataark-server -am -DskipTests package
cp backend/dataark-server/target/dataark-server.jar .loop/app.jar
docker compose --env-file .loop/compose.env -f deploy/compose/compose.loop.yml --profile web up -d --no-build --force-recreate dataark-server dataark-web
```

注：本地全栈使用 `deploy/docker/loop-server/Dockerfile` + 挂载 `.loop/app.jar`（镜像内**不打 jar**），因此后端改动只需重新 `mvn package` 并重建容器；`deploy/docker/server/Dockerfile` 面向生产，依赖私服产物，本地无 nexus 时构建会失败。

---

### V0.3.0 第二轮（P1 五项）

#### 1. 任务列表动作收敛（含用例改造）

- 列表主操作只保留 **详情 / 启动或停止 / 更多**；运行记录、历史补数、数据核对、数据浏览、编辑、版本、校验、删除收进「更多」内联菜单。
- 运行中的任务**不再渲染 disabled 的「启动」**，主操作直接换成「停止」——原来既显示「启动(禁用)」又显示「运行」，语义界限模糊且容易误点。
- 菜单用内联面板（绝对定位）而非 `el-dropdown`：dropdown 内容 teleport 到 body，Tab 顺序会跳出表格行，组件测试也要先触发 popper 才能拿到元素。
- 用例改造：`tests/task-list.spec.ts` 新增 `openMore()` 辅助，37 处点击改为「先展开菜单再点菜单项」；并新增两条用例断言「菜单展开前菜单项不在 DOM」「执行后自动收起」「详情跳转正确」。
- 结果：42 个用例通过（原 40 + 新增 2）。

#### 2. 数据源能力检测结果持久化 → 列表分项状态

- 新增迁移 `V023`→实际 `V022__datasource_capability.sql`：`sync_datasource.last_test_detail TEXT`（存探测步骤 JSON）。
- 新增 `DataSourceCapabilities`：把 TCP/JDBC/FE HTTP 步骤映射为 **JDBC / CDC / Stream Load** 三态，5 条单测钉住口径。
  - **CDC 恒为 NOT_TESTED**：平台没有 binlog 权限探测，不允许拿「UP」冒充「能 CDC」。
  - `SKIPPED`（前置失败）不算通过。
- 连接测试成功后回写明细；连接参数变更时**清空**旧明细（旧结果对新地址无效）。
- 列表「状态与能力」列显示 `JDBC 可用/失败/未检测`、`CDC 未检测`、Doris 额外显示 `StreamLoad`。
- 测试：`DataSourceCapabilitiesTest` 5 条 + 既有 `DataSourceApiTest/DataSourceRepositoryTest` 18 条通过。

#### 3. 审计详情抽屉 + 脱敏

- 新增 `src/utils/mask.ts`：`maskSensitive()`（口令/令牌/Bearer/Basic/连接串口令）+ `maskSummary()`（**先脱敏再截断**），9 条单测。
- 审计列表改为「详情摘要」单列 + 「详情」按钮；完整内容进抽屉（`audit-detail-drawer`）。
- 实测：行高 65–83px → **31px**；抽屉显示 `username=a***n`，列表与抽屉均无明文口令。
- 脱敏放在展示层而非落库层：审计记录必须保持完整可追责。

#### 4. Kettle 迁移摘要卡与「需人工确认」清单

- 报告顶部新增摘要条（步骤 / 可迁移表 / 字段映射 / 告警）。
- 新增「需人工确认（N 项）」折叠清单，合并三类来源：解析告警、不支持/降级步骤、`needsManualFix` 的表映射；每条给出**影响 + 处理建议**。
- 测试：`migration-view.spec.ts` 新增 1 条（8 通过）。

#### 5. 指标接入（Flink metrics → sync_task_run）

- 新增迁移 `V023__run_metrics.sql`：`sync_task_run.source_reads / sink_writes / metrics_at`（可空，NULL = 未采集）。
- `FlinkRestClient.jobMetrics(jobId)`：
  - 作业级 `/jobs/{id}/metrics` 取 checkpoint/重启/uptime；
  - 行数在**算子级**：`/jobs/{id}` 取 vertices，首顶点 `numRecordsOut` 之和 = Source 读取，末顶点 `numRecordsIn` 之和 = 进入 Sink；
  - 取不到返回 `null`（不是 0）。
- `CdcEngineClient.jobMetrics` + `CliCdcEngineClient` 实现（异常降级为 null，不影响状态机）。
- `TaskRunService.collectMetrics()` 挂到 `RunStatusScheduler` 的 30s 巡检；`RunRepository.updateMetrics` 用 `COALESCE` 保留上次成功值。
- 总览 `metrics.processedRows` 改为真实值，口径写明「Source 读取累计（非新增行数）」。
- **实测结果**：本地全栈运行中的 `loop-orders-cdc` 采集到 `sourceReads=29 / sinkWrites=30`，总览 KPI 显示 **29 行**（`state=OK`）。
- 踩坑记录：SQLite `INTEGER` 经 `rs.getObject()` 在值较小时返回 `Integer`，`(Long)` 强转抛 `ClassCastException` 被上层 catch 吞掉 → 页面一直显示「未接入」。改用 `rs.getLong + wasNull()`。

#### 本轮测试汇总

```
后端：mvn -f backend/pom.xml -pl dataark-server -am test -Dtest="OverviewSummaryApiTest,DataSourceCapabilitiesTest,DataSourceRepositoryTest,DataSourceApiTest,RunQueueApiTest,EngineSettingsApiTest" -Dsurefire.failIfNoSpecifiedTests=false
      → Tests run: 38, Failures: 0, Errors: 0 / BUILD SUCCESS

前端：pnpm vue-tsc --noEmit            → exit 0
      pnpm vitest run                  → Test Files 23 passed / Tests 203 passed
```

#### 仍未完成 / 已知限制

1. **增量延迟**仍未接入：需要采集 binlog 事件时间与处理时间两个时间戳，属独立工作项。
2. **吞吐趋势**仍是空态：需要在 `sync_task_run` 之外建按小时的指标采样表。
3. 数据源能力分项在本机环境显示「未检测」——因为该环境的两个数据源没有跑过连接测试（不是 bug）。
4. `HomeView.vue`（原环境自检）仍保留文件但未挂路由，待删除。

---

### V0.3.0 第三轮（收尾四项）

#### 1. 延迟与吞吐：采样表 + 真实值 + 趋势图

- 新迁移 `V024__run_metric_sample.sql`：`sync_run_metric_sample(run_id, task_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms)`，保留 7 天。
- `FlinkRestClient` 新增 CDC 延迟采集：按后缀匹配 `currentFetchEventTimeLag`（算子名动态，写死前缀换任务就取不到），取各 subtask **最大值**。
- `TaskRunService.collectMetrics()` 每次采集顺带落一条采样，`rows_delta` 在写入时算（重启后累计归零不写负数）。
- 总览三项指标全部改为真实值：
  - `processedRows` = 窗口内 `SUM(rows_delta)`；
  - `cdcLagSeconds` = 最近一条采样延迟（毫秒→秒，四舍五入到 0.1）；
  - `throughputTrend` = 按小时聚合，**无采样的整点不补 0**。
- 前端用**内联 SVG** 画折线（不引图表库）：折线 + 面积 + 数据点 `<title>` 悬浮、合计/峰值/时间范围。
- 实测：`cdcLagSeconds = 0.5s`（真实 480ms）、趋势图渲染 132px、作业空闲时 `processedRows = 0`（真实：窗口内无新增）。

#### 2. 迁移向导化：定位 + 确认后忽略

- 每条「需人工确认」问题可**定位**到对应映射行（滚动 + 高亮 2 秒）；只有映射类问题带定位按钮（告警/不支持步骤没有对应行）。
- 支持**「已确认，忽略」**：条目从清单移除，顶部显示「已忽略 N 项（仅影响本次查看，迁移结论未改变）」+ 恢复入口；全部忽略后显示明确空态。
- 忽略状态只存在组件内存：写库会让下一个人看不到真实告警。
- 实测：4 条问题（3 告警 + 1 映射）→ 定位后高亮 1 行 → 忽略后剩 3 条 + 恢复入口。

#### 3. 数据源保存后自动探测

- 新增 `DataSourceProbeConfig`（单线程池 `datasourceProbeExecutor`）。
- `DataSourceService` 在保存后通过 `TransactionSynchronization.afterCommit` 触发探测：**必须等事务提交**，否则子线程读不到刚写入的记录。
- 三个约束：提交后才跑、失败只记 debug 日志（不影响保存）、无凭据不探测（否则白污染成 DOWN）。
- 开关 `dataark.datasource.auto-probe-enabled`（默认 true），**测试 profile 关闭**——用例不该依赖外部数据库可达性。
- 新增 `DataSourceAutoProbeApiTest`：打桩探测返回成功 → 轮询等待状态离开 UNKNOWN → 断言 `UP` + `last_test_detail` 已落库。

#### 4. 清理与决策记录

- 删除 `frontend/src/views/HomeView.vue` 与其用例（内容已并入运维中心）。
- 新增两份 ADR：
  - `ADR-0048-task-row-action-consolidation.md`（动作收敛：为什么内联菜单而不是 el-dropdown、为什么运行中换成「停止」）；
  - `ADR-0049-overview-metric-definitions.md`（指标口径：null≠0、采样表设计、延迟取最大值、指标名后缀发现、三个真实踩坑）。

#### 本轮测试汇总

```
后端：mvn -f backend/pom.xml -pl dataark-server -am test \
      -Dtest="OverviewSummaryApiTest,DataSourceApiTest,DataSourceCapabilitiesTest,DataSourceAutoProbeApiTest,RunQueueApiTest,EngineSettingsApiTest,DataSourceRepositoryTest" \
      -Dsurefire.failIfNoSpecifiedTests=false
      → Tests run: 40, Failures: 0, Errors: 0 / BUILD SUCCESS

前端：pnpm vue-tsc --noEmit   → exit 0
      pnpm vitest run         → Test Files 22 passed / Tests 202 passed
```

#### 本轮修掉的两个「自己造出来的」问题

1. **峰值显示错误**：画图时为防除零把刻度上限钳到 1，展示层却复用了这个值 → 全 0 时显示「峰值 1 行/小时」，会让人误以为有流量。改为刻度用 `scaleMax`、展示用真实 `peak`，并加回归用例。
2. **KPI 文案残留旧口径**：处理量从"累计"改成"窗口增量"后，副标题仍写"Source 读取累计"。已同步为「窗口内 Source 读取增量（非落库行数）」。

---

### V0.3.0 第四轮：迁移向导闭环

#### 做了什么

把「需人工确认」里的**定位**升级为真正的编辑闭环：

```
定位到映射行 → 就地修改（目标表 / 列映射）→ 保存并重算草稿 → 用新草稿建任务
```

##### 后端：`POST /api/v1/migrations/{id}/draft`

| 行为 | 说明 |
|---|---|
| 整体替换 tables | 不做增量合并——"改了一半"的语义无法解释 |
| 重算 `needsManualFix` | 目标表为空、或一列映射都没有 → 仍标记需人工处理 |
| 重算 `migratable` | 无不支持步骤 + 无待修映射 + 至少一张表 |
| **report 保持不变** | 原始解析结果是事实记录，人工修改只影响 draft |
| 审计留痕 | `MIGRATION_DRAFT_UPDATE` 记录表数量 |
| 错误语义 | 记录不存在 404；空表清单 400（`@NotEmpty`）；无草稿的记录 400 |

##### 前端：映射行就地可编辑

- 目标表：`el-input`（占位提示 `ods.orders`）
- 列映射：每个 chip 的**目标列**可就地改名，可单条删除
- 「有未保存的修改」提示 + 「撤销修改」+ 「保存并重算草稿」
- **脏标记期间禁用「按草稿建任务」**：否则会用旧草稿建出与眼前映射不一致的任务（这是本轮最关键的正确性约束）

#### 关键实现细节

1. **编辑态是整体副本**，不与 props 双向绑定：props 是服务端事实，直接改会让"未保存的修改"和"已保存的草稿"混在一起，用户看不出改没改、也无法撤销。
2. **脏标记按 JSON 快照比对**，不是"输入框触发过就算改"——点进去又改回原值不算脏。
3. **`watch` 监听整个 record 而不是 record.id**：保存后父组件用新视图替换当前项，id 不变但内容变了；只 watch id 会导致"已保存却仍显示未保存"（实测踩到并修复）。
4. 保存后 `useMigrations.replace()` 同时更新 `current` 与列表项，避免左侧"可自动迁移/需人工确认"标签与右侧报告矛盾。

#### 测试与实测

```
后端：mvn -f backend/pom.xml -pl dataark-server -am test -Dtest="MigrationDraftApiTest" -Dsurefire.failIfNoSpecifiedTests=false
      → Tests run: 4, Failures: 0, Errors: 0
      （补齐目标表 / 留空仍需人工 / 空列映射仍需人工 / 404 与 400）

前端：pnpm vue-tsc --noEmit → exit 0
      pnpm vitest run       → 22 files / 208 passed（含 2 条新用例：编辑闭环、撤销修改）
      pnpm build            → ✓
```

**真实记录实测**（`mig_686b9be893ae4f41`，KTR 解析出 1 张表且 needsManualFix=true）：

| 阶段 | 观测 |
|---|---|
| 修改前 | sink=`t_order_master`，migratable=**false** |
| 改目标表为 `ark_demo.t_order_master_0` 并补 2 列映射 | 脏标记出现，建任务按钮**禁用** |
| 保存后 | migratable=**true**，needsManualFix=false，`report` 逐字节**未变** |
| 浏览器 | 徽标从「需人工确认」变「可自动迁移」，保存后脏标记消失、建任务恢复可用 |

#### 已知边界

- 列映射只能改目标列名与删除，**不能新增源列**（源列来自 Kettle 解析结果，凭空加列没有依据）。
- 不支持"新增表映射"：多表拆分由解析阶段决定，向导只负责修正已有表。
- 编辑不保留历史版本（草稿是单值覆盖）；需要审计追溯时看 `MIGRATION_DRAFT_UPDATE` 审计记录的表数量与时间。


---

## 附录 A：遗留与优化台账

> 用途：记录**已发现但不在当前修复阶段**的问题，供后续新开阶段排期。
> 规则：每条必须写清「现象/影响/建议做法/验收口径/建议阶段」，不允许只写一句「待优化」。
> 当前修复阶段内的缺陷不记在这里（它们直接修 + 补测试 + 写进 ADR/PRD）。

最后更新：2026-12-09（进度盘点：B69 闭环；路线图重排，0.3.0 打包与全链路验收提为 P0）

### 优先级说明

| 级别 | 含义 |
|---|---|
| P0 | 会导致数据错误或不可用，必须在下一个相关阶段解决 |
| P1 | 影响可用性/可运维性，应尽早排期 |
| P2 | 性能、体验、工程化改进 |

#### B67 多标签页错开时容量查询线性叠加，超出 R7 的 3 倍阈值【P2，2026-12-02】

- **现象**（R7 实测，见 ADR-0053）：单标签页自动刷新 15s = 8.0 次容量查询/分（人工 30s 点击 = 4.0，
  比值 2.0 通过）；但 **3 个标签页错开 5 秒时为 24.0 次/分 = 人工的 6 倍**。
- **原因**：`capacity()` 每次要打两次 Flink REST（`/overview` + `/taskmanagers`），
  而 `CapacityProbeCache` 的合并窗口只有 3 秒。同相位并发能被合并（实测 3 个同时请求 = 1 次查询），
  但浏览器的 ±15% 抖动让多个标签页几乎不同相位，缓存命中率接近 0。
- **影响**：多人/多开标签页的场景下 Flink REST 调用量按标签页数量线性增长。量级仍很小
  （3 个标签页 24 次/分 ≈ 每 2.5 秒一次），但对"≤3 倍"这条验收口径不公平。
- **建议做法**（二选一，未实施）：
  1. `dataark.overview.capacity-cache-seconds` 由 3 提到 **10**：错开 5 秒的标签页会有大量命中，
     代价是容量卡片最多陈旧 10 秒（准入路径不走缓存，不受影响）；
  2. `localStorage` 单主选举：只让一个标签页轮询，其余标签页通过 `BroadcastChannel` 共享结果。
- **验收口径**：3 个错开标签页的容量查询 ≤ 12 次/分（即不超过人工基线的 3 倍）。
- **建议阶段**：与 P3（关注即加速）一起做，或按现场实际多开情况决定是否做。

- **评估结论（2026-12-02）：两条都不做，保留为已知边界。**
  - 绝对值不成问题：单标签页 8 次/分（0.13 次/秒），3 标签页错开 24 次/分（0.4 次/秒）；
    Flink 自身 Web UI 打开一个 Dashboard 就在按秒级轮询 `/jobs/overview`、`/taskmanagers`。
  - 关键是**负载有结构上界**：缓存是「1 次加载 / TTL」，与标签页数量无关。
    TTL=3s ⇒ 最多 20 次加载/分 = 40 次 REST/分（0.67 次/秒），开 20 个标签页也超不过。
    所以 R7 的「3 倍」是**相对阈值**（检测放大器存在与否），不是压力阈值；无界放大才危险，这里没发生。
  - 方案 1（TTL 3→10s）：能把上界降到 12 次/分，代价是容量卡片最多陈旧 10 秒
    （准入路径不走缓存，不会误放行，只是观感偏差）。**收益不抵代价，暂不做。**
  - 方案 2（单主选举）：复杂度高（leader 交接、页面冻结/bfcache、多窗口/隐身），
    且只覆盖**同一浏览器**的多标签页——真实的"多人同时看"是不同机器，根本不适用。**不推荐。**
- **触发条件（满足任一再启动）**：① 生产观测到容量查询持续 > 1 次/秒，或 Flink JM CPU/GC 受其影响；
  ② 出现"多人多标签页"成为常态的使用模式。
  在此之前应**先加可观测**（Micrometer 计数器统计 Flink REST 调用），把"觉得多"变成"看到多少"。


| 级别 | 含义 |
|---|---|
| P0 | 会导致数据错误或不可用，必须在下一个相关阶段解决 |
| P1 | 影响可用性/可运维性，应尽早排期 |
| P2 | 性能、体验、工程化改进 |

#### ~~B66 本地 E2E 的 stub 作业被误判 LOST，长观察窗口的用例不稳定~~【已关闭 2026-12-02】

- **现象**：本机 `tests/e2e-browser/run.sh` 里，启动后的 run 在几秒内被平台判成
  `作业在 Flink 中已不存在，判为 LOST`（→ FAILED），于是「停止」按钮消失，
  凡是"启动后静置观察"的断言都会失败（V0.4 加自动轮询证据时暴露）。
- **根因（不是时序，是路径）**：`run.sh` 启动 stub REST 时把 `STUB_STATE_DIR` 传成了
  MSYS 路径 `/d/workspace/...`。**Python 是原生 Windows 程序，MSYS 只转换命令行参数、
  不转换环境变量**，它把该值解释成「当前盘符根下的 `d\workspace\...`」，
  于是 stub REST 读的目录与容器里 CLI 写的目录不是同一个 → `/jobs/{id}` 永远 404。
  容器里 CLI 写的是 `/stub-state`（挂载到宿主真实目录），REST 却在别处找，必然找不到。
- **为什么潜伏这么久**：旧流程在第一次状态巡检（2 秒）**之前**就点了停止，
  靠时序侥幸通过；一旦有人在启动后多等几秒（自动刷新验收正是如此）就必然踩到。
- **修复**：`STUB_STATE_DIR="$(native_path "$STATE_DIR")"`（`cygpath -m` → `D:/...`）。
- **验收**：本机全量 E2E 通过；诊断输出里 run 行状态稳定为「运行中」、
  停止后 1712ms 收敛为「已停止」；`/jobs/{id}` 与 `/jobs/overview` 能看到同一个作业。
- **顺带修掉的同类问题**：`browser-flow.mjs` 里"读一次就断言"的地方
  （活跃运行横幅、停止按钮）改为有界等待，避免真实网络的渲染竞态。

### 一、调度与容量（T006 暴露）

#### ~~B01 单 slot 集群并发提交会失败，缺少排队与配额~~【已关闭 2026-11-24】

- **现象**：T006 端到端验证中，前一个作业仍占着唯一 slot 时，新作业提交后 Flink 报
  `NoResourceAvailableException: Could not acquire the minimum required resources`，作业直接 FAILED。
- **影响**：现场若只有一个 slot（或 slot 已被占满），用户点「启动」会失败且不易理解原因；
  多个任务同时启用时没有任何排队或配额约束。
- **建议做法**：
  1. 提交前查询 `GET /overview` 的 `slots-available`，不足时进入「排队」状态而不是直接提交；
  2. 平台维护任务级并行度配额（每任务 max parallelism、全局 slot 预算）；
  3. 提交失败时给出可读原因（区分「集群容量不足」与「配置错误」），并支持自动重试排队。
- **验收口径**：单 slot 环境下连续启用 3 个任务，全部最终 RUNNING（排队推进），
  或在明确提示后拒绝，且 run 记录里能看出「等待资源 → 提交成功」的过程。
- **建议阶段**：新增「调度与配额」阶段（T011 之前）。

> **关闭说明（2026-11-24）**：已实现提交前置准入（集群 slots-available + 平台配额）、
> `QUEUED` 状态与 FIFO 推进、提交撞资源不足回队列、容量查询接口与界面横幅。
> 决策与实测缺陷（`created_at` 字符串排序导致插队 → 改 rowid）见 ADR-0011；
> 验收 H1–H11 由自动化测试覆盖，H12（真实单 slot 集群端到端）待补。
> 遗留：容量只按 slot 数判断不评估内存/CPU —— **已由 B16 解决**（ADR-0032）。

#### ~~B02 运行状态无自动巡检，只能手动刷新~~【已关闭 2026-11-25】

- **原现象**：`refresh` 只能手动触发；作业在 Flink 侧失败/被外部取消后，平台一直停在 RUNNING。
- **已交付**（ADR-0027）：`RunStatusScheduler` 每 30 秒巡检**活跃** run（终态跳过），
  失败/取消自动收敛；失败只在**状态变化**时写一条 `TASK_RUN_FAILED`
  （否则一个挂掉的作业一天能写 2880 条，把审计表冲垮）；
  顺带闭环 ADR-0026 遗留的「保存点仍在生成」——凭 `savepoint_trigger_id` 补回路径。
- **验收**：`RunStatusConvergenceTest` 8 例，含「Flink 侧取消 → 一个巡检周期内变 CANCELED」
  这条原始验收口径。
- **开关**：`dataark.engine.status-poll-enabled`（默认 true）、`status-interval-seconds`（默认 30）。
- **仍未做**：告警推送（只写审计+日志）；状态最长滞后一个巡检周期；不做多实例去重。

#### ~~B03 保存点目录未纳入统一管理与清理~~【已关闭 2026-11-25】

- **原现象**：保存点只是某个 run 的字段；下一次运行覆盖字段后，前面的保存点
  从平台视野里消失（文件还在 `/tmp`、HDFS 或 S3 上），没人知道、也没人清理。
- **已交付**（ADR-0028）：`sync_task_savepoint` 按 **path** 唯一登记（幂等）；
  停止成功与巡检补回路径时自动登记；提供清单接口与删除接口；
  删除由 Flink `/savepoint-disposal` 执行，`file://` 删除后**复查目录**，
  目录仍在则报 409 且不标 `DELETED`；被活跃运行使用的保存点拒绝删除。
- **验收**：`SavepointApiTest` 7 例（含「本地目录仍在 → 不谎报」与「删除失败原因可见」）。
- **仍未做**：**不做自动清理**（有意：保存点即恢复点，自动删可能删掉唯一回滚点）；
  备份策略（存储侧能力）；人工在集群上生成的保存点无法被发现。

#### ~~B04 同一任务不允许并行 run，切换期间存在空窗~~【已关闭 2026-11-25，后端+契约；真实双跑未验证】

- **原现象**：为防两个作业写同一张 Doris 表，平台在数据库层用部分唯一索引限制「同一任务最多一个活跃 run」，
  因此升级配置必须「先停再起」，窗口内该表停止同步。
- **影响**：对时效敏感的表不可接受；而并发提交又必须被拦住，两者不可偏废。
- **已交付**（ADR-0036）：
  - 「先起后停」切换：**启动新版本 → 新作业 RUNNING → settle 窗口 → 优雅停止旧作业**；
  - 失败方向永远在安全侧：新作业提交失败/挂掉/被取消 → `ABORTED`，**旧作业继续同步**；
    只有「旧作业已在停但停不干净（超时）」才 `FAILED`，消息明确要求人工处理；
  - **硬前提**：必须配置 `sequenceColumn`（ADR-0013/0014 实测无 sequence 并发写会回退），
    未配置直接 409 并给出「配 sequence」/「仍用先停再起」两条出路；
  - 数据库层不放松原不变量：`sync_task_run.switchover_id` 作为**例外开关**，
    普通活跃 run 仍每任务唯一，切换产生的 run 带标记才允许并存（V019 两个部分唯一索引）；
    切换结束清标记，若旧作业尚未终态会撞唯一索引——由数据库拒绝"不成立的完成"；
  - `DRAINING_OLD` 之后**拒绝取消**（此时取消会把两个作业都停掉 = 主动断流）；
  - 接口 5 个操作 + OpenAPI 契约（`OpenApiContractTest` 双向校验）+ `SwitchoverApiTest` 12 例
    （含直接插库断言「普通活跃 run 仍唯一、带切换标记才并存」）。
- **验收**：PRD §6.30（AE1–AE13 已验证）。
- **未验证**：**AE14** 真实 Flink+Doris 上的「双跑期间持续写入、切换后逐键无缺失无回退」——
  本机无集群，属 ADR-0016 那类必须真实环境才能证明的事项，**不宣称已通过**。
- **仍未做**：精确「追平判定」（settle 是下界，需引擎侧位点/指标）；
  同表被**两个不同任务**写的互斥（B04 原文另一条建议，属独立问题）；
  切换成功后无自动回滚。**界面入口已由 B64 补上**（运行弹窗内的切换区块）。

#### B69 JM 重建后只能逐个手工重提，没有批量恢复入口【P1，2026-12-08 **A1+A2+A3+B1+B2 全部完成**】

- **现象**：本项目没有启用 Flink HA。JobManager 一旦重建（容器 `up -d` 重建、OOM、节点重启、
  改配置后重新拉起），作业元数据随 JM 内存消失，**作业不会自己回来**。平台能把 run 收敛为
  `FAILED` 并写 `TASK_RUN_LOST` 审计，消息也说了「需重新提交」——但只能一个个人点「启动」，
  而且每次都要人自己判断「用哪个保存点」「这张表刚才有没有在跑」。现场几十个任务时，
  这既慢又容易判断错（重复全量、或从过期保存点恢复到错误位点）。
- **影响**：JM 重建是「一次故障 → 几十次人工操作」的放大。恢复得慢，表就滞后得久；
  判断错恢复源，会引入新的不一致。属可运维性缺口，不影响单任务正确性。
- **方案**：见 [ADR-0057](ADR/ADR-0057-jm-rebuild-job-recovery.md)。要点（已由业务确认）：
  1. **人工一键**，不做自动自愈——不可自愈的失败（权限、表被删）在自动模式下会变成重启风暴；
  2. **三级恢复源**：`checkpoint.external_path` → 同 `task_version` 的保存点 → **只报告、等人决定**；
     无恢复源时**不替人做全量重扫的决定**，界面必须把「重扫代价」摆出来；
  3. 候选判定**落库**（`sync_run_lost.from_status`），不靠 message 文案；
     排除用户主动停止（`from_status='STOPPING'`）与带 `switchover_id` 的 run；
  4. 恢复走既有 `launchInternal`：准入、`QUEUED` 排队、审计一个都不跳过；后台单线程顺序推进；
  5. 恢复期间禁止对该任务建补数（现有守卫只在「实时正在跑」时生效，空窗期是漏洞）；
  6. **本轮不做 Flink HA**（单机 Docker 加 ZK 不划算，且 HA 覆盖不了「JM 被重建 + 卷被清」「HA 未配好」）。
  重新评估条件：JM 重建每月 ≥1 次 / 现场升级为多机共享存储 / 恢复耗时超出可接受窗口。
- **验收口径**：AF1–AF12（见 ADR-0057「验收口径」）。核心几条：主动停止的任务不进候选；
  无恢复源的任务一行都不提交；10 个任务一键恢复时容量不足的正确排队；平台中途重启后可续且不重复提交。
- **建议阶段**：下一次「运行治理」迭代。实施顺序 A1（加标记 + 候选查询）→ A2（会话 + 单线程执行 + 审计 + 接口）
  → A3（前端面板）→ B1（实测 `external_path` 是否非空，决定「checkpoint 优先」这一级是否真的可用）
  → B2（三级降级 + 平台补挂 checkpoints 只读卷）。估时合计约 4 天。
- **A1 已交付（2026-12-08）**：
  - 迁移 `V031__run_lost.sql`：`sync_run_lost(run_id, task_id, from_status, lost_at)`，
    独立表 + `INSERT OR IGNORE`（幂等，重复巡检不覆盖首次丢失时刻）。**不动 `RunRecord` 的 13 处构造点**。
  - 两处 LOST 产生点都写标记：巡检 404（`from_status=RUNNING`）、停止时作业已不存在（`STOPPING`）。
  - `RunLostRepository#findRecoverable()`：**一条 SQL** 取全判定所需字段（JOIN 保存点与 checkpoint，
    不做 N+1）。五个过滤条件：`from_status='RUNNING'`、run 为 `FAILED`、无 `switchover_id`、
    是任务最近一次 run（`MAX(rowid)`，与 ADR-0049 的教训一致）、任务无活跃/排队 run。
  - 恢复源判定为**纯函数** `RecoveryService.chooseSource()`：checkpoint → 保存点 → NONE。
  - 接口 `GET /api/v1/recovery/candidates`（只读，**不提交任何作业**），返回
    `source` / `sourcePath` / `recommendedAction` / `versionChanged` / `notes`。
  - 证据：新增 14 例（`RecoverySourceChoiceTest` 6 + `RecoveryCandidateApiTest` 8）；
    `mvn clean verify` → 685 例全绿；`OpenApiContractTest` 2 例通过，并做了**负向验证**
    （临时删掉契约里的 path → 精确报出「控制器有、契约没有」，恢复后转绿）。
  - **写用例时抓到一处设计错误**：初版保存点匹配用的是「丢失 run 的 `task_version`」，
    而恢复实际按 `current_version` 提交——任务在丢失后被编辑过时，会拿到旧版本保存点按新映射恢复。
    已改为对齐 `sync_task.current_version`，用例断言固定在 `usesSavepointOnlyForSameVersion`。
  - 顺带：`SchemaMigratorTest` 的迁移指纹（数量 30→31、版本 `030`→`031`）被全量 verify 抓到，
    已按该用例的设计意图更新（它的作用就是防止「迁移没打进包」）。
- **A2 已交付（2026-12-08）**：恢复会话 + 后台单线程提交。
  - 迁移 `V032__recovery_job.sql`：`sync_recovery_job` / `sync_recovery_item`。
    「同一时刻只有一个未结束会话」用**常量表达式部分唯一索引**在库层面保证
    （`((1)) WHERE status IN ('PENDING','RUNNING')`，实测 SQLite 3.45 可用），
    并发创建时第二条直接失败，而不是两个都以为自己赢了。
  - 接口：`POST /recovery/jobs`（只计划，**不提交**）、`POST /{id}/start`（后台单线程）、
    `POST /{id}/cancel`、`POST /{id}/items/{itemId}/confirm`（全量重扫，**必须写 reason**）、
    `GET /jobs`、`GET /jobs/{id}`。
  - 执行：逐条走 `runService.submit(taskId, sourcePath)`——准入/排队/审计一个都不跳过；
    每条前重读会话状态（取消后不再提交下一个）；`QUEUED` 记为排队不记失败；
    `ApiException 409`（已有活跃 run 等）记 `SKIPPED` 而非失败。
  - 两条额外的安全闸门：**执行前重校版本**（计划后任务被编辑 → `SKIPPED` 并说明，
    不拿旧恢复源套新映射）；**补数守卫**（`hasPendingRecovery` → 409，决策 5）。
  - 平台重启：`RecoveryStartup` 把遗留 `RUNNING` 收成 `INTERRUPTED`，明细保留、可再次 start。
  - 证据：新增 9 例（`RecoveryJobApiTest`）；`mvn clean verify` → 694 例全绿；
    契约 6 条 recovery 路径全部覆盖，`OpenApiContractTest` 通过。
  - **一处需要说清的取舍**：`create()` 快照的是**当时全部候选**（一次会话处理所有）。
    这是运维视角（"这次 JM 重建影响了谁，就一起恢复"）；代价是没有"只挑几个"的入口，
    想排除某个任务只能在启动前取消整个会话。若现场出现"部分任务想延后恢复"，A3 再加勾选。
- **A3 已交付（2026-12-08）**：前端面板 `运维中心 → 作业恢复`（`OpsRecoveryView.vue` +
  `RecoveryConfirmDialog.vue` + `api/recovery.ts` + `types/recovery.ts`，路由 `/ops/recovery`）。
  - 界面守的是「不误导」：创建按钮文案写明**不提交作业**；启动/取消都要二次确认（说明后果）；
    `NEED_DECISION` 行只给「确认全量重扫」且弹窗内**原因必填**（写进审计）；
    `排队中` 与 `已提交` 分开显示（前者还要等容量）；终态会话不再显示可点的启动/取消。
  - 只有会话处于 `PENDING`/`RUNNING` 时才 3 秒轮询，跑完自动停（复用平台唯一的
    `useAutoRefresh`，带退避、标签页隐藏暂停、单飞）。
  - 证据：新增 9 例（`frontend/tests/ops-recovery.spec.ts`）——创建只调 `createJob` 绝不调
    `startJob`、二次确认取消则零请求、已有未结束会话时禁止再建、启动/取消成功与失败提示、
    终态不可启动、原因必填、`confirmFullRestart` 收到 `(jobId, itemId, reason)`；
    前端全量 **27 文件 / 267 例**通过，`pnpm typecheck` / `pnpm build` 通过（新页面为独立懒加载 chunk）。
  - 过程中两个实测结论（不是推断）：①Element Plus 的 `data-test` 会**透传到内部 `<textarea>`**，
    选择器写成 `textarea[data-test=...]`；②`el-dialog` 未设 `append-to-body` 时**就地渲染**，
    与 `extra-key-repair.spec.ts` 里那个 teleport 到 body 的弹窗不同，取元素要两处都找。
- **B1 实测完成（2026-12-08）**：用部署同款镜像（`dataark-server:0.2.9-cdc`，内置 Flink 1.20.1）
  起 JM+TM，按部署配置提交有状态作业逐项测量。**两条原推断被实测否定**：
  1. `external_path` **非空**（`file:/data/dataark/checkpoints/<jid>/chk-N`）——它与 retention 无关，
     只要 checkpoint 落到持久目录就有值；
  2. `file://` checkpoint **由提交端读取**（CLI 要读 `_metadata`），不是 JM 解析。
     平台容器不挂 checkpoints 卷时，恢复直接失败：
     `FileNotFoundException: Cannot find checkpoint or savepoint file/directory`。
  同时确认：JM 崩溃重建后作业全丢、checkpoint 文件仍在卷里；提交端挂上卷后
  `counts.restored=1`（真接上了）；未开 retention 时优雅取消会删掉 checkpoint 文件。
  **由此改了三处部署**：①`dataark-server` 挂 `dataark-checkpoints:ro`；
  ②Flink 加 `externalized-checkpoint-retention: RETAIN_ON_CANCELLATION`；
  ③`state.checkpoints.num-retained: 3`（实测用 `-D` 传给 `flink run` **不生效**，必须进集群配置）。
- **B2 已完成（2026-12-08）**：路径失效自动降级。
  - 提交**前**对 `file://` 恢复源做预检（复用 `SavepointPaths.preflight`，真查目录 + `_metadata`）——
    平台现在两个卷都挂了，能真查，不必等 Flink 报错。
  - 失效时：checkpoint → **自动改用同版本保存点**重试（明细 `source` 改写为 `SAVEPOINT`，
    审计与界面都看得出实际用了哪一级）；保存点**也会预检**，两者都失效或本来没有保存点
    → 记 `NEED_DECISION`（**不提交**，两个都失效时不再白提交一次）。
  - 分布式 scheme（hdfs/s3）预检 `checked=false` → 放行交给 Flink，不凭"看不到"否决合法路径。
  - 兜底：提交后 Flink 仍报状态文件不存在 → 同样记 `NEED_DECISION` 而非 `FAILED`
    （只认 `Cannot find checkpoint or savepoint` / `FileNotFoundException` 两种措辞；
    `does not exist` 太宽，会把"源表不存在"这类真故障误藏进 NEED_DECISION）。
  - **降级不等于自动全量重扫**：最后一级只改状态与说明，仍要人确认（决策 2）。
  - 证据：新增 5 例（`RecoveryJobApiTest` 共 14 例）——checkpoint 失效→退保存点且 `source` 被改写、
    都失效→`NEED_DECISION` 且零提交、两者同时失效→直接决策不白提交、保存点自己失效不再降级、
    **本地有效路径不被误判**；`mvn clean verify` → **699 例全绿**（server 612 / engine 52 / migrator 35）。
- **未验证**（不写成结论）：全量重扫的真实代价（只有 5M 行约 65 秒的证据）；保存点在"不挂卷"时
  是否同样失败（平台一直挂 savepoints，未暴露）。

### 二、数据正确性

#### ~~B05 Doris UNIQUE KEY 乱序覆盖策略未实测确认~~【已关闭 2026-11-24，实测确认】

- **现象**：T004 观察到 Doris 建表为 `UNIQUE KEY` + `enable_unique_key_merge_on_write=true`，无 sequence 列；
  T006 未做乱序写入实测。
- **影响**：CDC 乱序或补数与实时并发写时，旧值可能覆盖新值，核对会表现为「字段回退」。
- **建议做法**：在 T007/T008 显式构造「先写新值再写旧版本」场景确认行为；
  必要时引入 sequence 列（Doris 支持 `function_column.sequence_col`）并在建表属性中声明。
- **验收口径**：乱序写入后目标表保留期望版本；文档写明采用的版本策略与前提。
- **建议阶段**：T008（数据核对）前必须完成。

> **关闭说明（2026-11-24，真实 Doris 3.1.4 实测）**：
> 1. 普通 UNIQUE KEY 下**迟到的旧值确实覆盖新值**（v2 → v1），且三次写入全部 `Success`、无任何告警；
> 2. 加 `function_column.sequence_col` 后旧版本被拒（保留 v2）；
> 3. 平台已支持任务级 `sequenceColumn` 配置，并强制它必须出现在目标列映射里（否则保护会静默失效）；
> 4. 默认不自动加：源端不一定有可信单调列，不猜。
> 顺带修掉 T007 补数客户端的协议错误（POST → PUT + 100-continue + 307），原实现对着真实 Doris 会 100% 失败。
> 详见 ADR-0013；遗留：不配 sequence 的任务仍会回退，已文档化并由 T008 核对覆盖。

#### ~~B06 server-id 靠任务名哈希派生，存在碰撞可能~~【已关闭 2026-11-24】

- **现象**：T005 实现的 `deriveServerId(name)` = `5400 + (hash % 1000) * 10`，同集群两个任务可能撞区间；
  T006 只做了提交前两两比较（O(n)）。
- **影响**：撞区间后 MySQL CDC 报错或互相干扰；任务多时检测成本线性上升。
- **建议做法**：把 `server_id` 冗余到 `sync_task` 并建唯一索引；任务编辑界面提供显式配置 + 冲突即时提示。
- **验收口径**：两个任务无法保存相同的 server-id；界面上能看到当前占用情况。
- **实测补充（2026-11-24，B01 收尾时）**：集成测试里连续创建 ~30 个任务后出现偶发 409
  「server-id 冲突」——按生日问题估算 1000 个桶装 30 个任务的碰撞概率约 1/3。
  说明这不只是理论风险：**任务数上到几十个就会频繁撞车**，该条应从 P1 提升为 P0。
- **建议阶段**：「调度与配额」阶段。

> **关闭说明（2026-11-24）**：server-id 已提升为 `sync_task.server_id` 权威字段 + 唯一索引；
> 创建时留空自动探测分配、更新时留空保持原值、显式值冲突在保存阶段即被拒绝（含占用者名）；
> 唯一冲突异常翻译为 409（SQLite 特例已处理）；历史行由启动回填补齐。
> 决策见 ADR-0012，验收 I1–I11 由自动化测试覆盖。
> 遗留：分配空间 1000 个区间，任务上千时需扩展。

#### ~~B07 补数与实时同步的并发写未做协调~~【已关闭 2026-11-24，实测确认】

- **现象**：T007 的补数只负责历史区间写入，若同一区间正被 CDC 实时任务写入，
  两个写入源会按到达顺序互相覆盖（UNIQUE KEY）。
- **影响**：补数后字段可能被实时流的旧事件覆盖，核对出现偶发差异。
- **建议做法**：补数前置检查该任务是否在跑；提供「暂停实时 → 补数 → 恢复」的编排；
  或补数与 CDC 使用同一 sequence 语义。
- **验收口径**：补数与实时并行时，最终数据与源库一致（逐键校验）。
- **建议阶段**：T007 收尾 + T008 联合验证（本台账登记，不在 T007 强行解决）。

> **关闭说明（2026-11-24，真实 Doris 3.1.4 实测）**：
> 1. 无 sequence 列时并发写确实回退（CDC 写 v10、补数迟到写 v5 → 最终 v5）；
> 2. 有 sequence 列时交替写四次收敛到最大版本（ver=11）；
> 3. 平台已实现策略：**有 sequence 保护才允许并发，否则拒绝**（补数 create/start 与实时 submit 双向检查），
>    拒绝文案给出「先停另一侧」或「配 sequence 列」两条出路；
> 4. 补数界面在未配置 sequence 时直接提示覆盖风险。
> 详见 ADR-0014；自动编排（暂停→补数→恢复）已由 B18 实现（后端），见 ADR-0031。

#### ~~B29 多余键（EXTRA）没有修复入口~~【已关闭 2026-11-25，后端+契约；真实 DELETE 2026-12-08 已实测语法/影响行数/分块上限，并发与 sequence 列未验证】

- **原现象**：核对把差异分成四类，其中缺失键（补数）、字段差异（重同步）都有出口，
  **多余键没有任何出口**——源端删过、Doris 还留着的行只能人工连库删。
- **影响**：核对永远无法归零；而"顺手加个 DELETE 接口"又违反安全红线（删生产数据不可逆）。
- **已交付**（ADR-0037，PRD §6.31）：
  - **两步确认**：`POST /tasks/{id}/repairs` 只做「复核 + 落快照 + 预览」返回 `PENDING`，一行都不删；
    必须再 `POST /repairs/{id}/confirm` 才执行；
  - **批准落在请求里**：必须带 `acknowledgeDestructive=true` 与非空 `reason`（审计要回答"为什么删"）；
  - **删除依据是重新计算**：核对只存抽样差异（`sampleLimit`），用它删除等于修一部分；
    因此新增 `ReconcileService#scanExtraKeys`，用核对作业同一套参数重新扫描两侧取差集；
  - **执行前再复核一次**（最关键）：只删「计划时多余 ∧ 此刻仍多余」的键，源端已补回的计入
    `skippedKeys` **绝不删**；若一个都不剩，返回 `SUCCEEDED` 且删 0 行；
  - **删除前留快照**（键 + 映射列值）+ 审计 `REPAIR_CREATE/DONE/FAILED/CANCEL`；**不做自动回滚**；
  - **三道硬闸**：核对/复核被截断 → 409；单次上限 1000 键（每批 500）；键必须是整数（B28 未关闭）；
  - **SQL 单入口**：`JdbcDorisRowDeleter#buildDelete` 内部完成标识符白名单 + 反引号 + 整数重生成，
    调用方无法绕过校验拼 SQL（这条是写测试时改出来的设计缺陷，见 ADR-0037 §7）。
- **验收**：`ExtraKeyRepairApiTest` 16 例 + `JdbcDorisRowDeleterTest` 9 例（PRD §6.31 AF1–AF14）。
- **AF15 更新（2026-12-08）**：真实 Doris 3.1.4 上已验证 DELETE 语法/影响行数/分块上限（500、1000 键），
  并修掉非 MoW 表行数统计恒为 0 的问题（B68）。**仍未验证**的是删除与实时写入的并发交互、
  以及带 `sequenceColumn` 的表——这两项在集群上闭环前，仍不宜对外宣称"可安全自动修复"。
- **仍未做**：非整数主键（B28）；单次上限以上的批量；
  删除后自动再核对；失败自动重试（重试须重新复核并由人再确认）。
  **界面入口已由 B64 补上**（核对结果的「修复多余键（删除）」按钮）。

#### ~~B68 非 MoW（或开轻量删除）时，修复删除的行数统计恒为 0~~【已关闭 2026-12-08，真实 Doris 3.1.4 实测 + 修复】

- **现象**（真实 Doris 3.1.4，单 BE，`replication_num=1`）：下面两种表的 `DELETE` 会**真的删掉行**，
  但 `Statement.executeUpdate` 返回 **0**：
  1. `enable_unique_key_merge_on_write=false`（非 MoW）；
  2. `enable_unique_key_merge_on_write=true` **且** `enable_mow_light_delete=true`（MoW + 轻量删除，后补测发现）。
  默认的 MoW + `light_delete=false` 表返回正确的影响行数。
- **影响**：`JdbcDorisRowDeleter#deleteByKeys` 用影响行数累加 `deletedRows`，于是修复记录与审计会写
  「删了 0 行」而数据其实已删；运营会以为没删成功而重复确认。建表体检只校验「必须是 UNIQUE KEY」，
  不校验 MoW / light delete，所以这类表能通过体检、也能正常同步，问题只在点「修复多余键」时以统计口径暴露。
- **修复**（不是只加提示，是把数字变成真的）：
  1. `DorisKeyModel` 增加 `mergeOnWrite` / `mowLightDelete`（`null` = 未知，**不退化成 false**），
     由 `DorisDefinitionParser` 从 `SHOW CREATE TABLE` 的 PROPERTIES 解析——实测 3.1.4 会连默认值一起显式写出，
     所以「读不到」只可能是老版本或非 OLAP 表；
  2. `deleteAffectedRowsReliable()`：仅「明确 MoW 且未开 light delete」为真；
     **未知按不可信处理**——删除走计数口径，宁可多查一次也不写假数字；
  3. `JdbcDorisRowDeleter` 在每次修复开始时做**一次** `SHOW CREATE TABLE` 判口径
     （不是每块一次）：不可信则「先 `SELECT COUNT(*)` 再 `DELETE`」，计数与删除共用同一个
     `buildWhere(...)`，保证两条语句的筛选条件逐字一致；DDL 读取失败也走计数（不因读不到 DDL 而失败）；
  4. 建表体检新增 WARN `SINK_DELETE_COUNT_UNRELIABLE`（非 MoW 或开了 light delete 时提示，**不阻断**同步）；
  5. 前端 `DorisKeyModel` 类型补两个可选字段（`undefined` = 未知，与后端语义一致）。
- **证据**（先红后绿 + 真实实例）：
  - 真实 Doris 实测（临时用例，验证后删除：`TempRealDorisDeleteVerification`）：
    非 MoW 表删 4 行 → 平台返回 **4**（修复前会返回 0），剩余 `1,6`；
    light delete 表同样返回 4，剩余 `1,6`；MoW 普通表仍走影响行数（删 2 返 2）；
    删除不存在的键返回 0 且不报错。日志逐块可见 `匹配 2 行 / Doris 自报 0 行`。
  - 纯函数用例：`DorisDefinitionParserTest` 7 例（含真实 3.1.4 的 DDL 样例与「属性缺失=未知」）、
    `JdbcDorisRowDeleterTest` 9 例（计数与删除 WHERE 逐字一致、空键拒绝、口径真值表）、
    `SchemaCompatibilityTest` 13 例（非 MoW / light delete 各有告警、MoW 与未知不告警）。
- **仍未做**：非整数主键（B28）仍不支持；删除与实时写入的并发交互仍未在真实环境验证（属 AF15 剩余部分）；
  已有历史修复记录里的 `deletedRows=0` 不会自动纠正（那是当时的事实，不改写历史）。
- **顺带**：`buildWhere` 增加了「键列为空 / 键值为空即拒绝」的硬保护——没有筛选条件的 DELETE 是不可想象的事故。

### 三、性能与工程化

#### ~~B08 任务列表存在 N+1 查询~~【已关闭 2026-11-25】

- **现象（原）**：`TaskService.list()` 对每个任务各查一次版本、源/目标数据源（1 + 3N 次查询）。
- **已完成**：改为固定 **3 条**语句（任务 + join 取当前版本 + 按 id 批取数据源，500 个 id 一批）。
  **实测：30 个任务 = 3 条，120 个任务 = 3 条；旧实现为 364 条。** 见 ADR-0033。
- **测试**：`TaskListNPlusOneTest`（调用形状）、`TaskListQueryCountMeasurementTest`（真库数字）、
  `TaskListBatchQueryTest`（内容正确 + 120 个任务）。
- **仍遗留**：**列表分页未做**（原文提到）。任务上千后语句数仍是常数，但响应体会变大；
  分页涉及前端交互，单列后续项。
- **一条教训**：第一版用 `@Primary` 替换 `JdbcTemplate` 计数，注入未生效导致计数恒 0，
  「30 与 120 相等」会假通过。**测量类测试必须带自检**（ADR-0033）。

#### ~~B09 任务运行页缺少真实浏览器 E2E~~【已关闭 2026-11-25，本地门禁；未进 CI】

- **原现象**：运行记录弹窗、启动/停止按钮只有组件测试（jsdom），未在真实浏览器 + 真实后端跑过。
- **影响**：布局、轮询/刷新等交互问题只在真实环境暴露。
- **已交付**（ADR-0038）：
  - `tests/e2e-browser/run.sh` 一条命令编排：构建 → 假引擎 → 后端容器 → 造数 → 前端 dev → 浏览器脚本；
  - 后端跑在 Linux 容器里（平台用 `ProcessBuilder` 执行 `bin/flink-cdc.sh`，Windows 上跑不了），
    **生产代码零改动**——拒绝给 `CdcEngineClient` 加"假引擎"开关（测试后门会带来"假装提交成功"的假象）；
  - 假引擎是**外部进程 + 外部 HTTP**（假 CLI 打印 Job ID 并写状态、假 REST 实现四类端点），
    状态跨进程演化，时序结构与真实环境一致；
  - 浏览器走**真实登录**（前端路由守卫要求 token），并在启动前清 localStorage——
    否则会踩到"上一轮后端的 token 残留 → 守卫放行 → 401 → 踢回登录页"这条跳转；
  - 端口自动避让且互斥（本机 18080 被无关企业服务占用；曾因端口串了把自己当 Flink 报 404）。
- **验收**：`bash tests/e2e-browser/run.sh` → 8 条断言通过（登录 / 启动按钮 / 运行中 / 弹窗活跃横幅 /
  B64 切换区块真实渲染 / 停止按钮 / 收敛为已停止 / 关闭后列表不再运行中），逐步截图留证；
  `--no-browser` 提供纯 HTTP 冒烟，便于把环境问题与浏览器问题分开。
- **本任务抓到真缺陷**：运行弹窗**没有轮询**——点停止后只刷新一次（仍是 STOPPING），
  之后再也不刷新，用户永远看到"停止中"，必须手点刷新。已修为"存在非终态 run 时每 3 秒静默刷新"，
  并补了用假定时器的回归用例（126 例之一）。
- **仍未做**：**未进 CI**（ego-browser 是本机浏览器应用，CI 无此能力；要进 CI 需引入 Playwright，
  属新依赖决策）；只覆盖运行页主链路（补数/核对/切换/修复界面仍只有组件测试）。

#### ~~B10 干净克隆构建需要作为强制门禁~~【已关闭 2026-11-25】

- **原现象**：T006 中 `.gitignore` 的 `run/` 未锚定根目录，吞掉了整个 `task/run` Java 包，
  导致提交缺少核心实现；本地构建能过（文件在磁盘上），只有干净克隆才会暴露。
- **影响**：代码可能「看起来提交了、实际没进仓库」，而且没有任何反馈信号
  （当时 CI 还是空壳）。
- **已交付**（ADR-0035）：
  - `tests/ci/check-repo-completeness.sh`：扫描**源码扩展名 + 源码根**范围里
    未跟踪/被忽略的文件；被忽略时打印 `git check-ignore -v` 的命中规则与修法；
    同时审计 `.gitignore` 的**裸目录规则**（行尾 `/` 且不含内部 `/`），指出行号；
  - `tests/ci/clean-clone-build.sh`：克隆到临时目录（只含提交内容）→ 完整性检查 →
    后端 `mvn verify` → 前端 `install/typecheck/test/build`；支持 `--skip-*`、`--keep`；
  - `.gitignore` 14 条裸目录规则全部改写为显式深度（`/xxx/` 或 `**/xxx/`，文件头写明规则与事故背景）；
  - CI：`backend` job 第一步跑完整性检查（约 1 秒，比编译失败更直接指出原因）；
    新增 `clean-clone` job 显式 `git clone` 后构建，同时证明仓库可克隆。
- **验收**：`check-repo-completeness.sh` 在干净树通过；三类负向构造（未跟踪源码 /
  被忽略源码 / 裸规则 `run/`）均失败且信息精确；`clean-clone-build.sh` 在克隆内
  后端 409 例 + 前端 103 例 + 构建全绿。**忽略行为未回退**：`target/`、`node_modules/`、
  `dist/`、`/run/`、`/data/` 仍被忽略，而 `task/run/*.java` 保持可见。
- **仍未做**：只扫源码扩展名白名单（新增语言需手动加）；不检查 Git LFS/子模块；
  不装 pre-commit hook（本地靠 1 秒脚本自查）；`clean-clone` job 与既有 job
  有重复构建，CI 时长约翻倍。

#### ~~B63 文档与接口契约长期不同步~~【已关闭 2026-11-25】

- **原现象**：功能交付速度盖过了文档更新，出现一批互相矛盾的表述：
  1. `docs/openapi/dataark-api-v1.yaml` 停在 T002，缺保存点（B03）与编排（B18）共 **9 个操作**，
     而 `docs/API.md` 与控制器里都有——前端按契约对接会漏掉整块功能；
  2. PRD 状态表写「管理页面 T010 **未开始**」「T007 真实 E2E 待验证 G14」，
     但页面早已交付、G14 已在 ADR-0016 记录为通过；
  3. README 停在「T007 已交付」，路线图把 T004–T007 同时列成"已交付"和"待做"两遍；
  4. `docs/API.md` §14「未实现接口」列着早已实现的 `validate`/`runs stop`/`reconciliations`；
  5. PRD 缺少 B02/B03/B08/B14/B16/B24/B62 的验收章节（只有 ADR 与 API.md 有）；
  6. 7 处 ADR 互相引用指向不存在的文件名（分布在 6 个文件，如 `ADR-0016-slot-budget.md`）。
- **影响**：不影响运行，但会误导排期与联调，且"下次记得改"没有约束力——
  本轮之后仍会漂移。
- **已交付**：
  - OpenAPI 补齐 9 个操作与 6 个 schema，`info.description` 不再写"CDC/补数未实现"；
  - `OpenApiContractTest` **双向**校验「控制器有 → 契约必须有」「契约有 → 控制器必须有」，
    带数量自检（解析失效即失败），并做过**负向验证**（删掉一个 path 会精确报出缺失项）；
  - PRD 补 §6.22–6.28（B02/B03/B08/B14/B16/B24/B18+B62）与 §8 未闭环清单；
    状态表、§6.3 T004 结论、文末"只允许 T001–T003"的过期限制一并修正；
  - README 重写状态区与路线图（已交付/未闭环两张表），模块表里 `dataark-migrator` 从"未开始"改为已交付；
  - API.md §14 改为"实现状态与新增接口流程"；ARCHITECTURE 补 §8.1 汇总并修正过期标注；
  - RUNBOOK 新增 §10.10 运行治理（状态巡检/保存点/排队/编排），修正"保存点只支持 file://"
    与"超时需手动刷新"两条过期说明；
  - 修复 6 处 ADR 交叉引用。
- **顺带修掉的真缺陷**：编排视图的 `active` 是 record 普通方法，Jackson 不序列化，
  而前端 `canCancel()` 依赖它 → 进行中的编排「取消」按钮一直禁用。
  已加 `@JsonProperty("active")`，由接口测试与契约测试双重守住（§6.28 AC10）。
- **验收**：`mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test` 2 例通过；
  删除任一 path 后该测试立即失败并报出缺失项（负向验证）；全仓 markdown 链接检查 0 失效。
- **仍未做**：PRD/ARCHITECTURE 的正文（非状态部分）没有随 T007–T011 逐节重写，
  只在 §8/§8.1 做汇总；`docs/PERF.md`、`docs/SIZING.md` 未复核。**文档门禁只覆盖契约路径一致性，
  不覆盖文字矛盾**——后者仍需人工复核。

#### ~~B11 审计日志无查询接口~~【已关闭 2026-11-25】

- **原现象**：`sync_audit_log` 只写不读（T002 起），只能连库 `SELECT` 才能看到。
- **已交付**（PRD §6.18，ADR-0022）：
  - `GET /audit-logs` 按动作/对象/时间/操作者/结果/关键字过滤，`LIMIT/OFFSET` 分页 + 独立 `total`；
  - `GET /audit-logs/actions` 动作清单供下拉；前端 `/audit` 页面（菜单仅 ADMIN，后端 403 兜底）；
  - 时间戳改为**固定宽度**（9 位小数 UTC），字典序 == 时间序，否则范围过滤与排序会错；
  - `V012` 补三条索引（`created_at`/`actor`/`action`）；
  - 保留期：`deploy/scripts/audit-retention.sh`，**默认 dry-run**，`--days` 下限 30，`--apply` 才删；
  - 平台**不提供**任何修改/删除审计的接口（可改的审计等于没有审计）。
- **验收**：`AuditLogApiTest` 10 例 + 前端 8 例 + `SchemaMigratorTest` 索引断言 +
  `tests/backup-restore/run.sh` 5 项保留期断言 + `tests/auth-smoke/run.sh` 6 项审计查询断言。
- **仍未做**：读审计不入审计（决策见 ADR-0022 §4）；越权 403 留痕已由 B42 补齐。
  审计**不自动清理**（刻意，删除必须是有人明确决定的动作）。

#### ~~B12 平台无鉴权（仅内网假定）~~【已关闭 2026-11-24】

- **原现象**：所有接口无认证；`created_by` 固定 `system`。
- **已交付**（PRD §6.16，ADR-0020）：
  - BCrypt 口令 + 不透明 token + **服务端内存会话**（登出即刻失效，可批量踢人）；
  - 三角色最小授权：ADMIN / OPERATOR / VIEWER；`/auth/**` 自助接口对 VIEWER 开放；
  - 账号枚举防护（同一文案）、恒定时间比较、5 次失败锁定 15 分钟；
  - 审计记录真实登录事件（用户名脱敏），初始密码写受限文件而非日志；
  - 验收：`AuthApiTest` 13 例 + `tests/auth-smoke/run.sh` 24 项真实进程断言 + 前端 12 例。
- **仍未做**：多实例共享会话（B37）、token 续期（B38）、强制改初始密码（B39）、会话管理界面（B40）。
- **备注**：B12 交付时 `created_by` 仍固定 `system`，业务动作的操作者归属由 B41 补齐（已关闭）。

### 四、小问题（随手可改）

| 编号 | 现象 | 建议 | 级别 |
|---|---|---|---|
| B13 | Doris `BUCKETS AUTO` 解析后 `buckets=null`，界面只能显示「自动」 | 增加 `bucketsAuto` 标记，界面明确区分「AUTO」与「未解析」 | P2 |
| ~~B14~~ | ~~保存点/恢复只在 `file://` 验证过~~【已实现 2026-11-25，**端到端 HDFS/S3 恢复未验证**】 | 平台侧已支持多 scheme 校验、停止时自带 triggerId 取回 Flink 实际路径并落库、预检提示；真实写/读需按 RUNBOOK §10.9 实测，见 ADR-0026 | 待实测 |
| B15 | 前端 Element Plus 深路径按需引入，升级易碎 | 升级时跑一次「构建 + 冒烟」清单，或改用官方 unplugin 自动解析 | P2 |
| ~~B16~~ | ~~排队只按 slot 判断容量/无超时/依赖 rowid~~【已关闭 2026-11-25】 | 容量评估加入**内存余量**（取不到则降级并如实标注）、排队**超时**（默认 1h，留痕）、FIFO 改为**显式序号** `queue_seq`；**故意不预估单作业内存**（算不准，不做假精度）；**优先级未做**（缺产品语义），见 ADR-0032 | — |
| B17 | 排队推进是 20s 轮询，资源释放后最多等一个周期 | 改为「作业结束事件 + 兜底轮询」双通道 | P2 |
| ~~B18~~ | ~~「暂停实时 → 补数 → 恢复」自动编排未实现~~【后端已交付 2026-11-25；界面入口见 B62】 | 状态机 + 失败补偿（补数失败仍恢复实时）+ 人工确认（PENDING 不执行）+ 巡检推进可重启恢复，见 ADR-0031 / API §10.8.1 | — |
| ~~B62~~ | ~~编排没有产品界面入口~~【已关闭 2026-11-25】 | 运行弹窗新增编排区块：建参数（PENDING，不执行）→ 确认（按钮文案写明会停实时）→ 状态与失败原因展示 → 失败按类型给动作（FAILED_RESUME 可重试恢复，FAILED_BACKFILL 只提示已恢复） | — |
| ~~B64~~ | ~~B04 切换与 B29 修复都只有 API，没有界面入口~~【已关闭 2026-11-25】 | ① 运行弹窗新增切换区块：新建（只落 PENDING）→ 确认（危险确认框写明"双跑、资源翻倍、不能中止"）→ 状态与失败说明；`DRAINING_OLD` **故意不显示取消按钮**。② 核对结果新增「修复多余键（删除）」：勾选风险 + 填原因 → 只生成计划 → 展示要删的键与快照 → 二次确认才执行 → 展示实际删除行数与跳过数。组件测试 22 例（切换 11 + 修复 10 + 入口开关 1） | — |
| B19 | 并发拦截只管平台侧写入；外部直写 Doris 无法感知 | T008 核对兜底，并在文档中声明边界 | P2 |
| ~~B20~~ | ~~核对差异 → 生成补数（PRD 的「补数联动」）~~【已关闭 2026-11-24】 | 已实现 `KEYS` 模式 + `POST /tasks/{id}/backfills/from-reconcile`，见 ADR-0018 | — |
| ~~B21~~ | ~~核对是全量扫描、单线程、单次硬上限 50 万键，500 万行必须人工切 10 次~~【已关闭 2026-11-25】 | 已实现分片核对：`shards` 切 N 片、`retry` 只重跑失败片、容量 = shards × maxKeys，见 ADR-0023 / PRD §6.19 | — |
| ~~B22~~ | ~~核对只比映射列，未比对 schema（列类型/精度/缺失列）~~【已关闭 2026-11-25】 | 已实现核对前 schema 对比：ERROR（缺列/类型族不同）判发现差异，WARNING（容量收窄）仅提示；含 Doris 方言校正，见 ADR-0024 / PRD §6.20 | — |
| ~~B23~~ | ~~真实 E2E 靠人工搭环境，未纳入常规门禁~~【已关闭 2026-11-24】 | 已提供 `tests/e2e/run.sh` 一键脚本（见下方关闭说明） | — |
| ~~B24~~ | ~~真实 E2E 数据量仅 5000 行~~【已关闭 2026-11-25】 | E2E 支持 `E2E_ROWS` 造数（默认仍 5000）；百万行 83 项断言全绿，实测补数 5,643~7,712 行/秒、百万键核对 20.3 秒，见 PERF.md §0 / SIZING §3.1 | — |
| ~~B25~~ | ~~Kettle 迁移只产出单表直连草稿~~【已关闭 2026-11-25】 | 按跳线连通分量拆分：一读多写拆成 N 条、独立链路各一条、**多读一写（JOIN）拒绝产出映射**（旧行为会生成错草稿）；缺跳线时退化为整组并提供人工确认提示，见 ADR-0030 | — |
| B26 | Kettle 变量（`${VAR}`）与连接参数未替换，报告中只提示 | 解析 job/trans 的 parameters 与 kettle.properties 覆盖 | P2 |
| B28 | 非整数主键（UUID/字符串/组合键）无法按差异键补数 | 需要一套安全的字面量转义规则（不能靠拼接），或改用「导出差异键→区间」策略 | P2 |
| B30 | 补数完成后未自动触发核对确认 | 补数成功 → 自动建一次核对作业（同参数），结果通知用户 | P2 |
| B31 | 分片 `attempts` 只反映本轮尝试，历史累计次数不可见 | 增加 total_attempts 列（V011），重试时累加而非清零 | P2 |
| B32 | `strict_mode` 固定开启，未提供「放宽并记录过滤行」的显式配置 | 需要时增加作业级开关，且必须把过滤行数写进结果，不能只放宽 | P2 |
| B33 | 分片失败原因只有 `last_error` 文本，缺结构化分类（类型/长度/权限/网络） | 解析 Doris 错误码归类，便于批量排障 | P2 |
| B34 | 压测只到 100 万行（B24），PRD 的 500 万行基线未验证。**分级口径见 PRD §8.1**（L1 上线前平台侧 / L2 上线后产能承诺）。**2026-11-26 L1 已闭环**：本机 Docker（单 BE、replica=1、全部组件同网络、本地 NVMe）跑完 5M 全流程，退出码 0——补数 **5,000,000 行 / 64.8s → 77,182 行/秒**（作业自报与 `COUNT(*)` 一致）、核对 **5,000,000 键 / 34.4s → 145,298 键/秒**（差异 0/0/0）、平台内存峰值 **1,732 MiB**（`-Xmx2g`，约 85%）。细节与"不可与 1M 基线直接比较"的原因见 [PERF.md §5.9](PERF.md) | **L2（未做）**：3BE + replica 3 + 安静主机 + 低峰窗口，产出可对外承诺的吞吐/线性度（PERF.md §5.5） | L1 已闭环 / L2 待做 |
| ~~B65~~ | ~~Stream Load 超时/状态不一致~~【已关闭 2026-11-26】**先证伪再修**：探针实测 1 秒超时 → 1019ms 抛错，`HttpRequest.timeout` **是生效的**，原判断「超时形同虚设」错误（栈里停在 `HttpClient.send` 只是慢：每批 1000 行约 5 秒）。真缺陷是**执行期间看不见进度**：分片 `rows_loaded`/状态只在结束时写一次，5M/12 片每片要跑 30-40 分钟，期间接口一直 `PENDING`+0 行 → "在推进"与"卡死"无法区分。修复（ADR-0039）：进入分片即落 RUNNING；每 10 批或每 2 秒（先到者）落进度；作业级 rowsLoaded 同步推进；超时错误改为明确「结果未知，重试按 label 幂等」。红绿验证：stash 掉修复后新用例报 `expected: "RUNNING"`，恢复后转绿。前端无需改动（`SHARD_STATUS_LABEL.RUNNING` 早就存在）。**未做**：单分片耗时本身（属环境/规模问题）；多分片并行时的写库频率评估 | 已闭环，见 ADR-0039 | P1 |
| B35 | 备份未做「定时 + 异地 + 保留策略」的自动化，依赖人工执行 | 提供 cron/系统定时示例与保留清理脚本 | P2 |
| B36 | 未做日志脱敏的**运行期**断言（只有源码扫描 + API 断言） | 加日志采集侧测试：跑一组请求后扫描日志文件，确认无明文凭据 | P2 |
| ~~B27~~ | ~~迁移草稿没有「一键创建任务」入口~~【已关闭 2026-11-24】 | 已实现前端预填（`/tasks?draftFrom=` + 弹窗预填），见 ADR-0018 | — |

### 五、鉴权与审计（B12 / B41 遗留）

> B12（鉴权）与 B41（操作者归属）关闭时，把「明确不做」的部分登记在此，
> 避免它们只存在于对话记录里。

#### B37 会话存在进程内存，多实例部署不共享【P1，已确认暂不排期】

- **现象**：`SessionStore` 用 `ConcurrentHashMap` 保存会话。多实例部署时每个实例各有一份，
  负载均衡把用户的下一个请求打到另一台就会 401。
- **影响**：**横向扩展前必须先解决**，否则表现为「随机掉登录」，且极难复现排查。
- **当前处置（2026-11-25）**：业务方确认**不打算多实例部署**，因此本轮不去做共享存储，
  而是把「**仅支持单实例部署**」写成明确约束并落到文档：
  - `docs/RUNBOOK.md` §10.0（部署形态章节，含逐组件原因与错误做法）；
  - §10.1 上线检查清单新增「部署为单个后端实例」一项；
  - `docs/RUNBOOK.md` §10.7 已知限制表；
  - `README.md` 部署章节。
- **未解决的连带项**：排队推进（B01 的 `RunQueueScheduler`）与运行状态巡检在进程内驱动，
  多实例会**重复推进同一批队列/重复刷新同一批作业**；这部分即便将来会话改成共享存储也必须单独
  加分布式锁，不能只解决会话。
- **建议做法**（需要扩容时）：会话换 Redis 等共享存储 + 调度加分布式锁/选主；
  或者做成「只有主节点跑调度，其余只读」的形态。
- **验收口径**：起两个实例 + 负载均衡，同一 token 交替访问两个实例均 200；登出后两边都 401；
  队列推进在两个实例同时运行时不会重复提交同一 run。
- **建议阶段**：横向扩展前（当前明确单实例，可继续用）。

#### B38 token 无续期，12 小时后需重新登录【P2】

- **现象**：`SessionStore.TTL` 固定 12 小时，到期即失效，无滑动续期或 refresh token。
- **影响**：长时间操作（如盯一个大表的核对/补数）可能中途被踢出，丢掉正在看的结果。
- **建议做法**：加「剩余有效期低于阈值时自动续期」的滑动窗口，或独立的 refresh token；
  续期本身要落审计，避免 token 无限延长。
- **验收口径**：活跃会话超过 12 小时仍可用；完全空闲超过 12 小时失效；
  续期不改变 token 所属用户与角色快照策略。
- **建议阶段**：B37 一并做（共享存储天然带 TTL）。

#### B39 未强制修改初始密码【P2】

- **现象**：`AdminBootstrap` 生成初始密码后仅**提示**「请登录后立即修改」，不强制。
- **影响**：初始密码可能长期留存（文件被复制、被遗忘在部署目录），等于长期后门。
- **建议做法**：`sync_user` 增加 `must_change_password` 标记；为真时除 `/auth/me`、
  `/auth/password` 外一律返回 403 并提示先改密；改密后清除标记。
- **验收口径**：用初始密码登录后除自助接口外全部被拒；改密后恢复正常；标记落库且可审计。
- **建议阶段**：上线前（若初始密码由运维分发则更需要）。

#### B40 无会话管理界面【P2】

- **现象**：`SessionStore` 已具备 `revokeAllOf` 与单用户会话上限，但没有界面查看/踢除在线会话。
- **影响**：应急响应（怀疑账号被盗）只能改密或重启进程。
- **建议做法**：ADMIN 可见「在线会话」列表（用户、创建时间、到期时间、当前会话标记），
  支持单个/按用户踢除；**不展示 token 明文**。
- **验收口径**：踢除后该会话下一个请求 401；操作落审计；列表不泄漏 token。
- **建议阶段**：B37 之后（共享存储后会话列表才有全局意义）。

#### ~~B41 业务审计与任务版本的操作者固定为 `system`~~【已关闭 2026-11-24】

- **原现象**：`AuditLogRepository` 与 `TaskService.versionRecord()` 把操作者写死 `"system"`；
  任务创建/修改/删除**完全没有审计**；`result` 恒为 `SUCCESS`（连登录失败也是）。
- **已交付**（ADR-0021）：
  - `ActorContext`（ThreadLocal）由 `AuthFilter` 在会话解析后写入并在 `finally` 清理；
  - `actor` 只取服务端会话，**不读请求头**；`system`/`anonymous` 禁止注册为用户名；
  - 后台线程（调度/异步）一律记 `system`，不伪造发起人；完成记录可按 `object_id`
    关联到发起动作，还原「谁发起 → 何时完成」；
  - 登录/登出显式归属（登录时还没有会话，必须先取身份再撤销）；
  - `result` 区分 `SUCCESS`/`FAILED`；补齐 `TASK_CREATE`/`TASK_UPDATE`/`TASK_DELETE`；
  - 任务版本 `created_by` 记真实用户（界面「操作者」列不再是 `system`）。
- **验收**：`ActorAttributionTest` 12 例 + `auth-smoke` 24 项（含 5 项归属 + 6 项审计查询）+ E2E 新增归属断言。

#### ~~B42 拒绝类操作（403 越权）不留痕~~【已关闭 2026-11-25】

- **原现象**：`AuthFilter` 对 `VIEWER` 写操作的 403 **不写审计**；控制器抛
  `ApiException.forbidden` 的那些 403 同样不入库。无法回答「谁一直在尝试越权」。
- **已交付**（ADR-0025，PRD §6.21）：
  - 外层过滤器 `DeniedAccessAuditFilter` 观察响应状态 403（同时覆盖过滤器层与控制器层，
    不改任何业务代码）；操作者只取服务端会话，拒绝前由 `AuthFilter` 登记到请求属性；
  - 按「操作者+方法+路径+原因」聚合到 60 秒窗口：**首次立刻落库**（只试一次也已留证），
    后续只计数，定时任务每 15 秒把次数回写 `detail`（`count=N`）；
  - 实测：21 次越权 → **1 行** `count=21`；100 次 → 1 行 `count=100`（写放大可控）；
  - 内存键上限 1000，超限丢弃并计数告警（不让审计机制自己成为内存风险）；
  - 401 不记录（无可信身份）；`objectId` 只含方法与路径，**不含 query string**，
    detail 不含 token/密码；
  - 审计页把 `ACCESS_DENIED` 显示为「越权被拒」并带标记，查询复用 B11（`?action=ACCESS_DENIED`）。
- **验收**：`DeniedAccessAuditTest` 6 例 + `DeniedAccessRecorderTest` 5 例 +
  `auth-smoke` 6 项（真实进程）+ 前端 2 例。
- **仍未做**（有意）：不做自动封禁（锁号策略需业务确认，误封代价高于漏记）；
  计数尽力而为（重启丢失当前窗口未回写增量）；只按状态码识别。

### 与阶段计划的对应

| 阶段 | 本台账条目的状态（2026-12-08） |
|---|---|
| T007（历史补数） | 已交付（label 幂等 + 断点续跑）；B05/B07 均已关闭（ADR-0013/0014） |
| T008（数据核对） | 已交付；B20/B21/B22 均已关闭 |
| 调度与配额 | ~~B01~~、~~B06~~、~~B03~~、~~B16~~（均已关闭） |
| T011（交付） | ~~B02~~、B11、B12、~~B03~~、~~B14~~（端到端待实测）；~~B10~~（已关闭） |
| 文档与契约 | ~~B63~~（已关闭：新增接口必须同时改 API.md 与 OpenAPI，由契约测试守住） |
| 工程化门禁 | ~~B10~~（已关闭：未跟踪源码扫描 + 干净克隆构建，见 ADR-0035） |
| QA/工程化 | ~~B09~~（已关闭：本地浏览器 E2E，未进 CI）、B13、B15（B08 已关闭） |
| 升级切换 | ~~B04~~（已关闭：后端+契约+B64 界面入口；真实双跑未验证） |
| 数据修复 | ~~B29~~（已关闭：两步确认+执行前复核+快照+审计+B64 界面入口；真实 DELETE 2026-12-08 已实测语法/影响行数/分块上限，删除与实时写入并发未验证；仅整数主键） |
| 未闭环 | B34 的 **L2**（产能承诺；L1 已于 2026-11-26 闭环） |
| 已交付 | **B69** JM 重建后的作业恢复（ADR-0057）：A1 标记/候选 + A2 会话/单线程提交 + A3 运维界面 + B1 实测（含部署挂卷与 retention）+ B2 失效降级 |
| 已交付 | **B70** 统一登录（SSO，ADR-0058）：票据换 identity、白名单放行、自动建只读账号、落地页 + 接口；**假身份源**验证（真实身份源未联调，U1/U4/U5 未验证） |
| 已交付 | **B71** 用户管理（P0b，ADR-0058 决策七）：`PATCH /users/{id}`、重置密码、用户管理页、最后一个可用 ADMIN 护栏；这是 B70 白名单的前提功能 |
| 未闭环 P2 | B13、B15、B17、B19、B26、B28、B30–B33、B35、B36、B38–B40、B67 |

> **B23 关闭说明（2026-11-24）**：`tests/e2e/run.sh` 一键跑完「起隔离 MySQL → 造数 → 建 Doris 库表 →
> 起平台 → 补数 → 四轮核对 → 断言 → 清理」，23 项断言覆盖 ADR-0016 的 4 个真缺陷（B24 后扩展到 83 项、
> 支持 `E2E_ROWS` 百万行）。
> 已做**负向验证**：把 label 修复临时回退后脚本 rc=1，并精确报出 `4000/5000`、`read=1250 loaded=1000`、
> 核对 `缺失键 1000`；恢复后 rc=0。脚本不依赖 Doris 凭据入库（只读环境变量），失败也会清理。


---

## 附录 B：历史验证记录

> 以下为部署与现场验证时的原始记录，保留作为证据，不代表当前版本的持续状态。

### B.1 跨网测试环境部署验证（原 DEPLOY-CROSS-NET §13）

#### 13. 本次交付的验证状态（不吹牛）

##### 13.1 已在本机真实验证（不是推演）

| 内容 | 实测结果 |
|---|---|
| 两个镜像真实构建（linux/amd64） | ✅ `dataark-server` 193 MB、`dataark-web` 75.6 MB，`docker build` 退出码 0 |
| `docker save` 打包 | ✅ 产物 98 MB 未压缩 tar（本机无 gzip，自动降级，`docker load` 正常） |
| 打好的包能被 `docker load` | ✅ `Loaded image: dataark/dataark-server:0.2.0` / `dataark-web:0.2.0` |
| **服务器端部署脚本全流程**（本机模拟同构环境实跑） | ✅ `load` → `compose up -d --no-build` → 后端 `healthy` |
| 后端健康接口 | ✅ `{"status":"UP","version":"0.2.0","javaVersion":"21.0.13.1"}` |
| 前端经 Nginx 反代 | ✅ 页面 HTTP 200，`/api/v1/health` 透传正常 |
| 生成的凭据可用 | ✅ 主密钥 44 字符（合法 32 字节 Base64）；用生成的密码 `POST /auth/login` 返回 `code=OK` + token |
| `check` 无副作用 | ✅ 不创建任何目录 |
| `.env` 生成（端口/镜像坐标/JVM 收敛/凭据） | ✅ 对真实 `.env.example` 改写，行数不变 |
| `pack-upload.sh` 打包 | ✅ 1.95 MB，无 node_modules/target/.git/.env |
| `local-mysql.ps1` 语法（PowerShell 5.1） | ✅ AST 解析通过（UTF-8 BOM，避免中文乱码） |
| 服务器 → 本机跨网回连 | ✅ <server-ip> → <dev-machine-ip>:13306 TCP 握手成功（经网关 <gateway-ip>） |
| 服务器环境（端口/防火墙/外网） | ✅ 18098/18099 空闲、`INPUT ACCEPT`、外网 HTTP 200 |

##### 13.2 实跑中发现并修复的 3 个真实缺陷

| # | 缺陷 | 不修的后果 | 状态 |
|---|---|---|---|
| 1 | Dockerfile 只复制 `dataark-server`，缺 engine/migrator 模块 | `docker build` 必然失败（本机与服务器都会失败） | ✅ 已修（`COPY backend/ backend/`） |
| 2 | jlink 运行时缺 `java.net.http` | 构建能过，容器起来即崩：`ClassNotFoundException` → `unhealthy` → `dependency failed to start` | ✅ 已修（补 `java.net.http`） |
| 3 | 主密钥/管理员密码生成依赖 `openssl` 与 `/dev/urandom` | Git Bash 下两者都不可用 → 主密钥被写成**空值**，平台能起但保存数据源报 `MASTER_KEY_MISSING` | ✅ 已修（三级降级 + 非空校验） |

> 说明：这让「本机构建镜像」这条路线**不只是换了个方式**——原仓库的镜像构建路径本身是坏的。
> 若不做这次实跑，脚本会在服务器上（或本机构建时）直接失败。

##### 13.2.4 本轮发现并修复的 3 个平台缺陷（都属"虚报/死锁"类）

| # | 缺陷 | 现象 | 修复 |
|---|---|---|---|
| C | Flink 作业已被遗忘，平台仍报 RUNNING | JM 容器重建后重启平台，run 状态永远 RUNNING（刷新也改不了） | `refreshState` 捕获 404 → 收敛为 FAILED，消息说明"作业在 Flink 中已不存在" |
| D | 保存点失败后 run 卡死在 STOPPING | 对已不存在的作业请求保存点必然失败 → 停在 STOPPING → **既不能 cancel 也不能重新提交**（实测死锁） | 保存点失败且作业已不存在 → 直接收敛 FAILED；另加 STOPPING 超时兜底（10 分钟） |
| E | Flink JM/TM 容器一直 unhealthy | 镜像的 HEALTHCHECK 探的是平台 8080 端口，集群角色没有该服务 | compose 按角色覆盖：JM 探 Flink REST `/overview`，TM 关闭探针 |

> 修复后实测：卡住的 run 自动变为 `FAILED`，随后重新提交返回 201，
> 新作业 jobId `4306b9b82da5f5e5e960095c7f2e8cfa`，跨网 INSERT/UPDATE 再次正确同步到 Doris。

##### 13.2.3 服务器上跨网 CDC 实测（2026-12-02，真实环境）

部署到 <server-ip> 后，用平台 API 真实提交并验证：

| 项 | 结果 |
|---|---|
| 镜像包上传（863MB） | ✅ SHA256 与字节数双校验一致，3.9 MB/s 约 220 秒 |
| 服务器 `up --cdc` | ✅ 平台 + web + Flink JM/TM 四个容器全部 Up，平台 healthy |
| Flink 集群 | ✅ `flink-version 1.20.1`，1 TM / 2 slots |
| 平台容器 → Flink REST | ✅ `http://flink-jobmanager:8081/overview` 正常 |
| 平台容器内执行 `flink-cdc.sh` | ✅ 正常输出 usage |
| **跨网提交 CDC 作业** | ✅ `POST /tasks/{id}/submit` 返回 201，Job ID `edd80df8c06bf0daa75711f1b90966d1`，state=RUNNING（3 个 task） |
| **INSERT 同步**（新增 id=5） | ✅ 服务器 Doris 出现 `5/eve/55.50` |
| **UPDATE 同步**（id=3 → 123.45） | ✅ Doris 变为 `3/carol/123.45` |
| **DELETE 同步**（删 id=4） | ✅ Doris 中 id=4 消失，两侧都是 3 行 |

> **重建 Flink JM 会丢作业（重要运维事实）**：作业状态在 JobManager 内存里，
> 改了 compose 或重建 JM 容器后，Flink 里就没有这个作业了，但平台的 run 记录仍是 RUNNING。
> 本次把这个"虚报成功"的缺陷修掉了：现在刷新会收敛为
> `FAILED — 作业在 Flink 中已不存在（JobManager 可能被重建，需重新提交）`，
> 并且 STOPPING 超过 10 分钟会自动判失败，避免任务被永久锁死无法再次提交。


> 真实跨越了两个网段（经网关 <gateway-ip>），不是同机自测。

**本轮又修掉 2 个真实缺陷**：

| # | 缺陷 | 现象 | 处理 |
|---|---|---|---|
| A | 端口体检把「本项目自己占着的端口」判为冲突 | 第二次部署直接失败：`端口 18098 已被占用` | 检查占用者是否属于本项目 compose project，是则视为正常（重建容器会释放） |
| B | Flink Web UI 默认端口 18081 在共享主机上被 `uvicorn` 占用 | `bind: address already in use`，整个部署失败 | 改为**只绑 127.0.0.1 并自动挑空闲端口**（实测 18081/18082/18091/18092 全被占，最终选了 18083）；Web UI 只是排障用，不该阻断核心部署 |

##### 13.2.2 CDC 也改成镜像方案（2026-12-02 实跑验证）

| 项 | 结果 |
|---|---|
| 新增 `Dockerfile.engine`：JDK21 + Flink 1.20.1 + CDC 3.7.0 | ✅ 构建成功，镜像约 700MB |
| 一个镜像两用（平台 / jobmanager / taskmanager） | ✅ `jobmanager`、`taskmanager` 与平台服务都从同一镜像启动 |
| Flink 集群能否在镜像上起来 | ✅ JM 启动、TM 注册成功，`/overview` 返回 `flink-version 1.20.1`、1 TM / 2 slots |
| CDC CLI 能否在容器内执行 | ✅ `flink-cdc.sh --help` 正常输出 |
| **真实提交 MySQL→Doris 作业** | ✅ `Job ID: 20e95e9d...`，state=RUNNING，2 个 task 在跑 |
| **Doris 是否真收到数据** | ✅ 4 行落库；`UPDATE amount=99.99` 同步 |
| **DELETE 是否同步** | ✅ 源库删 id=2 后 Doris 同步消失（补数做不到，CDC 才行） |
| `deploy-platform.sh up --cdc` 全流程 | ✅ 自动切镜像、写引擎配置、带 profile 起 4 个容器 |
| 平台容器 → Flink REST 连通 | ✅ `http://flink-jobmanager:8081/overview` 正常 |
| 服务器上是否还需要下载 Flink | ✅ 不需要，全在镜像里 |

> 期间修掉 3 个真实缺陷：
> ① 入口把 `sh` 也当启动平台（`docker run <img> sh` 直接跑起 Spring Boot）；
> ② 镜像缺 `envsubst`/`gosu`/`flink` 用户，官方 Flink 入口跑不起来；
> ③ 自造 `flink-conf.yaml` 会让 `config.yaml` 的内存默认值失效，JM 报
> `jobmanager.memory.process.size` 未配置——已改为完全复用官方入口。

##### 13.2.1 按真实使用反馈补的 3 处（PowerShell 环境）

| # | 问题 | 表现 | 处理 |
|---|---|---|---|
| 4 | PowerShell 不认 `VAR=value bash ...` 前缀赋值 | `术语 'DATAARK_MAVEN_MIRROR=...' 不会被识别为 cmdlet...` | 新增 `build-images.ps1` / `pack-upload.ps1`，自动设环境变量并调用 Git Bash |
| 5 | PowerShell 里的 `bash` 指向 WSL，而 WSL 没装发行版 | `<3>WSL (10 - Relay) ERROR: ... execvpe(/bin/bash) failed` | `.ps1` 入口自动定位 `C:\Program Files\Git\bin\bash.exe`；文档给出显式调用写法 |
| 6 | `pack-upload.sh` 把 `dist-images/`（~100 MB 镜像包）一起打包 | 上传体积从 2 MB 涨到 100 MB | 排除 `./dist-images`，恢复 2 MB |
| 7 | `pack-upload.sh` 的 `--exclude='./.env.*'` 把 `.env.example` 也排掉了 | 服务器上 `up` 直接失败：「找不到 .env.example」，体检不通过 | 排除项改为精确匹配；同时 `deploy-platform.sh` 增加内置模板兜底，缺 `.env.example` 也能部署 |

> 顺带修了 2 个自身失误：Maven 镜像默认值改为阿里云（实测快 45 倍）；
> 以及 python 改写脚本时把换行写成了 CRLF（会让 bash 报 `syntax error near unexpected token '||'`），已全部统一回 LF。

##### 13.2.5 checkpoint / savepoint 实测（2026-12-02，已验证续跑）

| 项 | 结果 |
|---|---|
| checkpoint 是否真产生 | ✅ `counts: total=2, completed=2, failed=0`，磁盘出现 `<jobId>/chk-3/_metadata` |
| 保存点是否真落盘 | ✅ `savepoints/savepoint-<jobId8>-<hash>`，属主 `flink(9999)`，16 KB |
| 优雅停止是否拿到保存点 | ✅ `已停止，保存点：file:/data/dataark/savepoints/savepoint-ad5823-b7f4f3003cbc` |
| **从保存点恢复** | ✅ `POST /tasks/{id}/resume` 返回 201，新 jobId `134fdd73...` |
| **是否真的恢复了状态** | ✅ Flink `checkpoints.counts.restored = 1`（不是重新起一个空作业） |
| **停止期间的变更能否追上** | ✅ 停服期间改 `id=1` 金额、插 `id=7`；恢复后 Doris 立即变成 5 行且两项都对 |

###### 过程中修掉的 4 个真实缺陷

| # | 缺陷 | 现象 | 修复 |
|---|---|---|---|
| F | **checkpoint 配置只写在集群侧** | 作业 checkpoint 计数永远是 0，保存点必然失败 | checkpoint/savepoint 的 `-D` 必须随 CLI 提交（作业级配置来自平台容器的 Flink 配置），deploy 脚本已默认追加 5 个 `-D` |
| G | **保存点/检查点目录属主是 root** | `IOException: Failed to create savepoint directory`、`CheckpointException: IO-problem detected`；而 Flink 进程以 `flink(9999)` 运行 | 入口脚本在 root 启动时先 `chown -R flink:flink` 这两个卷目录 |
| H | **STOPPING 超时判据用了会被刷新的字段** | 用 `updatedAt` → 每轮保存点解析都会刷新它 → 超时永不成立（实测卡 1 小时） | 改用审计日志里最后一次 `TASK_STOP/TASK_CANCEL` 的时间（`AuditLogRepository.lastStopRequestedAt`） |
| I | **UI 摘要列渲染整段 Java 堆栈** | 列表页那一格塞进 `{"class":...,"stack-trace":"几十行","serialized-throwable":"rO0AB...base64"}`，页面被撑爆 | `FlinkRestClient.summarizeFailure` 取 `Caused by:` 根因压成一句话（≤300 字），带单测 |

> 修复后 UI 上失败原因显示为：
> `作业在 Flink 中已不存在（JobManager 可能被重建，需重新提交）`
> —— 可读、可行动，不再是一屏 base64。

##### 13.2.6 checkpoint 指标接入 UI（2026-12-02，已上线验证）

任务详情页原来挂着「Checkpoint 状态等指标平台尚未采集」，现在接上了真实数据。

| 项 | 结果 |
|---|---|
| 数据源 | `GET /jobs/:id/checkpoints`（不是 `/metrics`：后者实测给 0 / -1，见 ADR-0050） |
| 采集频率 | 与状态巡检同一轮，30 秒一次 |
| 存放 | 独立表 `sync_run_checkpoint`（一个 run 一行快照） |
| 接口 | `GET /v1/runs/{runId}/checkpoints`、`GET /v1/tasks/{taskId}/checkpoints` |
| UI | 任务概览页「Checkpoint 状态」卡片 |

实测（服务器 <server-ip>，真实作业）：

```
提交后 10s  available=false  status=NONE      ← 还没采到，不瞎报
      30s  available=true   status=HEALTHY   completed=1  size=1.8 KB  dur=3.2 s
      60s  available=true   status=HEALTHY   completed=2  size=1.8 KB  dur=23 ms

从保存点恢复后：
      status=HEALTHY  completed=2  restored=1  checkpoint 编号=6
      ← 编号从 6 续上（不是从 1 开始），说明状态真的恢复了
```

UI 上的最终读数（DOM 实测）：

```
Checkpoint 状态 | 正常 | 采集于 2026/12/2 10:34:01（每 30 秒一轮）
成功 / 失败 | 7 / 0    最近一次大小 | 1.8 KB    最近一次耗时 | 20 ms
最近成功时间 | 2026/12/2 10:33:47    从检查点恢复 | 1 次    checkpoint 编号 | 11
落盘路径：file:/data/dataark/checkpoints/<jobId>/chk-11
```

###### 本轮修掉的问题

| # | 问题 | 处理 |
|---|---|---|
| J | 卡片用了 4 个**不存在的 CSS 变量**（`--da-surface-2`/`--da-radius-md`/`--da-font-md`/`--da-font-xs`） | 改为项目实际存在的 `--da-surface`、字面 `8px`、`--da-font-base/sm`。CSS 变量写错是**静默失效**（卡片透明、圆角消失），实测计算样式 `rgba(0,0,0,0)` 才发现 |
| K | `OverviewSummaryApiTest` 是**时间炸弹**：采样时间写死 `2026-11-30`，查 `window=24h`，过两天就滑出窗口 | 改为相对当前时间，并压进同一小时桶（跨桶会让趋势断言变 120） |
| L | OpenAPI 契约文件本身有语法错误（`EngineSettingsEnvelope:` 与 `type: object` 粘在一行，YAML 无法解析） | 补换行修好，并把 5 个未入契约的接口一并补录 |
| M | `SchemaMigratorTest` 硬编码迁移数 21（实际 25） | 更新为 26 并加 `sync_run_checkpoint` 表断言 |

##### 13.2.7 处理量 / CDC 延迟接入 UI + 列表页红点（2026-12-02）

| 项 | 结果 |
|---|---|
| 任务指标接口 | `GET /v1/tasks/{taskId}/metrics?window=24h` |
| 处理量口径 | 窗口内 `SUM(rows_delta)`，与首页总览一致；界面显示「处理量（近 24 小时）」 |
| CDC 延迟 | 最近一条 `cdc_lag_ms`；读数超过 3 分钟显示「（读数已过时）」，灰色不标红 |
| 窗口切换 | 1h / 24h / 7d，实测切到 1h 后 18 行 → 6 行 |
| 红点接口 | `GET /v1/tasks/checkpoint-alerts` 返回异常任务 id 数组 |
| 红点判定 | `failed > 0` 且（`completed == 0` 或 `failed > completed`），只看最近一次运行 |

实测（服务器真实作业，故意把 checkpoint 目录改成不可写来制造故障）：

```
failed=7  completed=7   status=HEALTHY   告警=[]        ← 偶发失败不报警（正确）
failed=8  completed=7   status=FAILING   告警=[task_7b...] ← 失败多于成功才报
目录恢复权限后：
failed=8  completed=9   status=HEALTHY   告警=[]        ← 自愈后红点自动消失
```

UI 实测（DOM + 计算样式）：

```
列表页红点：8px 圆形，rgb(245,108,108)，与「运行中」标签并存
          ← 作业在跑但状态后端有病，两者必须能同时出现
指标卡：处理量（近 24 小时）18 行 | CDC 延迟 58.4 s（读数已过时）| checkpoint 耗时 1.3 s
```

> 设计要点：红点放在**任务名前面**而不是「运行状态」列——那一列说的是"Flink 作业在不在跑"，
> 红点说的是"状态后端健不健康"，一个 RUNNING 的作业完全可能 checkpoint 一直失败。

##### 13.2.8 吞吐趋势折线图（2026-12-02）

任务详情页的「实时指标」卡里补上了按小时的吞吐趋势图。

| 项 | 结果 |
|---|---|
| 实现 | 内联 SVG 手写（`ThroughputSparkline.vue`），**未引入图表库**，依赖数不变（仍 11 个） |
| 数据 | 复用 `GET /v1/tasks/{id}/metrics` 的 `throughput` 点集，无需新接口 |
| 缺桶处理 | 不补 0，直接连线，图下注明「只画有采样的整点（缺口不补 0）」 |

实测（服务器真实数据，window=24h）：

```
横轴 08:00 09:00 10:00 11:00
4 个数据点 / 折线 4 个坐标
峰值 11 行/小时
SVG 尺寸 1599 × 110 px（宽自适应，高固定）
```

###### 修掉的问题

| # | 问题 | 处理 |
|---|---|---|
| N | `viewBox` + `height:auto` 让高度按固有比例被算成 293px（应为 110px），把详情页撑开 | 高度改用 `:style="{height: height+'px'}"` 固定；描边加 `vector-effect: non-scaling-stroke` 防拉伸变形 |
| O | `rows` 全为 0 时 `maxRows` 为 0 → `0/0 = NaN`，SVG 不渲染；单点数据 `n-1=0` 除零 | `Math.max(1, ...)` 兜底；`n===1` 时点放中间。已有 2 个单测覆盖 |

##### 13.3 仍未验证（如实标注）

| 内容 | 原因 |
|---|---|
| 镜像上传到 <server-ip> 并在该机 `docker load` + `compose up` | 按要求未在你的服务器上部署 |
| `local-mysql.ps1` 真实起容器 | 需你确认后执行（会占 13306 端口与本机磁盘） |
| Flink + CDC 实时链路（第 9 步） | 服务器只有 Flink 1.15.2，需另装 1.20.1 |
| 补数端到端落数 | 第 8 步为待执行步骤 |


跑完第 8 步后，建议把实测数字补回 `docs/PERF.md`，并把踩到的坑写进 `docs/ADR/`。

### B.2 现场部署验证（原 DEPLOY-ONSITE 附录 A/B）

#### 附录 A 已验证 / 未验证（如实说明）

| 项 | 状态 |
|---|---|
| Linux amd64 离线安装（`install.sh` 全流程） | ✅ 已实测：交付包 → 解包 → `--check` → 安装 → `smoke.sh` → 登录 |
| 镜像内含 Flink + CDC，服务器无需下载 | ✅ 已实测（Flink 1.20.1 起来，2 slots） |
| checkpoint / 保存点 / 从保存点续跑 | ✅ 已实测（见 `DEPLOY-CROSS-NET.md` 13.2.5） |
| 升级复用 `.env` 保住主密钥 | ✅ 已实测：连跑两次，主密钥与管理员密码均未变 |
| `--status` / `--down` | ✅ 已实测：状态列出 4 容器；down 停容器、保留数据卷 |
| 同机装第二套（端口自适） | ✅ 已实测：Flink UI 自动避开被占端口 |
| 容量调整（slot / TM 内存） | ✅ 已实测：`1728m → 2g → 1728m` 生效；`smoke.sh` 能认出不一致 |
| `smoke.sh` 负向验证 | ✅ 已实测：只改 `.env` 不重建 → 3 项 FAIL、退出码 1；恢复后全绿 |
| **无缝升级 `upgrade.sh`** | ✅ 已实测：0.2.0 → 0.2.1，作业取保存点 → 换镜像 → 恢复，Flink `restored=1`，Doris 数据 5 行未变（无丢失/重复） |
| 升级安全路径 | ✅ 已实测：保存点取不到时中止且平台未改动；`--rollback` 回到旧版本 |
| **arm64（鲲鹏/飞腾）** | ⚠️ **未实测**。脚本支持 `--arch arm64` 并会在架构不符时拦住，但需确认 `flink:1.20.1` 与 `eclipse-temurin:21-jre` 有 arm64 变体；若无，打包阶段会失败并提示。**首次交付 ARM 现场前，请先在有 ARM 环境的机器上打一次包验证** |
| 同机加第二个 TaskManager（`--scale=2`） | ⚠️ 未实测：文档给了命令，但没在真机跑过（怕影响共享机器）。首次使用请留意内存余量 |

---

#### 附录 B 现场化验证记录（给开发方看）

> 这一节是工程日志，运维可以跳过。留着是为了让后来的人知道"哪些坑已经被踩过"。

##### B.1 首次交付前的全流程验证（2026-12-02）

拿一台干净的 Linux amd64 服务器，用**真实交付包**走完整流程，修掉 5 个开发机上不可能暴露的问题：

| # | 问题 | 现象 | 修法 |
|---|---|---|---|
| 1 | 架构比对把全角括号一起取进来 | `--check` 报「包是 amd64，本机是 amd64」，同架构也被拒 | MANIFEST 取值时先去掉 `（...）` |
| 2 | Flink UI 端口写死在 compose 默认值 | 同机装第二套报 `port is already allocated`，容器建了一半 | 安装时自动挑空闲端口并写进 `.env` |
| 3 | 预检把默认 18083 当成本次要用 | 端口被别的服务占用时直接拒装，其实本可以换 | 只在**显式指定**时才预检该端口 |
| 4 | 预检不区分「自己的容器」 | 升级时端口被自己占着 → 误报占用，升级永远做不成 | 用 `docker ps --filter publish` 判断占用者是否本项目 |
| 5 | `--down` 只把项目名用于提示文案 | `down` 命令"成功返回"但一个容器都没停（项目名与 `.env` 不符） | 改用 `.env` 里记的项目名执行 |

> 第 5 条尤其值得记：它**静默成功**。运维会以为停了，实际还在跑——
> 和"作业还在跑"那类问题一样，都是"命令返回 0 但事实不符"，比报错更危险。

##### B.2 无缝升级的真机演练（2026-12-02）

真实交付包 + 真实 MySQL/Doris + 真实 Flink 作业：

```
0.2.0 安装 → 建数据源/任务 → 提交（checkpoint completed=2）
  → upgrade.sh 0.2.1
  → 作业停止取保存点 savepoint-76ae50-38ae6c932b46
  → 换镜像重建（4 容器 healthy）
  → 从保存点恢复：新 run trigger=RESUME，Flink counts.restored=1
  → checkpoint 状态 NONE → HEALTHY（新 checkpoint 成功）
  → Doris 数据 5 行不变（无丢失、无重复）
  → --rollback 回到 0.2.0，.env tag 一并回滚
```

修掉 2 个会让功能"看着成功实则没做"的缺陷：

| # | 问题 | 现象 | 修法 |
|---|---|---|---|
| 6 | 升级脚本解析接口返回时漏了信封 | `/runs/active` 明明显示 1 个 RUNNING，脚本却报「运行中作业: 0 个」，于是**什么都没停就直接换镜像**——正是这个脚本要避免的场景 | `json_each` 自动识别 `{code,data:[...]}` 信封 |
| 7 | 状态文件开始时被清空 | 若在「换镜像」阶段失败，已拿到的保存点被抹掉，下次只能人工猜 | 状态跨次保留，只有**全部恢复成功**后才归档 |

> 第 6 条是这一轮最值钱的一条：它不会报错，只会让升级"顺利"地跳过所有作业——
> 结果就是数据在无保存点的情况下被中断。dry-run 里那句「运行中作业: N 个」是唯一的预警，
> 所以 5.1 把它列为升级前必看项。

##### B.3 写"容量/端口"文档时修的 2 个缺陷 + 1 个认知错误（2026-12-02）

| # | 问题 | 现象 | 修法 |
|---|---|---|---|
| 8 | `--api-port` 传 `127.0.0.1:18081` 时探活 URL 拼错 | 变成 `http://127.0.0.1:127.0.0.1:18081`，健康检查永远失败，安装卡在"等待就绪" | 新增 `bare_port()`，探活/占用判断只取端口号 |
| 9 | 改完 `.env` 再跑 `bash install.sh`，端口被改回默认 | 脚本用命令行默认值 8080/8081 覆盖 `.env`，**不报任何错**，表现为"改了没生效" | 未显式指定时从 `.env` 继承端口 |
| 10 | 把 **TM 默认内存**记成了 1600m | 按 1600m 出厂会**悄悄把每个现场 TM 减少 128m** | 实测 `config.yaml`：TM 是 **1728m**，JM 才是 1600m；默认值改回 1728m |

`smoke.sh` 自己也修了 2 处：

| # | 问题 | 现象 | 修法 |
|---|---|---|---|
| 11 | 内存值抓 `jobmanager` 段而不是 `taskmanager` 段 | 误报"TM 内存与 .env 不一致" | 限定只在 `taskmanager:` 段内取值 |
| 12 | TM 数为 0 时 `0 × 2 = 0` 等于实际 0，判 PASS | **TM 根本起不来也显示"容量正确"** | TM=0 直接 FAIL |

> 第 9、12 条都是同一类病：**不报错，但结论是错的**。
> 这类问题单看日志永远发现不了，只能按文档一步一步真跑一遍 + 用负数测试打一遍。

### B.3 V0.4 刷新策略验证证据

> 原 `docs/architecture/dataark-refresh-strategy-v0.4.md` §10.4 的原始记录。

| 项 | 命令 | 结果 |
|---|---|---|
| 后端全量 | `mvn -B -pl dataark-server -am test` | **506 通过**（新增 `CapacityProbeCacheTest` 5 例；`OverviewSummaryApiTest` 扩到 5 例含 `dataAsOf` 断言） |
| 前端全量 | `pnpm test` | **238 通过**（新增 `use-auto-refresh.spec.ts` 13 例、`live-badge.spec.ts` 7 例、列表/总览各补充用例） |
| 类型 | `pnpm typecheck` | 通过 |
| 构建 | `pnpm build` | 通过 |
| 契约 | `docs/openapi/dataark-api-v1.yaml` | 补齐 `OverviewSummary` / `OverviewSummaryEnvelope`（原文件只 `$ref` 未定义），YAML 解析通过 |
| 真实浏览器时序（R1） | `bash tests/e2e-browser/run.sh` | **已执行**：13 条断言全绿；停止后 **2470ms** 自动收敛；R6 三页静置 35s 零轮询 |
| 真实部署复验（跨网） | `bash tests/e2e-browser/remote-verify.sh --web http://<server-ip>:18098` | **已执行**：13 条断言全绿；运行中静置 8 秒自发 **8 个请求**（轮询证据）；R6 三页各 0 个请求；真实 CDC 提交耗时约 36 秒、停止落保存点 |

---

### 附录 A 追加：B70 / B71（2026-12-09）

#### B70 统一登录（SSO）：外部身份源免密进入【交付，假身份源验证】

- **场景**：运维希望从上游工作台（znws）点一下就进本系统，不必再输一次密码。
- **协议**（上游私有，非 OIDC/SAML）：点入口 → 铸一次性 ticket → 302 到本系统 →
  本系统**后端**持 PSK `POST <验票地址>` 换 identity → 签本系统会话。
- **关键设计**（详见 [ADR-0058](ADR/ADR-0058-sso-ticket-integration.md)）：
  1. **不照抄 Cookie 方案**：本系统不读 Cookie（ADR-0020），改为前端落地路由 `/sso/landing`
     + `POST /api/v1/auth/sso/exchange` 换**与密码登录同构**的 token；
  2. **白名单放行**：`sync_user.sso_login_allowed` 未放行一律 403。
     起因是上游实现按用户名匹配并沿用其角色——两套命名空间撞名即等于交出本地权限，
     而本系统的 `OPERATOR` 已能执行「确认修复并删除生产数据」；
  3. **自动建号只能建 VIEWER**（默认开启，否则没有用户管理页面时新人一个都进不来）；
  4. **公开接口必须限流**：全局令牌桶 + 在飞信号量（不用 per-IP——同源反代取不到真实 IP，
     XFF 又是追加式的可伪造）；
  5. **超时卡整请求 5 秒**，避免「浏览器已超时、会话已签发、票据已被消费」。
- **验证**：`SsoApiTest` 15 例 + `SsoDisabledTest` 4 例 + `SsoNoProvisionApiTest` 2 例
  （JDK `com.sun.net.httpserver` 起真 HTTP 假身份源）；冒烟新增 20 项断言（真实进程 + 真实出站）。
- **未验证**：U1（claims 完整字段，本地身份源仓库不含该功能实现）、U4（票据是否绑定目标系统）、
  U5（票据 TTL 与单次性）；**真实身份源端到端未联调**。按保守假设（单次、短时）实现。

#### B71 用户管理：白名单的前提功能【交付】

- **为什么必须一起做**：B70 的放行勾选没有落点。实施前核实：前端 `listUsers`/`createUser`
  **从未被调用**、无用户管理页面；后端只有 `GET`/`POST /users`，没有改角色/启停/重置密码。
  平台出厂只有一个 `admin`，加第二个人只能手搓 HTTP。
- **交付**：`PATCH /api/v1/auth/users/{id}`（显示名/角色/启停/放行，PATCH 语义只改传入字段）、
  `POST /api/v1/auth/users/{id}/password`（重置并踢会话）、用户管理页（运维中心页签，仅 ADMIN）、
  `source` 列让"SSO 自动建的影子账号"可辨认。
- **护栏**：停用/降级**最后一个可用 ADMIN** → 409 `LAST_ADMIN_PROTECTED`。
  没有它会怎样：一次误操作让系统再也没人能管理用户，而会话在内存里，重启也不会自动长出一个管理员。
- **验证**：`AuthApiTest` 7 例新增（含护栏自我还原的完整链路：造第二个管理员 → 停用第一个 →
  验证最后一个不可停用/降级 → 还原）；前端 `user-management.spec.ts` 5 例。
- **未做**：用户删除（只停用——删掉会让审计历史断链）、按来源筛选（待需要时再加）。

### 2026-12-11 ETL P3/P4/P5 验收 + G 门禁（10/14）+ 五个真实缺陷

用户要求「自主连续推进，不要反复确认」，只在架构/引擎变更、触碰生产数据等红线前停下。
本轮把 ETL 从"代码写完"推到"有真机证据"，过程中查出并修掉五个真实缺陷。

#### 已验收（真机证据见 [ETL-G-GATE](ETL-G-GATE.md) 与 [ETL-HANDOFF](ETL-HANDOFF.md)）

- **P3 历史补数**：编排端到端、有/无 sequence 并发、DELETE 与补数竞争、断点续跑用原版本、
  跨 Filter 边界、中断恢复、Label 幂等、重补数、逐主键逐字段、DECIMAL 数值语义。
  回归 56 项断言 0 失败。
- **P4 核对口径扩展**（六维度）：结构/数量/键集/值/目标端残留/规则版本 + settle 提示 +
  归属范围（共享目标表护栏）+ 全表残留扫描（不受分片边界限制）。
- **P5 前端零代码配置**：列三态、表达式构建器、过滤条件、风险提示、**影响预览**（真机 9/9，
  收紧过滤时给出"会删 95 行"的具体数字）、规则版本展示、规则变更发布向导。
- **GL7 规则变更安全**：四种存量策略（仅增量/范围重算/全量重算/暂不发布，**默认暂不发布**）、
  高风险变更（过滤/sequence）必须显式确认、混合口径常驻标记、保存点结构变更拦截、行数预估。

#### 五个真实缺陷（都是"看似能用但其实错"的那种）

1. **集群没配重启策略** → TM 挂一次作业就永久 FAILED
   （`Recovery is suppressed by NoRestartBackoffTimeStrategy`）。同时证伪：
   把 `restart-strategy` 写进 pipeline YAML **无效**（只映射类型，attempts 变未知键）。
2. **核对组合键文本碰撞** → `("a|2=b","c")` 与 `("a","b|2=c")` 拼成同一文本，
   两个不同的键被当成同一个键，核对把"键集合不一致"报成**一致**（静默漏报）。
   修：分隔符转义 + NULL 用 `\N`。
3. **`partial_columns=true` 让 DELETE 静默失效** → 源端删了、目标端永久留着，且无任何报错
   （全列任务开该开关同样如此，A/B 已验）。修：默认拒绝 + 显式确认 `partialColumnDeleteAccepted`。
4. **全列直通 + sequence 列被误拒** → `validateSequenceColumn` 只看 transform 投影，
   而最常见的全列直通任务没有 transform，合法配置无法提交。
5. **平台强杀后补数作业卡在 RUNNING** → 没有线程在跑、`retry-failed` 又只认 FAILED 分片，
   任务**永久卡死**。修：启动收敛（ApplicationRunner），真机验证 源 20000/目标 20000/重复 0。

#### 门禁现状

GL1/2/3/4/6/7/9/11/12 通过（9 项）、GL14 部分（5 万行对照：ETL 开销在噪声内）、
GL5/GL10 未通过、GL8/GL13 不适用（软删除未上线）。
**卡住的两件事都需要决策**：S1 方向（应用模式/升级 Flink/容量模型）、GL5 是否为删除通道立项。
`dataark.etl.enabled` 生产仍为 false。

#### 一个有用的基线观察

增量延迟约 **8.7 秒**，且 ETL 与不带 ETL 几乎相同 —— 延迟由管线**批量提交**决定
（平台没显式配 sink buffer flush，走 connector 默认），不是表达式计算带来的。
验收与 SLA 必须按"秒级"谈。

### 2026-12-11 ETL P3 补强：长序列 + 大 batch 补数 × 删除竞争（6/6 通过）

台账里"长序列 / 大 batch"一直标为未覆盖，本轮补上（`tests/etl-g-gate/longseq-bigbatch.py`，
1 个实时 + 1 个补数，共 2 次提交）：

- **长序列值**：`ver` 用 10^12 量级（`1000000000001`），写入后**未截断未溢出**；
- **大 batch**：`batchSize=5000`、2 分片，每片 15 000 行 ⇒ 每片多批；
  **每片 `rowsRead == rowsLoaded`**，说明"label 每批唯一"在大 batch 下仍成立
  （历史上 label 按分片复用导致第 2 批起静默丢数据）；
- **补数中删除**：补数运行期间在源端删 `id%7=0`（4 285 行），最终目标行数 = 源端 25 715，
  复活计数 **0**。

两个坑记下来免得后人再踩：

1. **补数作业视图没有 `rowsRead`**（只有 `rowsLoaded`），`rowsRead` 在**分片**级
   （`GET /backfills/{id}/shards`）。读错字段会让 label 幂等断言恒为 `None == None`，等于没断言；
2. `columns_of("p3")` 含计算列，任务**不配 ETL** 时 `c_amount` 等恒为 NULL，
   而 `compare_rows` 会比对它们 ⇒ `wait_rows_converge` 永远不收敛（我因此误报过两次超时）。

### 2026-12-11 S1 方案 A POC + GL5 部分修复 + 规模门禁暂缓（三项决策落地）

**S1：方案 A 隔离环境 POC 完成**（`tests/etl-s1-metaspace/poc-perjob-jm.py`、`poc-scenarios.py`；
结论见 [ADR-0062](ADR/ADR-0062-s1-per-job-jm.md)）：

- 每作业一套专属 JM+TM：3 个作业串行后，各集群**基线** Metaspace 43.8/43.8/43.7 MiB（极差 0.1）
  ⇒ **残留不跨作业累积**；
- 成本：集群就绪 9.2~9.5s、提交→RUNNING 8.4~9.5s、销毁 0.5~0.6s、JM RSS 约 500 MB/作业；
- 场景：TM kill 后恢复 RUNNING、取消重建基线回 43.6 MiB、stop+savepoint 正常、
  并发 2 套集群互不影响；**HA 未验证**（需 ZK，本栈没有）；
- 形态说明：CDC CLI 无 standalone 应用模式、`run-application` 只支持 k8s，
  因此"独立 JM"在本栈落地为**每作业一套 session 集群**，对内存生命周期等价。

**GL5：定位到机制并做部分修复，但验收未全通过 ⇒ 护栏保留**：

- 机制：`columns` 白名单漏掉 `__DORIS_DELETE_SIGN__` ⇒ 删除被丢弃且不报错；
  Doris 禁止声明 `__DORIS_*` 列但唯一键表自带该隐藏列（**无需 DDL**）；
  **sequence 表的删除行若 sequence 值为空，Doris 返回 Success 却不删**（实测）；
- 已实现：白名单追加删除标记 + `sink.ignore.update-before=false` + 3 个单测；
- 验证：参考场景 `driver.py gl5` **7/7 通过**（非空断言）；自建组合场景**仍失败**，
  两表 DDL 一致、差异仅剩映射列集合，未定位 ⇒ **不判定通过**。

**GL10/GL14：按决策暂缓**，解禁须按六级顺序（S1 方案验证 → 中等规模生命周期 →
容量/拒绝/恢复 → 小规模压测 → 千万级 → 大规模）。


### 2026-12-12 GL5 根因更正（推翻自己上一轮的结论）+ S1 方案 A 产品化第一批

**先说结论层面的更正**：上一轮写的"自建组合场景仍失败、差异只剩映射列集合"是**错的**。
本轮用三组独立实测把结论推翻，并把"为什么错了"记下来：

1. **Doris 层不是变量**（`tests/etl-g-gate/gl5-column-probe.py`）：同一张表、同一份数据，
   只换 `columns` 白名单形状（3 列 / 5 列 / 仅主键），删除行为**完全一致**；
   删除是否生效只取决于**删除行里 sequence 列有没有值**。
   ⇒ "映射列集合不同导致删除失效"在 Doris 层不成立。
2. **真机抓包看请求本身**（`tests/etl-g-gate/gl5-capture.py`，宿主机起 Stream Load 代理，
   把平台真实发出的头与 body 落盘）：删除行是
   `{"id":2,"qty":20,"ver":1,"__DORIS_DELETE_SIGN__":"1"}` —— ver 有值，通道本身能删。
   抓包过程中还查出**脚本自己的缺陷**：两个任务分配了重叠的 CDC server-id 段
   （24300-24310 与 24301-24311），第二个作业因此根本收不到删除事件
   （TM 日志反复 `bufferMap is empty, no need to flush`）。这也说明"失败"很容易被脚本制造。
3. **真正的分歧点是测试判据**：`gl5-acceptance.py` 用"源/目标行数相等"判断首轮快照完成，
   但目标表在任务启动前就被播种了 3 行 → 判据在任务尚未写入时就成立，DELETE 落在**快照窗口**内。
   那一次快照 load 只有 **2 行**（TM 日志 `NumberLoadedRows: 2`），删除既不在快照数据里、
   也没进 sink 缓冲，目标端留下的是**播种行**——看起来就像"删除没传播"。
   判据改成"播种 ver=0，等 ver 全部被源端值写回"（可证明快照已落盘）后，**8 个场景全 PASS**
   （单/组合主键、重复删除、UPDATE 竞争、重启后删除、未映射列保留、删除后复活）。

**教训（与 AGENTS.md 的"结论必须来自实测"同源，但更具体）**：
"两个场景只有一个变量不同"这种判断，必须先证明**该变量真的被送到被测系统**；
本次真实变量是"删除发生的时刻"，而它藏在测试判据里。
抓包（看系统真正收到的请求）比对比配置更快定位这类问题。

**S1 方案 A：产品化第一批落地**（`com.dataark.server.engine.cluster.*`）：

- 任务级 `executionMode`（SHARED 默认 / DEDICATED），随版本快照持久化，旧任务/旧客户端行为不变；
- `ProcessClusterProvisioner`：用同一份 `flink-home` 起独立 conf/log/pid 的 standalone JM+TM
  （**独立 JVM**，这才是 S1 需要的隔离），不引入 docker socket / k8s；
- 台账 `engine_cluster_instance`（V037）+ 容量准入（套数 + 内存预算，按配置值不按 RSS）+ 端口段分配；
- 创建失败标记 FAILED 并回收半起进程；提交失败回收集群；运行到终态自动回收；
  任务删除时回收；平台启动收敛：能接管则接管、不能则标 LOST 并清理残留；孤儿目录/过期日志清理；
- 销毁前日志归档、checkpoint 保留；
- API：`GET /api/v1/engine/clusters`（容量+清单）、`POST /api/v1/engine/clusters/{id}/destroy`（仅 ADMIN）；
- 测试：`ProcessClusterProvisionerTest` 4 例 + `DedicatedClusterServiceTest` 10 例全绿；
- **本形态的硬限制（必须如实写）**：进程是平台容器的子进程，"平台重启"会把集群一起带走。
  重启后平台能**如实识别 LOST + 清理 + 不重复创建**，但**做不到接管仍在跑的集群**；
  真正接管需要集群生命周期长于平台（容器/k8s 形态），SPI 已留、**未实现未验证**。

**未完成（下一步，不需要再问决策）**：执行模式与资源监控的**前端界面**、
跨集群 savepoint 恢复真机验证、GL5 回归矩阵 12 项、GL10/GL14 分级测试前两级。

### 2026-12-12（第二轮）GL5 回归矩阵 12/12 + 专属集群界面 + 共享 JM 现场死亡

**GL5：回归矩阵 12 项全部真机通过**（`tests/etl-g-gate/gl5-matrix.py`）。
覆盖：全列/部分列 × sequence、组合主键、主键变更、无 sequence、相同版本与乱序、
DELETE×UPDATE、DELETE×补数竞争、stop(savepoint)→resume、TM 故障恢复、非 ETL 旧任务、
不同映射列集合。判据统一为"目标端预置 ver=0，等被源端值覆盖"，可证明快照真落盘。

四个坑（都会把结论反过来，记下来省下次）：

1. 补数 `tableName` 必须写**源表**（写目标表 400：不在任务配置的同步表里）；`batchSize` 必须 100–100000。
2. **故障注入污染下一条**：场景 10 kill TM 后，场景 11 在 TM 未重新注册时提交 → 作业起不来 →
   看起来像"删除不传播"。已加"每场景后等 ≥2 空闲 slot"的屏障；隔离复跑 11 通过。
3. **恢复后不能立刻删**：TM 故障恢复后作业要从 checkpoint 回放，平台状态已 RUNNING 但未追平，
   删除会排队（5 分钟以上才生效）。改为先插"存活探针"确认追平再删。
4. 场景 12 第一版映射了**只存在于目标端的列**（shared_note），作业运行期失败 → 误报。

**S1 现场复现**：矩阵反复提交后 `dataark-loop-flink-jm-1` **Exited (239)**，
日志尾部是 Blob/类加载失败——与 ADR-0062 的"每作业 +6 个类加载器、640 MiB 约 40 次"一致。
重启 JM 后继续跑通。这条同时给"规模门禁不建在共享 JM 上"提供了直接证据。

**护栏为什么不解除**：参考 7/7 + 自建 8/8 + 矩阵 12/12 已满足"三类证据"要求，但决策另外点名
两项专项未做：① `sink.ignore.update-before=false` 对**存量任务**逐类回归；
② **多任务共享目标表**的删除并发安全。故维持"默认拒绝 + 显式接受风险可开"，等这两项补齐后再由用户确认。

**专属集群界面完成**（本轮新增）：任务编辑弹窗「执行模式」；引擎设置页「专属集群」卡片
（容量/实例/状态/进程号/强制销毁，仅 ADMIN）。测试 engine-settings +3、task-execution-mode +2；
vue-tsc 0 错、vite build 通过；前端全量 318 例里 317 通过，唯一失败是
`datasource-browse` 的 CodeMirror 异步加载用例（负载下抖动，隔离复跑 19/19 通过）。

### 2026-12-12（第三轮）GL5 两项专项通过 + S1 跨集群保存点恢复 18/18

**GL5 专项**（`tests/etl-g-gate/gl5-shared-legacy.py`）：

- **A 存量任务 update-before 回归**：部分列 + sequence 任务连做 3 轮 UPDATE，
  行数始终不变、未映射列保留、值正确、删除仍生效 ⇒ 修复引入的
  `sink.ignore.update-before=false` **不会**把 UPDATE 变成删行（这是"能不能给存量任务用"的关键）。
- **B 多任务共享目标表**：两个任务分别写同表的 a/b 列，并发后**列级互不覆盖**（a=111 且 b=211 并存）。
  同时如实记录一条模型限制：删除是**行级**语义，任一任务删键会连带删掉别列——
  平台能做的是列级隔离 + 重叠确认 + 告知，做不到"只删自己那列"。

**更正一处过期文案**：平台原提示"部分列更新不支持 DELETE"，已被 12 项矩阵推翻。
新文案保留护栏但说明真实理由（行级删除影响共享表）；代码注释写明"解除护栏需发布负责人确认"。

**S1 跨集群保存点恢复**（`tests/etl-s1-cluster/savepoint-restore.py`，18/18）：

- stop → 保存点落盘（磁盘目录存在）→ 集群销毁、进程清零；
- 停服期间改源库（+2 行、更新 1 行）→ **从保存点恢复到新集群实例** → 变更被 binlog 回放追平
  → 恢复后 DELETE 仍生效；
- 3 轮「起→跑→停→销毁」：无残留进程、容量归零。
- **实测代价**：专属模式提交→RUNNING **18.9s**（共享 8.7s）、取消→销毁 **11.8s**、每套 1.6 GiB。

**GL5 护栏状态**：技术前提全部满足，剩余未覆盖项仅"删除落在初始快照窗口"。
默认拒绝保持不变——解除数据安全护栏属需用户确认的变更，不在实现层静默放开。

### 2026-12-12（第四轮）Checkpoint 从"未配置"到"实测在跑" + 200k 小规模压测

**核查发现一个此前没人注意的缺口**：平台生成的 pipeline **从未配置 checkpoint 间隔**，
`/jobs/:id/checkpoints/config` 长期是 `interval=Long.MAX_VALUE`（=不检查点）。
也就是说 GL2/GL3 的故障一致性靠的是 binlog 回放，**"Checkpoint 持久化"其实不成立**。

**三次实测定位真开关**（只认 `/jobs/:id/checkpoints/config` 的生效值）：

| 尝试 | 生效值 | 结论 |
|---|---|---|
| 集群 `flink-conf.yaml` 写 `execution.checkpointing.interval` | `MAX_VALUE` | 无效（CDC 作业内自己设成 MAX_VALUE） |
| pipeline YAML 写 `pipeline.execution.checkpointing.interval: 10s` | `MAX_VALUE` | 无效（键不被采纳） |
| 作业级 `-Dexecution.checkpointing.interval=10s` | `interval=10000, mode=exactly_once` | **有效** |

实现：`CliCdcEngineClient.forCluster()` 给专属集群加 `-D...interval=30s` + `EXACTLY_ONCE`；
**共享集群不动**（既有生产路径，零回归；需要时由部署方在 `CLIENT_OPTIONS` 显式开）。
验收 6/6：生效配置 30s、`status=HEALTHY completed=3`、checkpoint 落盘、期间数据仍同步。
回归：开启 checkpoint 后重跑跨集群保存点/删除用例 **18/18 仍全绿**（提交节奏变化没破坏删除语义）。

**第 4 级小规模压测**（`tests/etl-g-gate/scale.py`，200k 行，9/9 PASS）：

- 快照吞吐：200 000 行 / 41.3s ≈ **4 846 行/秒**（含作业启动，偏保守）；
- 增量延迟：200 行 UPDATE → 目标端可见 **9.7s**；
- 正确性：行数 / SUM(qty) / MIN/MAX(id) 双侧一致，抽样 300 键逐字段一致；
- 并发删除 500 行后行数双侧一致、已删键不复活；
- 资源（RSS 参考）：平台 302 MiB、JM 1.04 GiB、TM 1.01 GiB。
  注：**不是 Metaspace** —— 平台镜像无 `jcmd`，无法在本形态复测 Metaspace。

**GL10/GL14 仍不能说通过**：第 4 级只是起点，门禁还要求多任务并发(≥3)、
千万级、24h 长稳、大规模，这些本机资源不足，缺口已如实记录。

### 2026-12-12（第五轮）C 方案容量保护验收 + 界面 1280/深浅色真实浏览器自检

**C 方案（共享 JM 容量保护）5/5**（`tests/etl-s1-cluster/capacity-guard.py`）：
把 `min-jm-metaspace-headroom-mb` 调到必然触发后，共享模式提交被 **409** 拦下，
文案带真实数字（`剩余 394 MiB，低于下限 100000 MiB（已用 245 MiB / 上限 640 MiB）`）
并说明"这是安全网"与处置建议；同一时刻**专属模式仍 201 正常起集群**（有自己的 JM）。
⇒ 混合部署两条路各自成立：共享有护栏、专属自带 JVM。

**界面自检不再是"目测"**：用 ego-browser 在真实浏览器里按 **1280×900** 跑了一遍（深浅两主题），
取的是可断言的数值而不是截图印象：

| 检查 | 深色 | 浅色 |
|---|---|---|
| `html.dark` / body 背景 | 生效 / `rgb(20,22,26)` | 未生效 / `rgb(245,243,239)` |
| 正文对比度 | **11.01:1** | **9.44:1** |
| 横向溢出（`scrollWidth > clientWidth`） | 无（1280 == 1280） | 无（三页均无） |
| 「专属集群」区块 | 可见（w=1192），表格 `width==scrollWidth` 无内部溢出 | — |

任务弹窗另测：900×792，`body scrollHeight 692 > clientHeight 644` ⇒ 滚动在弹窗体内
（符合 UI-GUIDELINES §4.3），footer 固定；「执行模式」选择器存在、286px、可见。

### 2026-12-12（第六轮）⛔ 发现阻断级缺陷：并行度 ≥ 2 时增量同步完全丢失

**这是本轮最重要的产出，也是目前最严重的缺陷**（高于所有规模项）。

- 3 行最小复现：并行度 1 → 快照 3 行 + 增量行 120s 内到达；并行度 2 → 快照 3 行正常，
  **增量行等 120s 始终不到**。
- 100 万行复现两次：并行度 1 的 `scale.py` 9/9 全过（快照 12 322 行/秒、增量 17.8s、
  聚合与 300 键抽样一致、删除不复活）；并行度 2 时 200 行 UPDATE 300s 未到
  （源/目标 SUM 差 200000、`ver=2` 计数 0），手工新插入的行 60s 也不到。
- 顶点指标：快照 100 万行后 Source→Sink 只再流过 **6** 条记录，而 DML 产生 201 次变更
  ⇒ 事件没进入管道；TM 日志无 Stream Load 失败 ⇒ 不是写入侧问题。

**为什么之前没发现**：GL2/GL3 与绝大多数既有验收都在并行度 1 下跑；平台允许 parallelism 到 64，
用户一调大就静默丢增量。这也解释了此前"个别任务像是不同步"的模糊印象——不是偶发。

**下一步**：定位 binlog reader / `PostPartition` 在并行度>1 时的路由；修好前建议提交侧拦截
（需用户确认，属于行为变更）。**千万级压测暂停**：并行度 1 吞吐不够、并行度 2 不具备正确性，
先修正确性问题再谈规模。

**环境**：本轮末 Docker Engine（WSL2 docker-desktop）停止，loop 栈不可用，
`docker` 报 `dockerDesktopLinuxEngine` 不可达；真机类验证需等 Docker Desktop 重启。

### 2026-12-12（第七轮）并行度缺陷边界钉死 + 临时护栏上线（6/6 真机）

**边界用 5 组单变量实验钉死**（`tests/etl-g-gate/parallelism-matrix.py`）：

| 组 | 表数 | 并行度 | 快照 | 增量 |
|---|---|---|---|---|
| A | 1 | 1 | ok | ok |
| B | 1 | 2 | ok | 丢失 |
| C | 2 | 1 | ok | ok |
| D | 2 | 2 | ok | 丢失 |
| E | 2 | 3 | ok | 丢失 |

⇒ **与表数无关，只要并行度 > 1 就断供**。这同时推翻了我上一轮的两个推断：
"并行度 > 表数才坏"（D 组并行度=表数，同样丢失）与"source 顶点指标能看出读入量"
（这版 CDC 的 `read-records` 恒为 0/空，不能作为证据）。

**顺手修掉一个会害人的文档 bug**：`docs/SIZING-onepage.md` 原来建议"并行度 ≥ 表数量"，
正好把用户引向故障配置；已改为"并行度只允许 1"并附实测表。

**临时护栏（不是修复）**：`ParallelismGuardProperties`（`dataark.engine.max-sync-parallelism`，默认 1）
- 保存时拒绝 `parallelism > 1`（400），文案讲清"快照能写、之后不再同步、平台仍显示运行中"；
- 提交时拒绝已存在的历史任务（409）——用"先放宽阈值建 p=2 任务、再恢复 1"复现真实升级场景；
- 并行度 1 不受影响（增量仍正常），避免误伤正确配置；
- 真机验收 6/6（`tests/etl-s1-cluster/parallelism-guard.py`）；单测 `ParallelismGuardPropertiesTest` 3 例。

**根因仍未定位**：并行度 2 的作业里 source 两个 subtask 都 RUNNING，但快照后不再读 binlog；
下一步查 CDC 3.x `PrePartition/PostPartition` 与 `ScanSourceEnumerator` 在"子任务数 > 表分片"时的行为。

### 2026-12-12（第八轮）24h 长稳采样启动 + 发版报告重写 + 护栏进 CI

**24h 长稳（GL14 硬性项）开始跑真数据**：`tests/etl-s1-cluster/soak.py`
- 3 个任务（并行度 1）持续写入，每 5 分钟采样：一致性（行数+抽样逐值）、容器 RSS、作业状态、checkpoint；
- **可跨轮次续跑**（state.json 复用任务，不重建表），因此不受单个会话时长限制；
- 三处设计取舍：① 一致性判定加 90s 收敛窗口（第一版插完立刻比对，把"还没追平"误报成不一致，连报 3 轮假告警）；
  ② 共享集群没有定期 checkpoint（completed 恒 0），这一列**不能**当健康指标，已在报告注明；
  ③ 采样异常记录而不中断，避免"重启后全绿"掩盖问题。
- 已启动 26h 采样，**尚无 24h 数据，不判定通过**；初步趋势（数十分钟）RSS 稳定。

**并行度护栏进 CI**：新增 `ParallelismGuardApiTest`（2 例）——
并行度 2 保存被拒 400 且文案含"并行度/增量"；并行度 1 保存+提交均放行（护栏不误伤）。
提交时拦截（历史任务）仍由真机脚本覆盖，因为构造"已存库且 parallel>1"的任务必须绕过该校验。

**发版报告重写**：`ETL-RELEASE-READINESS.md` 之前存在自相矛盾的段落与过期数字（768 例等），
已整体重写为：一句话结论 → 14 项门禁逐项（含证据位置）→ 三个阻塞项（并行度/24h/千万级）→
S1 已验能力与边界 → 上线前清单 → 易误解点 → 证据边界。

### 2026-12-12（第九轮）千万级实测：实时链路 9/9，核对撞上 50 万键硬上限

**1000 万行实时同步 9/9 通过**（`tests/etl-g-gate/scale.py --rows 10000000`，并行度 1）：

| 项 | 实测 |
|---|---|
| 播种 | 1000 万行 187.2s（交叉连接批量，此前递归 CTE 在千万级不可用） |
| 快照吞吐 | 1000 万 / **1406s = 7 112 行/秒**（含启动） |
| 增量延迟 | 200 行 UPDATE → **15.8s** 可见 |
| 一致性 | 行数/SUM(qty)/MIN/MAX(id) 双侧一致；300 键抽样逐字段一致 |
| 删除 | 删 25 000 行后 9 975 000，已删键不复活 |
| 源库 | `Threads_running=5`、`Innodb_row_lock_waits=0`（单次采样） |

**核对差点被我写成假结论**：第一次跑 1000 万行核对 **15.1 秒 SUCCEEDED**，看着像"千万级核对很快"。
实际平台返回 `truncated: true`、`maxKeys: 50000`，文案明写"已达扫描上限、**未完整核对**"，
只扫了 40 万键（8 分片 × 5 万）。**如果直接记"通过"，就是把平台已经如实标注的截断当成了全表结论。**

补齐真实数据：放宽上限 + 限定区间 + 单分片后 **399 000 键 / 9.1s ≈ 44 000 键/秒**、`truncated=false`、
0 差异。由此得出 GL10 的硬限制：**单次核对上限 `MAX_MAX_KEYS=500 000`**，千万级不可能一次核完，
必须区间拼接（约 20 个任务）；拼接方案本轮**未实跑**，按速率外推约 3.8 分钟（标注为推断）。

**顺手记下核对 API 的四个必填细节**（本轮连踩四次：裸表名、keyColumns、键列须在比对列里、
分片须给 rangeColumn），已写进 G-GATE，避免下次再花同样时间。

### 2026-12-12（第十轮）⛔ 修掉一个静默少数据的缺陷：区间上界被当开区间

**发现路径**：做千万级"区间拼接核对"时，每段扫到的键数总比 SQL `BETWEEN` 少 1，追到了根因。

**缺陷**：`BackfillPlanner.keyPredicate()` 生成 `col >= start AND col < end`（左闭右开），
但用户界面/API 的"结束主键"语义是**包含**；`ReconcileService` 的自动推导路径又在外面自己 `+1`，
两条路径语义不一致。影响**补数**与**核对**：区间拼接时每段上界那一行会被静默漏掉（少补数据、不报错）。

**真机证据（修复前，三组区间全部少 1）**：[1,1001] 998 vs 999、[1,1000] 997 vs 998、
[9999001,9999999] 996 vs 997。

**修复**：`planByKey` 把用户给的 `end` 统一视为**闭区间**、内部 `+1` 转开区间；
删掉 `ReconcileService` 里那处自行 `+1`（否则变 `+2` 越界）。选闭区间的理由：多覆盖一行幂等安全，少覆盖才危险。

**验证**：单测新增"结束主键被包含"回归例 + 单值区间用例；`ReconcileShardApiTest` 期望改 `< 302`；
后端全量 **792/792**；**真机三组区间修复后与 SQL 完全一致**（999/998/997）。

**千万级完整核对的资源边界（如实记录，不算通过）**：修复前 20 段全 SUCCEEDED、111.5s、89 462 键/秒
（但数据带缺陷）；修复后同时跑长稳采样时，后 6 段因 Doris BE `MEM_ALLOC_FAILED` 失败。
⇒ 机制可行、修复正确，但"有并发负载时能否跑完"**未证明**。

**长稳期间发现平台内存异常（未定性）**：48 个核对作业全部结束后，平台容器 RSS 从 322 MiB
涨到**约 7.9 GiB 且不回落**（当时 CPU 0.15%、仅 3 个轻任务）。两种解释目前**分不开**：
① JVM 堆扩张后不归还 OS（正常）；② 真泄漏。判据需要"GC 后堆使用量"，而平台镜像**没有 jcmd**。
⇒ 本轮只记录"RSS 不回落"，不下"泄漏"结论；下一轮先给镜像加 jcmd/JMX 再定性。

### 2026-12-13（第十一轮）⛔→✅ 并行度 > 1 根因修复：缺的不是并行度逻辑，是 checkpoint

**这是本轮价值最高的一条**（此前被记为"阻断级、根因未定位"）。

**根因（反汇编 `flink-cdc-pipeline-connector-mysql.jar` + JM 日志双向确认）**：
`MySqlSnapshotSplitAssigner.onFinishedSplits` 在 `currentParallelism == 1` 时直接把状态置
`finished`；**并行度 > 1 时只打印 "waiting for a complete checkpoint"，不翻转状态**，
翻转只能由 `notifyCheckpointComplete` 触发。而 CDC 默认
`execution.checkpointing.interval = Long.MAX_VALUE`（等于不检查点）⇒ 状态永远停住 ⇒
`MySqlHybridSplitAssigner.getNext()` 永不产出 `MySqlBinlogSplit` ⇒ 增量事件根本不进管道。
`MySqlSourceEnumerator.assignSplits()` 对空结果只 `break`，**不打日志不报错**，所以平台显示 RUNNING。

**为什么此前查错方向**：一直在查"CDC 的 split 路由 / 并行度配置"，但那是结果不是原因；
真正的变量是"有没有 checkpoint"。同时这也解释了旧记录里"共享集群 `completed` 恒为 0"。

**修复**：`CliCdcEngineClient.buildCommand` 对**所有集群**注入
`-Dexecution.checkpointing.interval`（默认 30s，新增 `dataark.engine.checkpoint-interval`）、
`mode=EXACTLY_ONCE`、`state.checkpoints.num-retained`（默认 3），
可选 `state.checkpoints.dir`（`dataark.engine.checkpoint-storage`）。
原来只有专属集群路径加，共享集群没加——这正是缺陷能在默认环境复现的原因。

**真机验证（同一脚本，修复前后对照）**：

| 组 | 表数 | 并行度 | 修复前增量 | 修复后增量 | 切换耗时 |
|---|---|---|---|---|---|
| A | 1 | 1 | ok | ok | 5.4s |
| B | 1 | 2 | **丢失** | **ok** | 31.4s |
| C | 2 | 1 | ok | ok | 21.4s |
| D | 2 | 2 | **丢失** | **ok** | 32.2s |
| E | 2 | 3 | **丢失** | **ok** | 21.3s |
| F | 4 | 4 | 未测 | **ok** | 17.5s |

**顺带纠正一条旧结论**：`docs/SIZING-onepage.md` 之前写"并行度建议 ≥ 表数量"——
在修复前这是把用户引向故障；现在该建议不再有正确性风险，但仍需按 slot 与任务数规划。

**代价（写进 SLA 口径）**：并行度 > 1 时"快照写完 → 增量可见"多一个 checkpoint 周期，
默认 30s 下实测 17~32s。这是 CDC 保证 exactly-once 交接的设计，不是缺陷。

### 2026-12-13（第十二轮）S2 内存专项定性：不是泄漏，是一次性加载 + 堆无上限 + 空闲不归还

判据不是 RSS 而是**GC 后的堆 used（存活集）**——先给平台镜像补诊断能力
（`Dockerfile.diag`：同一份 app.jar、同一 JVM 参数，只补 jcmd 等工具），
再以环境变量注入 `-Xlog:gc*` + `-XX:NativeMemoryTracking=summary` + JFR + `-XX:G1PeriodicGCInterval=30000`。

**决定性数据**（2 并发 × 50 万键 × 2 轮）：

| 指标 | 改造前 | 改造后 |
|---|---|---|
| 基线 RSS | 394 MiB | 399 MiB |
| 运行期峰值 RSS | 2678 MiB | **1794 MiB** |
| GC 后**存活集峰值** | 1372 MiB | **372 MiB（−73%）** |
| 静默末期 RSS | 852 MiB | **552 MiB** |
| 静默末期存活集 | 49 MiB | 48 MiB（都回落到基线） |
| 一致性 | 0 差异 | 0 差异 |

⇒ 存活集能回落到基线 = **没有泄漏**；RSS 不回落是"已提交堆不归还 + 空闲不触发 GC"。
历史 7.9 GiB 也是同一机制（48 个作业反复把堆顶上去后停住）。

**结构性整改**：核对从"两侧全量行装内存（键文本+行哈希+全部列值）"改成
"目标端只留紧凑键→哈希索引（`CompactKeyIndex`，开放寻址无装箱）+ 源端不落表 + 列值只取样本行"，
JDBC 侧 `setFetchSize(Integer.MIN_VALUE)` 让驱动逐行读（否则驱动会把结果集又攒起来）。
两条路径（流式/兼容）由 `StreamingComparisonEquivalenceTest` 用同一份数据逐字段比对守住。

**运行期保护**：提供 `deploy/compose/compose.mem-limit.yml`（容器内存上限，堆按上限算）、
空闲期 GC 归还（实测 RSS 2678→852 MiB）、核对并发固定 2、单次 50 万键上限。
**明确不做**：靠调大 Xmx / 加内存 / 定期重启"解决"S2。详见 `docs/S2-MEMORY-ANALYSIS.md`。

### 2026-12-13（第十三轮）区间边界加固：end+1 与宽度溢出（Long.MAX_VALUE 不再误判）

用户语义统一为「主键区间双闭 [start, end]」，内部规范形仍是左闭右开（分片首尾衔接靠它）。
本轮改的是**边界算术**：

- `parseKey(end) + 1` 在 `end = Long.MAX_VALUE` 时溢出成负数，报错文案还是
  「起始主键必须小于结束主键」——与事实相反，用户无从自查；改用 BigInteger，
  并把"上界是 MAX_VALUE"渲染成 `<= 9223372036854775807`；
- 宽度 `to - from` 在极端跨度（MIN_VALUE ~ MAX_VALUE）溢出，会把"区间比片数还小"误判成真；
- 空区间（start > end）文案改为「不能大于…区间为双闭区间」，避免与"单条记录区间合法"混淆。

**回归矩阵**（`BackfillPlannerTest` 新增 8 例）：Long.MAX_VALUE 上界、切到上界不丢尾、
负主键连续切分（相邻片首尾严格衔接）、极端跨度、单条记录区间（多量级）、空区间文案、
重复规划幂等、复合主键场景区间列只作用在范围列上。后端全量 **808/808**。

### 2026-12-13（第十四轮）并行度深层验收：1/2/3/4 全过，护栏按已验证范围放开

矩阵（A–F）只证明"插一行能到"，不足以放开护栏。新增
`tests/etl-g-gate/parallelism-acceptance.py`（并行度 2 真机）覆盖授权原文列的重点项：

| 项 | 实测 |
|---|---|
| 初始快照完整性 | 2 表各 3000 行，`COUNT(*)=COUNT(DISTINCT id)`（去重差 0） |
| 快照→增量切换 | 21~32s（= 一个 checkpoint 周期） |
| INSERT/UPDATE/DELETE | 100 插 + 100 改 + 50 删 ⇒ 3051 行，`SUM(qty)/MIN/MAX` 双侧一致 |
| 主键变更 | `id=1→900001`：新键到达、旧键计数 0 |
| 删除不复活 | 多轮增量后已删键仍为 0 |
| TM kill 故障恢复 | 停机窗口继续写 ⇒ 恢复后 3032 行、去重差 0、两批已删键均 0 |
| 多任务并发 | 两个 p=2 任务同时跑 ⇒ 10/10（各 3001 行、增量行未串表） |

**护栏**：`max-sync-parallelism` 默认值 1 → **4**（= 已验证上限），>4 仍拒绝；
保存/提交文案与前端弹窗同步改为"已验证 1~4 + 多一个 checkpoint 周期的代价"。

**脚本工程经验（写进脚本注释，避免下次再踩）**：
① 真机脚本要**分阶段落盘指标**——只在最后打印，中途失败会丢掉全部数据（本轮踩过）；
② 千万行 `SUM()` 校验要按分钟级设超时，否则报 `退出码 4294967295`，看不出是超时；
③ 播种 SQL 的三层 10 叉连接只有 1000 行，要 3000 行得用四层——**期望值应从源表 `COUNT(*)` 读**，
不要写死常量（本轮踩过）。

### 2026-12-13（第十五轮）GL5 12 项矩阵在新构建上复跑 12/12 + 共享目标表专项 2/2

checkpoint 改动会影响所有作业，因此 GL5 必须在新构建上重跑（不能拿旧证据）：

- `gl5-matrix.py`：**12/12**（全列/部分列+sequence 删除、组合主键精确删除、主键变更、
  无 sequence、相同版本乱序、DELETE×UPDATE 竞争、DELETE×补数竞争、savepoint 恢复、
  TM kill 重试、旧任务兼容、不同映射列集合）；
- `gl5-shared-legacy.py`：**2/2**（update-before 回归 ×3 轮、多任务共享目标表列级互不覆盖）。

**按授权 §五 解除护栏**：删掉"必须传 `partialColumnDeleteAccepted=true` 否则 400"的硬拦截，
改为放行 + 日志留痕（字段保留向后兼容）。未验证组合（部分列 + 多表）继续拒绝。
后端全量 **810/810**；前端 319/319（改了弹窗文案的一条用例）。

**如实保留的一条约束**：共享目标表的删除是**行级**语义——任一任务删键会带走整行
（Doris 唯一键模型决定），平台只能保证列级写入互不覆盖 + 重叠显式确认 + 如实告知。

### 2026-12-13（第十六轮）GL10 千万级：补数 13.3 万行/秒、完整核对首次跑通（覆盖率 1.0）

新脚本 `tests/etl-g-gate/gl10-scale.py`（可失败并留证）：

**补数**（先清空目标表，证明是补进去的）：9 975 000 行 / **75.2s** / **132 646 行/秒**、
20 片 0 失败、`rowsRead==rowsLoaded`、聚合与键界双侧一致；BE 峰值 2.9 GiB、平台 1.28 GiB。

**完整核对**：40 段 × 25 万键，**40/40 SUCCEEDED**、扫描 **9 975 000 键（覆盖率 1.0）**、
**零截断**、缺失/多余/字段差异全 0、**79 167 键/秒**、BE 峰值 1.61 GiB、平台 790 MiB、
**无 `MEM_ALLOC_FAILED`**。

与上一轮对照（失败证据保留）：20 段 × 50 万键 + 3 个长稳任务并发 + 旧"两侧全量装内存"实现
⇒ 后 6 段 `MEM_ALLOC_FAILED`。结论：**不是平台逻辑问题**，是"单段太大 + 一次性加载 + BE 无上限"叠加。

### 2026-12-13（第十七轮）⛔ 环境资源事故：Docker 引擎被栈内内存配置压垮（三次）

现象：核对/补数进行中，**Docker 引擎整体消失**（宿主 `docker` 连不上 npipe，所有容器 exit 255），
不是单容器 OOM。定位到两条真实的配置问题：

1. 本机**没有 `.wslconfig`** ⇒ WSL2 默认最多拿宿主 50%（32 GB ⇒ ≈16 GB）；
2. 而 loop 栈 `taskmanager.memory.process.size` 默认 **8192m × 2 个 TM = 16 GB**，
   再加 Doris BE（无上限，默认按物理内存比例）、FE、MySQL、平台进程 ⇒ 必然压垮虚拟机。

处理（隔离测试环境资源调整，已记录前后配置）：
- 新增 `C:\Users\WYH\.wslconfig`：`memory=10GB / processors=8 / swap=8GB`（`wsl --shutdown` 生效，
  实测 Docker 可见内存从 15.48 GB 降到 9.94 GB）；
- 栈改为**单 TM × 4 slot × 2048m**（原 2×4 slot×8192m）；
- `compose.mem-limit.yml` 扩展到 BE/FE/JM（平台 3g、BE 3g、FE 1.5g、JM 1.5g）。

**这条对验收的影响**：本机吞吐数字偏保守（资源被刻意调小），**不能直接换算生产容量**；
但也说明"资源准入/上限"必须进生产基线——这正是 S2 整改里的一条。

### 2026-12-13（第十八轮）压缩版最终验收与版本收尾（按用户压缩授权执行）

用户明确压缩验收范围：不再机械追求 24h/72h 连续时长，改为**以风险覆盖为核心的针对性验收**，
并要求冻结 V1.1 候选版本、形成可交付部署包。本轮结果：

**① 长稳 14.76 小时**
166 轮采样全部一致；checkpoint 1802/1802/1803 **零失败零恢复**；容器 RestartCount 全 0；
平台 GC 后存活集 23~29 MiB 稳定；JM 元空间 15 小时仅 +9 MiB、Old GC 全程 0 次。
停止走平台 API 正常取消（3 个 run HTTP 200），证据固化在 `docs/evidence/v1.1-20261213/`。
**24h/72h 未完成，按授权延期，不相乘为通过**；交付 `tests/etl-soak/` 可独立执行的长稳工具
（start/status/stop/report，含资源保护告警与"中断不累加时长"）。

**② S2 收口 5/5 通过**（`s2-closure.py`）：重复核对存活集零增长；千万级核对峰值 859 MiB / 3072
且覆盖率 1.0、零截断；并发核对遵守 2 线程池准入；取消后存活集回落；`maxKeys` 不足时必标 truncated。
判据修正：首次跑 FAIL 是因为拿 RSS 当判据（422→773 MiB），而 GC 后存活集 29→29 MiB **零增长**——
与 S2 定性的方法论错误相同，已改为"存活集为主、RSS 只设上限"。

**③ S1 生命周期专项（重大发现）**
- 共享集群：每轮提交 **+26~34 MiB** 元空间（≈ +3900 类），第 6 次提交 `OutOfMemoryError: Metaspace`，
  JM 退出——缺陷复现并量化；
- **新发现：TM 同样中招**。GL5 跑到第 6~7 个作业时 TM 也元空间 OOM（此前只记录 JM 侧）；
- 独立集群：5 轮元空间仅 **+0.04 MiB**、类加载 0 增长、每轮 `clusters 1→0`、`procs 3→1`
  ⇒ **ADR-0062 方案 A 的隔离与回收得到真机验证**；
- 附带发现：专属 JM ≤512m 起不来（Flink 要求 Total Flink Memory ≥ Off-heap 128m，可行下限约 704m）；
  `/api/v1/engine/clusters` 的 instances 累积 DESTROYED 记录（实测 40 条）无清理窗口。

**④ GL5 最终构建复核 10/12**
9 项删除语义直接通过（含**保存点生成 + 从保存点恢复 201**——早前"卡 STOPPING"实为 JM/TM
处于元空间崩溃边缘的假象，在 1024m 元空间下自愈，结论据此更正）；
#8 判据有竞态（先停实时再补数、2s 后删源行，通过与否取决于时序）；
#10/#11 因**单 TM 拓扑**下 kill 唯一 TM 使 slot 归零，作业 10×10s 重试耗尽而 FAILED
（`NoResourceAvailableException`）⇒ 生产必须 ≥2 TM，已写入部署建议。

**⑤ 主动风险验证**（不依赖长时间运行）
日志轮转 Docker `max-size=50m × max-file=5`（单容器硬上限 250 MB）；SQLite 元数据库主库 3.00 MiB、
**WAL 3.96 MiB**、`auto_vacuum=0`、freelist 1.31 MiB，`sync_audit_log` 2148 行只增，
`audit-retention.sh` dry-run 可用；checkpoint 未配 storage ⇒ 不落盘无堆积（长稳累计 1800+ 零失败）；
跨日 TIME 模式分 3 片补数，目标端总数与逐日行数均与源端一致。

**⑥ 回归与收尾**
后端 **810/810**、前端 **319/319**、`pnpm typecheck`/`build` 全通过。
容器上限再次修正（FE 2560m 跑到 98% ⇒ 3584m；补上 TM 上限）；
保存点目录补齐到平台/JM/TM **三方共享**（原来只有平台挂载）。

**五级分类结论**：已通过（功能类全部）/ 部分通过（GL5 12 项中 10 项、S1 专项、GL14）/
未通过（GL5 #10-#11 单 TM 拓扑、S1 共享集群长期运行）/ 延期（24h、72h）/ 不适用（GL8、GL13、列级删除）。
发布层级：**内部测试达到、受控试用达到（有条件）、正式生产发布未达到**。

### 2026-12-29（第十九轮）进度复核 + ETL 后续开发计划

**复核（以 git 与实测为准）**：自 12-13 第十八轮后，仓库只有两笔提交（均为 12-14）：
`95f9c30` 给部署版 compose 补 ETL 开关透传（`DATAARK_ETL_ENABLED` / `DATAARK_ETL_L4_MODE`）、
`b4ca94d` 部署手册补「坑 4」。**功能代码未变**，当前基线 `b4ca94d`。
12-14 在测试环境打开 `dataark.etl.enabled`（受控试用），并验证：能力清单 200 `enabled:true`、
`/etl/validate` 越过闸门进入静态校验；**生产开关仍为 `false`**。

**发现文档滞后**：`ETL-PLAN.md` §0.0 阶段状态停在 12-11、`ETL-HANDOFF.md` §4 停在 12-12
（仍写"GL10 暂缓、S1 等授权"），与 12-13 结论冲突。本轮已同步：
- `ETL-PLAN.md`：头部状态与 §0.0 加 12-29 补注（并行度已修复、GL10 千万级/GL5 10-12/S1/长稳以 READINESS 为准）；
- `ETL-HANDOFF.md`：§4 重写为截至 12-29 的待决策（含 GL5 #10/#11、S1、生产开关条件），§5 测试数改为 810/319；
- `ETL-RELEASE-READINESS.md`：新增 §7「ETL 当前能力边界与后续计划」并链到新文档。

**新增 `docs/ETL-NEXT-PLAN.md`（后续开发计划）**，以代码与能力清单实测为边界：
- 当前只开放 `ROUND` / `UPPER` 两个函数、`INT/BIGINT/DECIMAL/VARCHAR` 四类类型；
  语法只支持列/字面量/`+ - * /`/比较/AND OR/CAST/CASE；不支持 `IN`、`LIKE`、`IS NULL`、`BETWEEN`、`NOT`；
  F1–F6：子查询/JOIN/窗口/聚合/正则/日期函数、IN 列表、可空列算术、裸除法、数值转字符串、过滤引用计算列；
  引擎 `SqlType` 无日期类型（日期列只能直通）；无多表 JOIN / SQL 任务 / UDF / 自动建表。
- 局限的根因是**双引擎语义一致**（实时 CDC 与 MySQL 补数必须算出同一值）+ AST 唯一真源 + 安全边界，
  **验证工作量而非代码量**；所以只能按白名单逐项开放。
- 计划分 7 批：**R** 可靠性收尾（S1 默认专属集群、多 TM 下复验 GL5 #10/#11、24h/72h 长稳、HA、开关分级）→
  **A** 字符串/NULL/数值/语法基础扩展 → **B** 字符串进阶、IN/BETWEEN、过滤引用计算列 → **C** 时间类型与函数（先出时区 ADR）→
  **D** 类型扩展 → **E** 多表/SQL/聚合/UDF/软删除重建（需单独立项，不在本计划承诺）→ **F** 产品化与运维；
  并写明"明确不做"（任意 SQL 文本、非确定函数/正则、自动 TRUNCATE/改列、UDF、未验证先开）。
- 立即可做的低成本项：**`capabilities.forbidden`（F1–F6）已由接口返回、前端类型里有，但
  `EtlConfigPanel` 只渲染 `functions` 与 `limits`，没有展示 forbidden** → 前端把能力边界常驻显示即可，
  这正对应"用户觉得局限大"的感受来源；另建议把能力边界写进任务编辑页提示与操作手册。

**未变更**：本轮只改文档与新增计划，未改代码、未跑回归（沿用 12-13 的 810/319 与 12-13 验收结论）。

### 2026-12-29（第二十轮）面向 AI 的说明文档审查：界面规则落成机检

**范围**：根 `AGENTS.md` 与它声明的必读规范（`docs/UI-GUIDELINES.md`、`docs/DEVELOPMENT-PROGRESS.md` §2.10）。
未改产品代码与业务逻辑。

**新增机检 `tests/ci/check-ui-guardrails.sh`**（接入 `.github/workflows/ci.yml` frontend job）：
1. `.vue` 的 `<style>` / `style=` / `:style=` 里写死十六进制颜色（允许 `var(--…)` 回退）；
2. 覆盖 Element Plus 的选择器优先级 < (0,2,0)（双类或父类+子类）；
3. 主导航必须是固定五项顶部导航（运行总览 / 同步任务 / 数据源 / Kettle 迁移 / 运维中心），无侧边栏；
4. 组件 `<style>` 必须 `scoped`、`src` 里不得新增 `base.css` 之外的全局样式入口、`src/styles/` 只放 `base.css`；
5. `tests/ci/ui-token-baseline.txt` 的 96 个 `--da-*` token 不得改名/删除（只增不改名）。

**注入验证**：临时样例目录分别注入 6 类违规，脚本均以退出码 1 命中对应项；本仓库运行通过（退出码 0）。
**顺带修复**：`frontend/src/styles/base.css` 一条 `.el-empty__description p`（(0,1,1)）改为
`.el-empty .el-empty__description p`（(0,2,1)），补上唯一低于门槛的 EP 覆盖选择器。

**清理**：
- `AGENTS.md` 3845 → 1808 字节：删除已机检的 4 条界面红线与 MySQL 8.4 长反例，保留"结论必须来自实测"的
  证据纪律与三级措辞（不可机检）、指向必读文档的指针与 `check-ui-guardrails.sh` 一行入口；
- `docs/UI-GUIDELINES.md` §2/§3.2/§15：手写 grep 自查替换为同一条机检脚本，补齐 `cd ..`；
- `docs/DEVELOPMENT-PROGRESS.md` §2.10：四条红线/提交门禁改为机检入口 + 保留判断项（皮肤复用、真实浏览器自检）。

**回归**：`pnpm typecheck` 0、`pnpm test` 319/319、`pnpm build` 0；界面门禁退出码 0。
**未处理（判断项）**：`rgba()` 渐变/阴影（22 处）未收紧，留作设计判断。

### 2026-12-29（第二十一轮）批次 S：受限 SQL 表输入（T01–T09；T09 真机已验证）

**范围**：按 [ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md) 与远端 issues #2–#10 的依赖顺序，
先完成 ADR-0064 与离线 PoC，再推进 SQL 模式实现与 T09 真机验收；未改生产默认
`dataark.etl.enabled=false`，未改执行架构/连接器。T01–T08 阶段未提交 Flink 作业；T09 在隔离
loop 栈提交真实 CDC 作业并在验收后停止、清理。

**已交付（代码 + 测试）**：

- `ADR-0064`：受限 SQL 表输入作为现有 ETL 编译前端的决策、边界与 PoC 证据；
- 引擎门面 `SqlTableInputCompiler`：单条单表 `SELECT` 骨架、直通/别名/`*`、表达式列、
  可选 WHERE、目标列覆盖/重复/未知列与 SQL 专属诊断（E400–E406，E340/E310 复用）；
  每个表达式复用 `RestrictedExpressionParser` / `TypeChecker` / `ExpressionCompiler` / 双渲染；
- 服务端：路由 ETL 配置新增 `inputMode`/`sqlText`，保存/校验时由 `EtlSqlCompiler` 重新编译并
  派生 `columns + computedColumns AST + filter AST`，不采信客户端派生字段；不可变版本递增；
  SQL 映射列的目标类型/容量检查、影响预览按 SQL 草稿重派生、变更分类覆盖映射来源变化；
- 前端：`EtlConfigPanel` 增加「结构化构建器 / SQL 模式」互斥选择、复用 `SqlEditor`、展示服务端
  SQL 能力/禁止项与结构化诊断、规范化 SQL/全输出列双渲染/试算过滤标记；SQL 模式 payload 只发
  模式与原文，`etlPayloadOf` 同步；TaskEditDialog 隐藏 SQL 模式下的列映射勾选区；
- T07 互转：服务端新增只读 `POST /api/v1/etl/convert`（构建器→SQL 复用 `CdcRenderer` 生成规范 SQL
  并重新编译；SQL→构建器复用派生结果），前端切换先请求候选、展示确认区，用户确认后才应用，
  转换被阻止时列出问题且不改原配置；ETL 关闭时转换接口同样 403；
- 能力清单新增 `sql` 字段；OpenAPI/API 文档与函数白名单/ADR-0061 边界同步更新。

**实测证据（2026-12-29，本机 JDK 21.0.11 / Maven 3.8.8）**：

| 检查 | 结果 |
|---|---|
| 后端全量 `mvn -o -B -f backend/pom.xml clean verify`（本机真实 L4 环境变量已配） | `Tests run: 825, Failures: 0, Errors: 0, Skipped: 0`，`BUILD SUCCESS` |
| 引擎 SQL 门面 `SqlTableInputCompilerTest`（含真实 L4） | `Tests run: 9, Failures: 0, Errors: 0, Skipped: 0` |
| ETL/任务定向回归（校验、SQL 保存/版本/互转、分类、影响、发布、关闭闸门、OpenAPI、TaskApi） | 全部通过；`EtlValidateApiTest` 11/11、`EtlSqlModeApiTest` 7/7、`EtlDisabledApiTest` 3/3、`OpenApiContractTest` 2/2 |
| 前端全量 `pnpm typecheck && pnpm test && pnpm build` | 35 个测试文件 / 326 用例通过；typecheck/build 通过 |
| 界面机检 `bash tests/ci/check-ui-guardrails.sh` | 通过（硬编码颜色 / EP 覆盖 / 五项导航 / 唯一全局样式 / token 不改名） |

**T09 真机验收（2026-12-29，已完成）**：

在独立 `dataark-loop-t09` 栈（MySQL 8.0.46 / Doris 3.1.4 / Flink 1.20.1 + Flink CDC 3.7.0-1.20，
1 TM × 2 slots）上运行 [tests/e2e-sql](../tests/e2e-sql/README.md)。真实 MySQL → Flink CDC → Doris
的 SQL 模式任务最终 `EXIT=0`，**97 项 PASS、0 项 FAIL**：

- SQL 校验 + 真实 L4 编译 + 样本试算；任务保存、服务端派生映射/计算列/过滤 AST 与 YAML；
- CDC 作业 `RUNNING`；快照 8 行；增量 INSERT/UPDATE、过滤跨越出/回、被过滤插入不落地、
  DELETE、drain/保存点停止；
- 补数恢复人为破坏的计算列，每片 `rowsRead == rowsLoaded`，已删除/被过滤的 id 不复活；
- 目标表按 SQL `SELECT` 交错列序建立，逐列值核对通过（含 `c_half`、`name_upper`）；
- 等待 120 秒写入冷却期后核对（未传 `allowWhileWriting`）：两侧各 8 行，0 差异、未截断。

完整命令与输出：[T09 证据](evidence/T09-sql-e2e-2026-12-29.md)、
[原始日志](evidence/t09-sql-e2e-2026-12-29.txt)；复跑说明：[tests/e2e-sql/README.md](../tests/e2e-sql/README.md)。

T09 真机暴露并修复两个产品缺口：

1. 保存含 L4 不可用问题的 SQL 时返回 500：`TaskService.validate` 现捕获 `TaskSpecException` 并转为
   结构化 400；`EtlSqlModeApiTest.saveRejectsL4UnavailableWithStructuredError` 回归。
2. SQL 模式计算列替代源列被误判为部分列写入：`TaskRunService.guardPartialColumnWrites` 现对
   `route.etl().sqlMode()` 跳过该守卫；`EtlSqlModeApiTest.sqlModeComputedReplacementIsNotTreatedAsPartialColumnWrite`
   与原有 `PartialColumnSubmitGuardTest`（8/8）回归。

**未验证 / 边界**：

- 本次隔离平台显式设置 `E2E_MIN_FREE_MEMORY_MB=0`：开发机上 Flink `/taskmanagers` 报告宿主机物理
  空闲内存仅 666 MiB，低于继承的 1024 MiB 准入门槛，会使真实作业停在 `QUEUED`；T09 不验证容量
  准入/排队，未改项目默认值。
- 未验证：多并行度、大规模表、HDFS 保存点、切换双跑、schema 演化、白名单之外的 SQL。

### 2026-12-29（路线 3 独立立项）Flink SQL 流式任务：ADR-0065 + 最小 PoC

用户确认把**路线 3（原 P6，Flink SQL 流式任务：`mysql-cdc + Flink SQL JOIN/GROUP BY/窗口 → Doris`）**
作为独立任务立项，并以官方 Streaming ETL 教程作为参考；经两轮评审（用户全部同意），边界与计划
记录在 [ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)，并在
[ETL-NEXT-PLAN](ETL-NEXT-PLAN.md) 批次 E 标注已独立立项。

**已确认的边界（摘要）**：

- 本轮交付 = ADR + 最小真实 PoC（不产出生产功能），沿用 P6 预研口径与 4–6 人日估算，不阻塞 S；
- 官方教程只作为参考/假设（Flink 1.20.5 + CDC 3.7.0，MySQL/Postgres → Elasticsearch，SQL CLI），
  不含 Doris sink、平台 DDL 生成、L4、补数/核对；**"可实现"只由锁定版本下的真实作业证明**；
- 首期 PoC 只做双表 INNER JOIN → 人工预建 Doris 表；验证快照、增量 INSERT/UPDATE/DELETE、
  维表更新传播、一次 checkpoint/savepoint 恢复；聚合/窗口、LEFT JOIN、UDF/维表关联、
  批式回填与核对不在本期；
- 与 S 的关系：S 仍只做单表受限 SQL 文本 → 现有 AST；路线 3 独立 SQL 入口/解析路径，
  不复用 S 的 parser、不要求 S 支持 JOIN；S 验收不含 JOIN/聚合/多表/窗口/子查询；
- 架构：新任务类型 + 新运行器/提交路径 + 独立版本/状态模型；平台只生成 Flink 逻辑表 DDL
  + `INSERT INTO` 外壳，用户受控 SELECT；物理 Doris 表人工预建，不自动建表/改列/TRUNCATE；
- 运行：只在专属 Flink 集群（S1 相关），Flink 1.20.x / CDC 3.7 沿用锁定版本，
  Doris connector 先试镜像已有 jar，失败再评估官方 connector，最终以 PoC 锁定；
- PoC 不改平台生产代码/元数据库/UI，用 SQL Client `-f` 提交；真实地址与口令只走环境变量，不进仓库；
- 本轮只落 ADR-0065 + 计划条目 + 本记录；正式规格、用户故事与 GitHub issue 等 PoC 后再发。

**最小真实 PoC 已完成（2026-12-29）**：在隔离测试机上的专属栈（Flink 1.20.1、MySQL 8.0.46、
Doris 3.1.4-rc02，1 FE / 1 BE）使用镜像已有 jar（CDC 3.7.0-1.20 的 MySQL/Doris pipeline
connector + `mysql-connector-j-8.4.0.jar`，放入 `/opt/flink/lib`），以 Flink SQL Client `-f`
提交 `dataark-sqlpoc-inner-join`（Job ID `83ac58667b99eb23dacf0061e1d5eb24`），RUNNING。

| 验证项 | 结果 |
|---|---|
| 双表 INNER JOIN 快照 → 人工预建 Doris Unique Key 表 | 3 行源数据 → 3 行目标，逐列一致（已验证） |
| 增量 INSERT / UPDATE / DELETE | 6 个步骤全部通过：新增 1004、改金额 1001、维表商品名更新传播、JOIN 键变更、维表类别更新传播、删除 1002（已验证） |
| 一次 checkpoint 恢复 | kill TM 容器并重建 TM：作业 RUNNING→RESTARTING→RUNNING，JM 日志从 Checkpoint 15 恢复；恢复后 INSERT 1005（product_id=1）在 Doris 正确出现 Laptop Pro 且其余行保留最新值（已验证） |

SQL 是平台生成形态的 Flink DDL（两个 `mysql-cdc` 源表 + `doris` sink + 受控
`INSERT INTO ... SELECT ... INNER JOIN`），在专属集群的 JobManager 容器内用 SQL Client 提交；
详细证据见 [ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)「PoC 实测证据」。
**仍未验证/未开始**：exactly-once、吞吐/长稳/并行度矩阵、LEFT JOIN/聚合/窗口、平台新任务类型
与 UI/API 接入、生产化实现；全部为合成小数据与临时环境，真实地址/口令未入库。

### 2026-12-29（路线 3 首期正式规格）Flink SQL 流式任务：双表 INNER JOIN → Doris

批次 S 已由提交 `02d23c4` 完成（T01–T09，真机验收通过）。按用户指示，把路线 3 从 ADR-0065 + PoC 推进到
**首期正式规格**：[ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)（状态：正式规格·首期切片），
并同步 ADR-0065、ETL-NEXT-PLAN 批次 E。

**规格要点（详见文档 D1–D12）**：

- 独立任务类型 `FLINK_SQL_STREAM`、独立三表（`flink_sql_task` / `_version` / `_run`）与 `/api/v1/flink-sql/**` 资源；不改 `sync_task*`、`TaskSpec*`、S 与既有 CDC 任务；
- 首期只支持同一 MySQL 数据源的两张表 INNER JOIN → 人工预建的 Doris UNIQUE KEY 表；右表 ON 列须包含唯一键、目标 Unique Key 须来自左表主键（拒绝多对多/一对多）；无 `*` 投影，列引用别名限定；输出按名称全覆盖目标表列；
- 平台生成 Flink 逻辑 DDL + INSERT 外壳，用户只写受控 SELECT；首期类型候选 INT/BIGINT/DECIMAL/VARCHAR（逐项实测入能力清单；PoC 已验 INT/DECIMAL/VARCHAR）；函数白名单初始为空并按能力清单逐项开放；
- 校验四态（PASSED/FAILED/L4_UNAVAILABLE/UNVERIFIED），静态 + L4 离线编译（不提交、不连库），未通过/不可用禁止保存与启动；保存/启动服务端重验，版本不可变、结构指纹漂移阻止启动；
- 只走专属集群、并行度固定 1、不排队；运行器沿用 PoC 路径（SQL Client `sql-client.sh embedded -f`）与锁定 jar；停止=取消，不做保存点恢复；
- 目标表独占；口令只在提交时解密、不入版本/API/UI/审计/日志，临时 SQL 文件 0600 并在提交后删除；新开关 `dataark.flink-sql.enabled` 默认 false。

**新增收敛（开发前确认）**：同源双表、右表唯一键/目标键来自左表主键、无 `*` 且别名限定、首期类型/函数清单口径、
并行度固定 1、目标表独占、不排队、不做保存点恢复、开关名与独立命名空间/表名 — 见规格「本规格新增的实现收敛」。

**验证状态**：本轮只写文档与核对代码，未改代码、未启动实例、未跑测试；新增功能均**未实现/未验证**。
ADR-0065 的 PoC 证据仍仅限其声明范围。已发布正式规格 Issue
[`#11`](https://github.com/Astronaut224/DataArk/issues/11)（open，标签 `ready-for-agent`）；
本轮未拆分子任务 issue。

---

## 2026-12-29（路线 3 子票拆分与 R3-T01 校验工作台）

用户确认后按 `/to-tickets` 的 6 个垂直切片发布子票 [#12–#17](https://github.com/Astronaut224/DataArk/issues/12)
（父规格 #11 保持 open，由用户决定关闭）。随后完成 **R3-T01（#12）校验工作台**：

- **引擎**（`com.dataark.engine.flinksql`）：独立受限 SQL 解析（T01 仅直通列/列别名、两表等值 INNER JOIN；
  表达式/WHERE 返回稳定的 `F113/F114` 暂未开放）、查询模型、能力清单（`INT / DECIMAL(p,s) / VARCHAR(n)`；
  BIGINT 仍未进入清单）、确定性渲染器、四态静态校验（同源表、左/右表顺序、别名限定、ON 唯一键、目标键来自左表主键、
  输出按名称全覆盖、类型兼容）与 Flink SQL L4 离线编译。
- **L4**：使用进程级复用的独立类加载器（只加载 Flink lib 与 mysql/doris pipeline connector + mysql-connector-j），
  用 Flink 1.20.1 Planner 注册三条 DDL 并对 INSERT 调用 `explainSql`；**不提交作业、不连接真实源/目标库**。
  因 Doris connector 在 `sink.enable-delete=true` 时规划期会访问 FE 获取 Key 模型，离线渲染临时覆盖为 `false`
  （预览/运行时仍为 `true`），并显式 `sink.enable-2pc=false`。
- **服务端**：新开关 `dataark.flink-sql.enabled`（默认 false）、`GET /api/v1/flink-sql/capabilities`、
  `POST /api/v1/flink-sql/validate`、403 `FLINK_SQL_DISABLED`、只读元数据→四态响应/脱敏预览、
  审计 `FLINK_SQL_VALIDATE`（不含 SQL 原文/口令）；OpenAPI 与 `docs/API.md` 同步。
- **前端**：在 `/tasks` 内新增任务类型页签（不新增顶部导航），Flink SQL 校验工作台支持同源两表与 Doris 目标表选择、
  服务端能力/禁止项展示、复用现有 `SqlEditor`、四态结果/问题/脱敏 SQL 预览；功能关闭时页签隐藏。
- **安全/边界**：T01 不保存任务、不建版本、不提交运行；预览口令固定 `******`，server-id/label-prefix 为占位值；
  不创建/修改任何物理表。未改现有 CDC/S/ETL 接口与模型。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine`、`dataark-migrator`、`dataark-server` 全部 SUCCESS；
  `dataark-server` 聚合 833 个测试通过，含新增 2 个开关测试与 6 个校验 API 测试。
- 引擎/真实 L4：配置 `DATAARK_ENGINE_FLINK_HOME`（本机解包的 Flink 1.20.1 lib）与
  `DATAARK_ENGINE_FLINK_CDC_HOME=.loop/flink-cdc` 后，`mvn -pl dataark-engine test -Dtest='FlinkSql*Test'`：
  15 个测试全部通过（含完整两表 CDC + Doris DDL + INSERT 的离线编译，未提交作业/未连真实数据库）。
- 前端：`pnpm run typecheck`、`pnpm test`（36 个测试文件 / 332 个测试）、`pnpm run build`、
  UI 门禁（`tests/ci/check-ui-guardrails.sh`）与 Spring 构造器门禁（`tests/ci/check-spring-constructors.sh`）通过。
- `docs/openapi/dataark-api-v1.yaml` YAML 解析通过，`OpenApiContractTest` 通过（新增两个 path 与控制器一致）。

**T01 交付时仍未实现/未验证**（其中 R3-T02 已由下一节完成）：R3-T02 保存/版本、R3-T03 运行器与专属集群提交、R3-T04 恢复/治理、R3-T05 表达式/WHERE、
R3-T06 全量真机验收；真实 MySQL→Flink SQL→Doris 数据结果、TM 丢失 checkpoint 恢复、维表删除、WHERE 跨出删除、
复合键与 exactly-once/吞吐/长稳均未验证。T01 的测试不替代真机语义证明。

---

## 2026-12-29（路线 3 子票：R3-T02 可保存的 Flink SQL 任务与不可变版本）

按依赖完成 **R3-T02（[#13](https://github.com/Astronaut224/DataArk/issues/13)）**：把 T01 校验工作台升级为可保存的独立
Flink SQL 任务类型，仍不提交任何运行作业。

- **独立持久化**：迁移 `V038__flink_sql_task.sql` 新增 `flink_sql_task` 与 `flink_sql_task_version`
  （名称/左右 server-id 唯一索引、版本 `(task_id, version)` 唯一、BEFORE UPDATE 触发器拒绝修改历史版本）；
  未改 `sync_task*`、`TaskSpec*`、批次 S 或既有运行表。迁移指纹测试同步为 38 个脚本 / `038`。
- **任务服务与 API**：新增 `/api/v1/flink-sql/tasks` 的创建/列表/详情/更新/删除、版本列表/详情、已保存版本复验；
  所有入口过 `FlinkSqlGate`，开关关闭 403 + `FLINK_SQL_DISABLED`。
- **服务端重验/派生**：保存和更新都重新读取元数据、重新解析/静态校验/L4/派生查询模型与脱敏预览；
  客户端只能提交用户原始输入，查询模型、预览、校验结论、指纹、server-id 不可由客户端提供；仅 `PASSED` 落库。
- **不可变版本与快照**：`PUT` 每次追加新版本；快照含 SQL 原文、规范化查询模型、脱敏预览、源/目标库表、
  server-id 区间、label-prefix、三张表结构指纹（列/类型/可空/键角色/主键/唯一键/Doris Key 模型）与规则版本；
  版本 checksum 为 `spec_json` 的 SHA-256，不含任何凭据。
- **目标表独占与 server-id**：保存/更新前检查其它 CDC/ETL/SQL 任务当前版本及其它 Flink SQL 任务写同一 Doris 表，
  冲突返回 `409 FLINK_SQL_TARGET_CONFLICT` 并列出冲突任务；每个任务分配左右两个互不重叠的 server-id 区间
  （分配空间 `15400–24399`，避开 CDC 自动分配空间），按数值区间检测与 CDC/ETL/SQL/Flink SQL 任务重叠，
  冲突返回 `409 FLINK_SQL_SERVER_ID_CONFLICT`。
- **结构漂移与审计**：`POST /tasks/{id}/validate` 以已保存版本重验并比对结构指纹，漂移追加 `F180` 并返回 `FAILED`
  （不改写历史版本）；创建/更新/删除/复验写 `FLINK_SQL_TASK_CREATE/UPDATE/DELETE`、`FLINK_SQL_VALIDATE`，
  明细不含 SQL 原文与凭据。删除护栏 `FlinkSqlRunGuard` 独立可扩展，本票尚无运行表、当前无活跃运行。
- **OpenAPI/文档**：`docs/openapi/dataark-api-v1.yaml` 与 `docs/API.md` 新增 5 个任务相关 path / 8 个操作、请求/版本/schema
  与 3 个稳定错误码；`OpenApiContractTest` 通过。
- **前端**：`/tasks` 的 Flink SQL 页签改为任务列表，提供新建/编辑/详情/版本历史/删除与“重开历史版本重新编辑”；
  保存按钮仅在当前表单校验 `PASSED` 时可点击；回填不受 watcher 误清空；脱敏预览、能力边界、指纹与冲突原因可见；
  功能关闭时入口隐藏（不新增第六个顶部导航）。仍不提供运行/启停/保存点等操作。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine` / `dataark-migrator` / `dataark-server` 全部 SUCCESS；
  `dataark-server` 聚合 **844** 个测试通过（T01 后新增 11 个：`FlinkSqlTaskApiTest` 10 个与开关关闭接口矩阵 1 个；
  含 T02 的 CRUD/不可变触发器/服务端重验/目标表独占/server-id 冲突/审计/删除护栏/结构漂移/403 测试）。
- 前端：`pnpm run typecheck`、`pnpm test`（37 个文件 / **343** 个测试）、`pnpm run build`、
  `tests/ci/check-ui-guardrails.sh`、`tests/ci/check-spring-constructors.sh` 全部通过。
- OpenAPI YAML 解析与 `OpenApiContractTest` 通过；文档链接/敏感信息扫描与 `git diff --check` 通过。

**T02 交付时仍未实现/未验证**（其中 R3-T03 已由下一节完成）：R3-T03 运行器（专属集群申请/提交/生命周期/停止）、R3-T04 恢复与治理、R3-T05 表达式与 WHERE、
R3-T06 生产门禁与真机全量验收；真实 MySQL→Flink SQL→Doris 数据结果、目标表真实数据语义、运行期凭据注入与
checkpoint 恢复均未验证。T02 的测试不替代真机语义证明，也未启动/提交任何作业。

---

## 2026-12-29（路线 3 子票：R3-T03 最小运行闭环）

按依赖完成 **R3-T03（[#14](https://github.com/Astronaut224/DataArk/issues/14)）**：让保存后的直通列
Flink SQL 任务在**运行专属** Flink 集群上提交、查看、停止并回收；不启用共享集群、不排队、不提供保存点/恢复。

- **独立运行模型**：迁移 `V039__flink_sql_run.sql` 新增 `flink_sql_run`（状态 `SUBMITTING/RUNNING/STOPPING/STOPPED/CANCELED/FAILED/FINISHED`，
  无 `QUEUED`；任务外键级联；同任务活跃运行由部分唯一索引兜底）；运行表只存脱敏摘要、jobId、jobName 与专属集群实例 ID，
  不存 SQL/凭据/管理端点。`FlinkSqlRunGuard` 接入真实活跃运行查询，删除任务/启动重复均 409。
- **启动门禁与提交**：`FlinkSqlTaskService.prepareStart` 以当前不可变版本重验静态/L4、结构指纹、目标表独占与
  server-id；`FlinkSqlRunService` 先检查活跃运行、专属集群开关与运行器配置，再申请集群（并行度 1）、写入
  `SUBMITTING`。只有全部通过才解密源/目标凭据，按保存版本 + 本次运行 label 后缀渲染两条 mysql-cdc DDL +
  Doris `sink.enable-delete=true` sink + INSERT；提交成功记录 jobId/运行中，提交失败保留 `FAILED`、脱敏原因并回收资源。
  专属集群关闭（`FLINK_SQL_DEDICATED_DISABLED`）、引擎未配置（`FLINK_SQL_ENGINE_NOT_CONFIGURED`）、校验/漂移/
  冲突/容量拒绝均不会产生假 `RUNNING`。
- **SQL Client 运行器**：`SqlClientFlinkSqlJobRunner` 写入 POSIX 0600 临时 SQL（不支持时退化并记录）、为本次
  运行生成独立 `FLINK_CONF_DIR`（`execution.target=remote` + 专属 REST/RPC + 并行度 1 + 可追踪作业名），通过
  `FLINK_LIB_DIR` 使用该集群独立 lib，执行锁定版本 `sql-client.sh embedded -f`；解析 Job ID（缺失时按作业名回查
  该专属 REST）；`finally` 删除临时目录。`ProcessClusterProvisioner` 为每套集群建立独立 `lib`（Flink home/lib 全部
  jar + CDC mysql/doris pipeline connector + mysql-connector-j，符号链接不可用则复制），不改共享 Flink lib；释放时一并删除 lib。
- **checkpoint / 生命周期**：作业级设置沿用平台 `checkpointInterval`（默认 30s；显式关闭时不注入）、
  `EXACTLY_ONCE`、保留数；checkpoint 目录与重启策略由专属集群 `flink-conf` 继承。列表/详情刷新活跃运行并只查
  该运行的专属端点；Flink 状态按既有口径投影，RESTARTING/FAILED 根因脱敏，作业 404 收敛并回收，STOPPING 10 分钟
  超时收敛；终态写 `endedAt` 并释放集群。停止 = 取消（不生成保存点），仅取消、不提供恢复；终态重复调用幂等，
  无 jobId 拒绝。审计 `FLINK_SQL_RUN_START` / `FLINK_SQL_RUN_STOP` / `FLINK_SQL_RUN_FAILED` 不含 SQL 原文/凭据。
- **凭据边界**：`FlinkSqlRenderer.renderExecutableStatements` 是唯一接收真实口令的运行期入口；预览/L4 仍固定
  `******`。统一 `FlinkSqlSecretRedactor` 处理已知口令、SQL/JSON password 与 `password=...` 文本；运行消息、
  响应、版本、审计、日志和异常均不出现真实口令。
- **前端**：任务列表新增“运行”入口，打开独立 `FlinkSqlRunsDialog`：运行列表、详情（jobId/作业名/版本/时间/集群/
  失败原因）、启动/停止与活跃运行自动刷新；不提供补流、核对、编排、保存点、切换双跑等 CDC 专属入口；
  功能关闭时入口隐藏，服务端关闭时运行接口全部 403 + `FLINK_SQL_DISABLED`。
- **真机修复**：真实 Doris 3.1 元数据返回 `decimalv3(12, 2)`，首期 `FlinkSqlType` 只解析 `decimal(p,s)`，导致
  真实 DECIMAL 目标列被拒。现已接受 `decimal` / `decimalv2` / `decimalv3` 并统一渲染为 Flink `DECIMAL(p,s)`；
  首期能力白名单仍为 `INT / DECIMAL(p,s) / VARCHAR(n)`，E2E 使用 INT 键（BIGINT 仍未开放）。
- **真机 E2E**：新增 `tests/e2e-flink-sql/`（`run.sh` + `verify.py` + README），在隔离平台实例上真实完成：
  L4、启动提交、RUNNING/jobId、专属集群 RUNNING、临时 SQL 清理、checkpoint 实际落盘、快照 3 行、增量
  INSERT/UPDATE/DELETE、维表更新传播、维表删除、JOIN 键变化、停止后运行终态、集群 `DESTROYED`、无残留 Flink
  进程、lib 清理和审计/响应不含口令。证据见 [T03 真机证据](evidence/T03-flink-sql-e2e-2026-12-29.md) 与
  [原始输出](evidence/t03-flink-sql-e2e-2026-12-29.txt)。
- **文档/契约**：OpenAPI 与 `docs/API.md` 新增 4 个运行操作、`FlinkSqlRunView` 与 7 个稳定错误码；
  规格/ADR-0065/后续计划/测试索引同步。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine`、`dataark-migrator`、`dataark-server` 全部 SUCCESS；
  `dataark-server` 聚合 **860** 个测试通过（T02 后新增 16 个：`FlinkSqlRunApiTest` 9、`SqlClientFlinkSqlJobRunnerTest` 3、
  `FlinkSqlSecretRedactorTest` 2、`ProcessClusterProvisionerTest` +2）；引擎新增执行版渲染 2 个与 `decimalv3` 解析 2 个
  通过；迁移指纹同步为 39 个脚本 / `039`。
- 前端：`pnpm run typecheck`、`pnpm test`（**38 个测试文件 / 349 个测试**）、`pnpm run build`、
  `tests/ci/check-ui-guardrails.sh`、`tests/ci/check-spring-constructors.sh` 全部通过。
- OpenAPI YAML 解析与 `OpenApiContractTest`（2 个）通过。
- 真机：`tests/e2e-flink-sql` 最终一次完整执行 `EXIT=0`，**101 PASS / 0 FAIL**（120 行，日志 SHA-256
  `0A3A3712F49678776CB599AB86D796380E45CE0612E85B9BBDBCD8A5700B7C8C`）；环境与实际 jar 哈希见证据文件。

**T03 交付时仍未实现/未验证**（其中 R3-T04 已由下一节完成）：R3-T04 的 TM/JobManager 故障后 checkpoint 恢复、运行可靠性治理与冲突/容量错误矩阵；
R3-T05 的表达式与 WHERE；复合键、并行度 > 1、长稳/吞吐、exactly-once 承诺、保存点恢复（首期不做）与
R3-T06 的生产门禁/既有全量链路回归。T03 的真机 E2E 不替代这些后续验收。

---

## 2026-12-29（路线 3 子票：R3-T04 运行可靠性与治理）

完成 **R3-T04（[#15](https://github.com/Astronaut224/DataArk/issues/15)）**：为专属 Flink SQL 运行补上
TM 进程看护与 checkpoint 自动恢复，并加固启动前复核、容量/拒绝错误码、停止幂等和审计。

- **TM 看护与恢复**：新增 `DedicatedClusterSupervisor` 定时巡检（默认每 10 秒，可配
  `dataark.engine.dedicated.supervisor-interval-seconds`/`initial-delay-seconds`）；`DedicatedClusterService`
  只处理 `RUNNING` 实例，发现台账 `tmPid` 对应进程不存在时调用
  `ProcessClusterProvisioner.restartTaskManager`，用该实例原有 `conf`/`lib`/checkpoint 目录仅重启 TM，
  等待新 TM 注册并更新 PID，失败写可读 `lastError` 供下一轮重试。JM 与 checkpoint 目录不变，
  作业由专属集群 `restart-strategy`（fixed-delay 10 次/10s）从最近 checkpoint 恢复；
  JM 进程也已不存活时跳过 TM 重启并记录警告，避免空等超时与资源泄漏。
  TM 自动重启与实例释放在同一生命周期锁内串行，避免销毁后又被巡检拉起；平台不把 Flink
  `RESTARTING` 当作终态失败，运行保持平台 `RUNNING` 并保留原始 `flinkState`。
- **启动前复核与容量错误码**：启动前仍复核活跃运行、专属集群开关、运行器配置、保存版本校验/L4、
  源/目标结构指纹、目标表独占与 server-id；新增启动前容量复核，数量或内存不足返回
  `409 FLINK_SQL_DEDICATED_CAPACITY`，不创建运行/集群/作业、不排队。获取集群时并发竞态触发容量拒绝
  也统一映射到该错误码，并保留运行 FAILED/回收路径。结构漂移继续提示保存新版本。
- **拒绝与失败审计**：启动前拒绝写 `FLINK_SQL_RUN_REJECT`（对象类型 `flink_sql_task`，含错误码/脱敏原因）；
  提交失败保留 `FLINK_SQL_RUN_START` 失败审计；运行失败、jobGone、停止超时继续写
  `FLINK_SQL_RUN_FAILED`；停止请求写 `FLINK_SQL_RUN_STOP`，取消异常与无 jobId/缺端点停止拒绝也分别留痕。
  所有原因统一脱敏/截断，不含口令、SQL 原文或管理端点。
- **停止幂等**：终态重复停止返回当前记录；`STOPPING` 中再次停止只刷新并推动收敛，不重复向 Flink
  发送 cancel；无 jobId（`SUBMITTING`）或缺少专属集群端点返回 409 并写拒绝审计。
- **UI**：运行弹窗在平台状态为 `RUNNING` 且 `flinkState=RESTARTING` 时显示“Flink 重启中”标签，
  列表与详情均展示后端脱敏后的最内层 `Caused by` 根因；不新增 CDC 专属入口。
- **测试**：后端新增 10 个（`FlinkSqlRunApiTest` 6、`DedicatedClusterServiceTest` 4）与引擎
  `FlinkRestClientTest` 最内层根因 1 个；前端新增运行弹窗 `RESTARTING`/根因测试 1 个。假运行器覆盖
  重复启动、活跃运行拒绝、容量预检/竞态、专属集群禁用、结构漂移、目标表冲突、提交失败清理、
  运行失败、jobGone、停止超时、停止中重复停止、无 jobId 停止拒绝及根因脱敏；集群测试覆盖 TM 存活
  不重启、TM 丢失自动重启和重启失败重试。T01–T03 既有测试保持通过。
- **真机 E2E**：扩展 `tests/e2e-flink-sql`，在隔离平台实例 + 运行专属 Flink 集群上完成 T03 全链路
  回归（101 项）及 T04 新增断言：重复启动 409/不新增运行/拒绝审计、`kill -9` TM 后平台
  `RUNNING` + Flink `RESTARTING`、自动拉起新 TM 并更新 PID、从 checkpoint 恢复 `RUNNING`、
  恢复后继续追平新增 `order_id=105`、终态再停止幂等、停止后集群 `DESTROYED`/无残留 JVM/`lib` 清理。
  最终一次完整执行 `EXIT=0`，**116 PASS / 0 FAIL**（135 行，SHA-256
  `1B6D933F8A3254624ABED34222ECCAA4CD3CCBDCA5C81F326C29C892C964A738`）；证据见
  [T04 真机证据](evidence/T04-flink-sql-tm-recovery-2026-12-29.md) 与
  [原始输出](evidence/t04-flink-sql-tm-recovery-2026-12-29.txt)。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine`、`dataark-migrator`、`dataark-server` 全部 SUCCESS；
  `dataark-server` 聚合 **870** 个测试通过（T03 后新增 10 个：运行 API 6、专属集群巡检 4）；
  引擎新增 `FlinkRestClient` 最内层根因测试 1 个。迁移指纹保持 **39 个脚本 / V039**（本票无新迁移）。
- 前端：`pnpm run typecheck`、`pnpm test`（**38 个测试文件 / 350 个测试**）、`pnpm run build`、
  `tests/ci/check-ui-guardrails.sh`、`tests/ci/check-spring-constructors.sh` 全部通过。
- OpenAPI YAML 解析与 `OpenApiContractTest`（包含在 `dataark-server` 全量测试中）通过。
- 真机：`tests/e2e-flink-sql` 最终一次完整执行 `EXIT=0`，**116 PASS / 0 FAIL**；环境与实际 jar 哈希见证据文件。

**仍未实现/未验证**：R3-T05 的表达式与 WHERE（含跨边界删除）；复合键、并行度 > 1、长稳/吞吐、
exactly-once 承诺、JobManager 丢失恢复与保存点恢复（首期不做）；R3-T06 生产门禁与既有全量链路回归。
T04 的真机 E2E 不替代这些后续验收。

---

## 2026-12-29（路线 3 子票：R3-T05 表达式与 WHERE）

完成 **R3-T05（[#16](https://github.com/Astronaut224/DataArk/issues/16)）**：在不复用批次 S 表达式体系的
独立 Flink SQL 受限路径中，开放投影受限表达式、可选 WHERE 与 `BIGINT`，并贯通解析/静态类型/渲染/L4/
版本快照/运行/前端能力提示与快照展示。

- **表达式 AST 与解析/渲染**：新增可序列化的 `FlinkSqlExpression`（`COLUMN / LITERAL / UNARY / BINARY /
  IS_NULL / CASE / CAST`，record 节点便于 Jackson 往返保存到不可变版本）；解析器支持列、数值/字符串/NULL/
  BOOLEAN 字面量、括号、算术 `+ - * /`、比较 `= <> != < <= > >=`、逻辑 `AND OR NOT`、`IS [NOT] NULL`、
  搜索式 `CASE WHEN ... THEN ... ELSE ... END`、`CAST(expr AS <type>)`。非裸列投影缺少显式 `AS` 返回
  `F127`；函数调用在解析阶段返回 `F115`；`CAST` 目标只接受四种列类型（`F116`）；数值/字符串越界返回
  `F117`；`IN/LIKE/子查询` 等未受控表达式返回 `F113`；注释/多语句/其他子句继续按原稳定码拒绝。
  渲染器对表达式统一加括号并转义标识符/字符串，WHERE 渲染在 INNER JOIN ON 之后；旧版本快照缺少
  `expression`/`where` 时回落直通列路径，不破坏历史版本读取。
- **静态类型推断与 WHERE**：新增 `FlinkSqlExpressionAnalyzer`，按保守规则推断列/字面量/一元/二元/比较/
  逻辑/IS NULL/CASE/CAST 类型；DECIMAL 加减、乘、除按预精控制计算并拒绝超过 38 位的结果（`F118`）；
  WHERE、CASE WHEN、AND/OR/NOT 要求布尔（`F119`）；未显式 CAST 的收窄/不兼容写入拒绝，显式 CAST 可
  收窄到能力清单类型；WHERE 作用于 JOIN 后结果集、只可引用两表别名列；目标 Unique Key 仍必须来自左表
  主键直通映射，不允许表达式变换键列。
- **查询模型与版本快照**：`FlinkSqlQuery` 新增可选 `where`，`Projection` 新增可选 `expression`（构造重载
  保持旧测试/旧快照兼容）；直通列仍填充 `sourceAlias/sourceColumn`，表达式投影这两个字段为 null。
  服务端新增保存表达式 + WHERE 版本后读取的 API 测试；启动/运行继续从版本快照的查询模型渲染执行 SQL。
- **能力清单与 UI**：`FlinkSqlCapabilities` 阶段更新为 `R3-T05`，类型清单增加 `BIGINT`（4 类），
  operators 18 项、projections 10 项、函数白名单仍为空、`expressionsSupported/whereSupported=true`。
  前端能力区改为消费服务端布尔值展示表达式/WHERE 是否开放，运算符标签改为“运算符”；快照页新增
  `flinkSqlExpression` 纯展示格式化器，表达式投影与 WHERE 不再显示为 `null.null`；新增组件测试覆盖。
- **测试**：引擎新增 `FlinkSqlExpressionTest` 8 个（表达式/WHERE 正向、类型拒绝、函数/CAST/字面量/别名/
  布尔/溢出稳定码），`FlinkSqlDraftCompilerTest` 更新 T05 语义；服务端新增/调整 `FlinkSqlValidateApiTest`
  （T05 能力清单、WHERE 支持、非布尔 WHERE 返回 F119）与 `FlinkSqlTaskApiTest`（保存表达式/WHERE 快照）。
  全量结果见下方验证证据。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine`（**206** 个测试）、`dataark-migrator`、`dataark-server`
  全部 SUCCESS；`dataark-server` 聚合 **872** 个测试通过（R3-T05 新增 Task API 表达式/WHERE 版本 1 个、
  Validate API 非布尔 WHERE 1 个）；引擎新增 `FlinkSqlExpressionTest` 8 个。迁移指纹保持 **39 个脚本 / V039**
  （本票无新迁移）。
- 前端：`pnpm run typecheck`、`pnpm test`（**38 个测试文件 / 351 个测试**）、`pnpm run build`、
  `tests/ci/check-ui-guardrails.sh`、`tests/ci/check-spring-constructors.sh` 全部通过。
- OpenAPI YAML 解析与 `OpenApiContractTest`（包含在 `dataark-server` 全量测试中）通过。
- 真机（`E2E_SCENARIO=t05`）：隔离平台实例 + 运行专属 Flink 集群（MySQL 8.0.46 / Doris 3.1.4-rc02 /
  Flink 1.20.1 / CDC 3.7.0-1.20）上最终一次完整执行 `EXIT=0`，**114 PASS / 0 FAIL**；覆盖 CAST/CASE/算术
  表达式结果、BIGINT 键列/普通列/表达式结果、WHERE 对 INSERT 的过滤与 UPDATE 后目标行删除、维表更新/删除、
  JOIN key 变化、TM 丢失后 checkpoint 自动恢复与继续追平、停止幂等与专属集群回收；环境与实际 jar 哈希见
  [T05 真机证据](evidence/T05-flink-sql-expressions-2026-12-29.md) 与
  [原始输出](evidence/t05-flink-sql-expressions-2026-12-29.txt)。
  同一最终 jar 上默认 `t03` 场景也再次完整执行通过（`EXIT=0`；`verify.py` 断言集未变，仍为 T04 的
  **116 PASS / 0 FAIL** 口径），确认 T05 的解析/类型/渲染改动未破坏既有直通列 JOIN 与 TM 恢复闭环。

**仍未实现/未验证**：函数白名单开放（当前为空）、复合/多列键、并行度 > 1、长稳/吞吐、exactly-once 承诺、
JobManager 丢失恢复与保存点恢复（首期不做）；R3-T06 生产门禁与既有全量链路回归。
T05 的真机 E2E 不替代这些后续验收。

---

## 2026-12-29（路线 3 子票：R3-T06 生产门禁与全量验收）

完成 **R3-T06（[#17](https://github.com/Astronaut224/DataArk/issues/17)）**：不新增 SQL 能力、不改变
生产默认开关，补齐复合主键/唯一键的自动化与真机覆盖，完成首期发布前治理负向验收、全量自动化门禁、
批次 S 真机回归与真实浏览器 1280/深色自检；父规格 [#11](https://github.com/Astronaut224/DataArk/issues/11)
保持 open。

- **复合键单测**：`FlinkSqlDraftCompilerTest` 新增 `compositeKeysPass`（复合左/右主键、复合 JOIN ON、
  复合目标键、目标列顺序与 `PRIMARY KEY (...)` 渲染）和 `compositeTargetKeyMustMatchWholeLeftPrimaryKey`
  （目标键集合不等于左主键集合返回 `F134`）；引擎测试数由 206 增至 **208**。
- **T06 真机 E2E**：`tests/e2e-flink-sql/run.sh` 新增 `E2E_SCENARIO=t06`（隔离库 `t06_flink_sql`、复合主键
  `(tenant_id,id)` 的 `t06_orders`/`t06_customers`、复合 `UNIQUE KEY(tenant_id,order_id)` 的
  `t06_order_wide`）；新增 `verify-t06.py` 验证复合 JOIN ON 与跨租户同 `order_id` 并存/隔离、快照/增量、
  CAST/CASE/算术/BIGINT、WHERE 跨边界删除、复合键维表更新/删除、JOIN 键变化、目标表独占 409、无自动 DDL
  （缺失目标表不创建）、结构漂移（保存版本复验 `FAILED + F180`，启动 409 `FLINK_SQL_STRUCTURE_CHANGED`
  且不新增运行）、活跃运行重复启动 409、TM 丢失后 checkpoint 自动恢复与继续追平、凭据/审计/SQL 临时目录
  边界、停止幂等与专属集群回收。最终一次完整执行 `EXIT=0`，**127 PASS / 0 FAIL**（146 行，SHA-256
  `CC08C289377A6B88826EBE57DC88EAA6C66501696EBC5585E21EDF5DB6214FC8`）；证据见
  [T06 真机验收](evidence/T06-flink-sql-acceptance-2026-12-29.md)。
- **发布前门禁**：同一最终 jar（SHA-256 `5F8E6624…AC155DC`）上 T03/T04/T05/T06 四次隔离运行均
  `EXIT=0`（101/116/114/127 PASS，0 FAIL，非单次进程全部重跑）；批次 S `tests/e2e-sql/run.sh` 在当前 jar
  上重跑 `EXIT=0`，**97 PASS / 0 FAIL**（118 行，SHA-256
  `F0186F6117E1751097F9826968A7A57429CEF0726724D708F7B64A359483E996`），原始输出
  [t06-regression-e2e-sql-2026-12-29.txt](evidence/t06-regression-e2e-sql-2026-12-29.txt)。
- **真实浏览器 1280/深色**：本地后端（端口 18090，临时 SQLite、独立管理员、临时 MySQL/Doris 数据源、
  `DATAARK_FLINK_SQL_ENABLED=true`）+ Vite 5174 代理；ego-browser 真实登录后进入“同步任务 → Flink SQL
  流式 → 新建任务”。视口 1280×900 下浅/深色均无横向溢出（document/body `scrollWidth == clientWidth ==
  1280`），弹窗 1120×792 不超视口且 `scrollHeight = clientHeight = 790`，深色主色 `#f0a04b`、弹窗背景
  `rgb(26,29,34)`；截图见 [浅色](evidence/T06-browser-light-2026-12-29.png)、
  [深色](evidence/T06-browser-dark-2026-12-29.png)。**发现并修复**真实浏览器才暴露的遗留文案：工作台
  仍写“不支持表达式”，已改为由服务端能力驱动的 computed 提示（`data-test="flink-sql-hint"`）并新增
  组件测试。该自检只验证 UI/布局/能力展示，使用临时数据源，不是真实 L4/提交。
- **配置与文档**：`.env.example`、`compose.images.yml`、`compose.dev.yml`、`compose.loop.yml` 透传
  Flink SQL/专属集群开关与容量参数，默认均 `false`（loop 用 `DATAARK_LOOP_FLINK_SQL_ENABLED`）；三份
  compose 已做 `config --quiet` 渲染验证（loop 需 `DATAARK_LOOP_STATE` 与 `.loop/secrets.env`）。新增
  [evidence/README](evidence/README.md) 台账；更新 `RUNBOOK.md` §6.18、`ARCHITECTURE.md` §4.6、
  `README.md`、`tests/README.md`、`tests/e2e-flink-sql/README.md`、本规格/ADR-0065/ETL-NEXT-PLAN 状态。
  生产默认开关未改变。

**验证证据（2026-12-29，均本机真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine` **208** 个测试（0 failures/errors，**3 skipped**）、
  `dataark-migrator` **35** 个、`dataark-server` **872** 个；全模块 `BUILD SUCCESS`。含 OpenAPI 契约、
  迁移指纹（39 个脚本 / V039，本票无新迁移）、Flink SQL 功能关闭 403（`FlinkSqlDisabledApiTest` 3 个）、
  专属集群禁用/容量/冲突 fake 测试（`FlinkSqlRunApiTest` 15 个）与全部既有后端测试。
- 前端：`pnpm run typecheck`、`pnpm test`（**38 个测试文件 / 351 个测试**，含新增 hint 断言）、
  `pnpm run build` 均通过；`tests/ci/check-ui-guardrails.sh` 通过、
  `tests/ci/check-spring-constructors.sh` 通过（123 个 Spring 组件 / 386 个源文件）。
- 真机：T06 `EXIT=0` **127 PASS / 0 FAIL**；同 jar T03/T04/T05 回归口径 101/116/114 PASS；批次 S 真机
  重跑 **97 PASS / 0 FAIL**；浏览器 1280/深色自检通过，详见
  [T06 真机验收](evidence/T06-flink-sql-acceptance-2026-12-29.md) 与 [证据台账](evidence/README.md)。

**仍未验证/边界**：函数白名单开放（当前为空）、并行度 > 1、长稳/吞吐/规模、exactly-once 承诺、
JobManager 丢失恢复、保存点/停止保存点（首期不做）、生产发布/审批/rollout、真实生产 compose 镜像中的
Flink SQL 运行（本轮仅配置渲染验证）；T06 为单并行度、单 TM、合成数据，TM 进程丢失恢复不等于 JM 丢失
恢复。本轮未重复运行 `tests/e2e`、`tests/e2e-cdc`、`tests/etl-p3-*` 等全部旧真机套件，旧套件以全量后端
集成测试与既存证据为回归口径；不得把本票证据写成这些场景已通过。

---

## 2026-12-29（Kettle 迁移修复：草稿源连接不再受水位步骤顺序影响）

修复 `MigrationAnalyzer#sourceConnectionName`：此前取「第一个 TableInput」的连接，当转换把
`last_ts` 水位查询排在业务 `TableInput` 之前时，草稿的 `sourceHostHint` / `sourceDatabaseHint`
会指向水位所在的目标库（Doris），导致一键建任务时源数据源匹配失败、源表名丢失库名前缀。
现在跳过参数型输入，优先按映射源表匹配业务 `TableInput`，匹配不到才回退第一个非参数输入。

- 回归：`RealWorldKettleShapeTest#watermarkBeforeBusinessInputStillUsesSourceConnection`。
- 验证：`mvn -o -B -f backend/pom.xml -pl dataark-migrator -am test` → Tests run: 36, Failures: 0, Errors: 0；
  `mvn -o -B -f backend/pom.xml -pl dataark-server -am -Dtest=MigrationApiTest -Dsurefire.failIfNoSpecifiedTests=false test` → Tests run: 8, Failures: 0, Errors: 0。
- 用现场 5 个 KTR 重跑解析：5 条草稿的源连接提示全部落在源库 `sjtt_case`。

---

## 2026-12-30（运维中心运行时功能开关 + 同系蓝配色族）

按用户要求完成两项：① 运维中心可运行时开关 Flink SQL 流式任务；② 基于同系列产品截图总结
「家族蓝」改造指导并落地为可选配色族（默认仍是琥珀）。两项决策分别见
[ADR-0066](ADR/ADR-0066-runtime-feature-switch.md)、[ADR-0067](ADR/ADR-0067-family-blue-theme.md)。

### 一、Flink SQL 运行时功能开关（ADR-0066）

| 项 | 实现 |
|---|---|
| 迁移 | V040 `feature_switch`（`feature_key` PK / `enabled` 1|0 / `updated_by` / `updated_at`）；`SchemaMigratorTest` 指纹 39→40、V039→V040 |
| 服务 | `FeatureSwitchService`：配置默认 + 库覆盖；与默认值相同 → 删除覆盖；脏数据按默认值并告警；每次写入审计 `FEATURE_SWITCH_UPDATE` |
| 接口 | `GET /api/v1/features`（所有登录用户可读）；`PUT /api/v1/features/{key}`（仅 ADMIN，`Role.canManageFeatures()`）；未知 key 404 `FEATURE_NOT_FOUND`；缺 `enabled` 400 |
| 闸门 | `FlinkSqlGate` 改读 `FeatureSwitchService.enabled(FLINK_SQL)`；默认值仍来自 `dataark.flink-sql.enabled`（默认 false） |
| L4 装配 | `FlinkSqlL4Config` 不再按启动开关跳过（`fromEnvironment` 只读 env，jar 首次编译才加载），否则运行时打开后 L4 永远不可用 |
| 前端 | 运维中心新增「功能开关」子页（仅 ADMIN 可见 / 路由 `adminOnly`）：状态、配置默认、是否覆盖、最近修改；关闭前二次确认并说明不终止已运行作业；失败以服务端为准重拉；Flink SQL 关闭提示改为指向该页 |
| 文档/契约 | `docs/API.md` §0.8 + 错误码；OpenAPI `/v1/features` 与 schema；RUNBOOK §6.18、README、`.env.example` |

### 二、同系蓝配色族与改造指导（ADR-0067）

- 新增 [docs/ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md](ui-upgrade/FAMILY-BLUE-STYLE-GUIDE.md)：
  从三张同系列产品截图提炼色板、10 条原则、token 映射、对比度实测与验收清单；
  明确「借配色不借布局」，顶栏五项与信息密度不变。
- `base.css` §2.1 新增 `html[data-palette='blue']` 与 `.dark` 两块（只覆盖 `--da-*` 与 EP primary/mask）；
  新增公共 token `--da-page-glow` / `--da-page-glow-2` / `--da-page-grid` / `--da-panel-glow` /
  `--da-accent-ring`（四套都给值，已登记 token 基线）；登录/SSO 页的琥珀 rgba 光晕改为 token。
- `useTheme` 增加配色族（`dataark.palette`，默认 amber，与 `html.dark` 正交）；
  `App.vue` 页头新增 `data-test="app-palette"` 切换按钮。
- 关键值：蓝族浅色 primary `#2563eb` / bg `#f3f6fb` / cta `#2563eb`；深色 primary `#6ea8ff` / bg `#0e1624`；
  登录面板 `#1e5fd0`→`#1544a0`。对比度实测：文字蓝 6.52:1、正文 10.57:1、次要 5.01:1、
  主按钮 5.17:1、深色链接 8.96:1（其余见指导 §6）。

### 三、测试与验证（实测）

| 检查 | 命令 | 结果 |
|---|---|---|
| 后端定向 | `mvn -o -B -f backend/pom.xml -pl dataark-server -am "-Dtest=FeatureSwitchApiTest,FeatureSwitchConfigDefaultOnTest,SchemaMigratorTest,FlinkSqlDisabledApiTest" "-Dsurefire.failIfNoSpecifiedTests=false" test` | Tests run: 16, Failures: 0, Errors: 0 |
| 后端全量 | `mvn -o -B -f backend/pom.xml -pl dataark-server -am test` | dataark-server **877 例全绿**（含 OpenAPI 契约）；migrator 36 例；engine 另行复跑 **208 例（3 skipped）**；BUILD SUCCESS |
| 前端类型检查 | `cd frontend && pnpm typecheck` | 通过（无错误） |
| 前端单测 | `cd frontend && pnpm test` | **40 个文件 / 363 例通过**（新增 `theme.spec.ts` 6、`ops-features.spec.ts` 6） |
| 前端构建 | `cd frontend && pnpm build` | 通过 |
| 界面门禁 | `bash tests/ci/check-ui-guardrails.sh`（本机 PATH 的 bash 是 WSL 桩，改用 `C:\Program Files\Git\bin\bash.exe` + 临时 python3 shim） | 界面门禁通过 |
| 真实浏览器 | ego lite（Chromium）+ Vite dev + 桩 API（`frontend/tests/e2e/stub-api.mjs` 已补 `/v1/features` 与 `/v1/flink-sql/capabilities`） | 见下 |

浏览器实测（真实 Chromium；**前端表现用桩 API 验证，后端语义由上述后端测试覆盖**）：

- 琥珀浅色 `--el-color-primary=#ad5508`；切同系蓝浅色 `#2563eb`、`--da-bg=#f3f6fb`、
  `--da-cta-bg=#2563eb`、`--da-accent-ink=#1b56c9`；再切深色仍为蓝族（`#6ea8ff` / `#0e1624`）；刷新后保持。
- `/ops/features`：打开开关 → 页面显示「已开启 / 已覆盖默认值 / 最近修改 admin」，
  `/api/v1/flink-sql/capabilities` 403→200；`/tasks` 出现 `task-kind-tab-flink-sql`；
  关闭触发二次确认，确认后接口回到 403、重载后覆盖标记消失、配置默认仍为关闭。
- 1280×800 视口（CDP）：`/ops/features`、`/overview`、`/login` 横向溢出均为 0；
  2036×982 默认视口同样为 0。登录页同系蓝浅色 `--da-panel-ink-from=#1e5fd0`。
- 截图仅存本机临时目录，不随仓库分发（含桩账号/数据）。

### 四、风险 / 未验证 / 遗留

- 开关读取无缓存、无版本号：单实例下即时生效；多实例（B37 不支持）与多管理员并发切换 last-write-wins **未验证**。
- 浏览器验证使用桩 API，不是「真实后端 + 真实浏览器」联跑；生产 compose 镜像中的功能开关页面 **未验证**。
- 同系蓝主题：Firefox/Safari、系统缩放、高对比度、打印与 12 路由 × 4 组合的逐页人工走查 **未验证**。
- 已有未提交的 Kettle 迁移修复（`MigrationAnalyzer` / `RealWorldKettleShapeTest` 及对应进度记录）与本轮无关，未改动。

### 五、品牌图标随配色族切换（2026-12-30 补充）

用户反馈：切到同系蓝后原图标（石墨+琥珀）不适配，并提供了一版蓝橙同步标志。

- 新资产：`frontend/public/brand/dataark-mark-blue.png`（由用户提供的 1254px 原图去白底、裁切、768px 透明版）
  及蓝色 favicon 变体 `favicon-32-blue.png` / `favicon-64-blue.png` / `favicon-blue.ico` /
  `apple-touch-icon-blue.png`（冷白圆角托盘）。
- 选择逻辑集中在 `frontend/src/utils/brand.ts` 的 `brandAssetsFor(palette)`：
  琥珀族仍用 `dataark-mark.png` + 原 favicon；同系蓝用新标志 + 蓝色 favicon。
- `App.vue` 页头、`LoginView.vue`（品牌面板 + 小屏卡片）、`SsoLandingView.vue` 的产品标志改为
  `:src="brand.mark"`；`useTheme.applyPalette` 同步切换 `link[rel=icon]` 与 `apple-touch-icon`。
- 蓝族托盘 `--da-icon-tile` 改为冷白 `#f8fbff`（浅/深一致），与蓝橙图标协调。
- 测试：`frontend/tests/theme.spec.ts` 6 → **8 例**（新增品牌资产映射、App 图标随配色族切换、favicon 同步切换）。
  文档：UI-GUIDELINES §1.1/§13、FAMILY-BLUE-STYLE-GUIDE §5/§7、ADR-0067 决策 7。

---

## 2026-12-30（路线 3 运行可信闭环：R3-R01–R3-R06）

完成父规格 [#18](https://github.com/Astronaut224/DataArk/issues/18) 的 R3-R01–R3-R06（子票 #19–#24）；
R3-R01–R3-R05 的代码、测试与文档已提交，R3-R06 完成真机回归、补充场景、证据与文档收口。生产开关仍默认
`dataark.flink-sql.enabled=false`、`dataark.engine.dedicated.enabled=false`；未执行生产发布。

### R3-R01 运行生命周期自主收敛（#19）

- 运行列表/详情改为只读，不再靠 GET 触发刷新；后台巡检推进 `SUBMITTING/RUNNING/RESTARTING/STOPPING` 到终态，
  终态释放专属集群与目标声明；平台重启后继续接管活跃/遗留停止中记录。
- 停止超时从运行自身 `stop_requested_at` 起算（V041），不再从审计表推断；超时收敛 `FAILED`、写停止超时消息、
  释放集群并记审计 `FLINK_SQL_RUN_FAILED reason=stop-timeout`。
- 自动化：`RunStatusConvergenceTest` 13、`FlinkSqlRunStatusSchedulerTest` 3、`FlinkSqlRunApiTest` 停止超时用例；
  R3-R01/R3-R02 干净提交树后端 **879** 项、前端 **38 文件 / 351 项**、UI 门禁通过。

### R3-R02 统一执行计划（#20）

- `FlinkSqlExecutionPlan` 成为预览/L4/提交的唯一构造入口；预览与提交共享 DDL/INSERT/SET 语义，只替换凭据、
  真实运行期标识和目标表绑定；L4 用占位目标表离线编译，仍保留 `sink.enable-delete=true`。
- checkpoint 保留数归属专属集群 `flink-conf` 的 `execution.checkpointing.num-retained`；Flink 1.20.1 实测
  SQL `SET` 与 SQL Client `flink-conf` 均不生效，JM/TM 配置生效（保留 3 个）。
- 自动化：`FlinkSqlExecutionPlanTest` 3、`FlinkSqlDraftCompilerTest` 12、`FlinkSqlRendererExecutableTest` 2、
  `FlinkSqlValidateApiTest` 7、`FlinkSqlRunApiTest` 18、`SqlClientFlinkSqlJobRunnerTest` 3、
  `ProcessClusterProvisionerTest` 8；真实 L4 3/3。证据见
  [R3-R01/R3-R02 验证](evidence/R3-R01-R02-lifecycle-and-execution-plan-2026-12-30.md)。

### R3-R03 目标独占纳入活跃旧版本与数据源身份（#21）

- 目标身份改为“目标数据源 + 规范化 `库.表`”，不同数据源上的同名表不冲突。
- 检查范围纳入其它任务当前版本与任一活跃运行绑定的旧版本；同一任务更新时排除自身，任务换目标后旧目标仍由
  活跃旧版本持有。自动化用例纳入 `FlinkSqlTaskApiTest` / `FlinkSqlRunApiTest`。

### R3-R04 持久化目标写入声明与并发唯一（#22）

- V042 新增 `flink_sql_target_claim`，主键 `(sink_datasource_id, target_table)`；`task_id` / `task_version`
  记录 owner，`task_id IS NULL` 为历史多写入者冲突占位。
- `FlinkSqlTargetClaimService` 负责确认、任务级重算、全量重算与释放；启动时保守回填，巡检每轮重算并重试释放；
  SQLite 唯一约束异常统一映射为 `FLINK_SQL_TARGET_CONFLICT`。
- 自动化：`FlinkSqlTaskApiTest` 16、`FlinkSqlRunApiTest` 20、`FlinkSqlRunStatusSchedulerTest` 3、
  `FlinkSqlTargetClaimServiceTest` 1、`SchemaMigratorTest` 8；当轮后端全量 **892** 项。

### R3-R05 CDC/ETL 跨通道目标独占接入（#23）

- CDC/ETL 保存/启动读取 Flink SQL 声明并拒绝目标冲突；Flink SQL 保存/启动反向检查 CDC/ETL 当前版本与
  活跃旧版本。共享写确认、部分列确认与严格模式均不能绕过 Flink SQL 独占声明；CDC/ETL 之间共享写政策不变，
  不为 CDC/ETL 创建声明。
- 保存目标冲突写 `TASK_SAVE_REJECT` / `FLINK_SQL_TASK_REJECT`，启动拒绝写 `TASK_RUN_REJECT` /
  `FLINK_SQL_RUN_REJECT`；明细只含任务/版本/目标等治理信息，不含 SQL 原文/凭据。
- 自动化：`FlinkSqlTaskApiTest` 21、`FlinkSqlRunApiTest` 21、`CrossChannelStrictModeApiTest` 1；
  当轮主工作区（含既有功能开关改动）后端全量 **899** 项；R3-R06 干净提交树最终全量 **894** 项；OpenAPI 契约 2 项。
  代码提交 `70f7d18`，文档提交 `4558fc8`。

### R3-R06 真机回归、补充场景与验收证据（#24）

- 在干净 worktree（基线 `4558fc8`）构建平台 jar（42,158,587 字节，SHA-256
  `1C411D16AF8D0D239E7E351A21FA39B03C8D4FB9CC6DE0F56BAED9A6C778CEAC`），隔离真机环境重跑（三次独立运行）：
  T03/T04 **116 PASS / 0 FAIL**、T05 **114 PASS / 0 FAIL**、T06 **127 PASS / 0 FAIL**。
- 补充为单独一次 `E2E_R06_ONLY=1` 运行（复用 t03 平台/源表，跳过主断言），覆盖：版本预览与真实提交 SQL 语义一致（仅占位作业名与运行期标签前缀不同；真实作业名/server-id/
  运行期标签前缀 = 版本标签前缀 + `-r<runId 后 8 位>`）；
  CDC 与 Flink SQL 双向保存冲突；活跃旧版本 v1 目标冲突；专属集群 checkpoint 保留 3 个（实际 `chk-3/4/5`）；
  停止请求受理后暂停 JM、真实 10 分钟停止超时收敛 `FAILED` 并回收集群；
  删除目标表并写入新数据触发作业失败、平台收敛 `FAILED` 并回收集群。所有断言仅通过 API/容器命令轮询，无页面查看。
- 测试口径修正：R3-R01 后读接口只读，E2E 隔离平台显式注入
  `DATAARK_ENGINE_STATUS_INTERVAL_SECONDS=2` 以覆盖 10s 重启窗口；首次 T03 的 `RESTARTING` 断言失败为测试
  平台默认 30s 巡检错过短窗口，未回退产品只读语义。
- 补充断言修正（非产品缺陷）：预览/提交比较归一化 `pipeline.name` 与 `sink.label-prefix`，并单独校验真实
  作业名/server-id/运行期标签前缀；checkpoint 只在 `<state_dir>/clusters` 下定位。补充运行先后因占位作业名、
  运行期标签前缀与 checkpoint 同名目录问题失败，均为测试口径/路径问题，修正后重跑通过。
- 证据：[R3-R06 真机验收](evidence/R3-R06-real-acceptance-2026-12-30.md)、
  [T03/T04](evidence/t03-flink-sql-e2e-2026-12-30.txt)、
  [T05](evidence/t05-flink-sql-expressions-2026-12-30.txt)、
  [T06](evidence/t06-flink-sql-acceptance-2026-12-30.txt)、
  [R3-R06 补充](evidence/r06-supplemental-2026-12-30.txt)。
- 最终门禁（干净提交树）：后端 `mvn -o -B -f backend/pom.xml -pl dataark-server -am test` 通过：
  dataark-server **894** 项、dataark-engine **211** 项（3 skipped）、dataark-migrator **35** 项，均 0 失败/错误，
  含 `OpenApiContractTest` 2 项，`BUILD SUCCESS`；前端 `pnpm typecheck`、`pnpm test`（**38 文件 / 351 项**）、
  `pnpm build` 通过；主工作区（含既有功能开关/主题改动）前端 **40 文件 / 365 项**、typecheck/build 通过；
  UI 门禁通过；Spring 构造器门禁扫描 **128 个组件 / 395 个源文件**通过；完整 ApplicationContext 启动包含在后端
  全量测试中。生产开关仍默认 `false`，未发布。
- 边界：真机跨通道覆盖保存时 CDC 当前版本与 Flink SQL 声明的双向冲突；CDC 活跃旧版本与严格模式组合由
  R3-R05 自动化覆盖；ETL 复用同一 `TaskService` 检查路径，真机未单独构造 ETL 活跃旧版本；停止超时/失败收敛为
  受控场景；函数白名单、并行度 >1、长稳/吞吐/exactly-once、JobManager 丢失恢复、保存点与生产发布仍未验证。
  详见 R3-R06 证据文件。

### 2026-12-30/31 可执行发布验证流程落地（首个真实 run）

**目的与入口**：把分散的真实环境套件包成一个可复跑的发布验证入口，按证据判定是否能进入发布签核；
不把“脚本已写 / 短时抽检 / 未执行”折算成通过。新增 `tests/release/`（`verify.py`、`report.py`、
`gates.json`、`waiver.template.json`、单测 16 例）与 [RELEASE-VERIFICATION](RELEASE-VERIFICATION.md)：

- `verify.py static|functional|reliability|all|soak|report`；证据固定落到
  `.loop/release/<run-id>/`（manifest / steps.jsonl / logs / evidence / report）；
- `all` 顺序 static → functional → reliability，前一阶段未全绿不进入下一阶段；`soak` 单列，不混入 `all`；
- `report.py` 只按步骤证据、git 干净度、72h soak、发布负责人签核判定；签核必须覆盖生产环境与未满足的 soak；
- 参考栈显式 JM/TM Metaspace 1024m + JM 余量安全网 128m（共享默认 256m 会在多次提交后
  `OutOfMemoryError: Metaspace`）；专属集群保持 JM/TM 1024m 进程 + 256m Metaspace（512m 会把
  Total Flink Memory 挤到 320m 而启动失败）；
- 脚本硬化：GL5 矩阵开始时清理上一套 `g-` 任务（否则 slot 被占表现为功能失败）；`driver.py`
  断言失败退出码为 1；生命周期校验要求每轮 `submit=RUNNING`、`stop_graceful=STOPPED`、无
  `stop_timeout`、资源回收；生命周期停止前等待快照写入（本轮源表实测 100 行）再触发保存点，
  避免平台刚标 RUNNING、Flink 任务尚未全部调度时保存点失败。

**本轮发现并修复的专属集群回归**：`9c8bcad`（Flink SQL）把 mysql/doris connector 与 JDBC 驱动
放进所有专属集群 `lib`。CDC 任务提交时，Flink 默认 `classloader.parent-first-patterns.default`
含 `org.apache.flink.`，父加载器从 connector JAR 先加载 `DorisMetadataApplier` / `DorisDataSink`，
缺少 `flink-cdc-dist` 中的 `MetadataApplier` ⇒ `NoClassDefFoundError`；把 dist 放进 lib 又导致
`DorisOptions` 在父子类加载器各一份 ⇒ `ClassCastException`。最小类加载器实验复现了两条路径。
修复：`ClusterSpec` 增加 `cdcConnectorsInLib`；CDC/ETL 专属集群 lib 只放 Flink 自身 JAR（完整
CDC JAR 由 CLI 随作业 user JAR 上传），Flink SQL 显式传 `true` 保持原行为。

**实测 run**：`rel-20261230-233456`（2026-12-30 23:34 → 2026-12-31 00:33），候选 JAR
`d95be0583fc111235f5aeabf36b0f56d4faba937589b483474beec4d3964133c`；**工作区未提交，不是正式候选**。

- static：9/9 PASS；后端 dataark-server **900**、dataark-engine **211**（3 skipped）、
  dataark-migrator **36**，0 failure/error，`BUILD SUCCESS`；前端 40 文件 / 365 项、typecheck、build；
  Spring 构造器、UI 门禁、package 通过；`static.release_self_test` 16 例通过。
- functional：stack_shared、GL1（45.62s）、GL2（57.89s）、GL5（44.0s）、GL5 矩阵 12 项（493.3s）、
  ETL SQL E2E（213.59s）全部 PASS。
- reliability：stack_dedicated（5.0s）、s1_e2e（124.59s，创建/提交/真实写入/取消/销毁均通过）、
  s1_lifecycle20（1154.62s，20/20 轮 RUNNING → STOPPED，资源回收，metaspace 增长 0.02MiB）全部 PASS。
- 报告：**NOT_READY**，阻断项仅剩 3 个：工作区不干净（未提交）；缺 72h 连续长稳或发布负责人签核；
  缺 `waiver.json`。**未执行 soak**，未代签 waiver。

**下一步**：把本轮的后端修复/测试/文档提交成干净候选，再在同一提交上跑
`python tests/release/verify.py all`；72h 长稳可用 `soak`，否则按 `tests/release/waiver.template.json`
由发布负责人签核（必须覆盖 `production-env` 与 `soak`），再生成报告。报告 READY 仅表示可提交发布签核，
不代表生产环境容量/HA 已验证；仍需按 [RELEASE-VERIFICATION](RELEASE-VERIFICATION.md) 做发布后冒烟与巡检。

**注意**：`CliCdcEngineClient.stop` 的保存点预检把 `state.savepoints.dir` 目标目录当“具体保存点路径”
检查 `_metadata`，对 `file:///tmp/savepoints` 打非阻断 warning；本轮 20/20 保存点实际成功且 run
为 STOPPED，预检语义待单独修正。

---

## 2026-12-31（#25–#31：ETL 运行时开关与 CDC 完整授权 SQL）

本轮按远端 open issues 的依赖顺序实现：#27/#29（ETL 运行时开关与关闭保护）、#28/#30（CDC 完整授权
SQL 后端/前端）、#31（真实 MySQL 多库授权验证）。#11（Flink SQL 流式任务首期）已由既有 R3 提交交付，
本轮未重复实现；生产默认开关保持 `dataark.etl.enabled=false`、`dataark.flink-sql.enabled=false`。

### 一、ETL 运行时开关（#25 / #27 / #29）

- 后端：`FeatureKey` 追加 `ETL`（key=`etl`，位于 `FLINK_SQL` 之后）；
  `FeatureSwitchService.defaultEnabled(ETL)` 读取现有 `EtlProperties.etlEnabled()`；
  `EtlGate.enabled()` 改读运行时开关，`l4Required()` 仍读属性；
  `EtlL4Config` 始终装配 `CdcClasspathL4Validator.fromEnvironment()`，不再因启动期
  `dataark.etl.enabled=false` 提前返回占位实现；依赖缺失仍如实 `L4_UNAVAILABLE`。
  `ETL_DISABLED` 文案改为指向运维中心「功能开关」。
- 关闭保护：`TaskService.update` 在写新版本前读取当前版本；开关关闭且当前版本 `etlEnabled=true` 时，
  即使请求体去掉 ETL 也返回 `403 ETL_DISABLED`，当前版本号与内容不变。新建/修改带 ETL 配置仍按既有
  闸门拒绝；非 ETL 任务编辑不受影响；已保存 ETL 任务的列表/详情/版本/运行记录可读、删除可用；
  未新增提交/恢复/队列/补数/核对闸门，也不自动终止运行中作业。
- 前端：`TaskEditDialog` 在能力清单返回 `ETL_DISABLED` 且当前任务 `etlEnabled=true` 时显示明确说明、
  禁用保存并阻断 `onSave`，不再把 `form.etlEnabled` 静默重置为 `false`；非 ETL 任务仍隐藏 ETL 入口且
  保存不带 ETL 字段。
- 自动化：`FeatureSwitchApiTest`（ETL 项、PUT 开启立即生效、审计、恢复默认）、
  `EtlFeatureSwitchConfigDefaultOnTest`（属性默认 true 时页面可关闭/恢复）、
  `EtlRuntimeSwitchApiTest`（默认关闭、非 ETL 可编辑、运行时开启/关闭、去 ETL 版本被拒且不增版本、
  重开可编辑、读取/删除可用）、`EtlL4ConfigTest`（启动关闭仍装配、依赖缺失仍不可用）、
  `EtlDisabledApiTest`；前端 `ops-features.spec.ts`（7）、`task-etl-payload.spec.ts`（5）。
- 文档：`API.md` §0.8/§5.5/§6、OpenAPI 功能开关与 ETL/task 描述、`RUNBOOK.md` §6.19、
  `ADR-0066` 补记、ETL 规格状态。

### 二、CDC 完整授权 SQL（#26 / #28 / #30 / #31）

- 后端：`CdcReadiness` 新增 `grantScript`（非 null；未生成时为空串），保留原字段；
  `grantStatements` 改为同一完整全局基线的可执行语句列表（只含 `GRANT ...;`，不含注释）。
  `MysqlCdcReadiness` 用同一 `GrantPlan` 生成两者：生成条件为 `CURRENT_USER()` 可读且
  （任一必需权限为 `MISSING`/`UNKNOWN`，或缺少全局 `SELECT`）；固定全局基线
  `SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.*`；快照加锁才含 `RELOAD`
  （注释给出 `FLUSH_TABLES` 二选一替代），快照不加锁不含 `RELOAD`/`FLUSH_TABLES`；
  不再生成默认库范围的 SELECT。账号/主机沿用 `quoteAccount` 反引号转义；脚本不含密码、
  `WITH GRANT OPTION`、`CREATE USER`；仅 binlog 阻断且全局基线已满足时不生成。
  notes 更新表级/库级范围提示，删除旧的“再补 SHOW DATABASES”兜底。
- 前端：`ConnectionTestResultPanel` 以 `grantScript` 单块 `<pre>` 展示，只保留一个“复制完整 SQL”，
  复制内容与 `grantScript` 完全一致；空脚本隐藏授权块；账号未知显示手工处理说明；
  保留权限/binlog 表格与 success/WARN 语义；`CdcReadiness` 类型增加 `grantScript`。
- 自动化：`MysqlCdcReadinessTest` 24 例（含仅表级/仅库级 SELECT、缺 RELOAD/复制权限、快照不加锁、
  账号/host 转义、`CURRENT_USER()` 为空、`SHOW GRANTS` 不可读、仅 binlog 阻断、确定性与无凭据）；
  `DefaultConnectionTestServiceTest` 11 例；前端 `datasource-list.spec.ts` 18 例（含复制全部/失败、
  空脚本、账号未知、状态保持）。
- 真实 MySQL：`tests/datasource-grant/run.sh` 启动一次性 `mysql:8.0.46`；
  `MysqlGrantScriptLiveTest` 从 `DriverManagerJdbcProbe` + `MysqlCdcReadiness` 取得完整脚本，
  root 只执行脚本中的 2 条语句一次（无手工库级/表级补授权）。授权前受限账号看不到/读不到第二个
  合成库；授权后可见并可读、`SHOW MASTER STATUS` / `SHOW BINLOG EVENTS` /
  `FLUSH TABLES WITH READ LOCK` 可用，重新预检不再生成脚本。`Tests run: 1, Failures: 0, Errors: 0`。
  证据：[T03 结论](evidence/T03-mysql-grant-2026-12-31.md)、
  [原始输出](evidence/t03-mysql-grant-2026-12-31.txt)（137 行，SHA-256
  `376ECF806DB990FFCD6E297D437377A621A23AED03526814D16ABCAD41C7215E`；生成的加锁脚本 SHA-256
  `A3A40140BE0123714F10199E20D81F679BAAB420D1E039A163D8153D65529A35`）。
- 文档：`API.md` 连接测试章节、OpenAPI `CdcReadiness`（`required` 增加 `grantScript`、
  说明 `grantStatements` 语义变更）、`RUNBOOK.md` §6.5/§6.6.15、规格状态、证据台账。

### 三、质量门禁（本轮实测）

| 检查 | 命令 | 结果 |
|---|---|---|
| 后端全量 | `mvn -f backend/pom.xml -B clean verify` | BUILD SUCCESS；dataark-server **914**（1 skipped：真实环境测试按环境变量门控）、dataark-engine **211**（3 skipped）、dataark-migrator **36**，0 failures/errors；含 `OpenApiContractTest` 2、`FullContextStartupTest` 1 |
| 前端类型检查 | `cd frontend && pnpm typecheck` | 通过 |
| 前端单测 | `cd frontend && pnpm test` | **40 个文件 / 371 例通过** |
| 前端构建 | `cd frontend && pnpm build` | 通过 |
| 界面门禁 | `bash tests/ci/check-ui-guardrails.sh`（Git Bash + python3） | 通过 |
| Spring 构造器门禁 | `bash tests/ci/check-spring-constructors.sh` | `[SPRING-CTOR] OK`（131 个 Spring 组件 / 401 个源文件） |
| 真实 MySQL 授权 | `bash tests/datasource-grant/run.sh` | MySQL 8.0.46，`MysqlGrantScriptLiveTest` 1 PASS / 0 FAIL |

### 四、风险 / 未验证 / 遗留

- 真实 MySQL 只验证了 **8.0.46**；**8.4.x 未验证**，不得把结论扩张到 8.4。
- 未执行生产发布；两个功能开关的生产默认值仍为 `false`。未连接或修改任何生产库。
- 前端新增的授权单块展示与 ETL 关闭提示由 Vitest 组件测试覆盖；**未做真实浏览器走查**。
- ETL 关闭时已保存任务的停止/取消未构造真实运行验证；本轮只验证读取/删除与“禁止修改”；
  代码未向运行路径新增开关闸门。
- 多管理员并发切换（last-write-wins）与生产 compose 镜像中的页面操作仍未验证。
- #11 的既有 Flink SQL 首期实现与证据未改动；本轮不宣称重新验证其真机 E2E。
