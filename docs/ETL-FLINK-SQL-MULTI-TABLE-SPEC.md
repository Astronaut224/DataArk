# ETL Flink SQL 流式任务“单任务多表”立项规格

- 日期：2026-12-30
- 状态：**立项规格（待评审确认）**；PoC 未开始、未进入实现；生产开关仍默认关闭
- 依据：[ADR-0068](ADR/ADR-0068-single-task-multi-table.md)（独立立项）、
  [ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)（Flink SQL 流式任务首期）、
  [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)（首期语义）、
  [ADR-0062](ADR/ADR-0062-s1-per-job-jm.md)（每作业专属集群）、
  [ADR-0063](ADR/ADR-0063-checkpoint-for-all-cdc-jobs.md)（作业级 checkpoint）
- 定位：**Flink SQL 流式任务通道的扩展**（单任务 → N 个表同步单元 → 1 个 Flink 作业），
  不是 CDC pipeline 多表改造（现有 `TaskSpec.tables` / YAML 通道已支持），
  不是批次 S 的扩展，也不是“多表 JOIN”立项
- 首期范围：**同一对 MySQL/Doris 数据源下，N 个互相独立的表同步单元（单表直连或双表 INNER JOIN），
  一个不可变版本、一个 Flink 作业（Statement Set）、一条运行记录**；N 默认上限 5（可配置）

---

## Problem Statement

现有 Flink SQL 流式任务（ADR-0065 首期）按“单查询”建模：

- 任务版本只有 `leftTable / rightTable / sinkTable` 与一对 server-id（见
  `FlinkSqlTaskSpecDocument`）；
- 查询模型 `FlinkSqlQuery` 固定为两张源表 + JOIN 条件 + 投影 + WHERE；
- 目标表声明一次只登记一个目标（`FlinkSqlTaskService` 调 `reconcileForTask` 时只传单目标）；
- 编辑器 `FlinkSqlTaskEditorDialog.vue` 只能编辑一条 SQL、一个目标表；
- 运行记录 `flink_sql_run` 按一个作业一行，UI 也只展示单查询。

业务需要**用 1 个 Flink 作业同步 5 张表**，并希望在界面上把它们放进同一个任务。现有模型有三处直接障碍：

1. **装不下**：一个任务一条查询、一个目标表，不能表达 5 张表；
2. **拆成 5 个任务不符合诉求**：会得到 5 个 Flink 作业、5 套专属集群资源与 5 条运行记录，
   与“1 个作业”不一致，也放大 S1 的元空间/提交次数与运维成本；
3. **方言不支持单表直连**：首期只接受“双表 INNER JOIN”，而“5 张表各自同步”通常是一张源表到一张目标表，
   现有方言无法表达。

同时必须澄清：**现有 CDC pipeline 任务已经支持一个任务多张表、一个 Flink CDC YAML 作业多条路由**
（`TaskSpec.tables`、`TableRoute`、`FlinkCdcYamlGenerator`、`TaskEditDialog.vue` 均为多表）。
如果业务实际要的是 CDC 通道的多表同步，则不需要本项目；本立项针对的是 **Flink SQL 流式任务通道**。

---

## Solution

把 Flink SQL 流式任务从“单查询”扩展为“**任务 → N 个表同步单元 → 1 个 Flink 作业**”：

1. **任务层**：名称、描述、一对源/目标数据源；下面维护一个“表同步单元”列表（可增删、复制）。
2. **单元层**：每个单元是独立的一条受控查询，两种模式二选一：
   - `SINGLE_TABLE`：1 张源表 → 1 张目标表，受控投影 + 可选 WHERE，无 JOIN；
   - `INNER_JOIN`：2 张源表 INNER JOIN → 1 张目标表，语义完全沿用 ADR-0065 首期。
   每个单元有自己的目标表、SQL、查询模型、结构指纹、server-id 区间与 sink label 前缀。
3. **版本层**：一次保存生成一个不可变版本，`spec_json` 为 v2，包含全部单元的完整快照；
   旧 v1 版本读取时视为 1 个 `INNER_JOIN` 单元，无需数据迁移。
4. **执行层**：平台生成一份脚本——共享 `SET` 配置 + 各单元 `CREATE TABLE` +
   一个 `EXECUTE STATEMENT SET BEGIN INSERT ...; INSERT ...; END;`——提交为一个 Flink 作业；
   运行记录仍为一条，状态为作业级。
5. **治理层**：任务一次性声明全部单元的目标表（任一冲突整体失败）；server-id 按单元批量分配并扩容；
   沿用专属集群、checkpoint、停止即取消、审计、凭据隔离；并行度固定 1。
6. **开关**：新增 `dataark.flink-sql.multi-table.enabled`（默认 `false`）；关闭时旧任务/接口行为不变，
   多单元与单表直连请求被拒绝。

**技术可行性尚未验证**：Statement Set 在锁定版本（Flink 1.20.1 + CDC 3.7.0-1.20 + Doris connector）下
是否只产生一个 Job ID、checkpoint 恢复是否覆盖全部 sink、5 个 sink 的 slot/连接数是否可接受，
均须先做最小真实 PoC。PoC 不通过不得进入实现，也不得静默改成“多条 INSERT 分别提交多个作业”。

---

## User Stories

1. 作为数据开发，我想在一个 Flink SQL 任务里添加多张表的同步配置，这样 5 张表可以放在同一个任务里管理。
2. 作为数据开发，我想让一个任务只对应一个 Flink 作业，这样不会因为拆成 5 个任务而占用 5 套集群资源。
3. 作为数据开发，我想为每张表单独选择目标表、写自己的 SELECT，这样各表互不影响。
4. 作为数据开发，我想让每个单元支持“单表直连”，这样把一张 MySQL 表同步到一张 Doris 表时不需要硬写 JOIN。
5. 作为数据开发，我想让每个单元也支持现有的双表 INNER JOIN，这样已有的关联查询能力不会在“多表任务”里丢失。
6. 作为数据开发，我想让单元之间互相独立（不做跨单元 JOIN/聚合/窗口），这样语义清晰、失败边界清楚。
7. 作为数据开发，我想在任务层只选一次源/目标数据源，单元里只选表，这样不会配出跨数据源的混合任务。
8. 作为数据开发，我想让同一任务内源表、目标表不能重复，这样不会出现两个单元抢同一张表或重复读 binlog。
9. 作为数据开发，我想让单元数有明确上限（默认 5，可配置），超限时在保存前被拒绝并说明当前上限。
10. 作为数据开发，我想在保存前逐个单元校验（静态 + L4 离线编译），并看到每个单元的四态结论，这样能定位是哪张表没通过。
11. 作为数据开发，我想让平台对“整份脚本”再做一次 Statement Set 离线编译，这样单条能过但组合后冲突的问题不会留到启动时才暴露。
12. 作为数据开发，我想在保存前预览整份生成脚本（各单元 DDL + 多个 INSERT），凭据被掩码，这样我知道平台会执行什么。
13. 作为数据开发，我想让每次保存生成新版本，运行中的作业继续用绑定版本，这样改配置不影响正在跑的任务。
14. 作为数据开发，我想在旧任务上继续按原来的单查询方式编辑，打开旧版本时自动视为一个单元，这样升级无感知。
15. 作为数据开发，我想在任务列表看到“N 个表同步单元 / N 张表”，在详情里看到每个单元的源表→目标表与 SQL 预览，这样能快速核对。
16. 作为数据开发，我想在运行页看到作业级状态与本次绑定的单元清单，这样知道这个作业包含哪些表。
17. 作为数据开发，我想让启动前检查所有单元的结构指纹、目标声明与 server-id，任一不满足就拒绝并指出具体单元，这样不会跑到一半才发现。
18. 作为数据开发，我想能一次停止整个作业并确认专属集群已回收、临时 SQL 文件已删除，这样资源不会泄漏。
19. 作为数据开发，我想让任一单元失败时作业整体失败并按 checkpoint 恢复（重启整个作业），这样不会出现“部分表继续、部分表停”的静默状态。
20. 作为安全/数据负责人，我想让任务独占全部目标表，任一目标被其他任务占用就整体拒绝并指出冲突目标与占用任务，这样不会互相覆盖或误删。
21. 作为安全/数据负责人，我想让多单元任务的 server-id 与现有 CDC/ETL/SQL 任务都不重叠，并在空间不足时明确拒绝，这样多个 CDC 源不会互相干扰。
22. 作为安全负责人，我想让每个单元的 sink label 前缀互不相同且确定，这样多个 sink 的写入 label 不会冲突。
23. 作为安全负责人，我想让数据源口令只在校验/提交时按需解密，不进入版本 JSON、API 响应、UI、审计或日志，这样凭据边界与现有通道一致。
24. 作为平台管理员，我想让多表能力有独立开关且默认关闭，关闭时旧任务与旧接口完全不受影响，这样生产默认安全。
25. 作为运维，我想在 5 个单元的真实作业上拿到 slot、内存、MySQL 连接数、server-id 占用与 checkpoint 恢复证据，这样再决定容量与发布口径。
26. 作为发布负责人，我想在 PoC、全量回归与真实 5 表 E2E 全部通过前不打开开关，这样不会把未验证能力发布出去。
27. 作为规划者，我想在规格中明确首期不含跨单元 JOIN、3+ 表 JOIN、聚合/窗口、保存点、批式回填/核对、单元级独立启停，这样后续能力不会被误当成本期附赠。

---

## Implementation Decisions

### D1. 首期范围与单元语义

- 一个任务包含 `1..N` 个表同步单元；`N` 默认上限 5，由
  `dataark.flink-sql.multi-table.max-units`（建议名）配置；`N = 1` 且 `INNER_JOIN` 时行为与现有单查询任务等价。
- 单元模式：
  - `SINGLE_TABLE`：`SELECT <受控投影> FROM <源表> [AS 别名] [WHERE <受控表达式>]`；
    输出列按名称覆盖目标表全部列；目标表 Unique Key 列必须来自源表主键（只允许列别名）；
  - `INNER_JOIN`：完全沿用 [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md) 的
    两表 INNER JOIN、ON 等值条件、右表键约束、目标键来源与 WHERE 规则。
- 单元之间不共享查询、状态或数据；不做跨单元 JOIN/聚合/窗口。
- 首期限制：
  - 所有单元使用**同一个源数据源与同一个目标数据源**（源/目标数据库取自数据源配置，不跨库）；
  - 同一任务内源表（按数据源 + 表名）不得重复；目标表不得重复；
  - 并行度固定 1；不提供单元级并行度。
- 单表直连的表达式能力、类型与函数白名单沿用现有 Flink SQL 能力清单；
  不因为“单表”放宽成任意 SQL，仍只接受受控 SELECT，DDL/INSERT 外壳由平台生成。

### D2. 任务/版本模型（v2）与兼容

- 现有 `flink_sql_task` 表头不变；`flink_sql_task_version.spec_json` 升为 v2，至少包含：
  - `specVersion`（2）、`rulesVersion`；
  - `sourceDatasourceId`、`sinkDatasourceId`、源/目标数据库；
  - `units[]`：`unitKey`、`mode`、`leftTable`、`rightTable`（仅 JOIN）、`sinkTable`、`sqlText`、
    派生 `queryModel`、`leftServerId`/`rightServerId`（按需）、`labelPrefix`、单元级脱敏 `previewSql`、
    源/目标结构指纹；
  - 任务级脱敏 `previewSql`（整份脚本）与单元数。
- 版本只增不改；运行绑定版本，不随新保存变化。
- **旧 v1 兼容**：读取 v1 文档时映射为 1 个 `INNER_JOIN` 单元；旧 API 请求体（不含 `units`、
  含 `leftTable/rightTable/sinkTable/sqlText`）按同一规则映射为单单元请求；旧任务无需重新保存。
- **首期零 DDL**：任务/版本/运行表结构不变；目标声明表已是多行/任务，`reconcileForTask` 已接受目标集合；
  若实施中发现必须新增表列，按仓库迁移纪律单独评审并补迁移指纹测试，不静默加列。

### D3. SQL 生成与执行（待 PoC）

- 一份脚本 = 共享 `SET`（checkpoint 等运行时配置，沿用现有 `FlinkSqlRuntimeSettings`）
  + 每个单元唯一的源/目标 `CREATE TABLE`（Flink 逻辑表名按单元序号隔离，避免重名）
  + 一个 `EXECUTE STATEMENT SET BEGIN ... END;`，其中每个单元一条 `INSERT INTO <sink_i> SELECT ...`。
- 每个源表使用独立 server-id；每个 sink 使用独立、确定性的 `sink.label-prefix`；
  作业名、任务版本与单元序号的组合必须稳定可复现。
- 预览、L4 与提交必须消费**同一份语义计划**（沿用 `FlinkSqlExecutionPlan` 的“同一构造入口”思路），
  只在适配器边缘替换凭据/运行期标识；预览与 L4 一律掩码。
- 提交仍走已验证的 Flink SQL Client 路径（`sql-client.sh embedded -f`），除非 PoC 证明必须更换；
  若更换提交方式，需新 ADR/评审。
- **PoC 必须证明**：一个 Statement Set 只产生一个 Job ID；SQL Client 输出能被现有运行器正确解析；
  5 个 sink 的快照/增量正确；停止回收与 checkpoint 恢复覆盖全部单元；记录 slot/内存/MySQL 连接数。

### D4. 校验

- 每个单元独立执行现有静态校验 + L4 离线编译，返回四态
  `PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED`（不得折叠）。
- 另加**整份脚本的 Statement Set L4 编译**：任一单元失败、表名/别名冲突或 Statement Set 不被支持时，
  整任务不得保存/启动；L4 不可用同样视为未通过。
- 跨单元校验：源表重复、目标表重复、单元数超限、数据源不一致、目标声明冲突、server-id 冲突，
  在保存前给出明确错误码与可执行建议；服务端重新解析/校验，不信任客户端传来的派生字段或结论。
- 错误码沿用现有 Flink SQL 错误码体系并新增可识别码（如多表开关关闭、单元数超限、重复源/目标、
  组合编译失败）；`docs/API.md` 与 OpenAPI 同步维护。

### D5. 目标表独占

- 保存/更新时由任务一次性声明全部单元目标（目标身份 = 数据源 + 库 + 表），
  **任一新目标冲突则整体失败**，不产生部分版本或部分声明。
- 复用 `FlinkSqlTargetClaimService.reconcileForTask(taskId, Map<target, version>)` 的集合语义；
  任务服务从“传单目标”改为“传全部单元目标”。
- 与 CDC/ETL/SQL 的跨通道独占继续通过同一张声明表与现有历史多写入者占位行机制；
  启动前仍逐目标复核，缺失补建、属于他人则拒绝。
- 删除任务、版本切换、运行终态释放逻辑必须覆盖 N 个目标；冲突信息指出目标与占用任务。

### D6. server-id 分配

- 现状（已读代码）：`FlinkSqlServerIdAllocator` 从 15400 起、每任务固定 10 个号、900 个槽位；
  每侧区间宽度 5；同时检查 CDC/ETL/SQL 与其它 Flink SQL 任务显式占用的区间。
- 多单元需要按单元/源表分配多个区间；5 个单表单元至少 25 个号，现有“每任务 10 个号”不适用。
  实施时改为**批量分配/复核**，并扩容可用空间；分配与保存/版本切换要么全成功要么全不落库。
- 继续保证与 CDC 自动分配空间（5400–15394）及任意显式区间不重叠；空间耗尽时 409 并给出清理/扩容指引。
- PoC/真机验收记录：5 单元任务的 server-id 占用、MySQL 连接数与 binlog 读取情况。

### D7. 运行、停止与恢复

- 一次提交 = 一条 `flink_sql_run` = 一个 Job ID；状态沿用现有
  `SUBMITTING / RUNNING / STOPPING / STOPPED / CANCELED / FAILED / FINISHED` 与 Flink 原始状态。
- 启动前检查：功能开关、引擎/连接器、专属集群、全部单元结构指纹、全部目标声明、server-id；
  任一不满足即拒绝并指出单元。
- 运行页展示作业级状态 + 绑定版本的单元清单（序号、模式、源表、目标表）；首期**不提供单元级状态/失败归因**。
- 任一单元失败 = 作业失败；checkpoint 恢复重启整个作业（全部单元）。首期不提供保存点/从保存点恢复，
  不承诺跨表 exactly-once；Doris 写入的幂等语义沿用现有通道。
- 停止 = 取消整个作业；专属集群回收、临时 SQL 文件删除与现有流程一致。
- 同一任务同时只有一个活跃运行；重复启动 409。

### D8. 开关与权限

- 新增 `dataark.flink-sql.multi-table.enabled`，默认 `false`；仅当
  `dataark.flink-sql.enabled` 也为 `true` 时可用。
- 关闭时：旧单查询任务的列表/编辑/校验/启动行为不变；包含 `units[]` 且单元数 >1 或
  `SINGLE_TABLE` 的请求被拒绝（可识别错误码）；前端不出现多单元入口。
- 打开时：旧任务仍按单单元兼容方式工作；新建任务可选择多单元与单表直连。
- 鉴权/审计沿用现有角色与操作记录；不新增角色模型。

### D9. API 与 OpenAPI

- 任务创建/更新/校验请求支持 v2：
  `{name, description, sourceDatasourceId, sinkDatasourceId, units:[{mode, leftTable, rightTable?, sinkTable, sqlText}]}`；
  同时保留旧单查询请求体兼容。
- 响应包含 `specVersion`、`units[]`（含每个单元的脱敏预览与校验状态）与任务级脱敏预览；
  单单元任务可保留旧字段以兼容现有客户端。
- 校验接口返回**逐单元四态结果 + 整份脚本组合编译结果 + 整体结论**；整体未通过不得保存/启动。
- 运行接口路径与状态语义不变；运行视图增加单元清单（来自绑定版本）。
- `docs/API.md`、`docs/openapi/dataark-api-v1.yaml` 同源更新，`OpenApiContractTest` 通过。

### D10. 前端

- 任务编辑器：任务层选源/目标数据源；单元列表支持新增、删除、复制、排序（排序只影响展示与稳定命名）；
  每个单元复用现有 SQL 工作台（表选择、SQL 编辑、校验、预览），增加 `SINGLE_TABLE / INNER_JOIN` 模式切换。
- 保存前要求所有单元校验通过；单单元校验与“校验全部”都要有明确状态；失败时定位到具体单元。
- 任务列表显示单元数（如“5 张表”）；详情展示单元清单与脱敏 SQL 预览；运行页展示作业状态与单元清单。
- 遵循 [UI-GUIDELINES](UI-GUIDELINES.md)：不新增顶部导航项、不写死十六进制颜色、复用组件皮肤；
  真实浏览器 1280 宽度无横向溢出、深色模式正常、弹窗不超视口。

### D11. 审计与凭据

- 创建、修改、校验、启动、停止写现有审计；审计包含任务、版本、单元数、目标表清单与运行 ID，
  不包含口令或完整连接串。
- 口令只在提交/校验需要时解密；版本 JSON、API 响应、UI、日志、审计均不含口令；
  含口令的临时 SQL 文件权限仅属主可读写并在提交后删除。

### D12. 文档与发布

- 同步更新：`docs/API.md`、OpenAPI、`docs/RUNBOOK.md`、`docs/DEVELOPMENT-PROGRESS.md`、
  `docs/ETL-NEXT-PLAN.md`、本规格与 ADR-0068；如新增 UI 模式，补 `docs/UI-GUIDELINES.md`。
- 发布前必须有真实 5 表 E2E 证据与旧单表任务回归；生产开关默认关闭，打开需单独审批。

---

## Acceptance

### A. PoC（先做）

在隔离的锁定版本栈（Flink 1.20.1 + CDC 3.7.0-1.20 + Doris connector，MySQL/Doris 合成数据）上：

1. 生成并提交含 3–5 个单元的 Statement Set（至少包含单表直连单元，最好再含 1 个双表 JOIN 单元）；
2. **只有一个 Flink Job ID**；SQL Client 输出可被运行器解析；
3. 每个目标表快照与增量 INSERT/UPDATE/DELETE 正确；
4. 停止后专属集群回收、无残留进程；
5. 一次 TM 丢失后从 checkpoint 恢复并继续追平（覆盖全部 sink）；
6. 记录 slot、内存、MySQL 连接数、server-id 占用与 sink label 前缀；
7. 任一项失败：停止实施、记录证据、重评方案。

### B. 实现后

1. **引擎**：v2 spec 序列化/反序列化、v1 兼容、单表直连解析/校验/渲染、多单元 Statement Set 生成、
   组合 L4 编译、单元级表名/label 唯一性、旧单查询 YAML/SQL 逐字节或语义不变（按现有金样口径）。
2. **服务端**：创建/更新/删除 N 单元任务、不可变版本、旧请求兼容、开关拒绝、逐单元校验与整体结论、
   目标声明集合的原子性、server-id 批量分配/冲突/耗尽、启动前复核、OpenAPI 契约、完整 Spring 上下文启动。
3. **前端**：多单元编辑/校验/保存/详情/运行页展示、开关关闭时不出现入口、组件测试、typecheck/build。
4. **真机 E2E**：至少 5 个单元（含单表直连）在一个任务中启动，只产生一个 Job ID；逐目标表核对
   快照与增量增删改；停止/回收；TM 丢失后 checkpoint 恢复；目标冲突 409；server-id 冲突；
   凭据不落库/不打印；旧单表 Flink SQL 任务回归通过。
5. **回归**：后端全量、前端 typecheck/test/build、Spring 构造器门禁、UI 门禁、OpenAPI 契约；
   旧 CDC/ETL/批次 S 行为不变。
6. **文档**：API/OpenAPI/RUNBOOK/进度/计划与本规格同步；证据文件落 `docs/evidence/` 并登记。

> 以上为验收口径；未取得真实输出的项一律写“未验证”，不得写成通过。

---

## Out of Scope

- CDC pipeline 多表改造（现有 `TaskSpec.tables` / YAML 多路由已支持，不在本项目）；
- 跨单元 JOIN、3+ 表 JOIN、LEFT/RIGHT/FULL/CROSS JOIN、聚合/窗口、子查询/CTE/UNION/DISTINCT/ORDER BY/LIMIT；
- 跨数据源/跨库的多表任务；同一任务内源表共享/去重优化；
- 单元级独立启停、调度、重试、状态/失败归因、指标看板；
- 保存点/从保存点恢复、切换双跑、并行度 >1、共享集群/排队、HA/多 JM；
- 批式回填、核对、差异修复、重算/重刷历史；
- 自动建表/改列/加列/改键/TRUNCATE、结构演进；
- UDF、任意 SQL、DML/DDL 用户输入、定时任务、模板/批量导入导出；
- 吞吐/延迟/长稳/规模上限/exactly-once 承诺；
- 生产发布与审批流程本身（另行按发布门禁执行）。

---

## 里程碑与估算

| 阶段 | 内容 | 估算（人日） | 出口 |
|---|---|---|---|
| M0 PoC | Statement Set 一作业多 sink、5 表、增量、checkpoint 恢复、资源/连接记录 | 3–5 | 上述 A 全过；否则停止 |
| M1 引擎 | v2 模型、单表直连、多单元渲染、组合 L4、兼容 | 4–6 | 引擎测试 + L4 证据 |
| M2 服务端 | 保存/版本/声明/server-id/API/开关/OpenAPI | 4–6 | 服务端测试 + 契约 + 上下文启动 |
| M3 前端 | 多单元编辑器/列表/详情/运行页 | 3–5 | typecheck/test/build/UI 门禁 |
| M4 验收 | 单元/集成/5 表真机 E2E/旧任务回归/文档 | 4–6 | 上述 B 全过 |

合计 **18–28 人日**（含 PoC；PoC 通过后再锁定）。未通过 PoC 前不排开发、不写“已验证”。

---

## 待确认（开工前）

1. 目标通道是否确为 **Flink SQL 流式任务**（CDC pipeline 任务已支持一个作业多表）；
2. 首期是否包含**单表直连**单元（否则 5 张独立表无法用现有双表 JOIN 表达）；
3. 是否接受首期限制：同一对源/目标数据源、同任务源表/目标表不重复、单元数默认上限 5；
4. 是否同意先做 PoC，PoC 通过后再锁定排期与实施。

---

## 相关文档

- [ADR-0068 单任务多表独立立项](ADR/ADR-0068-single-task-multi-table.md)
- [ADR-0065 Flink SQL 流式任务](ADR/ADR-0065-flink-sql-streaming-task.md)
- [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)（首期单查询规格与语义）
- [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md) 批次 E
- [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md)（立项记录与后续进度）
- [API](API.md) / [OpenAPI](openapi/dataark-api-v1.yaml)（实施时同步）
