# 载数方舟 ETL 后续开发计划（V1.2 起）

- 日期：2026-12-29
- 状态：**执行中（批次 S 已完成 T01–T09；路线 3 首期正式规格已定稿，R3-T01 校验工作台、R3-T02 任务/不可变版本、R3-T03 最小运行闭环、R3-T04 运行可靠性与治理、R3-T05 表达式与 WHERE 与 R3-T06 生产门禁与全量验收已完成；父规格 #11 保持 open，生产开关仍默认关闭；单任务多表（Flink SQL）已独立立项（ADR-0068），PoC 未开始）**；每批开工前需确认排期与预算，`dataark.etl.enabled` 生产仍为 `false`
- 依据：[ETL-PLAN](ETL-PLAN.md)（P0–P5 已验收）、[ETL-V1.1-FINAL-ACCEPTANCE](ETL-V1.1-FINAL-ACCEPTANCE.md)、
  [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)、[ETL-FUNCTION-WHITELIST](ETL-FUNCTION-WHITELIST.md)、
  [ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)（受限表达式）、
  [ADR-0062](ADR/ADR-0062-s1-per-job-jm.md)（专属集群）、[ADR-0063](ADR/ADR-0063-checkpoint-for-all-cdc-jobs.md)（checkpoint 注入）
- 纪律（沿用 AGENTS.md / ADR-0061）：**AST 是唯一真源、双引擎（CDC 与 MySQL）双渲染、三路（实时/补数/核对）口径一致**；
  每开放一项能力都要有"双侧语义矩阵 + L4 离线编译 + 真机端到端 + 核对"的证据；没有证据不开放。

---

## 0. 一句话

V1.1 的 ETL 是**受限表达式引擎**，不是"SQL 转换"：目前只开放 `ROUND`、`UPPER` 两个函数、4 类类型，
过滤只能引用源列。**用户感知到的局限，主要不是"缺高级功能"，而是最常用的字符串、日期、NULL 兜底都还没开放**。
后续计划按"先可靠性收尾 → 再按风险从低到高扩表达式 → 最后才谈多表/SQL"的顺序推进。

---

## 1. 当前能力边界（以代码与 `/api/v1/etl/capabilities` 实测为准，2026-12-29）

### 1.1 已经能做的

| 能力 | 边界 |
|---|---|
| 表达式语法 | 列、数值/字符串字面量、`()`、`+ - * /`、比较 `= <> != < <= > >=`、`AND OR`、`CAST`、`CASE WHEN` |
| 函数（仅 2 个） | `ROUND(x, n)`、`UPPER(x)` |
| CAST 目标类型 | `INT`、`BIGINT`、`DECIMAL(p,s)`、`VARCHAR(n)` |
| 数值上限 | DECIMAL 精度 38 位、ROUND 小数位 0–18（`limits.decimalPrecision/roundScale`） |
| 行过滤 | 只引用**源表列**；可做比较 + 与/或组合 |
| 结构 | 每张表可独立配置计算列与过滤（`etl` 按表） |
| 发布与核对 | 四种存量发布策略（仅增量 / 范围重算 / 全量重算 / 暂不发布）；核对已含规则版本、settle、归属范围 |
| 校验 | 静态 + L4 离线编译 + 可选 50 行样本试算；不提交 Flink 作业 |

### 1.2 明确不支持（能力清单 `forbidden` F1–F6 原样）

| 码 | 内容 |
|---|---|
| F1 | 子查询、JOIN、窗口函数、聚合、正则、**日期函数** |
| F2 | `IN` / `NOT IN` 列表（CDC 侧编译会失败） |
| F3 | **可空字段参与算术**（NULL 参与运算会让作业崩溃） |
| F4 | 裸除法（必须 `ROUND(a / b, n)`） |
| F5 | 数值转字符串 CAST（两侧格式化规则不同） |
| F6 | 过滤条件引用**计算列**（当前仅支持源表字段） |

### 1.3 还有哪些"没做"（与功能清单无关的边界）

- 日期/时间列**只能原样直通**：引擎 `SqlType` 只有 INT/BIGINT/DECIMAL/STRING 四个种类，ETL 包里没有任何日期类型。
- 没有 `IS NULL` / `IS NOT NULL` / `BETWEEN` / `NOT` / `LIKE`（解析器语法层就不认）。
- 没有跨表 JOIN / 维表关联（多表任务本身允许，但每张表各自独立配置表达式，不做表间关联）、
  没有 SQL 任务类型（原 P6 预研）、没有 UDF、没有聚合/窗口。
- 不会自动建表（DDL 必须人工先建）；不会自动清理目标表（规则变更后旧行会留成"混合口径"）。
- 规则变更不自动重算；差异修复是"两步确认 + 删除前快照"，不是自动修复。
- 运营侧：共享集群元空间会随提交次数累积（S1，需用专属集群或定期重启）；单 TM 拓扑下 TM 失效恢复未通过（GL5 #10/#11）。

---

## 2. 为什么局限这么大（不能简单"把 SQL 放开"）

| 根因 | 说明 |
|---|---|
| **双引擎语义一致** | 实时用 Flink CDC（Calcite/Janino），历史补数用 MySQL 自己算，核对用源库算。同一条 AST 必须在两个引擎算出**同一个值**。每加一个函数都要跑双侧矩阵（NULL/空串/中文/舍入/溢出/除零/时区），这是白名单只有 2 个函数的直接原因 |
| **AST 是唯一真源** | 不允许用户写 SQL 文本（ADR-0061）。每一步都经过类型推断、AST JSON 版本化、双渲染 |
| **类型系统未建日期** | 只有 4 类类型、没有日期时间，日期函数自然无从谈起 |
| **安全与存量保护** | 不自动建表/改列、不自动 TRUNCATE、不自动改存量、过滤只引用源列（避免"先投影还是先过滤"的坏值打死作业） |
| **资源约束（S1）** | 每作业残留 ~26–34 MiB 元空间（JM 与 TM 各自），共享集群约 6–8 次提交必崩 → 默认走专属集群已是已验证的出路 |

> 换句话说：**把"支持更多函数"变成"能安全放开"的，是验证工作量，不是代码量**。

---

## 3. 计划总览（按优先级）

| 批次 | 目标 | 估算（人日） | 依赖 | 出口条件 |
|---|---|---|---|---|
| **R 可靠性收尾** | 关闭生产门禁红项 | 8–12（不含长稳等待） | — | R1–R4 有证据；生产开关仍由发布负责人决定 |
| **A 表达式基础扩展** | 字符串/NULL/数值的常用函数 + 语法小项 | 8–12 | — | 双引擎矩阵 + L4 + 端到端 + 核对；白名单升版 |
| **B 表达式进阶** | 字符串进阶 + IN/BETWEEN + 过滤引用计算列 | 10–14 | A | 同上；F2/F6 用例重测 |
| **C 时间类型与函数** | DATE/DATETIME/TIMESTAMP 入类型系统 + 日期函数 | 12–18 | A、B 的矩阵框架 | 先出时区/格式串 ADR，再按子集开放 |
| **D 类型扩展** | 更多数值/字符/布尔类型 | 4–6 | C（复用类型框架） | 双侧溢出/比较矩阵 |
| **E 多表与高级能力** | JOIN/维表、SQL 任务、聚合/窗口、UDF、软删除重建；其中**路线 3（原 P6，Flink SQL 流式任务）已独立立项（[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)）并已有首期正式规格（[ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)）**；**单任务多表（Flink SQL）已独立立项（[ADR-0068](ADR/ADR-0068-single-task-multi-table.md)）** | 评估后再立项（路线 3：ADR + PoC 4–6 人日已完成；**首期正式规格已定稿**；单任务多表：立项文档已出，PoC 未开始） | 独立 ADR + 授权 | 每项单独评估，不打包承诺；路线 3 的 ADR-0065 + 最小真实 PoC（双表 INNER JOIN）**已验证**（2026-12-29）；**首期规格已定稿，R3-T01–T06 均已完成并有测试/真机证据**（父规格 #11 保持 open，生产开关默认 false）；单任务多表须先通过 3–5 表真实 PoC 再排开发 |
| **F 产品化与运维** | 自动建表（受控）、模板、坏值可见性、修复自动化、权限 | 8–12 | R | 有审批/回滚设计 |

> **新增候选批次 S（受限 SQL 表输入）**：给现有单表 ETL 增加受限 SQL 文本输入前端（单表 SELECT 的投影/别名/表达式 + WHERE），编译成现有 AST 后仍走 Flink CDC pipeline、MySQL 补数与核对；不新增执行通道，不支持 JOIN/聚合/多表/子查询/变量/定时。正式规格见 [ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md)；先 ADR-0064 + 离线 PoC，开发排在 R 之后，本表其余顺序不变。JOIN/聚合/多表不在 S，归 E 批单独立项；**路线 3（原 P6，Flink SQL 流式任务）已按 [ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md) 独立立项（最小 PoC 已验证；首期正式规格见 [ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)，R3-T01–T06 均已完成并有测试/真机证据），S 的验收不夹带 JOIN/聚合/多表/窗口/子查询**。近期多表需求仍可用“源端先加工成物化宽表/汇总表再单表同步”顶上。

> **2026-12-29 实施状态**：按规格与 issue #2–#10 的依赖顺序启动批次 S。`ADR-0064`、离线 PoC（真实
> Flink CDC 3.7 L4 编译通过）已完成；SQL 模式最小闭环/表达式/WHERE/样本试算全输出预览与既有治理
> 主链已落地，**T07 构建器↔SQL 互转已补齐**。**T09 真机端到端验收已通过（2026-12-29）**：真实
> MySQL 8.0.46 + Flink 1.20.1 / Flink CDC 3.7.0-1.20 + Doris 3.1.4，97 项断言 PASS、0 FAIL，见
> [T09 证据](evidence/T09-sql-e2e-2026-12-29.md) 与 [ADR-0064](ADR/ADR-0064-restricted-sql-table-input.md)
> 验证状态表；R 批次与生产开关决策未变。

> **2026-12-30 新立项：单任务多表（Flink SQL 流式任务）**：一个任务承载 N 个表同步单元
> （单表直连或双表 INNER JOIN），一个不可变版本、一个 Flink 作业（Statement Set）、一条运行记录；
> N 默认上限 5。依据 [ADR-0068](ADR/ADR-0068-single-task-multi-table.md) 与
> [ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)；**PoC 未开始、未进入实现**。
> 现有 CDC pipeline 任务已支持一个作业多表，不在本项目范围。

> 顺序建议：**R 与 A 并行**（R 是发布前必须，A 是用户最痛）→ B → C → D；E 只在明确需要时立项。

---

## 4. 分批明细

### 批次 R：可靠性收尾（不加新功能）

| 编号 | 内容 | 验收 | 备注 |
|---|---|---|---|
| R1 | S1 落地为产品默认：把"默认/长周期任务"切到**专属集群**；共享集群保留护栏并加"提交次数/元空间"配额与自动滚动重启；给出容量公式（每作业元空间增量 × 提交次数） | 默认路径 20 轮生命周期通过；元空间回落到基线；容量拒绝有 409 | ADR-0062 已验证（5 轮 +0.04 MiB、进程 5/5 回收），缺的是"默认值/配额" |
| R2 | **≥2 TM 拓扑** + GL5 #10/#11 复验（TM 失效后作业恢复） | 在 ≥2 TM 下 12/12 | 单 TM 下实测失败：`NoResourceAvailableException`（拓扑限制，不是删除语义缺陷） |
| R3 | 24h / 72h 长稳（工具已交付 `tests/etl-soak/`） | 连续段达标且 0 失败 0 恢复 | 需要专用测试机，不占开发机 |
| R4 | HA 形态验证（JM 单点） | 方案 + 真机切换 | 当前未验证 |
| R5 | 开关分级：生产 `false`；受控试用按角色/租户灰度 | 审计可见、可一键关 | 不改变"默认关闭"的纪律 |

### 批次 A：基础表达式扩展（低风险、最高收益）

| 编号 | 能力 | 为什么先做 | 主要验证点 |
|---|---|---|---|
| A1 | `LOWER` `TRIM` `LTRIM` `RTRIM` `CONCAT` `LENGTH` `CHAR_LENGTH` | 业务最常用的清洗/拼接；白名单里已列 B 级 | 空串 vs NULL、中文按字符还是字节、长度单位（`LENGTH` 在 CDC 可能按字符、MySQL 按字节——**高危项，要实测**） |
| A2 | `COALESCE` `IFNULL` `NULLIF` | 没有它们，可空列基本不能参与算术（F3）；业务数据普遍有 NULL | NULL 传播、混合类型公共类型推断 |
| A3 | `ABS` `CEIL` `FLOOR` `MOD` | 常规数值处理 | 负数取整、返回类型、除零 |
| A4 | 语法：`IS NULL` / `IS NOT NULL` / `NOT` | 过滤条件的刚需 | 解析器 + 类型推断 + 双渲染；与现有 AND/OR 组合 |
| A5 | UI 常驻展示能力边界（`capabilities.forbidden`） | **能力清单已返回 F1–F6，前端类型里有但组件没渲染**；用户看不到"不能做什么"，这正是"局限性很大"的感受来源之一 | 不改引擎，纯前端 |

**出口条件（每项）**：① 双侧语义矩阵（MySQL 与 CDC 同 AST 同结果）② L4 离线编译通过 ③ 真机端到端（实时 + 补数 + 核对）④ 文档白名单升版并写证据 ⑤ 回归（后端 810 / 前端 319）不破。
**灰度**：新函数先对内部账号开放，矩阵稳定后再全量。

### 批次 B：表达式进阶（中风险）

| 编号 | 能力 | 主要风险 |
|---|---|---|
| B1 | `SUBSTR` `LEFT` `RIGHT` `REPLACE` `LPAD` `RPAD` | 起始下标 1-based、负数下标、超长截断、中文长度 |
| B2 | `BETWEEN`；`IN` / `NOT IN` 列表 | B2 的 IN 在 CDC 侧已实测编译失败（当前直接禁）——要么渲染成 OR 链、要么确认可用的重载；必须实测 |
| B3 | 允许过滤引用计算列（解除 F6） | 投影先于过滤 → 表达式对坏数据求值会让作业崩；需要"表达式对全表安全"的语义/校验设计。**高风险，先设计评审再动** |
| B4 | 数值除法/舍入组合白名单扩展（`DivisionSupport` 已验证组合表增加档位） | 同型/精度/scale 差异 |

### 批次 C：时间类型与函数（高风险，需独立 ADR）

| 编号 | 内容 | 说明 |
|---|---|---|
| C1 | `SqlType` 增加 DATE/DATETIME/TIMESTAMP；CAST 到日期 | 引擎、类型推断、双渲染、核对 `ValueNormalizer` 全链路 |
| C2 | 日期比较、与字面量比较 | 时区/精度截断语义 |
| C3 | 函数：`DATE_FORMAT` `TO_DATE` `TO_TIMESTAMP` `EXTRACT` `TIMESTAMPADD` `TIMESTAMPDIFF` | 格式串 `%Y` vs `yyyy`、时区、精度 |
| C4 | **时区统一 ADR** | 现有 `DATAARK_ENGINE_SOURCE_TIME_ZONE` / 源库探测；补数走 MySQL 会话时区、实时走 Flink 时区。必须先定"同一时刻"的口径 |

> 时间函数**最容易静默算错**（两边都能跑、结果不同），所以必须先有 ADR + 时区矩阵，再按子集开放；不要一次性全开。

### 批次 D：类型扩展

`TINYINT` `SMALLINT` `FLOAT` `DOUBLE` `BOOLEAN` `CHAR(n)` 进入类型系统（含隐式提升规则、溢出拒绝、比较语义），复用 C 的类型框架。

### 批次 E：多表与高级能力（需单独立项授权，不在本计划承诺范围内）

- **路线 3（原 P6，Flink SQL 流式任务）——已独立立项**：[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)；
  首期正式规格：[ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)（双表 INNER JOIN → Doris）；
  已发布 Issue [#11](https://github.com/Astronaut224/DataArk/issues/11)（标签 `ready-for-agent`）及其子票
  [#12–#17](https://github.com/Astronaut224/DataArk/issues/12)。
  首期建成的是独立执行通道（新任务类型/表/API/运行器/版本模型），不与 S 共用解析器；平台生成 Flink 逻辑 DDL、
  用户受控 SELECT；物理 Doris 表人工预建（不自动建表/改列/TRUNCATE）；只在专属集群运行；
聚合/窗口与批式回填/核对不在首期，后续切片另定。**R3-T01 校验工作台已完成（[#12](https://github.com/Astronaut224/DataArk/issues/12)）；R3-T02 可保存任务/不可变版本已完成（[#13](https://github.com/Astronaut224/DataArk/issues/13)）；R3-T03 最小运行闭环已完成（[#14](https://github.com/Astronaut224/DataArk/issues/14)）；R3-T04 运行可靠性与治理已完成（[#15](https://github.com/Astronaut224/DataArk/issues/15)）；R3-T05 表达式与 WHERE 已完成（[#16](https://github.com/Astronaut224/DataArk/issues/16)）；R3-T06 生产门禁与全量验收已完成（[#17](https://github.com/Astronaut224/DataArk/issues/17)）**；证据见 [T06 真机验收](evidence/T06-flink-sql-acceptance-2026-12-29.md)。父规格 #11 保持 open，生产开关默认关闭。
  首期最小 PoC（双表 INNER JOIN → Doris：快照、增量增删改、维表更新传播、一次 checkpoint 恢复）
  已于 2026-12-29 在专属栈上用合成数据验证；exactly-once/吞吐/长稳仍未验证；运行期平台化实现与首期发布前
  验收已随 R3-T01–T06 落地（保存/版本/运行器/前端运行页、恢复/治理、表达式/WHERE、复合键与全量回归），
  生产开关仍默认关闭，未执行生产发布/真实生产 compose 部署。
- 双表 JOIN / 维表关联（原 P6 预研边界）—— 涉及执行架构，不是表达式扩展（首期 JOIN 范围见 ADR-0065）。
- 聚合 / 窗口（实时 CDC 场景语义需评估；可能只适合补数侧）。
- UDF（ADR-0061 之外的新信任边界，**不建议开放**）。
- 软删除历史重建（原 P7，独立立项）。

### 批次 F：产品化与运维

| 编号 | 内容 |
|---|---|
| F1 | 自动建表（受控：生成 DDL 预览 + 审批，不自动执行） |
| F2 | 规则模板 / 批量配置 / 批量发布 |
| F3 | 过滤行与坏值的可见性（沿用 R3 的 ErrorURL 替代口径） |
| F4 | 差异修复自动化（保留"两步确认 + 删除前快照"） |
| F5 | 权限模型：ETL 开关按角色/租户，操作留审计 |

---

## 5. 建议排期

```
第 1 阶段（先做）：R1（默认专属集群）+ R2（多 TM 复验）+ A1/A2/A4/A5
第 2 阶段：A3 + B1 + B2 + R3（24h/72h 长稳）
第 3 阶段：B3（设计评审后）+ C（先 ADR，再子集开放）
第 4 阶段：D + F
E 视业务需要单独立项（不在本排期）
```

**为什么这个顺序**：
1. 生产要开开关，卡的是 R（S1/GL5#10-11/长稳）而不是函数数量；
2. 用户最痛的三类（字符串、NULL 兜底、日期）按风险从低到高：字符串/NULL 是低风险、日期是高风险；
3. B3（过滤引用计算列）会改变"求值顺序"的安全前提，必须单独设计评审，不放进第一批。

---

## 6. 明确不做（保持架构边界，避免又走回"能跑但不可信"）

- 不做任意 SQL 文本输入通道（AST 唯一真源）。
- 不放开非确定函数（`NOW`/`RAND`/`UUID`）与正则族（两侧实现不同）。
- 不做自动 TRUNCATE / 自动改列 / 自动清目标表。
- 不开放 UDF（信任边界不可控）。
- 不在没有双侧矩阵的情况下"先开再补验证"。

---

## 7. 立即可做的低风险项（不改引擎）

1. **前端把 `capabilities.forbidden` 常驻显示**（数据已有；当前 `EtlConfigPanel` 只用了 `functions` 与 `limits`，F1–F6 没渲染）。
2. **能力边界写进任务编辑页提示与操作手册**：一句话说明"当前只支持 ROUND/UPPER 与四类类型"。
3. **白名单文档升版流程**：每开放一项同步改 [ETL-FUNCTION-WHITELIST](ETL-FUNCTION-WHITELIST.md) 的状态与证据。
4. **开关运维说明**：打开 `DATAARK_ETL_ENABLED` 需要 compose 透传（见 [DEPLOY-CROSS-NET](DEPLOY-CROSS-NET.md) 坑 4），避免"设了没生效"再被误判。

---

## 8. 相关文档

- 能力定义与验证方法：[ETL-FUNCTION-WHITELIST](ETL-FUNCTION-WHITELIST.md)、[ETL-PLAN](ETL-PLAN.md) §6.6/§6.13
- 验收现状：[ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)、[ETL-V1.1-FINAL-ACCEPTANCE](ETL-V1.1-FINAL-ACCEPTANCE.md)
- 门禁台账：[ETL-G-GATE](ETL-G-GATE.md)
- 交接与未完成：[ETL-HANDOFF](ETL-HANDOFF.md)
- 受限 SQL 表输入（批次 S）规格：[ETL-SQL-TABLE-INPUT-SPEC](ETL-SQL-TABLE-INPUT-SPEC.md)
- Flink SQL 流式任务（路线 3，独立立项）：[ADR-0065](ADR/ADR-0065-flink-sql-streaming-task.md)
- Flink SQL 流式任务（路线 3）首期正式规格：[ETL-FLINK-SQL-STREAMING-SPEC](ETL-FLINK-SQL-STREAMING-SPEC.md)
- 单任务多表（Flink SQL 流式任务，独立立项）：[ADR-0068](ADR/ADR-0068-single-task-multi-table.md)
- 单任务多表立项规格：[ETL-FLINK-SQL-MULTI-TABLE-SPEC](ETL-FLINK-SQL-MULTI-TABLE-SPEC.md)
- 路线 3 首期正式规格 Issue：[#11](https://github.com/Astronaut224/DataArk/issues/11)
- 进度台账：[DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md)
