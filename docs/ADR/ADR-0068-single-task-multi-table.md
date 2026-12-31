# ADR-0068：单任务多表（Flink SQL 流式任务）独立立项

- 状态：已立项（2026-12-30）；立项规格已写入 [ETL-FLINK-SQL-MULTI-TABLE-SPEC](../ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)，**PoC 未开始、未进入实现**；范围待评审确认
- 日期：2026-12-30
- 相关：[ADR-0065 Flink SQL 流式任务](ADR-0065-flink-sql-streaming-task.md)、
  [ETL-FLINK-SQL-STREAMING-SPEC](../ETL-FLINK-SQL-STREAMING-SPEC.md)、
  [ADR-0062 每作业专属集群](ADR-0062-s1-per-job-jm.md)、
  [ADR-0063 作业级 checkpoint](ADR-0063-checkpoint-for-all-cdc-jobs.md)、
  [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md) 批次 E
- 影响面：**Flink SQL 流式任务通道**（`flink_sql_task` / `_version` / `_run`、目标声明、server-id 分配、
  `/api/v1/flink-sql/**` 与前端）；**不改** CDC pipeline 通道（`sync_task*` / YAML 生成 / 补数 / 核对）、
  批次 S 与现有 ETL 表达式引擎

## 背景

先澄清一个容易混淆的事实（以当前代码为准）：

- **现有 CDC pipeline 任务已经支持一个任务多张表**：`TaskSpec.tables` / `TableRoute` 是列表，
  `FlinkCdcYamlGenerator` 生成一个 Flink CDC pipeline 作业承载多条路由，前端 `TaskEditDialog.vue`
  也已支持勾选多张源表。**本立项不改造这条通道**。
- 真正按单表/单查询设计的是 **Flink SQL 流式任务**（ADR-0065 首期）：
  一个任务 = 一条受控 SELECT = 恰好两张源表 INNER JOIN → 一张目标表；
  `FlinkSqlTaskSpecDocument` 只有 `leftTable/rightTable/sinkTable` 与一对 `leftServerId/rightServerId`；
  目标表声明、运行记录、结构指纹与 UI 编辑表单也都按“单目标/单查询”建模。

业务现在提出：**用 1 个 Flink 作业同步 5 张表**，并希望在界面上把它们放进同一个任务。
现有 Flink SQL 任务模型不能直接承载：

1. 一个任务只有一条查询、一个目标表，放不下 5 张表；
2. 建 5 个任务会得到 5 个 Flink 作业、5 套专属集群资源与 5 条运行记录，与“1 个作业”的诉求不符，
   也会放大 S1 的元空间/提交次数与运维成本；
3. 当前 Flink SQL 首期只支持“双表 INNER JOIN”，连“单表直连”都不是合法输入，
   “5 张表各自同步”在现有方言下无法表达。

因此单独立项，不在 ADR-0065 首期规格上追加开关，也不混入批次 S、CDC/ETL 或“多表 JOIN”能力。

## 决策

### 1. 立项对象与边界

- 立项对象：**Flink SQL 流式任务的“单任务多表”**——一个任务包含 N 个**表同步单元**，
  一个不可变版本、**一个 Flink 作业**、一条运行记录。
- 首期每个单元允许两种模式：
  - **单表直连（新增）**：1 张源表 → 1 张目标表，受控投影 + 可选 WHERE，无 JOIN；
  - **双表 INNER JOIN（沿用 ADR-0065 首期语义）**：2 张源表 → 1 张目标表。
- 单元之间**互相独立**：不做跨单元 JOIN、聚合、窗口或数据依赖；每个单元只写自己的目标表。
- 首期 N 默认上限 **5**（可配置），正好覆盖“5 张表”的业务场景。
- 明确不做：CDC pipeline 多表改造（已支持）、3+ 表 JOIN、跨单元 JOIN、聚合/窗口、LEFT/RIGHT/FULL/CROSS JOIN、
  跨数据源/跨库、保存点、批式回填/核对、单元级独立启停/调度、自动建表/改列/TRUNCATE、共享集群、
  并行度 >1、UDF、软删除历史重建。

### 2. 执行形态：一个 Statement Set = 一个作业

- 平台生成一份脚本：共享 `SET` 运行配置 + 各单元 `CREATE TABLE` + **一个**
  `EXECUTE STATEMENT SET BEGIN INSERT ...; INSERT ...; END;`。
- 目标：提交后**只产生一个 Flink Job ID**；停止一次取消该作业并回收专属集群；运行记录仍只有一条。
- **未验证**：锁定版本（Flink 1.20.1 + CDC 3.7.0-1.20 + Doris connector）下，SQL Client 提交
  Statement Set、只产生一个 Job ID、checkpoint 恢复覆盖全部 sink、以及 5 个 sink 的 slot/连接数，
  均没有实测证据。**先做最小真实 PoC（3–5 张表）再排开发**；PoC 不通过则停止实施并重评方案，
  不得静默改用“多条 INSERT 分别提交多个作业”。

### 3. 任务模型与兼容

- 版本 `spec_json` 升为 v2，新增 `units[]`；每个单元保存模式、源表/目标表、用户 SQL、派生查询模型、
  目标结构指纹、server-id 区间、label 前缀与单元级预览。
- 旧 v1 版本（现有单查询任务）读取时视为“1 个 INNER_JOIN 单元”，**无需数据迁移**；
  新保存一律写 v2。
- 不改 `sync_task*`，不新增 `flink_sql_task*` 表列；目标声明表 `flink_sql_target_claim`
  已经是“目标 → 任务/版本”的集合模型（`reconcileForTask` 接受多目标 Map），首期**零 DDL**。
- 运行记录 `flink_sql_run` 仍按作业一行；首期只展示作业级状态与绑定版本的单元清单，
  不提供单元级状态/失败归因（任一单元失败即整个作业失败）。

### 4. 治理与资源

- **目标表独占**：任务一次性声明全部单元的目标表；任一目标被他人占用则**整体失败**，
  冲突信息指出目标表与占用任务；与 CDC/ETL/SQL 的跨通道独占继续走同一张声明表。
- **server-id**：现状是每任务固定 10 个号（左右各 5）、900 个槽位；5 单元任务至少需要
  25–50 个号，现有槽位不够。实施时必须改为按单元/源表动态分配并扩容，且继续与 CDC 自动分配空间
  及显式区间做重叠检查；PoC 记录 MySQL 连接数与 server-id 占用。
- 首期**所有单元共享同一对源/目标数据源**（与现有单查询任务一致，简化 server-id 与声明治理）；
  同一任务内源表不得重复、目标表不得重复。
- 沿用：专属集群（ADR-0062）、作业级 checkpoint（ADR-0063）、停止即取消、审计、凭据隔离、
  结构指纹启动前复核；并行度固定 1；不承诺跨表 exactly-once，不提供保存点。

### 5. 开关与发布

- 新增独立开关 `dataark.flink-sql.multi-table.enabled`，默认 `false`；关闭时旧单查询任务/接口行为不变，
  多单元或单表直连请求被拒绝并返回可识别错误码。
- 与 `dataark.flink-sql.enabled` 同时为 `true` 才开放新能力；生产发布按现有门禁另行审批。

### 6. 交付顺序

1. 最小真实 PoC（3–5 人日）：Statement Set 一作业多 sink、5 张表、增量、checkpoint 恢复、资源/连接记录；
2. 规格评审确认范围（见文末待确认项）；
3. 再按“引擎模型 → 服务端/API → 前端 → 真机验收”实施。

## 备选方案与否决

| 方案 | 结论 | 理由 |
|---|---|---|
| 让用户建 5 个任务 | 否决 | 不满足“1 个 Flink 作业”，且 5 套专属集群/运行记录放大资源与运维成本 |
| 复用现有 CDC pipeline 多路由 | 不是本项目 | CDC 通道已支持多表；若实际诉求是 CDC 多表则无需立项，需先确认通道 |
| 在一个 SELECT 里写 UNION/多条 INSERT 文本 | 否决 | 用户 SQL 只允许受控 SELECT，DDL/INSERT 外壳必须由平台生成 |
| 5 个任务拼成一个作业提交 | 否决 | 绕过版本、目标独占与运行记录，失败恢复语义不清 |
| 只扩 UI 不改模型 | 否决 | 运行/声明/server-id/校验仍是单目标，会静默漏表或互相覆盖 |

## 待确认（开工前必须回答）

1. 目标通道是否确为 **Flink SQL 流式任务**（现有 CDC pipeline 任务已支持一个作业多表）；
2. 首期是否必须包含**单表直连**单元（否则“5 张表各自同步”无法在现有双表 JOIN 方言中表达）；
3. 是否接受首期限制：同一对源/目标数据源、单元间源表不重复、单元数默认上限 5；
4. 是否同意先做 PoC、PoC 通过后再锁定开发排期。
