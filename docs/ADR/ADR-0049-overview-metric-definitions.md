# ADR-0049：运行总览指标的口径与"未接入"约定

- 状态：已采纳（V0.3.0）
- 日期：2026-11-30
- 相关：`backend/.../overview/OverviewService.java`、`backend/.../task/run/{TaskRunService,RunMetricSampleRepository}.java`、`backend/.../flink/FlinkRestClient.java`、`docs/metrics/overview-metrics.md`

## 背景

运行总览要回答"现在正常吗"，就必须有数字。但平台的可观测数据并不完整：

- `sync_task_run` 只有状态与时间，**没有**读取行数、延迟、吞吐；
- Flink **作业级** metrics 只暴露 23 个 id（checkpoint/重启/uptime 一类），没有任何行数字段（本项目实测确认）；
- 引擎侧之前也没有采集代码。

于是有两种做法：填个看起来合理的数，或者如实说"没有"。前者会让首页变成装饰品，出故障时反而误导人。

## 决策

### 1. 三个状态，不允许"用 0 冒充没有"

每项指标返回 `{value, state, unit, definition, reason}`：

| state | 含义 | 界面 |
|---|---|---|
| `OK` | 有真实来源，且窗口内有数据 | 显示数值 + 口径 |
| `NOT_AVAILABLE` | 平台确实没有这个数据 | 显示「未接入」+ 原因 |
| `NOT_CONFIGURED` | 依赖的组件未配置（如引擎） | 显示「引擎未配置」 |

**硬约定：`value=null` 与 `value=0` 必须区分。** 0 表示"确实处理了 0 行"，null 表示"没采集到"。

### 2. 指标来源与口径（V0.3.0 起全部真实）

| 指标 | 来源 | 口径 |
|---|---|---|
| 处理记录量 | `sync_run_metric_sample.rows_delta` 按窗口求和 | **窗口内 Source 读取行数的增量**，不是新增目标行数，也不是 Doris 落库成功数 |
| 增量延迟 | 采样表最近一条 `cdc_lag_ms` | Flink CDC 源算子 `currentFetchEventTimeLag`（当前时间 − 最近事件时间），取各 subtask 最大值 |
| 吞吐趋势 | 采样表按小时 `SUM(rows_delta)` | 小时桶内有采样才画点，**不补 0** |

采集链路：`RunStatusScheduler`（30s）→ `TaskRunService.collectMetrics()` → `FlinkRestClient.jobMetrics()` → 落 `sync_task_run`（最新快照）+ `sync_run_metric_sample`（时间序列）。

### 3. 为什么要有采样表

`sync_task_run` 上的三列是"最新快照"，能回答"现在多少"，回答不了"过去 24 小时处理了多少"。
采样表按 30s 一条记录 `(run_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms)`，
保留 7 天（每次采集顺手清理更早的）。

`rows_delta` 在**写入时**算好，而不是查询时对累计值做差分：
- 差分查询需要窗口函数，SQLite 上语句复杂且慢；
- 采集中断（服务重启）后，差分会在缺口处算出虚高尖峰；
- 作业重启后累计值归零，写入时可以直接判负为"重新计数"，不写负数。

### 4. 为什么延迟取最大值而不是平均

延迟回答的是"此刻能不能接受"。一次 30 秒的卡顿如果被平均进 24 小时，会变成几毫秒，
曲线永远是绿的——这不是观测，是自我安慰。

### 5. 指标名必须按后缀发现，不能写死前缀

Flink 的算子级指标 id 形如 `Source__Flink_CDC_Event_Source__mysql.currentFetchEventTimeLag`，
前缀由 pipeline 里的 source 名拼成。写死前缀换个任务就取不到，所以实现里先列全部指标再按后缀匹配。

## 后果

**正面**
- 首页三个数字都有真实来源与采集时间；没有数据时明确显示"未接入 + 原因"，排障时不会被假数带偏。
- 采样表让趋势、窗口吞吐成为可能，后续加更多指标（背压、checkpoint 时长）只需扩展采样列。

**负面 / 代价**
- 采样表会增长：7 天 × 每 30s 一条 × 运行数。已加 `sampled_at` 索引与定期清理。
- 指标采集失败会被静默跳过（只记 debug 日志）：这是刻意的——观测链路不能反过来影响同步主链路，代价是"采集坏了没人喊"，需要运维看首页的采集时间。
- `processedRows` 是"Source 读取"而非"落库成功"，两者可能不一致（Sink 过滤、Unique Key 合并）；**不能拿它做对账**，对账有专门的核对作业。

## 踩坑记录（实现期真实问题）

1. **SQLite 的 `getObject` 类型不稳定**：值较小时返回 `Integer`，`(Long)` 强转抛 `ClassCastException`，被上层 `catch (RuntimeException)` 吞掉 → 页面一直显示"未接入"。统一改为 `getLong + wasNull()`。
2. **迁移版本号冲突**：新迁移脚本必须取当前最大版本号 +1（当时是 V022），且 `target/classes` 里的旧副本要清掉，否则启动时历史表主键冲突。
3. **`rs.getObject("queue_seq")` 一类的强转**：同一类问题的历史版本，说明这个坑踩过不止一次。

## 验证

- `OverviewSummaryApiTest`：5 用例，含"空库 → NOT_AVAILABLE 且 value 不存在"、"有采样 → 200 行 / 0.5 秒 / 趋势点"。
- 本地全栈实测：`loop-orders-cdc` 运行中，采集到 `sourceReads=29 / cdc_lag=480ms`，总览 KPI 显示 **29 行**、延迟 **0.5 秒**，趋势图渲染出真实折线。
