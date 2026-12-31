# ETL 运行时功能开关（CDC 任务）正式规格

- 日期：2026-12-31
- 状态：已实现（2026-12-31；生产默认仍为 `false`；真实证据见 DEVELOPMENT-PROGRESS 同日条目）
- 发布：[#25](https://github.com/Astronaut224/DataArk/issues/25)
- 范围：把 **CDC 任务 ETL 数据转换能力** 的总开关从启动配置迁移到运维中心「功能开关」；不改变 ETL 的转换语义、能力清单与默认关闭策略
- 关联：[ADR-0066](ADR/ADR-0066-runtime-feature-switch.md)、[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)、[ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md)、[RUNBOOK](RUNBOOK.md)
- 实现相关：`FeatureKey`、`FeatureSwitchService`、`EtlGate`、`EtlProperties`、`EtlL4Config`、`TaskService`、`TaskEditDialog.vue`

## Problem Statement

ETL 数据转换（计算列、行过滤、SQL 模式与后续已开放能力）目前只有一个启动期开关 `dataark.etl.enabled`（默认 `false`）：

- `EtlGate.enabled()` 直接读 `EtlProperties`，`/api/v1/etl/**` 与任务保存/校验都会在关闭时返回 403；
- 运维想开启 ETL，必须改环境变量或 yml 并重启进程；
- 本平台会话保存在进程内存里（B37），重启会让所有用户掉登录。这个代价与 Flink SQL 在 ADR-0066 中已经解决过的问题相同。

因此，运维中心需要出现一个可运行时开关的 ETL 项：默认值仍由现有 `dataark.etl.enabled` 决定（默认关闭），但管理员可以在页面上开启或关闭，下一次请求立即生效，并留下审计。

只把 `EtlGate` 改成读运行时开关并不够，还有两个必须一起处理的边界：

1. **L4 装配依赖启动开关**：`EtlL4Config` 在启动时若看到 `dataark.etl.enabled=false` 会直接返回 `L4Validator.unavailable()`，而 ETL 校验默认要求 L4。这样即使页面打开 ETL，保存/校验仍会得到 `L4_UNAVAILABLE`，能力实际上不可用。`CdcClasspathL4Validator.fromEnvironment()` 只读环境变量，真正的 CDC JAR 在第一次校验时才加载，因此这里可以像 Flink SQL 的 L4 一样改为“总是装配、由运行时闸门决定是否开放”。
2. **关闭时不能静默丢数据**：现有任务编辑弹窗在能力清单返回 403 时会把 `form.etlEnabled` 设为 `false` 并隐藏 ETL 面板；若一个已启用 ETL 的任务在开关关闭后被打开并保存，前端可能提交一份“去掉 ETL”的新版本。运行时开关使这种场景从理论变成日常，必须在服务端和前端同时禁止。

## Solution

1. 在现有运行时功能开关中增加 `ETL` 开关项（API key 为 `etl`），默认值来自 `dataark.etl.enabled`；复用 ADR-0066 的“配置默认 + 库覆盖 + 审计 + 仅 ADMIN”机制，不新建页面、接口、表或角色。
2. `EtlGate.enabled()` 改读运行时值；现有 `/api/v1/etl/**` 和任务保存校验仍走该闸门。关闭时继续返回 403 + `ETL_DISABLED`，文案改为指向运维中心「功能开关」。
3. `EtlL4Config` 不再因启动开关关闭而返回占位校验器；L4 依赖缺失时仍如实返回 `L4_UNAVAILABLE`，不能显示为通过。
4. 关闭状态下，**禁止修改当前版本已启用 ETL 的任务**（无论新请求是否带着 ETL 配置），服务端返回 403；前端给出明确说明，不再提供会提交“去 ETL 版本”的编辑路径。任务可读、可运行、可停止、可删除的行为不因本规格改变。
5. 不把该开关扩展成运行期 kill switch：是否阻断已保存 ETL 任务的新提交/恢复/补数/核对，是另一项运行生命周期策略；本规格不新增这些闸门（见 Out of Scope）。这样不会引入“UI 关了但排队/恢复仍能启动”的半吊子停用语义。

## User Stories

1. 作为平台管理员，我想在「运维中心 → 功能开关」看到「ETL 数据转换（CDC 任务）」这一项，并看到当前生效值、配置默认值、是否页面覆盖、最近修改人和时间。
2. 作为平台管理员，我想在默认关闭的部署上直接打开 ETL，无需改配置、无需重启；下一次 ETL 校验/保存请求就按新状态执行。
3. 作为平台管理员，我想在页面上关闭 ETL，下一次对 ETL 配置/校验的请求返回可识别的 403，而不是等到重启或出现难以理解的内部错误。
4. 作为平台管理员，我想把开关“恢复默认”时删除库覆盖项，以后调整 `dataark.etl.enabled` 或环境变量仍然生效。
5. 作为平台管理员，我想每次开启、关闭或跟随默认都留下一条 `FEATURE_SWITCH_UPDATE` 审计；审计里只有开关状态与操作者，不含任何凭据。
6. 作为普通用户，我想能查看 ETL 开关的当前状态以理解为何入口不可用，但不能修改它；直接调用修改接口必须被拒绝。
7. 作为数据开发，在 ETL 关闭时，我仍能正常创建、编辑和运行不带 ETL 的 CDC 任务，行为与现在完全一致。
8. 作为数据开发，在 ETL 关闭时，我不想在任务编辑表单里看到或误触 ETL 入口；能力清单返回 `ETL_DISABLED` 时入口隐藏而不是变成一条红色报错。
9. 作为数据开发，在 ETL 开启后，我想继续看到与当前相同的计算列、行过滤、SQL 模式及已开放能力，不需要学习新的入口或配置格式。
10. 作为数据开发，我想在 ETL 关闭时仍能查看、停止、删除已存在的 ETL 任务；不期望开关把任务、版本或运行记录改掉。
11. 作为数据开发，我不想在 ETL 关闭时打开一个已启用 ETL 的任务、只改名字/描述然后保存，就悄悄把 ETL 配置去掉；如果确实要移除 ETL，应先由管理员开启开关。
12. 作为数据开发，在开关开启但 L4 依赖不可用时，我想看到明确的 `L4_UNAVAILABLE` / “未验证”，保存和启动按既有规则被拒绝；不想看到 L4 被静默视为通过。
13. 作为发布负责人，我想让生产默认继续是关闭；打开 ETL 必须是一次显式、可追溯的管理员操作，且不自动影响已经运行的作业。
14. 作为维护者，我想这次改动不新增数据库迁移、不新增接口、不改变 `dataark.etl.enabled` 的默认值，也不改变 ETL 的转换语义。
15. 作为维护者，我想在 ETL 关闭时仍保持既有运行/排队/恢复行为不变，并且文档明确说明这一点，避免用户误以为这是停用所有 ETL 作业的开关。

## Implementation Decisions

### D1. 开关标识、文案与默认值

- 在 `FeatureKey` 中追加 `ETL`（放在现有 `FLINK_SQL` 之后，避免改变已有列表首项与现有测试的索引假设）：
  - `key = "etl"`；
  - `displayName = "ETL 数据转换（CDC 任务）"`；
  - 说明必须写清：开启后 CDC 任务的编辑表单开放 ETL 配置与校验；关闭时 `/api/v1/etl/**` 返回 403；
  - `effectHint` 必须写清：`dataark.etl.enabled` 只是默认值；关闭不会自动终止已运行作业，也不会删除已保存的任务、版本或运行记录。
- `FeatureSwitchService.defaultEnabled(FeatureKey.ETL)` 返回 `etlProperties.etlEnabled()`。为此注入现有 `EtlProperties`，**不要**新增第二套配置前缀。
- 不新建数据库迁移：`feature_switch` 表与 V040 已由 ADR-0066 提供。库覆盖行继续由 `FeatureSwitchRepository` 读写；值为默认值时不落覆盖。

### D2. `EtlGate` 与运行时读取

- `EtlGate.enabled()` 改为 `featureSwitchService.enabled(FeatureKey.ETL)`；`l4Required()` 继续读 `EtlProperties`，因为 L4 策略不是功能开关。
- 不引入缓存或事件广播：沿用 ADR-0066 的单实例、下次请求生效语义。多个管理员并发切换仍是 last-write-wins（既有边界，不在本规格扩大）。
- 保留 HTTP 403 与错误码 `ETL_DISABLED`，避免破坏现有客户端与前端 `isEtlDisabled` 判断；只更新异常文案，指向「运维中心 → 功能开关」并说明这是可运行时修改的管理员开关。
- `EtlController`、任务保存/修改校验以及 `EtlGate` 的其他现有调用点都继续使用同一个 `requireEnabled()`，不得只在新入口或前端单独判断。

### D3. L4 装配

- `EtlL4Config` 不再按启动时的 `dataark.etl.enabled` 提前返回 `unavailable`；始终调用 `CdcClasspathL4Validator.fromEnvironment()` 装配。
- 依据现有实现：`fromEnvironment()` 只读取 `DATAARK_ENGINE_FLINK_CDC_HOME` 与 `DATAARK_ENGINE_FLINK_HOME`/`FLINK_HOME`，真正的 JAR/类加载在第一次 `validateProjection` 校验时发生；不要在描述中声称“启动即加载全部 CDC 依赖”。
- 依赖目录缺失或第一次编译失败时，仍按既有四态契约返回 `L4_UNAVAILABLE`；`dataark.etl.l4-mode=required` 下校验/保存不得绕过。
- 同步修订 `EtlL4Config` 的注释和日志：旧注释“关闭时不加载 CDC jar”不再成立；现在由运行时开关决定是否开放，而 L4 装配本身不依赖启动开关。

### D4. 关闭时保护已存在的 ETL 任务

- 关闭状态下，任何修改当前版本 `etlEnabled=true` 的任务的请求都在写入新版本前被拒绝（403 + `ETL_DISABLED`），即使客户端提交的 `etlEnabled=false`。这防止接口调用或旧前端把 ETL 静默剥掉。
- 判定“当前版本已启用 ETL”必须先读取现有当前版本，再与本次请求比较；不能只依据新请求是否带 ETL。校验草稿接口不需要读取旧任务，按现有闸门处理即可。
- 关闭状态下可继续：任务列表/详情/版本/运行记录读取、已有运行停止/取消、删除任务。删除不是本规格要阻止的行为，但如果删除时存在活跃运行，仍由既有生命周期规则处理。
- 开启后，已存在的 ETL 任务恢复可修改；不需要重建任务或重跑版本。
- 前端：能力清单返回 `ETL_DISABLED` 且当前任务 `etlEnabled=true` 时，编辑弹窗必须显示“ETL 当前关闭，已启用 ETL 的任务暂不可编辑；请管理员在功能开关开启后重试”一类说明，并禁止保存提交会改变 ETL 的载荷。不得把 `form.etlEnabled` 静默重置为 `false` 后继续正常保存。非 ETL 任务仍可正常编辑。

### D5. 开关边界：不是运行期 kill switch

- 本规格中的“关闭”只改变 **ETL 配置与校验能力**：
  - `/api/v1/etl/**` 的校验、转换、影响预览、发布、查询能力清单/状态等继续 403；
  - 新建/修改带 ETL 配置的任务继续被拒绝；
  - 修改当前已是 ETL 的任务被拒绝（D4）。
- 已保存任务的运行路径（提交、恢复、切换、队列推进）、补数/核对及任务管理接口**不新增**本开关的闸门；正在运行的作业不会自动停止。
- 因此，“关闭后连已有任务的启动/恢复/补数/核对也一并阻断”不是本规格的交付内容；若需要，需另立规格并逐一覆盖提交、排队推进、恢复、切换、补数、核对与调度路径，避免只挡一部分入口。

### D6. 权限、审计与 API

- 不新增接口：
  - `GET /api/v1/features` 返回项数由 1 变 2，新增 `etl` 项；所有登录用户可读；
  - `PUT /api/v1/features/etl` 仅 ADMIN，复用 `Role.canManageFeatures()`；
  - 未知 key 继续 404 `FEATURE_NOT_FOUND`，缺 `enabled` 继续 400。
- 通过现有 `FeatureSwitchService.update` 写入 `feature_switch` 与 `FEATURE_SWITCH_UPDATE` 审计（objectType=`feature`，objectId=`etl`），不新造审计动作。
- 写失败时不改本地状态；前端沿用失败后重新读取服务端的口径。
- 更新 `docs/API.md`、OpenAPI 功能开关描述/示例（若 schema 用枚举需同步），并在 `RUNBOOK` 的功能开关/ETL 权限章节写明该开关、默认值与边界。

### D7. 前端

- 运维中心「功能开关」页已经是服务端枚举驱动的通用页面；本规格只要求它正确展示新增项，沿用“关闭前二次确认、说明不终止已运行作业、失败重新拉取”的交互，不新增顶部导航。
- 关闭 ETL 时的二次确认文案继续使用通用“入口隐藏、相关接口返回 403、已运行作业不会被自动终止”；不得暗示会停止作业或删除任务。
- 任务编辑弹窗按 D4 处理已存在 ETL 任务；对非 ETL 任务保持原行为（ETL 能力列表 403 时不显示 ETL 区域，不发送 ETL 字段）。
- 任何新增/修改按钮不得只靠前端隐藏作为安全边界；服务端仍必须拒绝。
- 不引入硬编码颜色或新设计 token；UI 门禁应继续通过。

### D8. 文档、兼容性与发布

- 生产默认仍是 `dataark.etl.enabled=false`；本规格不执行生产发布，不自动打开任何环境。
- 更新 `EtlProperties` 与 `EtlGate` 的注释：旧文案“关闭时不加载 CDC jar/不生成 transform”只描述了当时实现，应改为描述配置/校验闸门与 L4 装配的当前边界。
- 在 ADR-0066 的关联/适用清单中补充 ETL（机制完全复用，不新增 ADR）；在 `DEVELOPMENT-PROGRESS` 记录实现证据与未验证项。
- 不改变 `dataark.etl.l4-mode`、`ETL_DISABLED` 错误码含义、ETL 能力清单、SQL 语义、任务版本格式或持久化 schema。
- 保持与 Flink SQL 开关的隔离：`dataark.flink-sql.enabled` 与 `dataark.etl.enabled` 互不影响，两个开关各自只控制自己的能力。

## Testing Decisions

**主测试缝隙**：

- **服务端**：`GET/PUT /api/v1/features` 与 `/api/v1/etl/**`、`POST/PUT /api/v1/tasks` 的 HTTP 行为。通过真实 Spring 上下文与 MockMvc 断言状态码、错误码、审计记录和任务版本不增长；不把内部字段变化当成证明。
- **前端**：`OpsFeaturesView` 的真实 props/API 行为（通用页面渲染新项、ADMIN 可操作、非 ADMIN 只读）与 `TaskEditDialog` 的可见提示/请求载荷；使用现有 Vitest + mock API，断言用户可见行为与 payload，不断言内部实现。
- **L4 装配**：提供可注入/可替身的装配测试缝隙，证明在启动期 `dataark.etl.enabled=false` 的上下文里，运行时打开后仍会使用真实校验器或显式 unavailable，而不是因启动开关永远停在占位实现；严禁用“mock 返回 passed”冒充 L4 真实可用。

**后端测试要点**：

- `FeatureSwitchApiTest` 增加 ETL 项：默认值来自属性、GET 的 enabled/defaultEnabled/overridden、PUT 开启立即让 `/api/v1/etl/capabilities` 从 403 变 200、PUT 关闭回到 403、恢复默认删除覆盖行并重新跟随属性、写入审计、OPERATOR 只读/不可写。
- 属性默认值测试：一个上下文 `dataark.etl.enabled=false` 时 ETL 默认关闭；一个上下文 `true` 时默认开启；库覆盖优先于属性；删除覆盖后重新跟随属性。
- `EtlDisabledApiTest`（默认关闭）保持 403 + `ETL_DISABLED`，并补充：非 ETL 任务创建/编辑/列表不受影响；开关关闭时存在 ETL 配置的保存/修改请求 403；更新旧 ETL 任务为“去 ETL”同样 403 且不产生新版本（D4）。
- 关闭 ETL 时任务读取、停止/取消和删除仍按既有用例通过；增加一个回归断言确认开关修改本身不会调用引擎停止/提交接口（或通过代码评审与既有 TaskRunService 测试确认零行为变更）。不得为追求“有测试”而向运行路径引入新逻辑。
- L4 装配：旧条件下启动为 false 时打开开关，L4 不得是启动期占位；依赖缺失时四态仍为 `L4_UNAVAILABLE`，required 模式下按理拒绝保存；`l4-mode=off` 的既有开发行为不回归。
- 测试必须清理 `feature_switch` 覆盖行（至少在每个写开关的用例结束或开始清理），不能依赖测试执行顺序或上一条用例的残留；共享同一个 SQLite 上下文的用例要特别小心。
- 现有 `FeatureSwitchApiTest` 以 `data[0]` 断言 Flink SQL 的写法要么保留（把 ETL 追加在第二项）要么改为按 key 查找；不因新增 ETL 造成顺序耦合。
- Spring 构造器门禁、`FullContextStartupTest`、OpenAPI 契约测试与全量后端测试必须通过；`EtlL4Config` 去掉启动分支后不得因缺少环境目录让应用启动失败。

**前端测试要点**：

- `OpsFeaturesView` 在响应包含 `etl` 项时渲染它；非 ADMIN 开关禁用/页面只读；ADMIN 切换调用正确请求；关闭操作经二次确认；失败后重新拉取服务端状态。
- `TaskEditDialog`：能力清单 403 且当前任务无 ETL 时隐藏 ETL、保存不带 ETL 字段；当前任务有 ETL 时显示 D4 的说明且不能通过保存静默移除；ETL 开关开启时既有 ETL 表单行为不变。
- 前端 `typecheck`、`test`、`build` 与 UI 门禁通过；不新增顶部导航。

**不要求的测试**：

- 不需要为了本规格新增真实 Flink/CDC 数据链路 E2E：开关不改变转换语义、运行路径与数据结果。已有的真实 ETL 套件继续作为回归证据；不要把它们改写成本规格的通过条件。
- 不需要验证多管理员并发切换（ADR-0066 既有未验证边界）。

## Out of Scope

- 把 ETL 开关改造成**运行期 kill switch**：阻断已保存 ETL 任务的新提交、恢复、切换提交、队列推进、补数、核对或调度；自动停止/取消运行中作业。
- 修改 ETL 的计算列、行过滤、SQL 模式、补数、核对、发布、锁表、L4 校验算法、能力清单或任何数据语义。
- 修改 Flink SQL 开关、任务类型页签或其他功能开关的行为。
- 修改权限模型、新增角色、租户隔离；给普通用户开放开关写权限。
- 新增接口、页面、顶部导航、数据库表或迁移；修改 `feature_switch` 机制；多实例缓存/同步。
- 自动配置或安装 Flink/CDC L4 依赖；在页面展示或管理引擎进程。
- 生产发布、生产环境开关调整、发布审批、生产 HA/容量/长稳验证。
- 以“删除任务”作为关闭 ETL 的副作用；本规格不自动删除任何任务/版本/运行。

## Further Notes

- **实现前基线**（2026-12-31 核对；以下为开工前代码事实，已完成项与证据见 DEVELOPMENT-PROGRESS 同日条目）：
  - `FeatureSwitchService.defaultEnabled` 目前只处理 `FLINK_SQL`，`EtlGate.enabled` 直接读 `EtlProperties`；
  - `EtlL4Config.etlL4Validator` 在 `dataark.etl.enabled=false` 时提前返回 `L4Validator.unavailable()`；
  - `EtlController`、`TaskService` 的 ETL 闸门均在服务端；前端 `TaskEditDialog.loadEtlCapabilities` 在 `ETL_DISABLED` 时会把 `form.etlEnabled` 设为 `false`，这正是 D4 要封闭的静默剥离路径；
  - `TaskService.assertEtlSafeToLaunch` 是运行期 ETL 过滤共享表的安全闸门，不属于本规格的开关闸门；本规格不改它。
- 该功能与 ADR-0066 的 Flink SQL 开关同构，但关闭语义更窄：Flink SQL 的整套 API/运行入口在其命名空间下，而 ETL 是 CDC 任务的一个配置维度。**不要**在实现时顺手给 TaskRunService/补数/核对加上开关判断，否则需要同时定义排队、恢复、切换和错误码，超出本规格。
- 若将来产品要求“关闭后已有 ETL 任务也不能启动或继续补数”，请新建规格，列出所有启动/恢复/排队入口、正在运行作业是否终止、队列中 run 的处置（失败/保留/标记）、补数与核对的影响以及审计/错误码。不要以本开关的名义只拦一半入口。
- 本规格的生产默认值不改变；当前发布门禁仍以 [RELEASE-VERIFICATION](RELEASE-VERIFICATION.md) 与 [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md) 为准，本规格不声称已验证生产环境。
- **验证状态**：本轮按 Testing Decisions 完成后端/前端自动化；未新增真实 Flink/CDC 数据链路 E2E（开关不改变转换语义），生产环境未验证。
- 相关实现与测试入口：`FeatureKey`、`FeatureSwitchService`、`EtlGate`、`EtlL4Config`、`EtlController`、`TaskService`、`TaskEditDialog.vue`、`OpsFeaturesView.vue`；既有测试先例为 `FeatureSwitchApiTest`、`FeatureSwitchConfigDefaultOnTest`、`EtlDisabledApiTest`、`EtlValidateApiTest`、`EtlPublishApiTest`、`EtlLaunchGuardTest`。
