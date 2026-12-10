# 载数方舟（DataArk）项目开发进度

> 本文件是仓库内**唯一**维护以下内容的文档：开发指导标准、交付进度、质量门禁证据、
> 遗留与未验证项、变更记录。
>
> 其他文档（README / PRD / ARCHITECTURE / RUNBOOK / API / DEPLOY-* / ADR）只描述
> 产品需求、架构设计、操作步骤与决策依据，**不再重复维护进度与交付状态**；
> 若与本文档冲突，以本文档为准。
>
> 最后更新：2026-12-10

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

## 3. 进度总览

### 3.1 里程碑状态（截至 2026-12-09）

| 模块 | 核心能力 | 里程碑 | 状态 |
|---|---|---|---|
| 工程基线 | Monorepo、健康检查、最小首页、CI、测试框架 | T001 | 已交付 |
| 数据源 CRUD | MySQL/Doris 新增编辑删除、AES-GCM 凭据加密、分级连接测试 | T002 | 已交付 |
| 数据源元数据 | MySQL/Doris 库表字段、索引、Doris Key 模型与分桶（只读） | T003 | 已交付 |
| 同步任务 | TaskSpec、字段映射、合法性校验、版本不可变、server-id 唯一 | T005 | 已交付 |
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
| 后端 | 737 | server 650 + engine 52 + migrator 35 |
| 前端 | 284（30 个文件） | Vitest 组件与工具函数用例 |
| 浏览器 E2E | 8 条断言 | 真实浏览器 + 真实后端 + 假引擎（不证明真实同步） |
| 鉴权冒烟 | 45 项断言 | 真实进程；含 20 项 SSO 断言（假身份源） |
| 真实 MySQL→Doris E2E | 83 项断言 | 需 Doris 环境 |

> 用例数量随迭代变化，以当次 `mvn verify` / `pnpm test` 输出为准。

## 4. 质量门禁与验证证据

> **结论口径**：任何"能不能跑/兼容不兼容"的结论都按 **已验证 / 未验证 / 推断** 三级表述，
> 规则见 [AGENTS.md](../AGENTS.md)「铁律：结论必须来自实测」——手册推断不能代替实测。

| 检查 | 命令 | 结果 |
|---|---|---|
| 后端测试 + 打包 | `mvn -f backend/pom.xml -B clean verify` | BUILD SUCCESS，`Tests run: 737, Failures: 0`（server 650 / engine 52 / migrator 35） |
| 前端类型检查 | `cd frontend && pnpm typecheck` | 通过（无错误输出） |
| 前端单元测试 | `cd frontend && pnpm test` | 30 个文件 / 284 个用例通过 |
| 前端生产构建 | `cd frontend && pnpm build` | 通过 |
| 浏览器 E2E | `bash tests/e2e-browser/run.sh` | 登录→启动→RUNNING→停止→STOPPED + 截图（需 Docker） |
| 鉴权冒烟 | `bash tests/auth-smoke/run.sh` | 45 项断言（含 20 项 SSO：假身份源 + 真实出站 HTTP） |
| 契约一致性 | `mvn -f backend/pom.xml -pl dataark-server -am -Dtest=OpenApiContractTest test` | 双向零漂移 |
| 仓库完整性 | `bash tests/ci/check-repo-completeness.sh` | 未跟踪/被忽略源码 + `.gitignore` 裸目录规则 |
| 干净克隆构建 | `bash tests/ci/clean-clone-build.sh` | 克隆到临时目录后跑后端 verify + 前端 typecheck/test/build |
| 备份恢复演练 | `bash tests/backup-restore/run.sh` | 18 项断言 |
| 压测 | `bash tests/perf/run.sh 200000` | 需 Doris；结论见 `docs/PERF.md` |
| 真实 E2E | `bash tests/e2e/run.sh` | 需 Doris；83 项断言 |
| 黑盒冒烟 | `bash tests/smoke/health-smoke.sh` | `SMOKE OK` |

CI（`.github/workflows/ci.yml`）在 push / PR 时执行后端 verify、前端 typecheck/test/build，
并额外跑 `clean-clone` job：显式 `git clone` 到临时目录后重建，
证明**提交内容**（而非本地工作区）可构建。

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
| 已知限制 | 任务列表未分页 | 任务上千后响应体变大（语句数已恒定） | 列表分页（前后端一起改） |

> **未验证不等于通过**。上表中的"未验证"项有实现、有单元/契约测试，但没有在真实环境闭环。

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
| P1 | AF15 删除与实时写入并发 | 真实 Doris 上的语法/影响行数/分块已实测，并发未测 | 持续写入的同时执行多余键修复，逐键核对无丢数 |
| P1 | AE14 切换真实双跑 | 状态机有覆盖，"无空窗无回退"未在集群上证明 | 双跑期间持续写入，切换后逐键核对 |
| P1 | B34-L2 产能承诺 | 上线后在低峰窗口用生产规格集群补测 | 3BE + replica3 下的吞吐/SLA 数字（未达成前不得对外承诺产能） |
| 约束 | B37 多实例支持 | 会话/排队推进/巡检都在进程内 | 需先做共享会话 + 分布式调度锁，否则不要多实例部署 |
| P2 | 未验证项补齐（其余） | Z8 跨文件系统保存点、M12 真实 Kettle 样本、H12 真实单 slot 排队、AH10 E2E 进 CI | 各自见 §5.1 出口条件 |
| P2 | 任务列表分页 | 语句数已是常数，但响应体随任务数增长 | 前后端一起改，`LIMIT/OFFSET` + 总数 |
| P2 | 体验小项 | B67 多标签页容量查询叠加、B38 token 续期、B39 强制改初始密码、B40 会话管理界面 | 见附录 A 对应条目 |

**已从路线图移除**：B69（2026-12-08 完成）、原 P2 行里列的 B13/B15/B17/B19/B26/B28/B30–B36 等编号
——这些条目在台账中已关闭或不存在，继续列着会让人以为还有一堆历史债。

## 7. 变更记录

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

**按约束未实施的两项**

1. **不改导航结构**：仍是五项一级顶栏。侧边栏方案与代价写在 ADR-0059「决策五」，
   需产品确认后另开一轮（会改 IA、`/ops/*` 嵌套布局与 8 条路由用例）。
2. **不改任何交互语义**：`data-test`、按钮文案、二次确认、破坏性操作的原因必填等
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
