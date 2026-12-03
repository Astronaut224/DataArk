# ADR-0039 补数分片的执行可见性与超时语义

- 状态：已采纳（B65）
- 日期：2026-11-26
- 相关：[ADR-0013 Doris 写入顺序与 sequence](ADR-0013-doris-sequence-and-out-of-order.md)（代码里对 Stream Load 协议细节的引用出处）、
  [ADR-0038 浏览器 E2E](ADR-0038-browser-e2e.md)

## 背景

2026-11-26 的 B34 压测在 <server-ip> 上跑 500 万行补数时，出现了一个很坏的现象：

- Doris 里**实际已经有 275,001 行**（可直接 `SELECT COUNT(*)` 证实）；
- 而平台 `GET /api/v1/backfills/{id}` 报的是 `rowsLoaded=0, succeededShards=0, failedShards=1`；
- `GET /api/v1/backfills/{id}/shards` 显示分片 0 是 `FAILED`，其余**全部 PENDING**；
- 作业的 `updatedAt` 停在 30 分钟前。

当时的判断是「补数线程卡在 `HttpClient.send` 上，所以 Stream Load 超时形同虚设」。
**这个判断是错的**，本轮先做了验证再改代码。

## 验证过程（先证伪，再动手）

写了一个一次性探针：起一个 JDK `HttpServer`，handler 只接受连接但**永不回包**，
客户端 `timeoutSeconds=1`，测量抛错耗时。

结果：

```
[PROBE] 抛异常，耗时=1019ms；类型=java.lang.IllegalStateException；消息=Stream Load 连接失败：request timed out
```

**`HttpRequest.timeout` 是生效的。** 那 30 分钟不是"卡死"，而是**慢**：
每批 1000 行、单 BE + 重载共享机，实测约 5 秒一批；275 批就是 20 多分钟，
线程自然一直停在 `HttpClient.send` 里。jstack 的快照看起来像挂起，其实是正常推进。

## 决策

### 1. 真正要修的是「执行期间看不见进度」

根因在 `BackfillService`：分片的 `rows_loaded` 与状态**只在分片结束时写一次**。

```java
// 旧实现（伪代码）
load = sourceReader.read(..., batch -> { loadClient.load(...); loaded[0] += ...; });
repository.updateShard(SUCCEEDED, rowsRead, loaded[0]);   // ← 只有这里写库
```

5,000,000 行 / 12 片 = 每片约 41.6 万行；在这台机上单个分片要跑 **30~40 分钟**。
在这整段时间里，数据库里那一行永远是 `PENDING` + `rows_loaded=0`。
于是"正在慢慢推进"与"已经卡死"在接口上**完全无法区分**——
运维的合理反应是杀掉重跑，而这会浪费数小时（Unique 模型安全，但时间白费）。

修法：

- 进入分片就先落一次 `RUNNING`（带 `started_at`）；
- 每批累加 `rows_read` / `rows_loaded`，并按**双条件节流**落库：
  每 `PROGRESS_MAX_BATCHES=10` 批，或每 `PROGRESS_MIN_INTERVAL_MS=2000` 毫秒，先到者触发；
- 作业级 `rowsLoaded` 同步推进，消息写成「执行中：分片 N 已加载 X 行」。

为什么双条件：只按时间，很慢的分片（一批几十秒）会长时间没进度；
只按批数，超大表上可能很久才写一次。两者取先到者，写库频率上限是 1 次/2 秒。

为什么不做成每批都写：单分片串行执行，每批都写库会把 SQLite 和审计拖进写入路径，
反而降低吞吐；2 秒一次的粒度对"看得见推进"已经足够。

### 2. 超时语义要写清「结果未知」，而不是当作干净失败

虽然超时本身生效，但**超时的语义**原来是不清楚的：抛出的只是
`Stream Load 连接失败：request timed out`，读的人无法判断"到底写没写进去"。

现在单独捕获 `HttpTimeoutException` 并明确说：

> 该批次结果**未知**（可能已提交）。重试会复用同一 label，Doris 按 label 去重，不会重复写入。

这条"重试是安全的"不是安慰话，而是既有设计的直接推论：同一分片的所有重试
复用同一个 label（`dataark_bf_{job}_{shard}_{batchIndex}`，且重试时批次序号从 1 重新编号、
读取按分片列排序），所以第 n 批重发仍是同一批数据 → Doris 按 label 去重。

### 3. 进度写入绝不能碰取消标记（改的过程中发现的第二个真问题）

第一版实现直接复用了 `repository.updateJob(...)` 来写进度。**这是错的**：
`updateJob` 的 SQL 会连 `cancel_requested` 一起写回，而执行器手里是**分片开始前**的作业快照
（那时 `cancel=false`）。于是每写一次进度，就把用户在这期间点的「取消」擦掉。

- 原实现每片写一次进度，窗口很小（一个分片内只有一次机会），基本撞不上；
- 改成每 2 秒写一次后，**取消几乎必然被吞掉**，而且最终还会被判成 `SUCCEEDED`——
  比"消失的取消"更糟：运维以为跑完了。

修法：新增只更新进度列的 `BackfillRepository.updateProgress(...)`
（`succeeded_shards / failed_shards / rows_loaded / message / updated_at`），
两条进度路径都改用它；`cancel_requested` 只由 `requestCancel` 写。

红绿验证：把 `updateProgress` 临时改成同时写 `cancel_requested = 0`（等价旧行为），
`cancelSurvivesProgressWrites` 立刻失败：`expected:<CANCELED> but was:<SUCCEEDED>`。
恢复后转绿。

> 教训：给"高频写入"复用"全字段更新"是危险的。全字段更新隐含"我持有最新快照"的假设，
> 而进度回调恰恰不持有——它只有一个旧的 job 记录。

### 4. 前端不改

`BackfillShardStatus` 本来就包含 `RUNNING`，`SHARD_STATUS_LABEL.RUNNING = '执行中'` 也在。
缺的只是后端从不产出这个状态。**这类"后端没实现、前端早准备好"的情况，修后端即可，
不要去动界面**（否则会把一个后端缺陷伪装成前端问题）。

## 验收

| 用例 | 断言 |
|---|---|
| `BackfillApiTest.reportsProgressWhileShardIsRunning` | 25 批的第 10 批处**直接查库**：分片状态 = `RUNNING`、`rows_loaded > 0`、作业级 `rowsLoaded > 0`；跑完仍是 `SUCCEEDED` 且总数正确 |
| `HttpDorisStreamLoadClientTest.timesOutWhenFeNeverResponds` | FE 不回包时数秒内抛错，消息含「超时」「未知」与 label；证明超时没有被改坏、语义没被删掉 |
| `BackfillApiTest.cancelSurvivesProgressWrites` | 执行中途请求取消 → 作业最终 `CANCELED`、后续分片保持 `PENDING`、取消标记仍在；证明进度写入不会吞取消 |

红绿验证（两条都做了，不是"跟着实现写出来的断言"）：
- stash 掉 `BackfillService` 的改动 → `reportsProgressWhileShardIsRunning` 报
  `expected: "RUNNING"`（旧实现下分片全程 PENDING）；
- 让进度写入回退成"顺手写 cancel=0" → `cancelSurvivesProgressWrites` 报
  `expected:<CANCELED> but was:<SUCCEEDED>`。
两者恢复后转绿。

## 后果与边界

- **没有**改变写入的幂等模型，也没有引入重试策略变化；
- **没有**解决"单分片很久"这个性能事实本身——它属于环境/规模问题，不是本缺陷；
- 进度落库带来额外写入：单分片串行，上限 1 次/2 秒，实测对 5 万行级 E2E 无可见影响；
- 若将来改成多分片并行执行，需重新评估写库频率（当前假设"分片串行"）。
