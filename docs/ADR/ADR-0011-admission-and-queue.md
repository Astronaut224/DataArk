# ADR-0011：提交准入与排队（B01）

- 状态：已接受
- 日期：2026-11-24
- 关联：`docs/DEVELOPMENT-PROGRESS.md` B01；`docs/ADR/ADR-0009-run-lifecycle.md`

## 背景

T006 端到端验证时暴露：集群只有 1 个 slot，前一个作业占着，再提交新作业时 Flink 抛
`NoResourceAvailableException`，作业直接 FAILED。

三个问题：
1. 用户看到的是「提交失败」，看不出是**容量问题**；
2. 平台没有任何排队机制，多个任务同时启用必然互相踩；
3. 没有配额约束，一个任务把并行度开到很大就能吃满集群。

## 决策

### 1. run 增加 `QUEUED` 状态，排队中的 run 也算「活跃」

- `QUEUED` 不占 Flink 资源，也不产生 jobId；
- 但它**占用「同一任务一个活跃 run」的位置**（数据库部分唯一索引已包含 `QUEUED`）：
  否则会出现「一个在跑 + 一个在排队」，语义混乱且可能导致重复提交；
- 排队中可直接取消（没有 jobId，纯数据库操作，不需要碰集群）。

### 2. 提交前做容量准入，三层约束

```
requiredSlots      = 任务并行度
clusterAvailable   = Flink GET /overview 的 slots-available
platformRemaining  = slotBudget - 平台已占用（未配 budget 时不限制）
立即提交 ⟺ requiredSlots <= clusterAvailable 且 requiredSlots <= platformRemaining
```

- 平台已占用 = 活跃 run 的并行度之和，**不含 QUEUED**（否则排队会把自己算成占用，形成死锁）；
- 因此 run 记录新增 `parallelism` 列（V005 重建表时一并加入）——容量计算不能靠「读任务当前配置」，
  因为任务的并行度可能在 run 创建后被修改。

### 3. 排队推进：FIFO、不插队、轮询驱动

- `drainQueue()` 按**插入顺序**取 QUEUED，逐个尝试；**队首拿不到容量就整体停住**，
  避免小作业不断插队把大作业饿死；
- 由 `RunQueueScheduler` 每 `queue-interval-seconds`（默认 20s）轮询推进：
  作业结束信号只能通过 Flink REST 观察，没有可靠回调，轮询最简单且能自愈（平台重启后照样推进）；
- 同时提供 `POST /engine/queue/drain` 手动推进，便于排障与测试（也让集成测试不必等定时器）。

### 4. 提交时撞上资源不足：回队列，而不是判死

容量判断与真正提交之间有时间窗（CLI 启动 + 集群调度）。若提交输出里出现
`NoResourceAvailableException` / `Could not acquire the minimum required resources`，
就把这条 run 从 `SUBMITTING` 退回 `QUEUED` 并记录原因，等下一轮推进。

这比「判 FAILED 让用户重试」更符合现场预期：资源是暂时的，不该消耗用户的失败次数。

### 5. 配额：单任务上限 + 平台预算

| 配置 | 含义 | 默认 |
|---|---|---|
| `max-parallelism-per-task` | 单任务并行度上限，超了直接 400 | 64 |
| `slot-budget` | 平台可用 slot 上限（多团队共用集群时画边界） | 不限制 |
| `queue-enabled` | 容量不足时排队还是直接拒绝 | 排队 |

关闭排队（`queue-enabled=false`）时，容量不足直接 409 并给出「需要 X 个，可用 Y 个」的明确数字。

### 6. FIFO 排序不能用 created_at 字符串（实测缺陷）

时间以 `Instant.toString()` 存储，会省略末尾的 0：`.12Z` 与 `.9Z` 在**字符串比较**里顺序相反，
导致「后来的 run 先被推进」。集成测试第一次就是因为排队被插队而失败。

修复：`findQueued()` 改用 SQLite 的 `rowid`（插入顺序、单调递增）。
换库（或将来支持 MySQL 元数据库）时必须改为显式自增序号列，这一点已写进代码注释。

## 后果

- 排队会让「点启动」变成「已排队」，用户需要看容量提示才能理解——因此 `GET /engine/capacity`
  与界面容量横幅是必需的，不是可选项；
- 只按 **slot 数** 判断，不判断内存/CPU：一个 slot 很大时仍可能 OOM。真正的容量模型要等
  集群规格化后再做（见 DEVELOPMENT-PROGRESS.md 附录 A）；
- 排队没有超时：run 会一直等到资源。若任务被长期搁置，应人工取消（界面已有「取消」）；
- 轮询间隔 20s 意味着资源释放后最多等 20s 才提交，属可接受延迟；需要更快可调小该配置。
