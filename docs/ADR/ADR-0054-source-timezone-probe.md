# ADR-0054 源库时区探测：不再把 server-time-zone 写死成 UTC

- 状态：已接受
- 日期：2026-12-03
- 关联：`docs/ADR/ADR-0007-cdc-engine-boundary.md`（实测修正第 3 条）、`docs/RUNBOOK.md` §6.6.5、现场事故 2026-12-03

## 背景

现场源库是 MySQL `+08:00`，平台提交后作业反复重启，JM 日志：

```text
org.apache.flink.table.api.ValidationException: The MySQL server has a timezone offset
(28800 seconds ahead of UTC) which does not match the configured timezone UTC.
Specify the right server-time-zone to avoid inconsistencies for time-related fields.
```

连锁后果：

1. 作业启动即失败 → Flink 按默认重启策略无限重试；
2. 用户点「停止」→ stop-with-savepoint 需要一次全量 checkpoint，而 source 任务不在运行
   → `CheckpointException: Not all required tasks are currently running` → 保存点永远拿不到；
3. 平台按设计保持 `STOPPING`（作业还在），直到 10 分钟超时判 `FAILED`；
4. 用户只能登录服务器 `curl` Flink 才能把作业停掉。

根因不在“时区没配对”，而在**平台把 `server-time-zone` 硬编码成 `UTC`**（原
`TaskSpecAssembler` 直接传字面量），而这个值本应是源库的事实。

## 决策

### 1. 提交时从源库探测，而不是猜

`SourceTimeZones.detect()` 用平台统一的 JDBC URL 执行：

```sql
SELECT TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(), NOW())
```

平台的 URL 固定 `connectionTimeZone=SERVER + forceConnectionTimeZoneToSession=true`
（见 `MysqlJdbcUrls`），所以会话时区 = 服务器时区，差值与 Debezium 的校验口径一致。

### 2. 输出纯偏移 `GMT+08:00`，不用缩写

Debezium 用 `TimeZone.getTimeZone(...)` 解析。`Asia/Shanghai` 可以，`CST` 有歧义
（Java 会解析成美国中部时间），因此统一输出 `GMT±HH:MM`（0 输出 `UTC`）。

### 3. 优先级：数据源配置 > 平台环境变量 > 探测 > UTC

- **数据源上可配**（推荐）：`sync_datasource.time_zone`，在「数据源」页面填「服务器时区」。
  时区本来就是某个库的属性，页面配置比改服务器环境变量省事，也不会张冠李戴
  （同一平台可能连多个时区的 MySQL）。
- **平台级环境变量** `DATAARK_ENGINE_SOURCE_TIME_ZONE` 作为过渡/兜底。
- 都没配 → 提交时探测源库。
- 探测失败（网络不通、账号无权限）回退到配置值/UTC，并打 `WARN`，不阻断提交——
  但日志里明确写出“若源库不是该时区，CDC 会在启动时报 timezone offset 不匹配”。

保存数据源时用 `ZoneId` 校验：`CST` 这类缩写直接 400，把错误提前到填表阶段，
而不是等作业启动后崩溃重启。

### 4. 预览不探测

任务保存/试校验时的 YAML 预览用占位密码，无法连库，因此使用配置值（未配置为 UTC）。
真正提交时才探测。这一点写进代码注释与本 ADR，避免误以为预览就是提交值。

## 后果

- **正面**：`+08:00`、`+05:30`、UTC 等源库都能直接提交成功，不再需要人工猜时区；
  提交路径多一次只读查询（毫秒级，索引无关）。
- **边界**：源库时区在作业运行期间变化（极少见）不会自动跟随，需要重新提交任务；
  探测失败仍可能退回错误时区，但日志有明确告警。
- **不做**：不把时区写进任务版本快照（时区是数据源属性，不是配置版本）。
