# ETL Flink SQL 流式任务（路线 3 / 原 P6）首期规格

- 日期：2026-12-29
- Issue：[#11](https://github.com/Astronaut224/DataArk/issues/11)（open；标签 `ready-for-agent`）
- 实施进展：**R3-T01 校验工作台（[#12](https://github.com/Astronaut224/DataArk/issues/12)）、R3-T02 可保存任务/不可变版本（[#13](https://github.com/Astronaut224/DataArk/issues/13)）、R3-T03 最小运行闭环（[#14](https://github.com/Astronaut224/DataArk/issues/14)）、R3-T04 运行可靠性与治理（[#15](https://github.com/Astronaut224/DataArk/issues/15)）、R3-T05 表达式与 WHERE（[#16](https://github.com/Astronaut224/DataArk/issues/16)）与 R3-T06 生产门禁与全量验收（[#17](https://github.com/Astronaut224/DataArk/issues/17)）均已完成**；证据见 [T06 真机验收](evidence/T06-flink-sql-acceptance-2026-12-29.md)
- 状态：**正式规格（首期切片）**（需求与实现决策已定稿；首期实现与发布前验收已完成；生产开关仍默认 `false`，未执行生产发布/rollout）
- 范围：**首期 = 同一个 MySQL 数据源的两张表 INNER JOIN → 人工预建的 Doris UNIQUE KEY 表**；聚合 / 窗口 / LEFT JOIN / 多表 / 跨数据源 / 批式回填 / 核对不在本规格
- 定位：**独立的新任务类型与执行通道**（`mysql-cdc` 源 + Flink SQL → Doris），不是批次 S 的扩展，也不是现有 CDC pipeline / YAML 通道的扩展
- 依据：[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)（独立立项、首期 PoC 实测）、[ETL-PLAN](ETL-PLAN.md) §6.9 / §7.1（P6 预研）、[ETL-NEXT-PLAN](ETL-NEXT-PLAN.md) 批次 E、[ADR-0062](ADR/ADR-0062-s1-per-job-jm.md)、[ADR-0063](ADR/ADR-0063-checkpoint-for-all-cdc-jobs.md)
- 关联但不共享实现：[ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md)（批次 S：单表受限 SQL → 现有 AST，独立于本规格）

---

## Problem Statement

路线 3（原 P6）要解决的是真正的 Streaming ETL：`mysql-cdc` 读取 MySQL，经 Flink SQL 做 JOIN / 聚合 / 窗口后写入 Doris。它不是“在现有单表 ETL 上多写一个 SQL 输入框”能解决的问题：

- 批次 S 的输入是**单表** SQL，编译回现有 AST 后仍走 CDC pipeline、MySQL 补数与核对；它从设计上拒绝 JOIN、聚合、多表、窗口、子查询。
- 现有 CDC 任务以 Flink CDC YAML pipeline 为执行载体，`TaskSpec` / `TaskSpecDocument` 只承载表映射、列映射与受限 transform；SQL 任务需要另一套执行通道、任务模型、版本/状态模型与校验体系。
- 官方 Streaming ETL 教程证明了 Flink SQL 的 JOIN 能力形态（Flink 1.20.5 + CDC 3.7.0，MySQL/Postgres CDC → Elasticsearch），但它没有覆盖 DataArk 需要的 Doris sink、平台生成 DDL、提交前编译校验、专属集群、凭据隔离与运行治理。

按仓库铁律，教程只能作为假设来源；首期切片已由 ADR-0065 的最小真实 PoC 用合成数据验证（Flink 1.20.1 + CDC 3.7.0-1.20 + MySQL 8.0.46 + Doris 3.1.4-rc02）：双表 INNER JOIN 快照、增量 INSERT/UPDATE/DELETE、维表更新传播、JOIN 键变更、一次 TM 丢失后的 checkpoint 恢复。**该证据仅覆盖 PoC 范围**；正文中标为“待实施阶段验证”的项在取得真实证据前不得写成已验证。

本规格把这个已验证切片收敛为一个可开发、可验收、可回滚的正式产品切片，同时明确不把整条路线 3 的后续能力（聚合、窗口、LEFT JOIN、批式回填、核对等）夹带进来。

---

## Solution

在任务中心新增独立的**“Flink SQL 流式任务”**类型。数据开发选择：

- 一个 MySQL 数据源，以及该数据源下的**两张源表**；
- 一个 Doris 数据源，以及该数据源下**已人工预建**的 UNIQUE KEY 目标表；
- 一段**受控 SELECT**：双表 INNER JOIN（等值连接）+ 投影（列 / 首期支持的表达式 / 别名）+ 可选 WHERE。

平台做三件事：

1. **解析与校验**：按首期受限语法解析 SQL，结合 MySQL 表结构（列、类型、主键、唯一键）与 Doris 目标表结构（列、类型、UNIQUE KEY 模型）做静态校验；再用锁定版本的 Flink/连接器做离线编译校验（L4）。校验四态：`PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED`；未通过或不可用不得保存/启动。
2. **生成与控制**：源表、目标表的 Flink 逻辑表 DDL（`mysql-cdc` / `doris` connector）和 `INSERT INTO` 外壳由平台按元数据生成，**用户只写受控 SELECT**；物理 Doris 表必须预建，平台永不自动建表/改列/TRUNCATE。生成 SQL 的预览对凭据做掩码，真实口令只在提交时注入。
3. **执行与治理**：任务只投递到**按运行申请的专属 Flink 集群**（沿用 ADR-0062 的专属集群能力，不占共享集群、不排队）；通过 **Flink SQL Client**（沿用 PoC 已验证路径）提交；独立保存任务版本与运行记录，沿用现有数据源、鉴权、审计与引擎设置；首期并行度固定 1、目标表独占、停止即取消（不提供保存点/从保存点恢复）。

首期只交付这一条切片；S、现有 CDC/ETL/补数/核对/编排完全不变。

---

## User Stories

1. 作为数据开发，我想在任务中心看到独立的“Flink SQL 流式任务”入口/页签，这样能与现有 CDC 同步任务区分开，不改我的既有习惯。
2. 作为数据开发，我想新建一个 Flink SQL 流式任务并填写名称、描述，这样我能管理多个不同的流式关联任务。
3. 作为数据开发，我想为一个 SQL 流式任务选择一个 MySQL 数据源及该源下的两张表，这样首期就能用同一数据源内的表做双表关联。
4. 作为数据开发，我想让平台明确拒绝跨数据源、第三张表或其它源类型，这样我不会先保存一个首期根本跑不了的任务。
5. 作为数据开发，我想选择一个 Doris 数据源和一张已存在的 UNIQUE KEY 表作为目标，并看到“表不会自动创建”的提示，这样存量保护与预期清楚。
6. 作为数据开发，我想让目标表只能被这一个 Flink SQL 任务写（与其它 CDC/ETL/SQL 任务冲突时拒绝并指出冲突任务），这样不会被别的任务覆盖或误删行。
7. 作为数据开发，我想用一条 SELECT 写明两张源表的别名、INNER JOIN 与 ON 等值条件，这样表达式没有歧义。
8. 作为数据开发，我想让 ON 只接受两张表之间的等值条件（多个条件用 AND 连接），并拒绝 OR、函数、常量、非等值或跨表混用以外的东西，这样我能预期连接语义。
9. 作为数据开发，我想让右表的 ON 列集合包含右表的主键或唯一键，并让我知道此限制，这样 JOIN 不会把左表一行展开成多行写同一个目标键。
10. 作为安全/数据负责人，我想让目标表的 Unique Key 列必须一一来自左表主键（只允许列别名），这样目标键唯一、失败重放不会产生多行互相覆盖。
11. 作为数据开发，我想在 SELECT 列表中写列、列别名和首期支持的表达式，并按目标表列名匹配输出，这样宽表列可预期。
12. 作为数据开发，我想让 SELECT 输出按名称覆盖目标表的全部列（顺序可不同，平台按目标表顺序落列），缺列、多列、重名、类型不兼容都明确报错，这样不会写坏目标表。
13. 作为数据开发，我想让目标表列必须被完整覆盖、不能只写部分列，这样不会出现未选列被覆盖成默认值/NULL 的静默风险。
14. 作为数据开发，我想在 JOIN 结果上加可选的 WHERE，这样能只保留需要的行。
15. 作为数据开发，我想让 WHERE 只能引用两张源表的列（通过别名限定）、只能使用首期能力清单里的表达式，这样过滤规则可被静态验证。
16. 作为数据开发，我想让 LEFT/RIGHT/FULL/CROSS JOIN、第三张表、子查询、CTE、UNION、DISTINCT、ORDER BY、LIMIT/OFFSET、GROUP BY/HAVING、聚合、窗口函数、`*` 与 `t.*`、UDF、DML/DDL、注释与多语句被明确拒绝并给出原因，这样我不会保存一个“看似能跑、实际不支持”的 SQL。
17. 作为数据开发，我想在 UI 看到首期能力清单（类型、函数、运算符、禁止项、长度限制）由服务端提供，而不是我猜，这样我知道能写什么。
18. 作为数据开发，我想在保存前执行校验（静态 + L4 离线编译），看到 `PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED` 四态，这样“未验证”不会被显示成“通过”。
19. 作为数据开发，我想校验问题带稳定问题码、字段/位置、面向用户的原因和可执行建议，并在一次校验中看到全部可发现的问题，这样我能一次修完。
20. 作为数据开发，我想在 L4 引擎/类路径不可用时看到“未验证”，并且保存与启动都被拒绝，这样不会把未编译的 SQL 存成可用版本。
21. 作为数据开发，我想在保存前预览平台生成的 Flink SQL（`CREATE TABLE` × 3 + `INSERT INTO ... SELECT ...`），口令等凭据被掩码，这样我知道平台会执行什么。
22. 作为安全负责人，我想让用户只能写受控 SELECT，源表/目标表的 DDL 与 INSERT 外壳完全由平台生成且不可编辑，这样不存在用户提交任意 DDL/DML 的入口。
23. 作为安全负责人，我想让保存时由服务端重新解析/校验并派生查询模型，不信任客户端传来的派生字段或校验结论，这样绕过前端无法生效。
24. 作为数据开发，我想让 SQL 文本有明确长度上限（8000 字符）、单语句与标识符规则，超限/非法时给出具体提示。
25. 作为数据开发，我想让每次保存生成新的不可变版本，历史版本可查看（SQL、源表、目标表、校验结论），运行中的作业继续使用其绑定版本，这样改动不影响正在运行的任务。
26. 作为数据开发，我想在打开历史版本时原样看到保存时的 SQL；若源/目标表结构已改变，启动前被拦截并提示保存新版本，这样不会静默算错。
27. 作为数据开发，我想在任务详情看到任务类型、源/目标表、当前版本、校验状态、最近运行与失败原因，这样能排障。
28. 作为数据开发，我想点启动后只向该任务的专属 Flink 集群提交作业，不占共享集群、不排队；专属集群未启用/容量不足时收到清晰拒绝与下一步动作。
29. 作为数据开发/运维，我想让首期并行度固定为 1，不开放 UI 调并行度，这样与已通过 PoC 的范围一致。
30. 作为运维，我想在启动前检查功能开关、引擎配置（Flink home、SQL Client、连接器 jar）、专属集群可用性与元数据一致性，缺任一项就拒绝并说明缺什么。
31. 作为数据开发，我想让运行记录显示 `SUBMITTING / RUNNING / STOPPING / STOPPED / CANCELED / FAILED / FINISHED`，并同时显示 Flink 原始状态（例如 `RESTARTING`）与异常根因，这样能区分“正在恢复”与“失败”。
32. 作为数据开发，我想能停止/取消正在运行的 SQL 任务，并确认专属集群已回收、临时 SQL 文件已删除，这样资源不会泄漏。
33. 作为数据开发，我想让同一任务同时只有一个活跃运行，重复点击启动得到 409/冲突提示，这样不会两个作业写同一目标表。
34. 作为数据开发，我想让 SQL 作业启用 checkpoint，并在 Flink 重启策略下能从 checkpoint 自动恢复（PoC 已验证一次 TM 丢失场景），这样短时故障不会直接终止作业；同时我不期望平台承诺 exactly-once。
35. 作为运维，我想让每个 SQL 任务在保存时登记两个互不冲突的 MySQL CDC `server-id`（或区间），并保证不与现有 CDC 任务冲突，这样多个 CDC 源不会互相干扰。
36. 作为数据开发，我想让两张源表在 MySQL 中必须有主键，并在校验阶段检查 CDC 前置条件（`log_bin=ON`、`binlog_format=ROW`、`binlog_row_image=FULL`、可复制的账号权限），不满足时给出明确原因。
37. 作为平台管理员，我想让新任务类型拥有独立功能开关（建议 `dataark.flink-sql.enabled`，默认 `false`）；关闭时入口不出现，相关 API 返回 403（错误码可识别），这样生产默认安全。
38. 作为安全负责人，我想让数据源口令只在提交时解密，不进入版本 JSON、API 响应、UI、审计或日志；含口令的临时 SQL 文件权限仅属主可读写并在提交后删除，这样凭据边界与现有 CDC 一致。
39. 作为安全负责人/审计人员，我想让 SQL 任务的创建、修改、校验、启动、停止都写入现有审计（操作者、任务、版本、运行 ID），这样可追溯。
40. 作为现有用户，我想让所有现有 CDC 任务、批次 S、ETL、补数、核对、编排、接口和运行记录零改动、零数据迁移，这样升级无感知。
41. 作为现有用户，我想让新任务类型不出现在现有 CDC 任务列表/接口的语义中（不会把 SQL 任务误当 CDC 任务查询、启动或补数），这样不会互相干扰。
42. 作为发布负责人，我想让该功能默认关闭；在完整真机 E2E（快照、增量、WHERE 跨边界、维表更新/删除、JOIN 键变更、checkpoint 恢复、目标表独占、凭据不落库）全部通过并回归既有功能前，不允许打开。
43. 作为数据开发，我想让界面复用现有 SQL 编辑器与设计规范（不新增重型依赖、五项顶部导航不变），这样界面一致且无横向溢出/深色模式问题。
44. 作为支持人员，我想让 API 文档、OpenAPI、能力清单、运行手册与错误文案同步更新，这样能准确解释边界与排障。
45. 作为规划者，我想在规格中明确首期不含聚合、窗口、LEFT JOIN、多表、跨数据源、UDF、批式回填、核对与保存点恢复，这样不会把后续能力误当成首期附赠。
46. 作为后续开发者，我想让版本中保存规范化查询模型与脱敏的生成 SQL 预览，这样后续切片（聚合/窗口等）必须在新的 ADR/评审下演进，而不破坏首期版本。

---

## Implementation Decisions

### D1. 定位与首期范围

- 新增独立任务类型 **`FLINK_SQL_STREAM`（界面名“Flink SQL 流式任务”）**；它是**新任务类型 + 新运行器/提交路径 + 独立版本/状态模型**，不复用 `TaskSpecDocument` / `TaskSpec` / `FlinkCdcYamlGenerator` 的语义，也不改它们。
- 首期只支持：
  - 一个 MySQL 数据源（同一个库）下的**恰好两张表**；
  - 一个 Doris 数据源下**人工预建**的一张 **UNIQUE KEY** 目标表；
  - 双表 **INNER JOIN**（右表 ON 列须包含唯一键，目标 Unique Key 须来自左表主键，见 D4）；
  - SELECT 投影（受控表达式/列/别名）+ 可选 WHERE；
  - 快照 + 增量（INSERT/UPDATE/DELETE、维表更新、JOIN 键变化产生的 retract/ upsert）按 Flink SQL 语义写入 Doris。
- 首期**明确不做**：聚合 / GROUP BY / HAVING / 窗口函数、LEFT/RIGHT/FULL/CROSS JOIN、第三张表、跨数据源/跨库、子查询/CTE/UNION/DISTINCT/ORDER BY/LIMIT、`*` 投影、UDF、标量函数（除非进入能力清单并实测）、批式回填、核对、自动建表/改列/TRUNCATE、保存点恢复、并行度 >1、共享集群、排队、定时调度、样本试算。
- 路线 3 只有 **Flink SQL 一个执行引擎**，不承担批次 S 的“CDC 与 MySQL 双引擎同 AST 一致”约束；其正确性由 Flink SQL 语义 + L4 离线编译 + 真机 E2E 证明。S 的函数白名单/类型系统/F1–F6 边界**不**自动成为本规格的能力清单。

### D2. 独立任务模型、版本与存储

- 新增独立的持久化模型（建议表名，按仓库当时最新迁移号递增；不改 `sync_task*`）：
  - `flink_sql_task`：id、name（唯一）、description、current_version、created_by/at、updated_at 等；
  - `flink_sql_task_version`：task_id、version、`spec_json`、checksum、`sql_preview_masked`（可选）、created_by/at；版本只增不改，数据库层禁止 UPDATE（与 `sync_task_version` 同一约束思路）；
  - `flink_sql_run`：id、task_id、task_version、job_id、status、flink_state、trigger、message/failure_reason、created_at/started_at/ended_at 等。
- 配置快照 `FlinkSqlTaskSpecDocument`（建议名）**不含任何凭据**，至少包含：
  - 源数据源 ID、两张源表（`db.table` 或数据源库 + 表名）、目标数据源 ID、目标表；
  - 用户 SQL 原文（展示/审计用）；
  - 服务端派生的规范化查询模型（表别名/连接/投影与目标列/WHERE 表达式、规则版本）；
  - 两源 MySQL CDC `server-id`（任务级唯一，见 D5）；
  - 源/目标表结构指纹（列、类型、主键/Unique Key 等）；
  - 规范化后的执行配置/版本规则号（不含凭据）。
- **执行真源是服务端派生并保存的查询模型**（用户 SQL 原文不直接作为执行输入）；保存/启动时由服务端重新解析、校验、渲染。客户端传来的派生结果/校验结论一律不信任。
- 版本不可变：修改名称/描述之外的源表、目标表、SQL、表达式、连接条件等，必须产生新版本；旧版本保留可查。运行记录绑定创建时的 task_version，后续修改不影响已运行作业。
- 启动前比对 `schemaFingerprint`：源/目标表结构（列、类型、主键/Unique Key）变化时拒绝启动并提示保存新版本，不静默降级。
- 任务删除仅在无活跃运行时允许（沿用现有“尾部清理”安全思路）；运行/审计历史保留策略与现有任务一致。

### D3. 输入模型与受限 SQL 语法

首期只接受**单条** SELECT，形态固定为：

```sql
SELECT <projection>, ...
FROM <tableA> [AS] <aliasA>
INNER JOIN <tableB> [AS] <aliasB>
  ON <aliasA.col> = <aliasB.col> [AND ...]
[WHERE <predicate>]
```

规则：

- 末尾分号可省略；**不接受注释与多条语句**；SQL 文本上限 **8000 字符**；超限/多语句/注释在解析前拒绝。
- 两张源表必须是任务配置的两张表（允许写数据源库限定的 `db.table`，但必须解析为同一张表；数据源库以配置为准）。表名大小写/引号规则与 MySQL 元数据一致；首期允许反引号标识符。
- 两张表**必须各起别名**（`AS` 可省略），且列引用必须通过别名限定（`a.col` / `b.col`）；不允许裸列引用或无歧义猜测。别名不得相同、不得与另一张表名冲突。
- **JOIN**：只接受语义为 INNER JOIN 的 `INNER JOIN`（`JOIN` 若被接受必须等价为 INNER）；只接受两张表之间的等值条件，用 `AND` 连接；拒绝 `OR`、常量、函数、非等值、同表列比较、字面量比较等。ON 中**右表**出现的列集合必须包含右表的一个 PRIMARY KEY 或 UNIQUE KEY 的全部列（见 D4）。
- **投影**：
  - 项只能是受控表达式（见下）或列；**不允许 `*` / `alias.*`**。
  - 裸列可直接输出，目标列名=列名，可用 `AS <目标列>` 改名；非裸列（字面量、运算、函数、CASE 等）必须用 `AS <目标列>` 给出目标列名。
  - 投影输出列名按名称**必须与目标表全部列一一对应**（顺序可不同，平台按目标表列顺序生成最终 SELECT/INSERT；缺列、多列、重名均拒绝）。
  - 输出表达式类型必须能按 Flink SQL 规则写入目标列类型；不确定/不兼容时要求显式 `CAST`，否则校验失败。
- **表达式（首期受控集）**：列引用（别名限定）、数值/字符串/`NULL` 字面量、括号、算术 `+ - * /`、比较 `= <> != < <= > >=`、逻辑 `AND OR NOT`、`IS [NOT] NULL`、`CASE WHEN ... THEN ... ELSE ... END`、`CAST(expr AS <type>)`，以及**能力清单声明的标量函数**（函数调用必须来自服务端清单；不开放 UDF、聚合/窗口函数、非确定性函数如 `NOW/RAND/UUID`）。**初始函数清单可以为空**；任何函数开放前须有 L4 与真机语义证据。
- **WHERE**：可选；必须为布尔表达式（结果不确定/可为 NULL 的处理按 Flink SQL 三值逻辑，只有 TRUE 通过）；只可引用两张源表的列（用别名限定）；不得引用投影别名/目标列、不得含子查询/聚合/窗口/未列入清单的函数。WHERE 作用于 JOIN 之后的结果集。
- **类型（首期白名单，逐项实测后进入能力清单）**：`INT`、`BIGINT`、`DECIMAL(p,s)`、`VARCHAR(n)`。PoC 已验证 `INT`、`DECIMAL(10,2)`、`VARCHAR(100)` 的列投影/连接/写入；R3-T05 已通过引擎类型矩阵/L4 与 t05 真机 E2E 将 `BIGINT` 纳入能力清单（键列、普通列与表达式结果均实测，见 [T05 真机证据](evidence/T05-flink-sql-expressions-2026-12-29.md)）。日期时间、浮点、布尔、TEXT/JSON、枚举等首期**显式拒绝**；`BOOLEAN` 只作为表达式内部谓词类型，不是可声明列类型。类型映射：MySQL → Flink SQL → Doris 必须在能力清单中写明并校验。
- **首期显式拒绝**（给出稳定问题码与原因/建议）：LEFT/RIGHT/FULL/CROSS JOIN、第三张表、跨数据源/跨库、子查询/派生表、CTE（WITH）、UNION/INTERSECT/EXCEPT、DISTINCT、GROUP BY/HAVING、聚合函数、窗口函数、ORDER BY、LIMIT/OFFSET、`*`、`t.*`、UDF、表函数、未知/未声明函数、DML/DDL/DCL、多语句、注释、表达式之外的未受控子句、未声明类型。
- 表达式解析与渲染使用**独立于 S 的 Flink SQL 受限路径**；不复用批次 S 的单表 SQL 解析器/AST 作为契约，也不复用现有 CDC transform 渲染器作为执行真源。实现可在引擎内部复用通用工具，但行为与测试必须独立定义。
- 运行时执行 SQL 由服务端从已校验的查询模型 + 元数据 + 凭据渲染；查询模型的规范化渲染与校验必须可重复、确定（同一版本 + 同一元数据 → 同一 SQL）。

### D4. JOIN/键安全约束与输出语义（首期）

为保证结果键唯一、删除/更新语义可预期且不被多对多展开写乱，首期强制下列规则（均以当前元数据为准，静态 + L4 双重复核）：

1. **左表 = FROM 表，右表 = JOIN 表**；两张源表都必须有 PRIMARY KEY。
2. **右表连接键唯一**：ON 条件里右表参与等值的列集合必须包含右表的一个 PRIMARY KEY 或 UNIQUE KEY 的全部列（可含额外等值列）。否则拒绝，并说明“首期只支持主表 × 唯一维表”。
3. **目标键来自左表主键**：Doris 目标表 UNIQUE KEY 的列集合，必须与左表 PRIMARY KEY 的列集合一一对应；只允许直接列引用/列别名映射，不允许通过表达式变换得到目标键列。否则拒绝。
4. 因此首期每条左表行最多产生 0 或 1 条结果行；目标键唯一。
5. **Doris 目标表**必须是已存在的 UNIQUE KEY 表；平台读取 Doris 元数据（列、类型、Key 模型、Key 列）验证。Doris 表不自动创建、不修改列/键、不清空。
6. **写入语义**：Flink SQL JOIN 的 changelog 经 Doris sink（`sink.enable-delete=true`）写目标表。源行删除、维表更新/删除、JOIN 键变化、WHERE 条件不再满足，都应产生相应 retract，使目标行被删除或更新为该主表行的最新结果。**PoC 已验证**：快照、INSERT、UPDATE（含 JOIN 键变更）、维表更新传播、DELETE；**待实施阶段真机验证**：WHERE 跨边界、维表 DELETE、复合键、以及上述所有操作与 checkpoint 恢复的组合。
7. 首期不对结果做 MySQL 批式回填或核对，不承诺 exactly-once；重启/重放行为取决于 checkpoint 与 Flink 恢复语义，须在实施阶段用真机 E2E 验证，不作为对外承诺。

### D5. 元数据、类型与 Flink DDL 生成

- 源/目标结构统一走现有只读元数据能力（MySQL 表/列/类型/主键/唯一索引；Doris 表/列/类型/Key 模型/Key 列）；元数据读不到时校验结论为 `UNVERIFIED`，保存/启动被拒。
- 保存与启动前检查 MySQL CDC 前置条件：源库及源数据源账号需满足 `log_bin=ON`、`binlog_format=ROW`、`binlog_row_image=FULL` 与可复制权限（复用现有连接/前置检查能力，缺失时给可执行提示）；`server_id` 分配见下。
- **server-id**：每个 Flink SQL 任务需要两个互不冲突的 server-id（或区间）；保存时分配并持久化，需与现有 CDC 任务的 `server_id` 以及其它 SQL 任务/集群作业不冲突（沿用现有唯一约束/分配器思路，扩展为两源各一；PoC 使用 `5401-5404` / `5405-5408` 形式）。启动前再次校验唯一性。
- **Flink DDL（平台生成，用户不可编辑）**：
  - 源表 1/2：按 MySQL 元数据生成 Flink 逻辑表（包含该表全部列并映射到首期支持类型），`PRIMARY KEY (...) NOT ENFORCED`，`WITH ('connector'='mysql-cdc', ...)`（hostname/port/username/password/database-name/table-name/server-id 等运行参数；口令仅提交时注入）。
  - 目标表：按 Doris 元数据生成 Flink 逻辑表，`PRIMARY KEY (<Doris UNIQUE KEY 列>) NOT ENFORCED`，`WITH ('connector'='doris', 'fenodes'=<FE地址>, 'table.identifier'=<库.表>, 'username'=<用户>, 'password'=<提交时注入>, 'sink.enable-delete'='true', 'sink.label-prefix'=<任务/版本/运行唯一>)`；`sink.enable-2pc` 等其余选项按实现/测试取值。PoC 使用镜像已有 `flink-cdc-pipeline-connector-doris.jar` 内嵌的 flink-doris-connector-1.20 25.1.0；`sink.enable-delete=true` 已验证删除传播；`sink.label-prefix` 必须唯一以避免 Doris label 冲突。
  - `INSERT INTO <sink> SELECT <按目标列顺序的投影> FROM ... INNER JOIN ... ON ... [WHERE ...]` 外壳由平台生成。
- **连接器与类路径（锁定版本，沿用 PoC）**：`flink-cdc-pipeline-connector-mysql.jar`（CDC 3.7.0-1.20）、`flink-cdc-pipeline-connector-doris.jar`（CDC 3.7.0-1.20，内嵌 flink-doris-connector-1.20 25.1.0）、`mysql-connector-j-8.4.0.jar`；Flink 1.20.1。运行器必须把这组 jar 放到**该专属集群**的 classpath（不得修改共享集群的 lib 或共享 CDC 作业的 classpath）。jar 版本/校验和写入运行手册；升级需独立验证与记录。
- 生成 SQL 包含 `SET` 运行配置（checkpoint 间隔/存储、重启策略由专属集群配置注入）与三条 `CREATE TABLE` + 一条 `INSERT`。**物理 DDL 永不自动执行**。
- DDL 预览（校验响应/任务详情）对 `'password'` 等凭据字段做掩码；版本仅保存脱敏预览（如保存），真实 SQL 在提交时按当前凭据渲染。

### D6. 校验与 L4 离线编译

- 校验分两段、结论仍用现有四态：
  1. **静态校验**：SQL 语法/白名单/受限子句、表与列解析、类型、JOIN 安全约束、投影覆盖与目标列匹配、目标 Unique Key 与类型、源表主键、目标表独占、元数据/CDC 前置条件、server-id 唯一。
  2. **L4 离线编译**：在服务端/引擎侧用锁定版本的 Flink Table API/Planner 与连接器 factory 离线编译/生成执行计划，验证完整 Flink SQL（DDL + INSERT + SELECT）可编译；**不提交作业、不连接源库/目标库、不改数据**。
- L4 必须在独立的、进程级缓存的类加载器中执行（不得每请求新建，防重演历史类加载器泄漏）；失败信息以结构化诊断返回，凭据/口令不得出现在诊断中。
- 结论定义：
  - `PASSED`：全部必需检查（含 L4）通过；
  - `FAILED`：存在确定的语法/语义/编译错误或安全约束不满足；
  - `L4_UNAVAILABLE`：静态检查通过但 L4 引擎/类路径不可用（显示“未验证”，**保存/启动被拒**）；
  - `UNVERIFIED`：必需输入/校验无法完成（元数据读不到、能力清单不可用等，显示“未验证”，保存/启动被拒）。
- **保存门槛**：新建/修改任务必须为 `PASSED` 才能落版本；服务端重算，不信任客户端字段。**启动门槛**：重新执行全部校验（含 L4），通过后才允许提交；任何一项不通过返回明确 409/400 与问题码。
- 诊断字段：稳定 `code`、`field`（目标列/源列/表/连接条件/WHERE 等）、可用时的 SQL 位置、面向用户的原因、可执行建议；一次收集全部可发现问题。
- 能力清单（服务端唯一真源）：类型白名单、函数白名单、允许的运算符/表达式、禁止项、长度/嵌套/复杂度限制、当前引擎/连接器版本；UI 只能展示/守卫，后端必须强制校验。

### D7. 执行通道：专属集群与 SQL Client 运行器

- **只允许专属集群**：SQL 任务强制走 ADR-0062 的每运行专属 Flink 集群（`DedicatedClusterService` / 现有专属端点机制）；不申请共享槽位、不进入排队、不提供降级到共享集群的开关。`dataark.engine.dedicated.enabled=false` 或容量不足时，启动返回 409 并说明如何解决（不静默排队）。
- 首期**并行度固定 1**（不开放任务级并行度设置）；所需 slot 按专属集群最小配置申请；若专属集群配置不支持单 slot 作业则在启动前明确报错。
- **运行器（独立于 `CliCdcEngineClient`）**：新增 Flink SQL 运行器/引擎客户端，按 PoC 已验证路径：
  - 将服务端生成的 SQL 写入仅属主可读写的临时文件（0600）；
  - 在运行器进程内用锁定版本 Flink 的 `sql-client.sh embedded -f <file>` 指向该专属集群的 REST 端点提交（`execution.target=remote`，rest.address/port 指向专属集群）；从输出或 REST 获取 Job ID；
  - 提交后立即删除临时文件；提交日志/运行消息脱敏，不输出含口令的 SQL。
  - 运行器负责准备 SQL Client 与专属集群所需的连接器 jar classpath（见 D5）；启动前检查 `sql-client.sh` 与 jar 存在，缺失时拒绝并给出明确信息。
- **checkpoint / 恢复**：沿用平台引擎设置中的 checkpoint 间隔与存储位置（与现有 CDC 作业口径一致，ADR-0063 的作业级 checkpoint 必须开启）；专属集群的重启策略用于故障自动恢复（PoC 已验证 TM 丢失后从 checkpoint 15 恢复并追平）；平台**不承诺 exactly-once**。运行器不得把 Flink `RESTARTING` 误判为失败终态（原始状态另存 `flink_state`，沿用现有状态口径）。
- **停止/取消**：停止 = 通过该专属集群 REST 取消作业（cancel）；首期**不提供 savepoint、停止保存点、从 savepoint 恢复**。取消后轮询收敛、释放专属集群。
- **提交失败处理**：提交失败/预检失败形成 FAILED 运行记录并释放专属集群（不得留空转集群）；临时文件在 finally 中清理。
- 作业名包含任务/版本/运行标识（例如 `dataark-flink-sql-<taskId>-v<version>-<runId>`，或至少含 taskId/version 便于在 Flink UI 关联）。

### D8. 运行生命周期与失败处理

- 运行状态沿用现有 `RunStatus` 词汇（`SUBMITTING/RUNNING/STOPPING/STOPPED/CANCELED/FAILED/FINISHED`；首期不使用 `QUEUED`，因为专属集群不排队），另存 `flink_state`（Flink 原始状态）与 `message`/异常根因。
- 同一任务同一时刻最多一个活跃运行（数据库/事务级唯一约束，重复启动返回 409）；停止/取消需幂等（已终态返回当前状态，不重复提交）。
- 启动前必须完成：功能开关/权限检查 → 元数据/结构指纹校验 → L4 重验 → 目标表独占复核 → 专属集群申请 → 提交。任一失败不得产生假 RUNNING；失败原因落运行记录并写审计。
- 状态刷新、异常根因（沿用 Flink REST `/jobs/{id}/exceptions` 的最内层原因思路）、作业结束后的专属集群释放、临时文件清理，均需有明确责任路径；提交/状态/停止必须使用同一专属集群端点（与现有“视图绑定端点”思路一致，避免打错集群）。
- 功能开关关闭时：入口不显示；所有 `/api/v1/flink-sql/**` 接口 403（可识别错误码，如 `FLINK_SQL_DISABLED`）；已有运行暂不自动终止（开关只阻断新入口/新操作，不擅杀运行中作业）；如需停掉已有运行，走显式停止操作。

### D9. 凭据、安全、审计与权限

- 数据源口令只在启动/提交时从密钥存储解密；不进入任务版本 JSON、API 响应、UI、审计明细、日志和异常消息；DDL 预览/生成的脱敏文本用固定掩码。
- 生成的含凭据 SQL 仅存在于运行内存与 0600 临时文件，提交后立即删除；日志、运行 message、审计只记录脱敏摘要/作业 ID。
- 用户只能提交受控 SELECT；DDL/INSERT 外壳、表名解析、类型映射、连接器参数均由平台按元数据生成；防多语句/注释/注入；禁止执行任何源库/目标库 DDL/DML（平台只用只读元数据读取；写入只通过 Flink 作业）。
- 目标表独占：任何其它任务（CDC/ETL/SQL 任务、含草稿的当前版本）写同一 Doris 表时，保存与启动都拒绝并指出冲突任务；避免共享写入与行级删除冲突（比现有 CDC 共享写确认更严格）。
- 审计：复用现有审计仓库/权限模型（不新增角色）；记录创建、修改、校验、启动、停止，以及功能开关拒绝等关键动作（含任务/版本/运行 ID、操作者），但不含凭据。
- 权限与功能开关默认值：沿用现有任务接口角色矩阵；新开关 `dataark.flink-sql.enabled` 默认 `false`，生产开启需发布负责人按门禁决定；不改变 `dataark.etl.enabled` 等既有默认值。

### D10. 服务端 API、能力清单与 OpenAPI

- 新增独立命名空间（不修改现有 `/api/v1/tasks/**`、`/api/v1/etl/**`）：
  - `GET /api/v1/flink-sql/capabilities`：能力清单（类型/函数/运算符/禁止项/限制/引擎版本）。
  - `POST /api/v1/flink-sql/validate`：草稿校验（请求含源/目标数据源、两表、目标表、SQL 等）；返回四态、问题列表、脱敏生成 SQL 预览。
  - `POST /api/v1/flink-sql/tasks`、`GET /api/v1/flink-sql/tasks`、`GET/PUT/DELETE /api/v1/flink-sql/tasks/{id}`：任务 CRUD；PUT 生成新版本；`GET /api/v1/flink-sql/tasks/{id}/versions` 与 `/{version}` 查看不可变版本。
  - `POST /api/v1/flink-sql/tasks/{id}/validate`：以已保存当前版本做校验（启动前同口径）。
  - `POST /api/v1/flink-sql/tasks/{id}/runs`：启动（仅专属集群）；`GET /api/v1/flink-sql/tasks/{id}/runs`、`GET /api/v1/flink-sql/runs/{runId}`：运行记录/状态/根因；`POST /api/v1/flink-sql/runs/{runId}/stop`：停止（取消）。
- 具体 JSON 字段/响应结构在实现时扩展；但必须遵守：服务端重算、响应不含口令、独立资源与现有 CDC 任务接口零重叠。OpenAPI/`docs/API.md` 同步更新并加 `OpenApiContractTest` 同源校验。
- 错误码段稳定可测（建议 `F` 前缀或以 `FLINK_SQL_` 命名空间）；至少区分：校验失败、L4 不可用、未验证、功能关闭、专属集群未启用、目标表冲突、任务有活跃运行、结构漂移、引擎配置缺失。

### D11. 前端交互

- 在现有“同步任务”页（`/tasks`）内新增**任务类型切换/页签**：`CDC 同步`（既有默认）与 `Flink SQL 流式`（新）；**不新增第六个顶部导航**，不改变现有 CDC 任务页/编辑弹窗行为。新入口在功能开关关闭时不显示。
- 新建/编辑 Flink SQL 任务的表单：
  - 基本信息（名称、描述）；
  - 源 MySQL 数据源 + 两张源表选择（同源校验、禁止跨源/第三张）；
  - 目标 Doris 数据源 + 已存在 UNIQUE KEY 目标表选择；
  - SQL 编辑器（**复用现有 [`SqlEditor.vue`](../frontend/src/components/SqlEditor.vue) 组件**及其键盘交互，不引入重型编辑器依赖），带服务端能力清单/禁止项提示与首期语法骨架提示；
  - 校验按钮与四态结论、问题列表（码/字段/位置/原因/建议）、脱敏的生成 SQL 预览；
  - 保存（仅校验 PASSED 可保存）/版本记录；目标表/源表变更时按新版本保存。
- 任务详情/运行页：
  - 任务类型、版本、SQL、源/目标表；
  - 运行记录列表与详情：状态、Flink 原始状态（重启中标示）、jobId、根因、启动/停止按钮；重复启动/停止的冲突提示；
  - 首期不展示/不提供补数、核对、编排、切换双跑、保存点管理等 CDC 专属入口。
- UI 规范：复用设计 token/现有组件（`SqlEditor`、弹层/表格样式）；**禁止硬编码颜色**，遵守 [UI-GUIDELINES](UI-GUIDELINES.md)；`bash tests/ci/check-ui-guardrails.sh` 通过；1280px 无横向溢出、深色模式主色一致、弹窗不超视口；不新增顶部导航。

### D12. 推进顺序与完成定义

> 2026-12-29 更新：已按 `/to-tickets` 重新拆成 6 个垂直切片并发布（父规格仍为 [#11](https://github.com/Astronaut224/DataArk/issues/11)）：
> [#12 R3-T01 校验工作台](https://github.com/Astronaut224/DataArk/issues/12)、
> [#13 R3-T02 可保存任务与不可变版本](https://github.com/Astronaut224/DataArk/issues/13)、
> [#14 R3-T03 最小运行闭环](https://github.com/Astronaut224/DataArk/issues/14)、
> [#15 R3-T04 运行可靠性与治理](https://github.com/Astronaut224/DataArk/issues/15)、
> [#16 R3-T05 表达式与 WHERE](https://github.com/Astronaut224/DataArk/issues/16)、
> [#17 R3-T06 生产门禁与全量验收](https://github.com/Astronaut224/DataArk/issues/17)。实际依赖与验收以各 issue 为准。

- **原分层建议（历史；实际垂直切片见上方 Issue）**：
  1. T01 引擎：Flink SQL 受限解析/查询模型/渲染、静态校验、能力清单、L4 离线编译（含引擎级测试）。
  2. T02 服务端：迁移（独立三表）、任务/版本/校验 API、OpenAPI、目标表独占/结构指纹/server-id/凭据脱敏（依赖 T01，可用 fake L4/元数据做接口测试）。
  3. T03 运行器：专属集群申请/释放、SQL Client 提交、运行生命周期/停止/状态/根因（依赖 T02；用 FakeRunner 做服务端测试，再接真集群）。
  4. T04 前端：任务类型页签、编辑器/校验/预览、运行列表/启停/错误展示（依赖 T02；可并行）。
  5. T05 真机 E2E 与门禁：真实独占栈（MySQL 8.0.46 / Flink 1.20.1 / CDC 3.7.0-1.20 / Doris 3.1.4-rc02）全链路 + 负向护栏 + 凭据不落库检查 + 既有回归。
  6. T06 文档与运维：API/OpenAPI、能力清单、运行手册、ADR-0065/计划/进度更新；功能开关仍默认 false。
- **完成定义**（每项必须有真实证据）：
  1. 引擎静态/L4/渲染/能力清单测试全绿；L4 不可用=未验证且保存/启动被拒；
  2. 服务端 CRUD/版本不可变/校验/运行/独占/开关/凭据/审计/OpenAPI/迁移指纹测试全绿（含 Spring 构造器门禁与 FullContextStartupTest，如有新增 Spring 组件）；
  3. 前端 typecheck/test/build/UI 门禁全绿，真实浏览器 1280/dark 自检通过；
  4. 真机 E2E：创建→校验→保存→启动→snapshot→增量 INSERT/UPDATE/DELETE→JOIN 键变更→维表更新/删除→WHERE 跨出删除→TM 丢失后 checkpoint 恢复→停止/取消/专属集群回收，目标 Doris 行逐键逐列符合预期；运行与日志中无凭据泄露；
  5. 功能开关关闭时入口隐藏且 API 403；专属集群关闭时启动被拒并有清晰提示；
  6. 既有 CDC、批次 S、ETL、补数、核对、编排、OpenAPI 与全量回归不破；
  7. 文档（ADR-0065、ETL-NEXT-PLAN、本文档、API/OpenAPI、操作手册、DEVELOPMENT-PROGRESS）同步完毕，生产开关保持 false。

---

## Testing Decisions

**好测试的定义**：把 `selectSql` 与任务配置当作对外公开输入，只断言外部可观察行为——校验状态/问题码/建议、脱敏的生成 SQL、任务与版本 API 响应、运行状态与失败原因、真实 MySQL→Flink SQL→Doris 的数据结果；不测私有解析方法、token 顺序或内部类结构。边界用例表驱动；诊断断言稳定问题码与建议，不依赖引擎报错原文。单测不依赖真实数据库；真机语义必须由真机 E2E 证明，不能用 mock 宣布“能跑”。

**主测试缝隙（唯一）**：

`/api/v1/flink-sql/**` 的校验/保存/版本/启动 API 到真实数据结果的链路（MySQL CDC 2 表 → Flink SQL → Doris）。SQL 作为外部输入，断言四态/诊断/生成 SQL/版本与运行状态以及 Doris 最终行；服务端用 FakeRunner 覆盖生命周期分支，TrueRunner 只在真机 E2E 证明。

支撑主缝隙的快速反馈点（不新增跨模块接缝）：

- **引擎**：独立 Flink SQL 编译/校验门面（解析、查询模型、静态校验、渲染、L4）；只测该公开入口，不测解析器私有细节。
- **前端**：Flink SQL 任务编辑/运行组件的公开组件接口 + mock API；只断言用户可见行为/请求 payload/校验四态/预览脱敏，不测内部实现。

**测试模块与重点**：

- **dataark-engine（或新引擎包）**
  - 正例：两表 INNER JOIN、别名限定、列/别名/字面量/算术/比较/AND OR/CASE/CAST、可选 WHERE、`INNER JOIN`/`JOIN` 等价（如接受 `JOIN`）、大小写/反引号/空白、目标表列顺序不同但按名覆盖；生成 SQL 金样（脱敏）。
  - 负例：LEFT/RIGHT/FULL/CROSS JOIN、三张表、跨数据源/跨库、子查询/CTE/UNION/DISTINCT/ORDER BY/LIMIT/GROUP BY/HAVING/聚合/窗口/`*`/`t.*`/UDF/未知函数/注释/多语句/DML/DDL；右表 ON 列不含唯一键、目标键不来自左表主键、多对多/一对多；投影缺列/多列/重名/类型不兼容；WHERE 引用投影别名/非法函数；超长 SQL；未声明类型。
  - 类型映射：INT/BIGINT/DECIMAL(p,s)/VARCHAR(n) 逐项映射与不兼容拒绝；未通过实测的类型不进入能力清单。
  - L4：`available=false`、编译失败、编译通过；多问题聚合口径（未通过/不可用优先）；L4 不提交作业、不连库（用测试替身/离线环境断言）。
  - 确定性与版本：同一查询模型渲染稳定；规范化查询模型与用户原文可区分；原文仅审计不回放执行。
- **dataark-server**
  - 任务 CRUD、版本不可变（新版本/旧版本保留/运行绑定版本）、删除仅在无活跃运行；任务名称唯一。
  - 校验/保存：服务端重新解析/校验（不信任客户端派生）；四态与问题码；L4_UNAVAILABLE/UNVERIFIED 拒绝保存与启动；L4 不可用显示未验证。
  - 安全/治理：功能开关 off → 403 与入口数据（capabilities/接口）；目标表独占（与 CDC/其它 SQL 任务冲突）；结构指纹漂移阻止启动；server-id 两个且唯一；元数据缺失拒绝；只有专属集群（dedicated 关闭/容量不足 409）；并行度固定 1；不排队。
  - 运行：FakeRunner 下 start→SUBMITTING→RUNNING→STOPPING→STOPPED/CANCELED/FAILED；重复启动 409；stop 幂等；根因（Flink REST exceptions 最内层）展示；专属集群申请/释放与失败回滚；临时 SQL 文件不存在/权限 600/提交后删除（可用文件断言或替身）；日志/运行消息/API/版本 JSON 不含口令（静态扫描 + 断言）；审计事件（创建/修改/校验/启动/停止）无凭据。
  - API/OpenAPI 同源校验；能力清单为唯一真源；迁移指纹更新（`SchemaMigratorTest`）；Spring 构造器门禁与 FullContextStartupTest（若新增 Spring 组件）；既有 CDC/S/ETL 全量回归。
- **dataark-web**
  - 任务类型切换（CDC 默认不变、Flink SQL 页签仅在开关开启显示）、新建/编辑表单、两表选择（同源校验）、目标表选择、SQL 编辑器复用、能力/禁止项展示。
  - 校验四态、问题列表、脱敏生成 SQL 预览、仅 PASSED 可保存；版本查看/重开回显；运行列表/状态/重启中标识/根因/启停/冲突提示；功能关闭时入口隐藏。
  - 无第六个顶部导航、无硬编码颜色、typecheck/test/build/UI 门禁；真实浏览器 1280 宽度与深色模式自检。
- **真机 E2E（必须，新增 `tests/e2e-flink-sql/`）**
  - 隔离专属栈：MySQL 8.0.46（binlog ROW/FULL）、Flink 1.20.1（1 JM+1 TM，按 run 专属）、CDC 3.7.0-1.20 的两个 pipeline connector 与 mysql-connector-j 8.4.0、Doris 3.1.4-rc02（1 FE/1 BE），目标表人工预建 UNIQUE KEY；测试数据全部合成，凭据从环境变量注入，证据脱敏后保存。
  - 正向：通过 API（可含 UI 烟测）创建/校验/保存/启动；snapshot；增量 INSERT/UPDATE/DELETE；维表更新与删除；JOIN 键变更；WHERE 跨出后目标行删除；复合/多列键（如启用）；一次 TM kill 后从 checkpoint 恢复并继续追平；停止/取消后专属集群回收。
  - 负向：功能开关 off 403；专属集群 disabled；目标表被其它任务占用；结构漂移后启动被拒；右表非唯一/目标键不来自左表主键；非法 SQL 在保存前被拒；凭据不在版本/API/日志/临时文件残留中。
  - 回归：既有真实 MySQL→Doris CDC E2E、S 的真机 E2E、补数/核对/编排链路不回归（按仓库现有测试入口执行）。
  - 当前状态：ADR-0065 已记录首期 PoC 真机证据（合成数据、单并行度、单 TM、一次 TM 丢失恢复）；L4 离线编译、R3-T01 校验工作台、R3-T02 独立任务/不可变版本/结构指纹、R3-T03 运行器/专属集群提交/停止回收/前端运行页、R3-T04 TM 看护/checkpoint 自动恢复/拒绝审计/容量错误码/停止幂等、R3-T05 表达式/WHERE/BIGINT/类型推断/渲染/能力清单/UI 展示、R3-T06 复合主键/唯一键与发布前治理/全量回归均已实现并有测试与真机证据（[#12](https://github.com/Astronaut224/DataArk/issues/12)、[#13](https://github.com/Astronaut224/DataArk/issues/13)、[#14](https://github.com/Astronaut224/DataArk/issues/14)、[#15](https://github.com/Astronaut224/DataArk/issues/15)、[#16](https://github.com/Astronaut224/DataArk/issues/16)、[#17](https://github.com/Astronaut224/DataArk/issues/17)、[T03 真机证据](evidence/T03-flink-sql-e2e-2026-12-29.md)、[T04 真机证据](evidence/T04-flink-sql-tm-recovery-2026-12-29.md)、[T05 真机证据](evidence/T05-flink-sql-expressions-2026-12-29.md)、[T06 真机证据](evidence/T06-flink-sql-acceptance-2026-12-29.md)）。**函数白名单开放、并行度>1、长稳/吞吐、exactly-once、JobManager 丢失恢复与保存点（首期不做）、生产发布/rollout 与真实生产 compose 部署仍未验证/未实现**；复合键已由 T06 真机覆盖。

**既有测试先例（沿用风格，不另造体系）**：
- 引擎：`SqlTableInputCompilerTest`、`ExpressionCompilerTest`、`CdcRenderer`/`MysqlRenderer` 相关测试、`CdcClassLoaderCacheTest`；
- 服务端：`EtlSqlModeApiTest`、`EtlValidateApiTest`、`EtlDisabledApiTest`、`TaskService*`、`PartialColumnSubmitGuardTest`、`TaskRunService*`、`OpenApiContractTest`、`SchemaMigratorTest`、`FullContextStartupTest`；
- 前端：`etl-config-panel.spec.ts`、`sql-editor.spec.ts`、`task-etl-payload.spec.ts`、任务页/弹层相关组件测试；
- 真机/门禁：`tests/e2e-flink-sql`（R3-T03/T04）、`tests/e2e-sql`（S）、`tests/e2e`、`tests/e2e-cdc`、`tests/etl-l4`、`tests/etl-p2-engine`、`tests/etl-p3-backfill`、`tests/etl-p3-orchestration`、`tests/etl-p4-reconcile`、`tests/ci/check-ui-guardrails.sh`、`tests/ci/check-spring-constructors.sh`。
- **证据存放**：新增真机证据放 `docs/evidence/<task>-<date>.md`（脱敏），禁止把真实地址/账号/口令写入仓库。

---

## Out of Scope

- **聚合 / 窗口**：GROUP BY、HAVING、窗口函数、TVF、累计聚合等，均不在首期；需要后续切片 + 新 ADR/新证据。
- **其它 JOIN**：LEFT/RIGHT/FULL/CROSS JOIN、反连接、半连接、多表（≥3）、跨数据源/跨库 JOIN。
- **更多 SQL 能力**：子查询/派生表、CTE（WITH）、UNION/INTERSECT/EXCEPT、DISTINCT、ORDER BY、LIMIT/OFFSET、`*` 投影、任意函数/UDF/表函数、非确定性函数、动态 SQL、注释/多语句、参数化/变量（`${VAR}`）与定时调度。
- **批式与核对**：MySQL 批式 SQL 回填、定时/离线批任务、新建核对任务、复用现有四类差异核对/settle/六维核对、差异修复、数据重算/重刷历史（本首期不做）。
- **保存点与高级运行**：手动保存点、停止保存点、从保存点恢复、切换双跑、断点续跑/续传、并行度 >1、共享集群/排队、容量弹性、HA/多 JM、高可用 savepoint 存储、无状态重启等。
- **自动 DDL/结构演进**：自动建表/改列/加列/改键、Doris 表 schema evolution、源表 DDL 自动跟随、TRUNCATE/清目标表；只支持人工预建且与版本一致的目标表。
- **其它源/目标**：PostgreSQL/Oracle/SQL Server 等源，非 Doris 目标，源库写入，多目标表，表级改名/合并，跨库读取。
- **平台化增强**：模板/批量配置/导入导出、SQL 格式化/补全/历史查询/片段库、样本查询试算、运行指标/告警/checkpoint 监控看板、与运行总览/补数/核对/编排/切换双跑页面集成、多租户隔离、新角色/权限模型。
- **其它组合**：与 CDC/ETL 任务共享目标表、与补数/核对并发编排、软删除/重建、UDF 维表关联、把 S 的 SQL、能力白名单自动带入本通道等。
- **性能承诺**：吞吐、延迟、长稳、规模上限、exactly-once、跨版本兼容性承诺；首期只负责语义正确与可恢复（有证据的那部分）。

> 注：本规格中的“多表”指**同一查询内**的 JOIN 表数；**单任务多表**（一个任务/一个 Flink 作业同步多张独立表）
> 已按 [ADR-0068](ADR/ADR-0068-single-task-multi-table.md) 单独立项，规格见
> [ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)，不在本首期规格范围内。

---

## Further Notes

### 本规格新增的实现收敛（开发前请确认）

以下为本规格相对 ADR-0065 新增/收紧的决策，均按最保守口径写出；如与预期不符，请在开工前提出：

1. 两张源表必须来自**同一个 MySQL 数据源**；不支持跨数据源/跨库。
2. JOIN 安全约束：右表 ON 列集合须包含右表的 PRIMARY KEY/UNIQUE KEY；Doris 目标表 Unique Key 列集合须与左表 PRIMARY KEY 一一对应（列别名可映射，不允许表达式变换）；首期拒绝多对多/一对多展开。
3. 投影不接受 `*`/`t.*`；列引用必须用表别名限定；非裸列必须用 `AS` 指定目标列名；输出列按名称全覆盖目标表列（顺序可不同）。
4. 首期类型 `INT/BIGINT/DECIMAL(p,s)/VARCHAR(n)`（R3-T05 已全部进入能力清单：PoC 已验 INT/DECIMAL/VARCHAR，T05 补验 BIGINT）；首期函数白名单初始为空，按能力清单逐项实测后开放；不支持的类型/函数显式拒绝。
5. 首期并行度固定 1（不开放 UI）；目标表必须由本任务独占；SQL 任务不排队、不走共享集群。
6. 首期停止=取消（通过专属集群 REST cancel）；不提供保存点/从保存点恢复；checkpoint 只用于 Flink 自身故障重启。
7. 新功能开关建议 `dataark.flink-sql.enabled`（默认 `false`），独立于 `dataark.etl.enabled`；新增独立命名空间 `/api/v1/flink-sql/**` 与独立三表（`flink_sql_task` / `_version` / `_run`），不改 `sync_task*`。
8. 运行器沿用 PoC 已验证路径（Flink SQL Client `sql-client.sh embedded -f` 指向专属集群），不引入 SQL Gateway REST；连接器/版本锁定见 D5。

### 与 S / 现有平台的关系

- 批次 S 已经完成（T01–T09，见 [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md) 与 [ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md) 末尾）；本规格不改变 S 的验收、代码、函数白名单与功能开关。
- 现有 CDC 任务、ETL、补数、核对、编排、保存点、切换双跑等被动复用能力（数据源、审计、鉴权、引擎设置、专属集群）保持原样，不新增回归风险面。
- 本规格在既有“AST 是唯一真源、双引擎双渲染、三路一致”纪律之外开了一个**独立通道**；这是 ADR-0065 已确认的架构决定，不能反向用于放宽 S/CDC 的边界。

### 实施进展与未验证声明（2026-12-29 更新）

- 已发布父规格 [#11](https://github.com/Astronaut224/DataArk/issues/11) 与 6 个子票 [#12–#17](https://github.com/Astronaut224/DataArk/issues/12)；**R3-T01 校验工作台（#12）、R3-T02 可保存任务/不可变版本（#13）、R3-T03 最小运行闭环（#14）、R3-T04 运行可靠性与治理（#15）、R3-T05 表达式与 WHERE（#16）、R3-T06 生产门禁与全量验收（#17）已完成**：引擎受限解析/渲染/四态校验/能力清单/L4、独立任务/不可变版本/结构指纹、运行记录/专属集群提交/停止回收、TM 看护与 checkpoint 自动恢复、容量/冲突/漂移启动前复核与审计、API/OpenAPI 与前端校验/任务/运行界面、受限表达式/WHERE/BIGINT、复合键、发布前治理与全量回归均已落地。父规格 #11 保持 open，生产开关默认 `false`，未执行生产发布。
- 已实测（2026-12-29，R3-T06 本轮）：后端 `mvn test` 全模块 SUCCESS（`dataark-engine` **208** 个测试、0 failures/errors、3 skipped；`dataark-migrator` 35 个；`dataark-server` 聚合 **872** 个测试通过）；迁移指纹保持 V039 / 39 个脚本。前端 typecheck、全量 **38 个测试文件 / 351 个测试**、构建、UI 门禁与 Spring 构造器门禁均通过。OpenAPI 契约测试含在服务端全量测试中通过。R3-T06 真机见下。
- 真机（2026-12-29）：[tests/e2e-flink-sql](../tests/e2e-flink-sql/README.md) 在隔离平台实例 + 运行专属 Flink 集群（MySQL 8.0.46 / Doris 3.1.4-rc02 / Flink 1.20.1 / CDC 3.7.0-1.20）上 **101 PASS / 0 FAIL**；覆盖 L4、真实提交、checkpoint 实际落盘、快照、增量 INSERT/UPDATE/DELETE、维表更新/删除、JOIN 键变化、停止后 `DESTROYED` 与无残留进程；证据见 [T03 真机证据](evidence/T03-flink-sql-e2e-2026-12-29.md) 与 [原始输出](evidence/t03-flink-sql-e2e-2026-12-29.txt)。本轮真机还发现并修复 Doris `decimalv3(p, s)` 元数据未归一的问题。
- 真机（R3-T05，2026-12-29）：`E2E_SCENARIO=t05` 在隔离平台实例 + 运行专属 Flink 集群上 **114 PASS / 0 FAIL**；覆盖能力清单/版本 AST、CAST/CASE/算术结果、BIGINT 写入、WHERE 对 INSERT 的过滤与 UPDATE 后目标行删除、维表更新/删除、JOIN 键变化、TM 丢失后 checkpoint 恢复与继续追平；证据见 [T05 真机证据](evidence/T05-flink-sql-expressions-2026-12-29.md) 与 [原始输出](evidence/t05-flink-sql-expressions-2026-12-29.txt)。同一最终 jar 上默认 `t03` 场景再次完整执行通过（`EXIT=0`，T03/T04 断言集未变，保持 116 PASS 回归口径）。
- 真机（R3-T06，2026-12-29）：`E2E_SCENARIO=t06`（复合主键 `(tenant_id,id)`、复合 JOIN ON、复合 Doris `UNIQUE KEY(tenant_id,order_id)`）最终一次完整执行 `EXIT=0`，**127 PASS / 0 FAIL**；覆盖跨租户同 `order_id` 并存、快照/增量、表达式与 WHERE、复合键维表更新/删除、JOIN 键变化、TM 丢失后 checkpoint 恢复与追平、目标表独占 409、无自动 DDL、结构漂移 `FAILED + F180` / 启动 409 且不新增运行、重复启动 409、凭据/审计/临时文件与停止回收。证据见 [T06 真机证据](evidence/T06-flink-sql-acceptance-2026-12-29.md) 与 [原始输出](evidence/t06-flink-sql-acceptance-2026-12-29.txt)。同一最终 jar 上 T03/T04/T05/T06 四次隔离运行均 `EXIT=0`（101/116/114/127 PASS，0 FAIL）；批次 S 真机回归 `tests/e2e-sql/run.sh` 97 PASS / 0 FAIL（[原始输出](evidence/t06-regression-e2e-sql-2026-12-29.txt)）。真实浏览器 1280×900 浅色/深色自检通过，修复了工作台遗留的“不支持表达式”过期提示（证据见 T06 文件）。
- 仍未验证：函数白名单开放（当前仍为空）、并行度>1、长稳/吞吐/规模、exactly-once 承诺、JobManager 丢失恢复与保存点恢复（首期不做）、生产发布/审批/rollout、真实生产 compose 镜像中的 Flink SQL 运行（本轮仅做 compose 配置渲染验证）。本轮未重复运行 `tests/e2e`、`tests/e2e-cdc`、`tests/etl-p3-*` 等全部旧真机套件，旧套件以全量后端集成测试与既存证据为口径。这些不得写成已验证。
- ADR-0065 的 PoC 真机证据（Flink 1.20.1 + CDC 3.7.0-1.20 + MySQL 8.0.46 + Doris 3.1.4-rc02；Job `83ac58667b99eb23dacf0061e1d5eb24`）仅证明：双表 INNER JOIN 快照、合成数据下的增量 INSERT/UPDATE/DELETE、维表更新传播、JOIN 键变更、一次 TM 丢失后的 checkpoint 恢复；**未证明** WHERE 跨边界、维表删除、复合键、exactly-once、并行度>1、长稳、吞吐、平台集成与保存点恢复。后续 T03–T06 平台真机证据已另行补齐首期范围。
- 文中独立表/API、Flink SQL Client 运行器、目标表独占与完整凭据隔离流程已随 R3-T01–R3-T06 落地并具备测试/真机证据；父规格 #11 仍保持 open，生产开关仍默认 `false`。

### 相关文档

- [ADR-0065 Flink SQL 流式任务独立立项与 PoC](ADR/ADR-0065-flink-sql-streaming-task.md)
- [ADR-0068 单任务多表（Flink SQL）独立立项](ADR/ADR-0068-single-task-multi-table.md)
- [ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)（单任务多表立项规格，另行评审/实施）
- [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md) 批次 E、批次 S
- [ETL-PLAN](ETL-PLAN.md) §6.9（SQL 任务权限模型）、§7.1（P6 预研）
- [ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md)（S 的正式规格与范围外说明）
- [ETL-FUNCTION-WHITELIST](ETL-FUNCTION-WHITELIST.md)（S 的函数/类型白名单；**不是**本规格的白名单）
- [ADR-0062](ADR/ADR-0062-s1-per-job-jm.md)（每作业专属集群）、[ADR-0063](ADR/ADR-0063-checkpoint-for-all-cdc-jobs.md)（checkpoint 注入）
- [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md)（含 2026-12-29 路线 3 PoC 证据）
- [官方 Streaming ETL 教程](https://nightlies.apache.org/flink/flink-cdc-docs-stable/zh/docs/connectors/flink-sources/tutorials/build-streaming-etl-tutorial/)（参考/假设来源；PoC 之前不得作为结论）

### 术语

- **路线 3 / 原 P6**：Flink SQL 流式任务通道；本规格的首期切片是双表 INNER JOIN → Doris。
- **L4**：提交前的离线编译校验，不提交作业、不连接数据库；不可用=未验证，不能显示为通过。
- **查询模型**：由用户 SQL 目录解析并校验后得到的结构化对象（源表/别名/连接/投影/WHERE），是执行 SQL 渲染的真源；用户 SQL 原文只用于展示/审计。
- **目标键**：Doris 目标表的 Unique Key 列；首期须与左表主键列集合一一对应。
- **专属集群**：ADR-0062 的每运行专属 Flink JM/TM；首期 SQL 任务只使用它，不占共享集群。
