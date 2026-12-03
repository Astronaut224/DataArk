# 运行总览指标口径（V0.3.0）

> 接口：`GET /api/v1/overview/summary?window=24h`（只读、登录可读）
> 体系：`backend/dataark-server/.../overview/OverviewService.java`
> 原则：**没有可靠来源就不给数**——返回 `value: null` + `state: NOT_AVAILABLE` + `reason`，界面显示"未接入"。

## 1. 状态语义

| state | 含义 | 界面表现 |
|---|---|---|
| `OK` | 有真实数据来源且在窗口内 | 显示数值 |
| `NOT_AVAILABLE` | 平台未采集该指标 | 显示"未接入" + 原因，**不显示 0** |
| `NOT_CONFIGURED` | 引擎未配置（如 Flink 未接入） | 显示"引擎未配置" |
| `NOT_TESTED` | 尚未检测（保留值） | 显示"未检测" |

## 2. 已实现指标（有来源）

| 字段 | 口径 | 来源 |
|---|---|---|
| `tasks.total` | 全部任务数 | `sync_task` 行数 |
| `tasks.running` | 存在状态为 `SUBMITTING/RUNNING/STOPPING` 的最新运行的任务数（一任务计一次） | `sync_task_run` 每任务最新一行 |
| `tasks.queued` | 最新运行为 `QUEUED` 的任务数 | 同上 |
| `tasks.failed` | 最新运行为 `FAILED` 的任务数（与 `abnormalTaskCount` **同口径**） | 同上 |
| `tasks.stopped` | `total - running - queued - failed`（下限 0），即其余任务 | 计算 |
| `abnormalTaskCount` | `tasks.failed`：最近一次运行失败的任务数，去重 | 同上 |
| `datasources.total/mysql/doris` | 按 `sync_datasource.type` 计数 | `sync_datasource` |
| `datasources.up/down/unknown` | 按**最近一次检测**的 `status` 计数 | `sync_datasource.status` + `last_checked_at` |
| `reconciliation.checked/passed/failed` | 窗口内 `ended_at` 已落定、状态为 `SUCCEEDED`（通过）/ `DIFF_FOUND`+`FAILED`（未通过）的核对作业数；`PENDING`/`RUNNING`/`CANCELED` **不计入** | `sync_reconcile_job` |
| `reconciliation.lastFinishedAt` | 窗口内最近一次核对的 `ended_at` | 同上 |
| `backfill.active` | 状态为 `PLANNED`/`RUNNING` 的补数作业数 | `sync_backfill_job` |
| `backfill.failedShards` | 窗口内创建的补数作业累计 `failed_shards` | 同上 |
| `capacity.*` | 直接复用 `/api/v1/engine/capacity` 的服务实现（Flink 集群真实 slot / 内存） | Flink REST（经引擎客户端） |
| `capacityState` | `configured=true` → `OK`；`configured=false` → `NOT_CONFIGURED`；查询抛错 → `NOT_AVAILABLE` | 同上 |
| `recentRuns` | 每任务最新运行，按创建时间倒序，取 10 条 | `sync_task_run` |
| `abnormalTasks` | 最新运行为 `FAILED` 的任务，取 10 条，带 `message` 原文 | 同上 |
| `recentReconciliations` / `recentBackfills` | 最近 10 条核对 / 补数作业 | 对应表 |

### 为什么"任务运行状态"取最新一行
`sync_task_run` 没有"每任务当前状态"列，最新插入的一行即当前态（同一任务同一时刻只允许一个活跃运行，数据库有部分唯一索引兜底）。用 `MAX(rowid)` 而非 `MAX(created_at)`：时间以 `Instant.toString()` 存储会省略末尾 0，字符串比较与真实时间不一致（`RunRepository.findQueued` 已记录过同一坑）。

## 3. 指标采样（V0.3.0 第二轮起，三项全部真实）

采集链路：`RunStatusScheduler`(30s) → `TaskRunService.collectMetrics()` → `FlinkRestClient.jobMetrics()` → 写 `sync_task_run`（最新快照）+ `sync_run_metric_sample`（时间序列）。

| 字段 | 来源 | 口径 |
|---|---|---|
| `metrics.processedRows` | `SUM(rows_delta)` over 窗口 | **窗口内 Source 读取行数的增量**；不是新增目标行数，也不是 Doris 落库成功数 |
| `metrics.cdcLagSeconds` | 最近一条采样的 `cdc_lag_ms` / 1000 | Flink CDC 源算子 `currentFetchEventTimeLag`（当前时间 − 最近事件时间）；取各 subtask **最大值** |
| `metrics.throughputTrend.points` | 按小时 `SUM(rows_delta)` | 小时桶内无采样则不补点（补 0 会画出"假掉底"） |

### 采样表 `sync_run_metric_sample`

| 列 | 说明 |
|---|---|
| `run_id` / `task_id` | 归属 |
| `sampled_at` | 采样时间 |
| `source_reads` / `sink_writes` | 作业累计（自启动） |
| `rows_delta` | 相对上一条采样的增量（**写入时算好**） |
| `cdc_lag_ms` | CDC 源算子延迟（毫秒；用 ms 是因为亚秒级延迟是常态） |

保留 7 天，每次采集顺手清理更早数据。

**为什么 `rows_delta` 在写入时算**：查询时差分需要窗口函数、且①采集中断后会在缺口处算出虚高尖峰；②作业重启后累计值归零，写入时可判负为"重新计数"。

### 为什么延迟取最大而不是平均
延迟回答"此刻能不能接受"。一次 30s 卡顿若被平均进 24 小时会变成几毫秒，曲线永远绿——那不是观测。

### 指标名按后缀发现
Flink 算子级指标 id 形如 `Source__Flink_CDC_Event_Source__mysql.currentFetchEventTimeLag`，前缀由 pipeline 的 source 名拼成；写死前缀换个任务就取不到，所以先列全部指标再按 `currentFetchEventTimeLag` 后缀匹配。

## 4. 仍未接入的指标

| 字段 | 为什么没有 | 后续接入路径 |
|---|---|---|
| （已接入） | `processedRows`、`cdcLagSeconds`、`throughputTrend` 自 V0.3.0 第二轮起均为真实值 | — |
| checkpoint 时长 / 背压 | 采样表尚未扩展这两列 | 加列即可，采集端 `jobMetrics` 已能取到 checkpoint 相关指标 |

**明令禁止的替代做法**（评审时需拒绝）：用任务数代替处理量、用 upsert 行数当"新增数据数"、用 0 表示"没有延迟"、用固定值伪造趋势曲线。

## 4. 性能约束

- 全部查询带 `LIMIT` 或走聚合 SQL（`COUNT`/`SUM`），不做全表扫描的逐任务循环（原实现会 N+1）。
- 不查询 MySQL/Doris 业务表：总览只读平台元数据。
- 单个区块失败独立降级：容量/核对查询抛异常时只把该区块标 `NOT_AVAILABLE`，其余照常返回。
- `/api/v1/runs` 的 `limit` 上限 200，默认 50。
- **容量读数 3 秒合并缓存（V0.4）**：`CapacityProbeCache`，配置项
  `dataark.overview.capacity-cache-seconds`（`0` 表示关闭）。原因：容量查询每次要打两次
  Flink REST，而总览从 V0.4 起自动刷新。**该缓存只用于展示**，提交准入仍读实时数据。

## 4.1 时间语义（V0.4：自动刷新后必须区分）

| 字段 | 含义 | 界面文案 |
|---|---|---|
| `collectedAt` | 本次聚合时刻，每次请求都会变 | 「刷新于 12:35:32」 |
| `dataAsOf` | 最近一条指标采样的时间，采集停摆就停住 | 「数据 12:35:00」 |
| `metricsCollection.state` | 采集链路健康（`OK`/`DEGRADED`/`NOT_COLLECTING`） | 「采集异常」告警条 |

**硬约定**：有活跃运行、但 `dataAsOf` 落后超过 2 个采集周期（60 秒）时，界面必须显示
"数据停在 xx:xx"，不得继续以正常色展示数字。只显示 `collectedAt` 会让停止采集的页面
在自动刷新下**看起来一直是活的**——这是比"界面明显是旧的"更危险的失败模式。

## 5. 已知边界

1. `abnormalTasks` 只反映**最近一次运行失败**；"运行中但长期无进展"这类异常暂未纳入判定。
2. `tasks.stopped` 是推导值（总数减去其余分类），不是数据库里的独立状态。
3. 数据源 `up/down/unknown` 表示**上次检测结果**，不等于当前实时可用性。
4. `capacity` 是 Flink 集群真实容量；平台准入策略（`slotBudget` 等）只是提交闸门，**调大不会增加真实 slot**。
