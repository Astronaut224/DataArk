# ADR-0056 MySQL 8.4 源库支持：实测可用，此前的"不支持"判断有误

- 状态：已接受（**已实测闭环**：MySQL 8.4.5 + flink-cdc 3.7.0-1.20 官方连接器，快照与增量均通过）
- 日期：2026-12-04
- 关联：`docs/ADR/ADR-0007-cdc-engine-boundary.md`（第 4 条再次修正）、
  `docs/RUNBOOK.md` §6.5.1

## 背景与两次判断

现场反馈「平台似乎只支持 8.0.x，8.4 因为语法不支持」。围绕这件事，本项目先后得出过三个结论，
前两个都是错的，记在这里是为了不再重复：

| 时间 | 结论 | 依据 | 对错 |
|---|---|---|---|
| 原始文档 | 8.4 不能用：`SHOW MASTER STATUS` 被移除，Debezium 仍用它 | 版本迁移说明 | **错**：Debezium 会先探 `SHOW BINARY LOG STATUS`，失败才回落 |
| 2026-12-04 上午 | 8.4 不能用：`binlog_format` 变量被移除，连接器校验器要求它 | MySQL 8.4 手册 + 反编译 | **仍错**：真实 8.4.5 里该变量**还在**（值为 ROW） |
| 2026-12-04 下午 | 8.4 可用，无需补丁 | 真实 8.4.5 端到端跑通 | 已实测 |

## 取证（这次是实测，不是查文档）

用 MySQL 8.4.5（Windows 归档包，端口 13307，`--log-bin --binlog-row-image=FULL --server-id=2`）验证：

```sql
SELECT VERSION();                                -- 8.4.5  MySQL Community Server - GPL
SHOW GLOBAL VARIABLES LIKE 'binlog_format';      -- binlog_format = ROW   ← 变量确实还在
SHOW GLOBAL VARIABLES LIKE 'log_bin';            -- ON
SHOW GLOBAL VARIABLES LIKE 'binlog_row_image';   -- FULL
```

用**官方未打补丁**的 `flink-cdc-pipeline-connector-mysql-3.7.0-1.20.jar` 跑 pipeline
（mysql source → values sink，`-t local`，`server-time-zone: GMT+08:00`）：

```text
CreateTableEvent{tableId=ark_demo.orders, ...}
DataChangeEvent{... after=[2, 20.00], op=INSERT}     ← 全量快照
DataChangeEvent{... after=[1, 10.00], op=INSERT}
INFO: Connected to host.docker.internal:13307 at binlog.000001/1681 (sid:5601, cid:26)
DataChangeEvent{... after=[3, 33.33], op=INSERT}     ← 作业运行中插入，增量实时捕获
```

即 `MySqlValidator.validate()` 的五个检查（version → binlogFormat → rowImage →
rowValueOptions → timeZone）在 8.4.5 上**全部通过**。过程中唯一真实报错是
`server-time-zone` 不匹配（源库 +08:00、配置写 UTC），而这个问题平台早已通过数据源上的
「服务器时区」+ 提交时探测解决（ADR-0054）。

## 决策

### 1. 平台不按版本设墙，也不按版本猜

删掉基于版本的判定（`MysqlSourceVersions` 已移除）。判据回归**源库实际能力**：

- `binlog_format` 读得到且为 `ROW` → 通过；
- 读得到但不是 `ROW` → 阻断（给出 `SET GLOBAL binlog_format='ROW'`）；
- **读不到**（该版本真的移除了这个变量）→ 阻断，并给两条出路：升级到不再读取该变量的连接器版本，
  或改用仍保留该变量的源库版本；
- 完全读不到任何变量 → `UNKNOWN`，写"无法判定"，不默认通过。

这样将来任何版本（8.4.x / 9.x / 其他发行版）都不需要改平台代码：
变量在就放行，变量没了就报清楚原因。

### 2. 不随仓库携带厂商补丁

排查过程中曾实现过一个"改 `MySqlValidator` 跳过该检查"的本地补丁（含编译脚本与桩类），
验证其可行后**已于 2026-12-04 按要求删除**，原因是：8.4.5 实测不需要它，
长期保留一个厂商包分叉只会增加维护面与"忘了删"的风险。

若将来真有版本移除了 `binlog_format` 导致 CDC 起不来，正确做法是**升级连接器**
（上游加"变量不存在则跳过"的判断），而不是在本仓库养一个改过的 jar。
真要临时自救，届时按需重建补丁即可，不必常驻仓库。

### 3. 修掉文档里所有"8.4 不能用"的说法

`RUNBOOK` §6.5.1 / §6.16.2、`DEPLOY-CROSS-NET` §9.6、`ADR-0007` 第 4 条，
以及本 ADR 的前身版本，全部改为"8.0.x 与 8.4.x 均支持，8.4.5 已实测"。

## 后果

- **正面**：现场可以直接用 8.4 源库，不需要补丁、不需要让 DBA 降版本；
  平台也不再因为"版本号"误报——判定只看真实能力；仓库里也不留厂商包分叉。
- **边界**：本次实测的是 **8.4.5**。8.4 早期补丁版（8.4.0~8.4.4）未逐个验证，
  但它们同属 8.4 系列、`binlog_format` 未被移除；若某个版本真的移除了，预检会直接指出来。
- **教训（写在最显眼处）**：**手册推断不能代替实测**。这一轮先按手册得出"变量已移除"，
  又据此反编译"证明"连接器会崩，逻辑自洽但前提是错的，差点把一个不存在的限制写进产品、
  还配套了补丁与文档。今后凡涉及"某版本能不能跑"，必须拿真实实例跑一次再下结论。
