# ADR-0044 Kettle 真实文件形状适配与 JOIN 处理策略

- 状态：已采纳
- 日期：2026-11-30
- 相关：[ADR-0017 Kettle 迁移（只解析不执行）](ADR-0017-kettle-migration.md)、
  [ADR-0030 多表链路拆分](ADR-0030-kettle-multi-table-split.md)、
  [ADR-0042 只读查询](ADR-0042-readonly-sql-console.md)

## 背景

用户反馈：**「Kettle 迁移模块上传文件完全用不起来，解析都需要人工确认，无法按草稿建任务」**。

用现场 3 个目录、62 个真实文件（四川/盐城/浙江）实测，找到 5 个叠加的缺陷——
而当时 27 个单测**全绿**，因为它们用的是自己臆想的 XML（包了 `<steps>` 容器），
与真实 Kettle 导出格式不一致。这是"测试绿、功能废"的典型案例。

| # | 缺陷 | 影响面 |
|---|---|---|
| 1 | `parseSteps` 只认 `<steps><step>`，真实 KTR 的 `<step>` 是 `<transformation>` 直接子元素 | **全部 .ktr**：步骤数恒为 0，整条链路为空 |
| 2 | SQL 末尾的 `;` 让 `SELECT ... FROM t;` 匹配不上正则 | 现场绝大多数文件被判"不是简单 SELECT" |
| 3 | 把「取增量水位」的 TableInput（`SELECT MAX(ts)` / `SELECT '2026-09-01' AS d`）当成数据输入 | 两个输入的转换被判成 JOIN → 一条映射都不产出 |
| 4 | 遇到 JOIN 直接整条拒绝 | 30/38 个盐城文件完全不可用 |
| 5 | 写入步骤只认 `TableOutput/InsertUpdate` 的 `<field>`，不认 Doris Stream Loader 插件的 `<mapping>`，也不认 `<fields><field>` 包裹 | 盐城/浙江的 Doris 写入步骤列映射全空 |

## 决策

### 1. 步骤与字段按真实格式解析（并保留旧写法兼容）

- `<step>`：先找 `<steps>` 容器，没有就收根下的全部 `<step>`；
- 字段映射三种写法都读：
  `<field><column_name><stream_name>`、
  `<fields><field><column_name><stream_name>`、
  `<mapping><stream_name><field_name>`（Doris Stream Loader）。

### 2. SQL 规范化：去掉结尾分号后再分析

只是文本规范化，不改变任何语义；但少了它，现场 90% 的 SQL 都"不可识别"。

### 3. 区分「数据输入」与「参数/水位输入」

判据（按顺序）：

1. **整条 SQL 没有 `FROM`** → 常量查询（`select '2026-09-01' as start_date`），参数输入；
2. 有 FROM，但**投影全是表达式**（没有一个裸列名）→ 水位/时间窗口查询，参数输入。
   覆盖 `SELECT MAX(ts) AS a`、`SELECT COALESCE(...) AS a, NOW() AS b`；
3. 其余（含 `SELECT id, name FROM t`、`SELECT m.id ... FROM t m LEFT JOIN ...`）→ 数据输入。

参数输入**不计入"多读汇入"判定**，并在报告里说明它被忽略。这条修正让
「水位 + 业务数据」两输入的常见写法从"不可迁移"变成"可全自动"。

### 4. JOIN：取主表 + 只保留主表列 + 如实标注丢掉的列

平台只做单表直连，**不可能**复现 JOIN 结果。之前"整条拒绝"导致大多数现场文件不可用，
但也不能假装能迁。采取第三条路：

- 主表 = `FROM` 后第一张表（驱动表）；
- 只保留**不依赖其它别名**的列：`m.id`、`IFNULL(m.x, ...)` 保留；
  `att.name`、`IFNULL(att.name, m.x)` 丢弃并计数；
- 写入步骤若声明了映射，按主表列**过滤**，避免生成"列数对得上、运行时报缺字段"的假草稿；
- 该表映射 `needsManualFix=true`（丢列会改变写入内容），`fullyAutomated=false`；
- 报告明确写出：「草稿只含主表 N 列，另有 M 列来自关联表**无法迁移**；
  若这些列必须保留，请在源库建视图后再同步」。

**为什么允许"不完整但可用"**：字典表补充的展示名（`att.name`）在很多项目里可以由
源库视图或后续加工补回；把它整条拒绝等于把这个文件判死。而是否接受丢列，
用户必须自己决定——所以草稿给全信息、状态标"需人工确认"。

### 5. 列映射的推导顺序

1. 写入步骤显式映射（三种写法）；
2. 否则从 TableInput 的 SELECT 列表推导**同名映射**（现场 `TableOutput` 常是
   `specify_fields=N`，即"按流字段写入"，本来就没有列清单）；
3. 都不行 → 空列 + 明确要求人工补全。

`SELECT *` 属于第 3 类：宁可让人填，也不猜列。

## 后果

现场 62 个文件实测（`_RealFileProbe` 一次性探针，验证后删除）：

| 指标 | 修复前 | 修复后 |
|---|---|---|
| 能解析出步骤的 .ktr | **0** | 全部 |
| 有表映射的文件 | 0 | **55** |
| 可全自动迁移（无任何人工项） | 0 | **22** |
| 无表映射的文件 | 62 | 7（全是 .kjb 作业，按设计不迁移编排） |

- 四川 5 个转换：全部可全自动（每表 21–50 列）；
- 浙江：`full_*` 与 `inc_*` 多数可全自动，JOIN 的文件按上式处理；
- 盐城：38 个文件中 30 个是 JOIN，现均产出可用草稿并标注丢列数；
- KJB 作业仍不迁移编排（报告提示对内部转换单独上传），这是既有设计。

## 风险与未验证

- SELECT 解析仍是**文本分析**，不是 SQL 语法树：CTE（`WITH`）、`UNION`、相关子查询
  仍判为不可自动处理（宁可让人填）；
- JOIN 的"主表判定"取 `FROM` 后第一张表：`FROM a, b`（隐式联结）这种写法会把 a 当主表，
  可能不准确——但这类 SQL 同样会被 `dependsOnOtherTable` 过滤掉 b 的列，不会静默出错；
- 真实文件只在本机验证，未覆盖 Kettle 其它版本（5.x/9.x）导出格式；如遇新格式，
  应按本 ADR 的方式补 fixture 而不是先改断言。

## 验收

- `RealWorldKettleShapeTest`（8 例，**全部用脱敏后的真实形状**）：
  无 `<steps>` 容器的步骤解析、水位查询不阻塞、常量水位、时间窗口、
  Doris Loader `<mapping>`、`<fields><field>` 包裹、JOIN 丢列过滤、旧写法兼容；
- 既有 27 例全部保留通过（其中 1 例按本 ADR 更新契约为"取主表 + 丢列 "）；
- 端到端（本机全栈）：上传 `case_info.ktr` → 报告 3 步/1 映射/50 列/needsFix=false；
  上传 ZIP（5 转换 + 1 作业）→ 5 条映射、KJB 不迁移；
  上传 `t_order_master_0.ktr` → 60 列 + 明示「5 列来自关联表无法迁移」；
  `/tasks?draftFrom=<id>` → 建任务弹窗预填表名 `sjtt_case.case_info` 与 50 列。
