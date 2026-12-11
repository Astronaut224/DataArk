# 历史补数接入实时 ETL（P3 设计）

> 状态：**设计待评审**（本文不含 P3 实现代码）
> 上游：[ETL-PLAN](ETL-PLAN.md) §6.14（表达式引擎）、[ETL-P2-DESIGN](ETL-P2-DESIGN.md)（实时链路）、[ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)
> P0–P2 已冻结的决策不再重开：AST 为唯一真源、双渲染、白名单、除法组合闸门、Filter 只引用源表字段、
> 不自动建列/改列、永不自动 TRUNCATE、Savepoint 跨 transform 禁止。

---

## 0. 三个必须先说清的结论

### 0.1 补数与实时的表达式由**两个不同引擎**计算（本阶段最大风险）

| 路径 | 谁在算表达式 |
|---|---|
| 实时 CDC | Flink CDC（Calcite 编译 + Janino 执行） |
| 历史补数 | **MySQL 自己**（`SELECT ROUND(...) AS c_amount`，`MysqlRenderer` 产出） |

同一行数据、同一个 AST，两条路径的**计算结果可能不同**——P0 的 70 格矩阵已经量到过
（`DECIMAL(30,10)/DECIMAL(30,10)` 在 CDC 侧 scale-0 HALF_UP、MySQL 侧保留 4 位）。

**因此 P3 的第一条硬规则**：补数只允许使用 `DivisionSupport.VERIFIED` 里
**已在两个引擎上实测一致**的表达式组合；新增组合必须先跑双引擎矩阵，不许凭推断开放。
本设计**不引入任何"补数走一条宽松通道"的例外**。

### 0.2 `WHERE` 与 `filter` 语义等价是**有条件的**

- CDC：`projection` 先对每行求值 → 再 `filter`；
- MySQL：`WHERE` 在投影**之前**用源列过滤。

当前限制（Filter 只引用源表字段、可空列拒绝、禁 IN 列表）恰好让两者对"哪些行进入"等价；
但**异常行为不等价**：某行若会让表达式抛异常（如除零），CDC 会先崩，MySQL 的 `WHERE` 可能把它滤掉而"成功"。
→ 所以：**不允许用补数结果反证表达式安全**；也不允许表达式依赖过滤来规避坏数据（沿用 §6.13.4）。

### 0.3 Filter + 共享目标表：补数同样禁止

实时侧已实测"行跨出 filter 会删除目标行"（ETL-PLAN §6.13.5），并已加护栏。
补数虽然只写不删，但**任务级**的共享目标表冲突判定必须一致：同一判定逻辑复用到补数入口。

---

## 1. 整体补数执行流程

```
[创建补数]  ── 绑定 task_version + etl_rules_version + 配置快照(只读)
     │
     ├─ 复用：BackfillPlanner（分片 predicate，白名单列+字面量）
     ├─ 新增：ETL 渲染（ExpressionCompiler 同源产出的 mysql 表达式 + filter）
     └─ 新增：并发安全判定（§4 矩阵）→ 不满足直接拒绝创建（而非跑起来才发现）
     ▼
[执行分片]  JdbcBackfillSourceReader
     SELECT <投影：源列 + mysql 表达式> FROM db.t WHERE (<分片predicate>) [AND (<filter>)] ORDER BY <key>
     ▼
[分批 Stream Load]  DorisStreamLoadClient，label = dataark_bf_{jobId}_{shard}_{batch}
     ▼
[断点续跑]  BackfillShardRecord(status, loadedRows, lastKey) + 同 label 重试幂等
```

与现有框架的关系：**只换投影与谓词，不换执行器**。分片、限流、批次、重试、断点、任务隔离、
审计、排队全部沿用（`BackfillService` / `BackfillPlanner` / `BackfillQueueScheduler` / `DorisStreamLoadClient`）。

## 2. 现有代码改造点（精确到类与方法）

| 模块 | 改造 | 说明 |
|---|---|---|
| `BackfillService#create` | 绑定版本与规则快照；调用 ETL 安全判定 | 拒绝时不下发任何作业 |
| `BackfillService#executeShard` | 投影从"列名列表"改为"列 + 计算列表达式" | 表达式文本来自快照，不重新读当前配置 |
| `ShardReadRequest` | 新增 `computedColumns[]`（源→目标 + mysqlText）、`filterText` | 仍不接受任何外部 SQL 片段 |
| `JdbcBackfillSourceReader#read` | 拼 `WHERE (shard) [AND (filter)]`，投影含表达式 | 表达式文本**只来自** `MysqlRenderer` 落库快照 |
| `BackfillJobRecord` / 迁移 | 新增 `task_version`、`etl_rules_version`、`etl_snapshot_hash` | 断点续跑必须用原版本（§3） |
| `BackfillPlanner` | 不变（分片仍只按主键/时间列） | filter 不进分片，避免分片边界随规则变化 |
| 新组件 `EtlBackfillGuard` | 并发安全矩阵判定 + 目标列存在性/类型校验 | 复用 `EtlConfigValidator` 的目标校验 |
| `BackfillController` | 入口加 `dataark.etl.backfill.enabled` 开关校验 | 关闭时 403 |

**旧任务**：`etlEnabled=false` 时，上述分支全部不走——投影仍是列名、`WHERE` 仍只有分片 predicate、
`ShardReadRequest` 新字段为空。用金样测试锁定"生成 SQL 与改造前逐字符相同"。

## 3. 表达式与规则版本同源

| 项 | 做法 |
|---|---|
| 表达式来源 | 只读 **AST 快照**（来自 `sync_task_version.spec_json`），经 `ExpressionCompiler` 出两套文本 |
| 补数用哪套 | `MysqlRenderer` 的文本（`cdcText` 不用于补数） |
| 版本绑定 | 补数作业落 `task_version` + `etl_rules_version` + `etl_snapshot_hash`（spec_json 的 SHA-256 前 16 位） |
| 运行中改配置 | 不影响已创建的补数作业；新作业才用新版本 |
| 断点续跑 | 一律用作业里的 `task_version` 读快照，**禁止**读 `current_version` |
| 一致性自检 | 执行中发现快照 hash 与记录不符 → 拒绝续跑并提示（防"版本被换掉"） |

补数 SQL 生成示例（真实形态）：

```sql
-- etlEnabled=false（旧任务，与改造前逐字符相同）
SELECT `id`, `amount` FROM `shop`.`orders`
WHERE (`id` >= 0 AND `id` < 10000) ORDER BY `id`;

-- etlEnabled=true：投影加计算列，谓词加 filter
SELECT `id`,
       ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2) AS `c_amount`,
       UPPER(`s1`) AS `c_upper`
FROM `shop`.`orders`
WHERE (`id` >= 0 AND `id` < 10000)
  AND ((CAST(`qty` AS SIGNED) > CAST(0 AS SIGNED)))
ORDER BY `id`;
```

> 索引利用：分片 predicate 始终在最前且作用在**主键/时间列**上；filter 追加在后。
> `filter` 若作用在无索引列上，会退化为"分片内的行过滤"（不是全表扫描，但单分片更慢）——
> 这条要在界面上提示，并在压测里量出来（§11）。

## 4. Filter 语义一致性方案

### 4.1 结论（按当前限制推导，仍需真机确认）

| 场景 | CDC | MySQL 补数 | 是否一致 |
|---|---|---|---|
| filter 只引用非空源列 | 逐行判定 | `WHERE` 判定 | **一致**（同一批源值） |
| filter 引用可空列 | 已被服务端拒绝（E131/CASE_MAY_BE_NULL） | — | 不适用 |
| 表达式在某行抛异常 | 作业崩 | 该行可能被 `WHERE` 滤掉 → 补数"成功" | **不一致（且是危险的不一致）** |
| IN 列表 / 子查询 | 编译失败 | 可用但语义不同 | 已永久禁止 |

**规则**：补数结果不得用于证明表达式安全；表达式必须对所有行可计算。
诊断上必须能区分"实时崩了"与"补数算出来了"——这正是 P3 要在补数报告里写清来源的字段。

### 4.2 双引擎验证方案（P3 必做）

矩阵维度：类型（INT/BIGINT/DECIMAL 各精度）× 运算（+ - × ÷ ROUND CAST UPPER CASE）×
边界（0、负数、极大、NULL 行、空串）。

执行方式：同一批源数据，一次跑实时（真机 CDC），一次跑补数（MySQL 侧），**逐行逐列比对**
目标表终值 + 记录两侧的中间值；差异必须落到"归一化后一致"或"列入禁止项"。
沿用 P0/P1 的 70 格矩阵，扩展 cell 到补数侧。

### 4.3 Filter 未匹配记录与目标端残留

- 补数**不会删除**目标行：`WHERE` 只是不写入；
- 因此"改了 filter 之后"目标表的旧行会残留（与实时侧同一事实），**不允许宣称一致**；
- 处理边界：P4 差异清理上线前，Filter 任务的补数只允许在**独占目标表**上执行；
- 任何情况下**不自动删除**目标记录（不 TRUNCATE、不按 filter 反向 DELETE）。

## 5. 实时与补数并发冲突策略矩阵

判定输入：源表是否有**可靠版本列**（如 `updated_at`/自增版本，且实时已配 `sequenceColumn`）、
目标表模型、是否 partial columns、是否共享目标表、是否启用 filter。

| 场景 | 判定 | 理由 / 出路 |
|---|---|---|
| 有可靠版本列 + 目标 UNIQUE KEY + 已配 sequence | **允许并发** | Doris 按 sequence 比较，旧补数数据不会覆盖实时新值；补数必须写**源列里的版本值**，不得写 `now()` |
| 无可靠版本列 | **禁止并发** | 后写覆盖先写，无法判定谁新；出路：停实时 → 补数 → 恢复（现有编排 B18） |
| 仅新增型（append-only，无 UPDATE/DELETE） | **允许**（仍建议 sequence） | 不会互相覆盖；但源端若将来出现 UPDATE 需重新评估 |
| 存在 UPDATE / DELETE 且无版本列 | **禁止并发** | 补数可能把已删除/已更新行按旧值写回（§8） |
| 启用 filter 的任务 | **禁止并发** + 必须独占目标表 | filter 让"哪些行存在"依赖规则，补数只增不删 → 残留不可控 |
| partial columns 补数 | **禁止**（除非补全列） | 部分列补数会把未补列留旧值，且 `columns` 头是作业级单值 |
| 多任务共享目标表 | **禁止并发**（ETL 侧统一：任一侧有 filter 即冲突） | 删除/覆盖会互相波及（复用 P2 判定） |
| 补数与核对同时 | 允许（核对只读） | 但核对结论在补数进行中不可用于放行 |

**不把 UNIQUE KEY 当保护伞**：UNIQUE KEY 只保证"同主键只有一行"，
不保证"这行的值是最新的"——后者要求可靠版本值 + sequence。

**Label 也不是并发保护**：label 只解决"同一批次重复提交"的幂等，不解决"两路数据谁更新"。

## 6. 主键 / Sequence / 部分列 / 共享写入

| 项 | 策略 |
|---|---|
| 主键 | 分片仍按主键（或时间列）切；补数 `ORDER BY` 必须与分片键一致（批次边界稳定，label 幂等的前提） |
| Sequence Column | 有则并发放开（§5 第一行）；补数投影必须包含该列且取源值；不得用导入时间 |
| 部分列更新 | 补数要求"补的列集合与实时写入的列集合一致"，否则拒绝（会留下未补列旧值） |
| 共享目标表 | 复用 P2 的 `etlFilterConflicts` 判定；补数入口同样拦截 |
| 目标列校验 | 复用 `EtlConfigValidator`：目标列必须已存在、类型放得下、不能是键列（若计算列落在键列上，补数与实时都会破坏 upsert） |

## 7. 删除事件与软删除边界

- **不重建历史删除事件**（既有决策不变）；
- **必须避免"补数把已删除行写回"**：
  - 有软删除标记（如 `is_deleted`）的表：补数 predicate **必须**带上"仅取未删除行"的条件（由平台自动加，不让用户配），
    并把该标记作为普通列同步；这样补数不会让已软删行"复活"；
  - 硬删除 + 无版本列：**禁止并发**（§5），因为源端读取后立即被物理删除时，
    补数仍会把读到的那一行写回目标端——这是"合法删除被恢复"，必须靠"不同时跑"来避免；
  - 硬删除 + 有版本列：并发允许，但删除与补数仍可能竞争；删除会写 DELETE 到目标端，
    若补数在删除之后提交同主键行，Doris 会按 sequence 比较——**当且仅当删除也带版本值**才安全。
    因此要求：**启用软删除/物理删除语义的任务，必须配置可靠版本列才允许并发补数**。
- 核对口径：当前状态数据与软删除记录分别统计，不得混算（P4 承接）。

## 8. Label 幂等与断点恢复

| 概念 | 规则 |
|---|---|
| Label 组成 | `dataark_bf_{jobId}_{shardIndex}_{batchIndex}`（沿用现状） |
| 同一批次异常重试 | 同 jobId + 同分片 + 同批次 → **同 label** → Doris 幂等去重（`Label Already Exists` 视为成功，已有实现） |
| 补数中断后继续 | 仍是同一 jobId → 同 label 序列 → 从 `lastKey` 续读，已提交批次重放不会重复写 |
| 主动重新补数 | **新 jobId** → 新 label 序列 → 合法重写（用户明确发起，审计记录） |
| 新 ETL 版本重新加工 | 同样新 jobId，且绑定新版本快照 |
| Stream Load 超时但实际已提交 | 重试同 label → 命中去重 → 判成功（必须验证，§11） |
| 部分批次成功、部分失败 | 分片级 `loadedRows/lastKey` 落库；重试只重跑未完成批次，已完成批次靠 label 幂等 |

关键区分：**幂等只保护"同一次执行内的重试"**，不能阻止用户主动发起新的补数——
两者靠 jobId 区分，这是本设计刻意保留的能力。

## 9. 生产环境保护

| 保护 | 做法 |
|---|---|
| 索引利用 | 分片 predicate 必须在主键/时间列上；filter 不得替代分片条件；发布前用 `EXPLAIN` 抽检（§11） |
| 查询压力 | 沿用现有并发/限流/批次大小；单分片串行读、按 `fetchSize` 流式处理（无全量进内存） |
| 无全表扫描 | 禁止"filter 作为唯一谓词"的补数请求：必须有分片 predicate |
| 无大事务 | 只读查询 + Stream Load 批量提交，不开启跨批事务 |
| 无界内存 | 沿用批次上限与逐批 flush；计算列不额外缓存 |
| 超时 | 源库查询超时 + Stream Load 超时（现有 `LOAD_TIMEOUT_SECONDS=300`） |
| 任务隔离 | 沿用队列与并发闸门；ETL 补数不新增执行器 |
| 开关 | `dataark.etl.enabled`（总）+ 新增 `dataark.etl.backfill.enabled`（补数，默认 false） |

## 10. 旧任务兼容性

1. `etlEnabled=false` → 补数 SQL/行为与改造前**逐字符一致**（金样测试锁定）；
2. 新字段全部可空/有默认值 → 旧 `backfill_job` 行读出即为"无 ETL"，续跑走旧路径；
3. 迁移只加列（SQLite `ALTER TABLE ADD COLUMN`），不改既有列语义；
4. 开关关闭时补数入口 403，但**旧任务补数照常可用**（开关只控制 ETL 能力，不控制补数本身）。

## 11. 测试矩阵与量化验收门禁

| 组 | 用例 | 门禁 |
|---|---|---|
| 同源 | 同一 AST 的 `mysqlText` 在补数与"补数复核"里完全一致 | 逐字符相等 |
| 双引擎 | 70 格矩阵扩展到补数侧 | 每格"一致"或"禁止"，禁止格必须在白名单外 |
| SQL 金样 | 旧任务补数 SQL 与改造前一致 | 逐字符相等（4 个组合） |
| 分片 | 多分片边界不重不漏（`[start,end)` 语义） | 行数守恒 |
| 幂等 | 同 label 重提 3 次 | 目标行数不变 |
| 主动重补 | 新 jobId 重补 | 行数不变、审计有记录 |
| 超时已提交 | 注入超时后重试 | 判成功且不重复 |
| 并发 | §5 矩阵逐行；允许的组合真机跑并发 | 终值 = 最新源值（按 sequence 判定） |
| 禁止组合 | 无版本列并发 / filter 补数 / partial 补数 | **创建即拒绝**（不是跑起来才失败） |
| 删除竞争 | 软删标记表 + 并发 | 已删行不复活 |
| 性能 | 1000 万行、filter 有/无索引 | 有索引：单分片耗时线性；无索引：给出提示与实测数字，不得全表扫描 |
| 开关 | 关闭时入口 403、旧补数可用 | 2 条断言 |

## 12. 遗留风险、工作量、待决策

### 12.1 遗留风险

| # | 风险 | 影响 | 缓解 |
|---|---|---|---|
| R1 | 双引擎表达式差异 | 补数与实时值不同 | 只放行已验证组合；新增需矩阵 |
| R2 | 删除/更新竞争 | 已删行复活、旧值覆盖新值 | §5 矩阵；无版本列禁止并发 |
| R3 | Filter 残留 | 目标端多行 | 独占表 + P4 清理；不宣称一致 |
| R4 | 补数长事务感（长查询） | 源库压力 | 限流 + 分片 + 超时；压测量化 |
| R5 | JM/TM Metaspace（S1） | 作业重启 | 独立专项，见 §12.3 |

### 12.2 工作量（推算）

| 工作项 | 人日 |
|---|---|
| 版本绑定 + 迁移 + 快照读取 | 2 |
| ShardReadRequest / Reader 投影与谓词 | 1.5 |
| 并发安全矩阵 + 入口校验 + 开关 | 2 |
| 软删除/版本列策略 | 1.5 |
| 双引擎矩阵与真机验证 | 2 |
| 性能与索引验证 | 1 |
| 测试与文档 | 1.5 |
| **合计** | **11.5（区间 10–14）** |

### 12.3 Metaspace（S1）与本阶段的关系

S1 不阻塞 P3 的离线开发与设计，但属于 **G 门禁硬项**：真实集群的并发补数 + 实时同跑测试
必须在"有资源余量、可观测、有终止条件"的隔离环境执行；当前测试环境 JM 基线已占 88% metaspace。

### 12.4 需要你决策的两点

| # | 决策点 | 我的建议 |
|---|---|---|
| 1 | **无版本列表的 ETL 任务是否允许"停实时 → 补数 → 恢复"**（现有编排 B18 已有此能力） | 允许，但必须走编排（不能手工并发），并在补数报告里标注"期间实时中断" |
| 2 | **补数是否允许"仅补部分列"** | 禁止（会留下未补列旧值），除非补的列集合与实时一致——建议直接禁止，减少一类事故 |

---

## 附：本设计不做什么

- 不重建历史删除事件（既有决策）；
- 不自动清理目标端残留（P4）；
- 不引入新执行引擎、不改 Stream Load 协议；
- 不为补数放宽表达式白名单或除法组合闸门。
