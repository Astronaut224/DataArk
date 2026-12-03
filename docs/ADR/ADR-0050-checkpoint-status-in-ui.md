# ADR-0050：checkpoint 状态的数据来源、存放位置与"未采集"约定

- 状态：已采纳（V0.3.1）
- 日期：2026-12-02
- 相关：`backend/dataark-engine/.../flink/{CheckpointStatus,FlinkRestClient}.java`、
  `backend/dataark-server/.../task/run/{TaskRunService,RunCheckpointRepository}.java`、
  `backend/.../db/migration/V026__run_checkpoint_snapshot.sql`、
  `frontend/src/views/TaskDetailView.vue`、`docs/openapi/dataark-api-v1.yaml`

## 背景

任务详情页一直挂着一句话：「处理量、CDC 延迟、**Checkpoint 状态**等指标平台尚未采集」。
但到 V0.3.0 为止，平台其实已经在采 checkpoint 的**时长**（`sync_run_metric_sample.checkpoint_duration_ms`），
缺的是"稳不稳"这件事——用户真正想知道的是：

1. checkpoint 有没有在成功？（`completed` 增长）
2. 有没有一直在失败？（`failed` 增长，通常是状态后端/存储坏了）
3. 这次运行是从保存点恢复出来的吗？（`restored > 0`）

只有时长回答不了这三个问题。本次把 checkpoint **状态**接进平台并在详情页展示。

## 决策

### 1. 数据源用 `/jobs/:id/checkpoints`，不用 `/jobs/:id/metrics`

`JobMetrics` 里早就有 `completedCheckpoints / failedCheckpoints / lastCheckpointSizeBytes` 三个字段，
但它们是走 `/jobs/:id/metrics` 拿的。实测（Flink 1.20.1）这个端点在作业刚启动/刚恢复时
给出 `numberOfCompletedCheckpoints=0`、`lastCheckpointSize=-1`，
与同一时刻 `/jobs/:id/checkpoints` 的 `counts` 对不上：

```
/metrics           → numberOfCompletedCheckpoints=0   lastCheckpointSize=-1
/checkpoints       → counts:{completed:5, failed:0, restored:0}
```

前者是"作业自带的 metric 注册表"，后者是 JobManager 里 checkpoint 协调器的**权威视角**。
界面要回答"这个作业的 checkpoint 到底稳不稳"，只能用后者。

结论：新增 `FlinkRestClient.jobCheckpoints()` 解析 `/checkpoints`，**不复用** `jobMetrics` 的那三个字段
（它们保留原样，避免影响既有总览口径）。

### 2. Flink 的 `-1` 一律转 `null`，绝不留到界面

Flink 用 `-1` 表示"没有值"（例如从未完成过 checkpoint）。
采集端统一过 `nonNegative()`，`latest.completed` 缺失时字段保持 `null`。
**`null`（没采到）与 `0`（确实 0 次）语义不同**，沿用 ADR-0049 的约定。

### 3. 存独立表 `sync_run_checkpoint`，不加列到 `sync_task_run`

与 ADR-0049 / `RunRepository.findLatestMetricsPerTask` 的既有取舍一致：
`sync_task_run` 是状态机的载体，`RunRecord` 有 13 处构造点；
把采集侧观测值塞进去，每加一列都要改所有构造点，而它们与状态流转无关。
独立表让"采集写坏了"不可能影响状态判断。

一个 run 一行（当前快照），不是时序——趋势仍然看 `sync_run_metric_sample`。

### 4. 采集独立成 `collectCheckpoints()`，且**不吞 404**

- 与 `collectMetrics()` 分开：端点不同，一个慢不该拖住另一个。
- `jobCheckpoints()` **不把异常吞成 null**（`jobMetrics` 是吞的）：
  采集方需要区分「REST 临时不可达」（下轮重试）与「HTTP 404 作业已被 Flink 遗忘」（状态事实，
  由 `reconcileActiveStates` 收敛为 FAILED）。吞掉就无法区分。

### 5. 接口与展示

- `GET /v1/runs/{runId}/checkpoints` 与 `GET /v1/tasks/{taskId}/checkpoints`
- **只读快照，不实时打 Flink**：详情页刷新不该依赖集群可用性，也不该给集群加压。
- `available=false` 表示还没采到（引擎未配置 / 作业刚启动 / 作业已结束），前端显示「未采集」。
- 三个展示状态：`NONE`（还没跑满一个周期，正常启动态）、`HEALTHY`、`FAILING`（标红）。
- 大小与耗时在后端格式化成 `1.8 KB` / `19 ms`（`humanBytes` / `humanDuration`），
  避免每个前端各写一份、口径还不一致。

## 后果

- 详情页「Checkpoint 状态」从占位文案变成真实数值；`处理量/CDC 延迟` 仍是占位（未变）。
- 代价：每 30 秒多一次 `/jobs/:id/checkpoints` 请求/运行中作业（共用一个 HTTP 客户端）。
- `SchemaMigratorTest` 的迁移数断言同步更新为 26（新增迁移必须改它，这是有意的"指纹"）。
