# ADR-0064：受限 SQL 表输入作为现有 ETL 的编译前端

- 状态：已采纳（2026-12-29）
- 相关：[ADR-0061 受限 ETL 表达式](ADR-0061-etl-constrained-expressions.md)、
  [ETL-SQL-TABLE-INPUT-SPEC](../ETL-SQL-TABLE-INPUT-SPEC.md)、
  [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md)
- 影响面：`dataark-engine` 的 ETL 编译门面、`dataark-server` 的 ETL 校验/保存/任务版本、
  `frontend` 的单表 ETL 面板；不改变执行架构、函数白名单与生产开关默认值

## 背景

V1.1 的 ETL 只有结构化构建器：计算列 + 行过滤。熟悉的 Kettle「表输入」用户希望直接写
单表 `SELECT` 完成选列、别名、计算与过滤；但平台的三路口径（实时 CDC、补数、核对）
建立在同一份受限 AST 上，不能新增任意 SQL 执行通道。

批次 S 要解决的是**输入方式**，不是开放 SQL 能力：把受限单表 `SELECT` 编译回现有
`columns` + `computedColumns AST` + `filter AST`，之后仍走 CDC、MySQL 补数与核对。

## 决策

### 1. 唯一新门面与 AST 真源

在 `dataark-engine` 新增公共门面 `SqlTableInputCompiler`（与 `ExpressionCompiler` 并列），
输入 SQL 原文、当前源表、源列（类型/可空性）、目标写入列与 L4 校验器；输出既有形态的
列映射、计算列 AST、过滤 AST、双渲染文本、聚合 L4 与结构化诊断。

- SQL 层只解析 `SELECT` 列表 / `FROM` / `WHERE` 骨架与子句白名单；
- 每个投影表达式与 WHERE 复用 `RestrictedExpressionParser`、`TypeChecker`、
  `ExpressionCompiler` 与既有渲染器，**不建第二份函数表/类型表/渲染器**；
- 运行期只读持久化 AST，不重新解析 SQL 原文；SQL 原文只做回显、审计与保存/校验时重编译。

### 2. 受限语法与产品边界不扩大

- 一期只接受单条 `SELECT ... FROM 当前源表 [WHERE ...]`，末尾分号可省略；
  注释、多语句、JOIN、逗号连接、子查询/派生表、CTE、UNION、GROUP BY/HAVING/ORDER BY/
  LIMIT/OFFSET、DISTINCT、聚合、窗口、DML/DDL、文件导出与锁定子句在 SQL 层拒绝（`E4xx`）。
- `*` 按源表当前列展开；裸列形成列映射，可省略别名；非裸列表达式必须声明目标列名；
  目标列缺失/重复/覆盖不全按目标列问题处理（`E320/E340/E405/E406`）。
- WHERE 仅引用源表字段（可引用未投影源列）；引用 SELECT 别名或计算列给专门的
  `E310`（F6 产品边界，不是引擎限制）。
- 表达式层继续执行 F3/F4/F5、可空列、函数白名单与类型规则；SQL 入口不绕过任何一条。
- SQL 文本上限 8000 字符，超限在解析前拒绝（`E400`）。

### 3. 服务端重新派生与版本化

- 路由 ETL 配置增加可选 `inputMode`（`BUILDER` 默认 / `SQL`）与 `sqlText`；
  旧 JSON/旧请求缺省即 `BUILDER`，无 DDL 迁移，不改变未使用 SQL 模式的 YAML 输出。
- **保存/校验时服务端重新解析 SQL**，重新生成列映射、计算列 AST 与过滤 AST；
  客户端提交的派生字段不采信，也不覆盖服务端结果。
- 派生结果写入同一份不可变任务版本 JSON；修改 SQL 生成新版本，旧版本继续用旧规则。
- SQL 模式仍受 `dataark.etl.enabled` 服务端 403 闸门、权限与审计约束；生产默认仍为 `false`。

### 4. 复用既有治理

派生后的列映射/计算列/过滤 AST 进入现有 `EtlChangeClassifier`、影响预览、高风险确认、
四种存量策略与保存点结构拦截。SQL 原文、空白、大小写或可选 AS 的格式差异若派生结构等价，
不误判为实质变更；过滤或映射来源变化仍须被分类并可触发高风险确认。

### 5. 校验与样本试算

- 校验响应保留四态结论与结构化问题（码/字段/位置/原因/建议），并返回 SQL 派生预览：
  规范化 SQL、全部输出列（映射 + 计算列）及其 CDC/MySQL 文本、过滤双渲染。
- 样本试算仍由平台从已校验 AST 渲染只读 SQL，**不执行用户原文**；SQL 模式展示全部输出列
  与每行过滤标记，沿用现有行数/超时/并发限额与审计。

## 备选方案与否决

| 方案 | 否决原因 |
|---|---|
| 直接把用户 SQL 交给 Flink SQL / 源库执行 | 新增执行通道与信任边界，破坏实时/补数/核对同源；JOIN/聚合也不属 S |
| 在服务端另写一套 SQL 函数/类型规则 | 会与既有白名单漂移，无法构造性保证双侧语义一致 |
| 把 SQL 原文作为任务唯一执行输入 | 解析器演进会改变历史版本行为；违反 AST 唯一真源与不可变版本约束 |
| 只在前端隐藏 SQL 入口，不做服务端重编译 | 客户端可绕过；保存路径必须不信任客户端派生字段 |

## T01/T02 结果：离线 PoC（已验证范围）

日期：2026-12-29。环境：本机 JDK 21.0.11、Maven 3.8.8；Flink CDC 3.7.0 / Flink 1.20.1
使用本地已解压发行包（通过 `DATAARK_ENGINE_FLINK_CDC_HOME` 与
`DATAARK_ENGINE_FLINK_HOME` 指定）。

复跑命令（把两个目录替换为本机实际路径）：

```bash
DATAARK_ENGINE_FLINK_CDC_HOME=<flink-cdc-3.7.0-1.20 目录> \
DATAARK_ENGINE_FLINK_HOME=<flink-1.20.1 目录> \
mvn -o -B -f backend/pom.xml -pl dataark-engine -am \
  -Dtest=SqlTableInputCompilerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

真实输出摘要：

```text
Tests run: 9, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.495 s
BUILD SUCCESS
```

这次 PoC 覆盖并断言了：

1. 直通列 / 列别名 / `*` / `ROUND` 与 `UPPER` 表达式列 / 可选 WHERE / 尾分号 →
   派生同形 AST 与列映射；
2. 同一 AST 的 CDC 与 MySQL 双渲染文本来自一次 `ExpressionCompiler`；
3. 真实 `CdcClasspathL4Validator` 对最小 SQL 派生的表达式做**离线编译**并通过
   （测试未跳过、`l4Verified()=true`）；**没有提交任何 Flink 作业**；
4. 四类基础类型（INT/BIGINT/DECIMAL/VARCHAR）与 ROUND/UPPER 的最小路径；
5. 错表、JOIN/子查询/注释/多语句/聚合/排序/限制、非裸列缺别名、目标写入列缺失、
   WHERE 引用别名、可空算术、裸除法、数值转字符串 CAST 的稳定诊断。

真实 L4 不可用时的口径：`L4Result.available=false` → `E200`，状态
`L4_UNAVAILABLE`，保存路径拒绝；不得把“没跑 L4”写成通过。

### 复杂度、缺口与工期回报

- 引擎 SQL 门面约 700 行 + 测试；服务端派生/校验/版对接约 500 行；前端面板与 payload
  约 300 行。主要复杂度不在 SQL 语法，而在**保存期重派生、四点口径一致与既有治理复用**。
- T03–T06 的主链（映射/别名/`*`、表达式、WHERE、试算全输出预览）、T07 互转（服务端只读
  `/api/v1/etl/convert` + 前端确认后应用）与 T08 的版本/变更/影响预览接入已落到代码；
  构建器→SQL 复用既有 `CdcRenderer` 生成文本，再经 SQL 门面重新编译验证；SQL→构建器复用
  派生结果。转换失败时列问题并保留原配置，不静默切换。
- **T09 真机端到端已执行并通过（2026-12-29）**：在隔离的 MySQL 8.0.46 + Doris 3.1.4 +
  Flink 1.20.1（Flink CDC 3.7.0-1.20）栈上，真实 CDC 作业 RUNNING；快照 8 行、增量
  INSERT/UPDATE、过滤跨越出/回、DELETE、savepoint 停止、补数恢复与 0 差异核对共
  97 项断言通过。证据见 [T09 真机验收证据](../evidence/T09-sql-e2e-2026-12-29.md) 与
  [原始日志](../evidence/t09-sql-e2e-2026-12-29.txt)。
- 映射列与计算列交错时，T09 的目标表按 SQL `SELECT` 交错顺序建列，真实写入后逐列值核对通过，
  未发现列序或按名写入偏差。

## 后果

- 正向：用户可用熟悉的单表 SELECT 表达现有白名单内能力；执行、补数、核对与治理仍共享
  同一 AST 与渲染，降低“SQL 入口另起口径”的风险。
- 代价/限制：S 不是任意 SQL，也不是 Kettle 完整表输入；SQL 只作为输入元数据，修改或
  解析器升级不改变已保存版本语义；`LIMIT` 等仍被拒绝，样本限制由只读通道控制。
- 生产门禁不因本 ADR 放宽：`dataark.etl.enabled` 仍由发布负责人决定，S1/S2 与 R 批次
  的可靠性门禁仍独立。

## 验证状态（严格分级）

| 项 | 状态 | 证据 |
|---|---|---|
| SQL→AST→双渲染 | 已验证 | `SqlTableInputCompilerTest` 9/9；引擎回归通过 |
| 真实 Flink CDC L4 离线编译（最小子集） | 已验证 | 上述真实发行包命令，9/9 未跳过 |
| 服务端校验/保存/版本/互转 API | 已验证（单元/集成，metadata/L4 为 mock） | `EtlValidateApiTest` 11/11、`EtlSqlModeApiTest` 7/7、`EtlDisabledApiTest` 3/3；全量后端 825/825 |
| 前端组件/typecheck/build | 已验证 | `pnpm typecheck`、`pnpm build`；全量前端 326/326；UI 门禁通过 |
| 真实 MySQL+Doris+Flink CDC 三路一致（快照/增量/过滤跨越/补数/核对；SQL 交错投影列序） | 已验证（T09 真机） | 97 项 PASS、0 项 FAIL，`EXIT=0`；[证据](../evidence/T09-sql-e2e-2026-12-29.md) |
| 构建器↔SQL 完整互转（T07） | 已验证（转换 API + 前端确认流；metadata mock） | `EtlSqlModeApiTest` 7/7；前端 `etl-config-panel` 14/14、`task-etl-payload` 4/4；全量 825/825、326/326 |

## 相关文档

- [ETL-SQL-TABLE-INPUT-SPEC](../ETL-SQL-TABLE-INPUT-SPEC.md)
- [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md)
- [ADR-0061](ADR-0061-etl-constrained-expressions.md)
- 复跑脚本：[tests/etl-sql-poc/run.sh](../../tests/etl-sql-poc/run.sh)
- 真机验收脚本与说明：[tests/e2e-sql/README.md](../../tests/e2e-sql/README.md)
