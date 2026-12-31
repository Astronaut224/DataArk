# ADR-0066：运维中心运行时功能开关（配置默认 + 库覆盖 + 审计，仅 ADMIN）

- 状态：已采纳（2026-12-30）
- 日期：2026-12-30
- 关联：[ADR-0065](ADR-0065-flink-sql-streaming-task.md)、[RUNBOOK §6.18](../RUNBOOK.md)、
  [RUNBOOK §6.19](../RUNBOOK.md)、[ETL-RUNTIME-FEATURE-SWITCH-SPEC](../ETL-RUNTIME-FEATURE-SWITCH-SPEC.md)、
  [API.md §0.8](../API.md)、`FeatureSwitchService`、`feature_switch`（V040）
- 影响面：新增 `feature_switch` 表、`/api/v1/features` 两个接口、运维中心「功能开关」页；
  Flink SQL 与 ETL 闸门改为读运行时开关；两者的 L4 装配不再依赖启动开关。**不改**任务/版本/运行模型。

## 背景

Flink SQL 流式任务（R3-T01–T06）已经具备保存、版本、运行与验收证据，但功能开关此前只能通过
环境变量 `DATAARK_FLINK_SQL_ENABLED` 修改，**改完必须重启进程**；而本平台会话在进程内存里（B37），
重启会让所有人掉登录。用户要求：在运维中心给 Flink SQL 流式增加功能开关，让管理员可以直接开启。

生产默认仍必须为 `false`（发布前审批与引擎镜像前提不变，见 ADR-0065 / RUNBOOK §6.18）。

## 决策

1. **配置默认 + 库覆盖**（与 `engine_setting` 同构）：
   - `dataark.flink-sql.enabled` 只作为**默认值**；
   - `feature_switch` 表只保存与默认值不同的覆盖项（`enabled` 以 1/0 存储）；
   - 页面把开关改回默认值 = 删除覆盖行，以后改 yml / 环境变量依然生效；
   - 脏数据按「无覆盖」处理并告警，不让功能闸门抛异常。
2. **闸门统一读运行时值**：`FlinkSqlGate.enabled()` 读 `FeatureSwitchService.enabled(FLINK_SQL)`，
   不再直接读 `FlinkSqlProperties`。所有 `/api/v1/flink-sql/**` 入口本来就在控制器过闸门，
   所以开启后下一次请求立即生效；关闭后下一次请求返回 403 + `FLINK_SQL_DISABLED`。
   **开关不自动终止已运行作业**（与既有约定一致），界面与接口文案都写明。
3. **权限与审计**：
   - `GET /api/v1/features`：所有登录用户可读（透明比隐藏更利于排障）；
   - `PUT /api/v1/features/{key}`：**仅 ADMIN**（`Role.canManageFeatures()`，与用户管理/引擎准入同级）；
     写一条审计 `FEATURE_SWITCH_UPDATE`（objectType=`feature`，objectId=key，detail 记目标状态与是否覆盖）；
   - 未知 key → 404 `FEATURE_NOT_FOUND`；缺 `enabled` → 400 `VALIDATION_FAILED`。
4. **L4 装配不依赖启动开关**：`FlinkSqlL4Config` 启动时总是调用 `FlinkSqlL4Validator.fromEnvironment()`
   （只读环境变量；Flink/连接器 jar 在首次编译才加载）。否则进程以「关闭」启动、管理员随后在页面打开时，
   L4 会永远停在占位实现。是否允许调用仍由 `FlinkSqlGate` 在入口拦截。
5. **前端**：运维中心新增「功能开关」子页签（仅 ADMIN 显示、路由 `adminOnly`），
   每项同时显示「当前状态 / 配置默认 / 是否覆盖 / 最近修改人时间」；关闭前二次确认并说明不影响已运行作业；
   失败时重新拉取服务端状态，不在本地假装成功。Flink SQL 关闭提示改为指向该页面。

## ETL 作为第二个开关（2026-12-31 补记）

- `FeatureKey.ETL`（key=`etl`）追加在 `FLINK_SQL` 之后；`FeatureSwitchService.defaultEnabled(ETL)`
  读取现有 `EtlProperties.etlEnabled()`，不新增配置前缀、数据库迁移、接口或角色。
- `EtlGate.enabled()` 改读 `FeatureSwitchService.enabled(ETL)`；`l4Required()` 仍读 `EtlProperties`。
  `EtlL4Config` 不再按启动期 `dataark.etl.enabled` 提前返回 `L4Validator.unavailable()`，而是始终装配
  `CdcClasspathL4Validator.fromEnvironment()`；依赖缺失仍如实返回不可用，不伪造通过。
- 关闭语义：`/api/v1/etl/**` 与带 ETL 配置的新建/修改返回 `403 ETL_DISABLED`；**当前版本已启用 ETL
  的任务禁止修改**（即使请求体去掉 ETL），前端显示说明并禁用保存，防止静默剥离 ETL。已保存 ETL 任务
  仍可读、停止/取消、删除；不自动停作业，也不新增对提交/恢复/队列/补数/核对的闸门——它不是运行期 kill switch。
- 自动化证据：`FeatureSwitchApiTest`、`EtlFeatureSwitchConfigDefaultOnTest`、`EtlRuntimeSwitchApiTest`、
  `EtlL4ConfigTest`、`EtlDisabledApiTest` 与前端 `ops-features.spec.ts`、`task-etl-payload.spec.ts`；
  真实证据与边界记录在 `DEVELOPMENT-PROGRESS.md` 2026-12-31 条目。

## 后果与边界

- **已验证**：`FeatureSwitchApiTest`（默认关闭、打开立即生效、审计、改回默认删覆盖、OPERATOR 只读、
  未知 key 404、缺字段 400）、`FeatureSwitchConfigDefaultOnTest`（默认 true 时页面可关闭、恢复默认）、
  `FlinkSqlDisabledApiTest`（默认仍 403）、`SchemaMigratorTest`（V040 指纹 40/040）。
  全量后端 `mvn -o -B -f backend/pom.xml -pl dataark-server -am test` → dataark-server
  `Tests run: 877, Failures: 0, Errors: 0`（含 OpenAPI 契约测试）；命令与输出见
  DEVELOPMENT-PROGRESS 2026-12-30 记录。真实 Chromium（ego lite）+ 本地桩 API 验证前端：
  功能开关页打开后 `GET /api/v1/flink-sql/capabilities` 403→200、同步任务页出现 Flink SQL 页签、
  关闭二次确认后回到 403；浏览器用桩 API 只证明前端，后端语义由上述后端测试覆盖。
- **单实例前提（B37）**：开关每次读取库、不做进程内缓存，单实例下即时生效；多实例本就不支持。
- **未验证**：多个管理员并发切换的竞态（无版本号，last-write-wins）；生产 compose 镜像中的页面操作
  （本轮只在本地测试/假接口/本地后端验证）。
- 开关只控制「平台是否开放该能力」；不停止已运行作业，不清理任务/版本/运行记录。
