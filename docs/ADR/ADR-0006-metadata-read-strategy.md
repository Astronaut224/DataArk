# ADR-0006：元数据只读读取策略（含 Doris Key 模型解析）

- 状态：已接受
- 日期：2026-11-24
- 关联：T003；`docs/API.md` §5

## 背景

T003 需要读取库表结构，为后续任务配置（T005）与核对（T008）提供依据。约束：

1. 只读，不得建表/改表/写数据；
2. 不得让接口变成任意 SQL 执行器或跨库探测工具；
3. Doris 的「Key 模型」决定更新语义，必须展示，否则用户无法判断补数风险；
4. 本机没有 Doris 实例，Doris 路径只能通过解析器单测 + MySQL 真实实例验证通用 SQL。

## 决策

### 1. 库名固定来自数据源配置

接口只接受 `datasourceId` 与 `table`，**不接受 `database` 参数**，从根源上避免“拿一个数据源扫全部库”。
库名为空时返回 400 并提示补充配置，不猜测默认库。

### 2. 标识符白名单 + 参数化

- 表名 `^[A-Za-z0-9_$]{1,64}$`，`SHOW CREATE TABLE` 前先校验再用反引号包裹；
- 其余查询全部使用 `PreparedStatement` 占位符；
- 读取器只执行代码内固定 SQL，不接受任何外部 SQL 片段。

### 3. MySQL 与 Doris 共用 information_schema，差异做降级

- 列信息：MySQL 用 `column_type`/`column_key`；Doris 的 information_schema 可能不含这些列，
  查询失败时自动降级为 `data_type`（键信息改由 Key 模型提供）；
- 表元信息：`engine` 列同样采用「先查完整、失败再降级」；
- 索引：仅 MySQL 查询 `information_schema.statistics`；Doris 无二级索引，`indexes` 返回空数组；
- 视图：`table_type=VIEW` 原样返回，列可正常读取。

### 4. Doris Key 模型：解析 SHOW CREATE TABLE

Doris 的 information_schema 不暴露 Key 模型，因此执行 `SHOW CREATE TABLE` 并解析：

- `(UNIQUE|DUPLICATE|AGGREGATE) KEY(...)` → 模型类型与 Key 列；
- `DISTRIBUTED BY HASH(...) BUCKETS n` → 分桶列与桶数；
- `"replication_num"` → 副本数。

解析器是纯函数（`DorisDefinitionParser`），用固定 DDL 样例覆盖 5 个用例，包括非 OLAP DDL 返回空。
解析失败时 `keyModel=null`，界面显示「未解析出 Key 模型」而不是编造结论。

### 5. 边界与防护

- 列数上限 500，`truncated=true` 提示；
- 查询超时取 `dataark.probe.read-timeout-ms`（默认 5s），避免慢库拖住请求；
- 远端失败映射为 502 `METADATA_READ_FAILED`，原因只保留异常类型/SQLState/vendor code；
- 元数据接口与连接测试共用 `ConnectionTargetGuard`（主机/端口/库名/云元数据地址/白名单）。

## 后果

- 前端「结构」入口直接调用两个只读接口，无缓存；表很多时首屏只展示列表，结构按需加载；
- 新增数据库类型（如 PostgreSQL）时需要新的读取器实现，不能直接复用 MySQL 方言；
- **Doris 路径已于 2026-11-24 在真实 Doris 3.1.4-rc02 验证**（自建临时库，验证后已删除）：
  `tables` 返回 `orders/BASE TABLE`；`schema` 返回 4 列（Doris 类型 `bigint(20)`、`decimalv3(10, 2)`），
  `keyModel={type:UNIQUE, keyColumns:[id], distributionColumns:[id]}`，`indexes=[]`，
  `ddl` 为真实 `SHOW CREATE TABLE` 原文；`columnKey` 由 Doris 报为 `UNI`；
  `BUCKETS AUTO` 时 `buckets` 为 `null`（生成器只解析数字桶数，属预期，界面展示为“自动”）。
- 统计行数（`table_rows`/`estimatedRows`）不能用于核对结论，核对必须实查（T008）。
