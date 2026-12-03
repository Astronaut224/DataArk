# ADR-0016：G14 + L12 真实端到端验证的结论（含 4 个被真实环境抓到的缺陷）

- 状态：已接受
- 日期：2026-11-24
- 关联：`docs/PRD.md` §6.6 G14、§6.11 L12；`docs/ADR/ADR-0013`、`ADR-0015`

## 背景

T007（补数）与 T008（核对）的自动化测试全部用的是假实现（假读取器、假 Stream Load 客户端、假引擎）。
这类测试能证明「逻辑自洽」，但**证明不了对外部系统的协议与语义正确**。B05 那次已经吃过一次亏
（Stream Load 用 POST，桩测试全绿，真机 100% 失败）。

因此本轮把 G14（真实补数）与 L12（真实逐键核对）合起来跑一次，环境：
- 源：`mysql:8.0` 容器（隔离，端口 13306），表 `orders` 5000 行，`amount DECIMAL(10,2)`，`created_at TIMESTAMP`；
- 目标：真实 Doris `3.1.4`（FE 8030 / BE 8040），隔离库 `dataark_e2e`，`UNIQUE KEY(id)`；
- 平台：真实 `dataark-server.jar`（端口 18081、独立 SQLite、测试主密钥）。

## 结论（都通过，但过程抓到 4 个真缺陷）

### 最终结果

| 项 | 结果 |
|---|---|
| G14 补数 | 4 分片全部 SUCCEEDED，`rowsLoaded=5000`（每片 read=loaded=1250），耗时 18.2s |
| L12 全量核对 | 5000/5000 行、5000/5000 键，缺失/多余/字段差异均为 **0**，耗时 1.0s |
| L12 截断核对 | 100/100 键，`truncated=true`，计数为 0（排序修复后不再出现假差异） |
| L12 单日范围 | 2026-11-02 当天 631 行两侧一致 |
| 差异检出能力 | 故意注入 3 类差异 → 精确报 `missing=1 extra=1 field=1`，样本含键/列/两侧原值 |
| 截断下的真实差异 | 前缀内删 1 键 → 精确报 `missing=1`（修复前会报 50/50 假差异） |

## 被真实环境抓到的缺陷（均已修复）

### 1. Stream Load label 每分片一个 → 第 2 批起被静默丢弃（**丢数据**）

- 现象：每片 `rowsRead=1250` 但 `rowsLoaded=1000`，5000 行只进了 **4000 行**；
- 原因：label 形如 `dataark_bf_{job}_{shard}`，一片多批时第 2 批复用同一 label，
  Doris 返回 `Label Already Exists`（被当作幂等成功）→ 整批被丢弃，**不报错**；
- 修复：label 改为 `dataark_bf_{job}_{shard}_{batch}`，批次序号**每次尝试从 0 重新编号**；
- 配套：读取必须 `ORDER BY <分片列>`，否则重试时批次边界会变，label 去重就不再等价于幂等；
- 回归护栏：`BackfillApiTest.usesDistinctLabelPerBatch`（断言 6 个 label 互不相同、行数累加 12）。

> 这是本轮最有价值的发现：自动化测试（假 loader 每次返回成功）永远发现不了它。

### 2. 补数 JDBC URL 硬编码 `serverTimezone=UTC` → TIMESTAMP 整体 +8 小时

- 现象：源 `2026-11-01 00:02:17` 写进 Doris 变成 `08:02:17`；
- 原因：Connector/J 把 TIMESTAMP 当作 UTC 时刻再转成 JVM 时区（宿主机 +08）；
- 修复：统一到 `MysqlJdbcUrls`，固定 `connectionTimeZone=SERVER + forceConnectionTimeZoneToSession=true
  + preserveInstants=false`，即**按 MySQL 会话时区渲染墙上时间**，与运维在客户端看到的一致；
- 为什么不用 UTC：Doris 的 `DATETIME` 是无时区墙上时间，按 UTC 渲染会把时区偏移写进数据。

### 3. 核对 JDBC URL 给库名加了反引号 → `Unknown database '`dataark_e2e`'`

- JDBC URL 的路径段不是 SQL 标识符，反引号会被当作库名一部分；
- 修复：统一构造器只做百分号编码，不加任何引号。

### 4. 截断时未排序 → 报出大量假差异

- 现象：`maxKeys=100` 时两侧各取任意 100 行，报 `missing=50 extra=50`；
- 原因：无 `ORDER BY`，两侧扫描的是不同键集合；
- 修复：扫描按**组合键排序**，截断时两侧落在同一键前缀，差异才有意义；
- 文案：截断时明确写「计数只覆盖已扫描的键前缀，不能当作全表结论」；
- 回归护栏：`JdbcReconcileRowSourceTest`（断言 `ORDER BY` 与 `LIMIT maxKeys+1`）。

## 得到的教训（写进做法）

1. **假实现测试只能证明逻辑，不能证明协议/语义**：Stream Load 的 label、URL 参数、时区策略
   都是「桩测试看不见」的地方，关键链路必须对着真实系统跑一次；
2. **时间字段是最容易错、最难发现的一类**：+8 小时既不报错也不影响行数，只有逐键核对或人工比对才看得见；
3. **「已成功」的语义要盯住计数**：`rowsRead ≠ rowsLoaded` 是丢数据的强信号，
   本轮正是靠这两个数字不等才顺着查到 label。

## 遗留

| 编号 | 内容 | 级别 |
|---|---|---|
| B23 | 真实 E2E 目前靠人工搭环境执行，未纳入 CI/常规门禁 | P1 |
| B24 | 核对对大表是全量扫描（B21 相关），E2E 未覆盖百万级数据量与耗时 | P2 |
