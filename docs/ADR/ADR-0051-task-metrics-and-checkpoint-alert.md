# ADR-0051：任务级实时指标与"checkpoint 异常"红点

- 状态：已采纳（V0.3.2）
- 日期：2026-12-02
- 相关：`backend/.../task/run/{TaskRunService,RunMetricSampleRepository,RunCheckpointRepository}.java`、
  `backend/.../task/dto/TaskMetricsView.java`、`backend/.../task/run/RunController.java`、
  `frontend/src/views/{TaskDetailView,TaskListView}.vue`、ADR-0049、ADR-0050

## 背景

ADR-0050 把 checkpoint 状态接进了任务详情页，但同一张卡片上还有一句占位：
「处理量、CDC 延迟等指标平台尚未采集」。

这句话当时就已经**不准确**了——数据早在 `sync_run_metric_sample` 里（首页总览一直在用），
缺的只是"按任务维度"取出来的接口。另外 checkpoints 只在详情页可见，
列表页几十个任务里哪个状态后端有病，得逐个点进去才知道。

## 决策

### 1. 指标口径直接复用总览的，不另起一套

`TaskMetricsView` 的字段与 `OverviewSummary` 的指标**同源同义**（ADR-0049）：

| 字段 | SQL | 口径 |
|---|---|---|
| `processedRows` | `SUM(rows_delta)` where `task_id=? AND sampled_at>=?` | 窗口内**源端读取行数增量**，不是新增目标行数、不是落库成功数 |
| `cdcLagMs` | 最近一条 `cdc_lag_ms` | `currentFetchEventTimeLag`，取各 subtask 最大值 |
| `throughput` | 按小时 `SUM(rows_delta)` | 不补 0（补 0 会出现"假掉底"） |

**窗口必须回传**（`window` 字段）：不写窗口的话，"处理量 0"会被读成"这个任务从没同步过"。

### 2. 按任务维度新增查询，而不是在 Java 里过滤

`RunMetricSampleRepository` 原本只有全局版本（`sumRowsSince(since)`）。
给它们各加一个带 `task_id` 的重载，而不是"查出全部再 stream 过滤"——
采样表是随时间增长的表，全量扫一遍再过滤，代价随历史线性上升。

### 3. 红点走**单独一个轻量接口**，不塞进任务列表

`GET /v1/tasks/checkpoint-alerts` 返回 `[taskId...]`：

- 列表页一次请求拿到全部红点，避免每行查一次（N+1）；
- 不修改 `SyncTask` 视图：给任务列表加字段会牵动列表/编辑/版本等多处，而红点是纯展示；
- 判定只看**每个任务最近一次运行**的快照，历史失败不能让红点永久点亮。

`FAILING` 的判定沿用 `CheckpointStatus.unhealthy()`：`failed > 0` 且（`completed == 0` 或 `failed > completed`）。
这样区分了两种完全不同的情况：

- 作业**从来没成功过** checkpoint（状态后端/存储配错了，很危险）；
- 曾经成功过、偶尔失败一两次（Flink 常见，可自愈，不该报警）。

### 4. 红点放在任务名前面，而不是"运行状态"列

两列语义不同，混在一起会误导：

- **运行状态**列说"Flink 作业在不在跑"（RUNNING/STOPPED…）；
- **红点**说"状态后端健不健康"。

一个 RUNNING 的作业完全可能 checkpoint 一直失败（数据在流但无法恢复），
所以两者必须能同时出现、各自独立。

### 5. UI 细节：过时读数要标注，但不标红

`cdcLagAt` 超过 3 分钟就显示「（读数已过时）」，用灰色小字而不是红色：
采样停了说明任务没在跑，不等于故障——标红会和真正的 `FAILING` 混淆。

## 后果

- 任务详情页的占位文案只剩「Checkpoint 明细见下方」这层指引，不再有"未采集"的假话。
- 列表页多一次轻量请求（返回一个字符串数组）；该请求失败时红点不显示，不影响列表本身。
- 前端测试的 `vi.mock('@/api/task')` 是**逐项列举**的：新增 API 函数必须同步加进去，
  否则运行时 `undefined is not a function` 会让整个 `load()` 失败（实测 42 个用例全红）。
