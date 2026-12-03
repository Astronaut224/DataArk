# ADR-0032 容量评估：slot 之外补上内存，排队要有序且有超时

- 状态：已采纳（B16）
- 日期：2026-11-25
- 相关：[ADR-0011 提交准入与排队（B01）](ADR-0011-admission-and-queue.md)、[docs/SIZING.md](../SIZING.md)

## 背景

B16 的原描述有三条：容量只看 slot、排队无超时、FIFO 依赖 `rowid`。它们共同指向一个问题：
**平台的容量判断是"名义上的"**。

- 只看 slot：一个 slot 的作业可能吃掉大量堆内/托管内存。准入通过了，作业起来就 OOM，
  用户看到的是"提交成功"后来莫名其妙失败。
- 排队无超时：一条排队记录可以挂一整天。排队本身是正常现象（等资源），
  但"等一整天"说明容量评估或调度出了问题，而平台一声不吭。
- `ORDER BY rowid`：`rowid` 是 SQLite 的实现细节，换库直接失效；
  而且它也不是"入队顺序"的稳定表达（重建/VACUUM 后不保证）。

## 决策

### 1. 内存维度：用"余量"判断，而不是预估单个作业的内存

Flink 1.20 的 `GET /taskmanagers` 提供每个 TM 的 `hardware.freeMemory`（未分配字节）。
这是**唯一可靠的输入**：集群还剩多少内存可以再接一个作业。

**刻意不去预估"这个作业需要多少内存"**：那要看作业的算子、状态后端、堆内外配置，
在准入阶段算不准。写一个看似精确的公式，等于制造一个会被证伪的承诺。

因此判定是：`freeMemory >= minFreeMemoryMb` 才放行（默认 512 MiB，可配，0 表示不限制）。
拒绝时原因里写明「slot 本身够用，是内存不足」——否则用户会去调并行度，方向就错了。

### 2. 取不到内存信息时降级，而不是拒绝

`/taskmanagers` 可能临时不可用、集群可能没有 TM。这时：

- **降级为只看 slot**，并在 `CapacityView.message` 里如实写「内存维度未评估」；
- **不拒绝**：让一个附属查询的偶发失败变成全面停摆，是把健壮性做成了脆弱性；
- **不假装**：`memoryKnown=false` 会传到界面，前端显示「未评估」而不是「0 GB」。

`memoryKnown` 做成记录**组件**而不是派生方法，因为 Jackson 只序列化组件——
否则前端无法区分"内存是 0"和"没取到内存"。

### 3. 排队超时：默认 1 小时，超时即失败并留痕

`dataark.engine.queue-timeout-seconds`（默认 3600，0 表示不超时）。

超时的记录被标为 `FAILED`，消息写明等待了多少秒、上限多少、以及该查什么
（集群容量或调大该配置），并写 `TASK_QUEUE_TIMEOUT` 审计。

默认给 1 小时而不是几分钟：排队等资源是正常的，频繁误杀比不杀更烦人。

### 4. 排队顺序用显式序号 `queue_seq`

V018 增加 `queue_seq`，入队时取 `MAX(queue_seq) + 1`；`findQueued()` 按
`queue_seq, created_at, id` 排序。

为什么不用时间戳：同一毫秒入队会重复，重复序号会让"先来先服务"退化成不确定顺序。
为什么不用 `rowid`：换库失效，且不保证稳定。

序号在出队后**保留**（不清空），这样事后能回答"它当初排第几"。

### 5. 容量视图把内存/CPU 一起暴露

`CapacityView` 增加 `cpuCores / physicalMemoryMb / freeMemoryMb / minFreeMemoryMb / memoryKnown`，
界面在容量横幅里显示「内存：16 / 32 GB 可用（准入下限 0.5 GB）」。

理由：**只显示 slot 会让人以为集群很空**——32 个 slot 可用但内存只剩 200 MiB 时，
那个"很空"的显示是误导。排队中的 run 也会显示 `#序号`，让用户知道还要等几个。

## 交付

| 位置 | 内容 |
|---|---|
| `ClusterResources`（engine 模块） | `/taskmanagers` 汇总：TM 数、核数、物理/未分配/托管内存（MiB） |
| `FlinkRestClient#clusterResources` | 解析 `hardware.*`（字节→MiB），跳过 `blocked` 的 TM |
| `SlotAdmission#evaluateWithMemory` | 纯函数：slot 与内存两个维度都要满足 |
| `EngineProperties#minFreeMemory/queueTimeout` | 两个新配置 |
| `TaskRunService` | 准入带内存；`expireIfTimedOut`；`capacity()` 带资源 |
| `V018__run_queue_seq.sql` | `queue_seq` 列 + 索引 |
| 前端 | 容量横幅显示内存（未评估时明确提示）、排队显示 `#序号` |

## 验收

后端新增 10 例（`SlotAdmissionTest` +4、`CapacityAndQueueTest` 6）、前端 +2（共 103）。

| 用例 | 证明 |
|---|---|
| `rejectsWhenMemoryBelowFloor` | slot 够但内存不足 → 拒绝，原因指明是内存且"slot 本身够用" |
| `unknownMemoryFallsBackToSlots` | 取不到内存 → 仍可准入（降级而非停摆） |
| `bothDimensionsRequired` | 两个维度都满足才放行 |
| `capacityIncludesMemory` | 容量视图带内存/CPU/下限 |
| `capacityDegradesWhenMemoryUnknown` | 取不到时 `memoryKnown=false` + 消息含"未评估" |
| `queuesWhenMemoryLow` | 内存不足时排队（不是提交后 OOM） |
| `queueTimesOut` | 超过上限 → `FAILED` + 消息含等待秒数 + 审计 |
| `queueOrderUsesExplicitSeq` | 顺序由 `queue_seq` 决定，与插入顺序无关 |
| `enqueueAssignsIncreasingSeq` | 入队序号严格递增（同毫秒也不乱） |
| 前端 2 例 | 内存显示/未评估回退、排队显示 `#7` |

## 实现中踩到的坑

1. **`memoryKnown` 用派生方法时不进 JSON**：Jackson 只序列化记录组件，
   接口测试报 `No value at JSON path "$.data.memoryKnown"`。改成紧凑构造器里计算的组件。
2. **测试插入两条排队记录被唯一索引挡住**：`sync_task_run` 有「同一任务最多一个活跃 run」
   的部分唯一索引（B04）。这反而证明该约束仍在生效；排序测试改用两个任务。
3. 容量端点是 `/api/v1/engine/capacity`（不是 `/runs/capacity`），写测试时踩了一次。

## 已知限制

1. **内存判定是"余量哨兵"，不是精确预算**：不看作业实际需求，只保证集群还有余量。
   多个小作业并发时可能因为余量恰好够而放行，之后仍可能紧张；
2. `hardware.freeMemory` 的口径取决于 Flink 配置（是否含 managed memory）；
   不同部署方式（standalone / k8s / yarn）上报值可能不同，需要现场核对一次；
3. CPU 只做展示，未参与准入：Flink 的 slot 已隐含了 slot 数与核数的关系，
   再叠一层 CPU 判断容易与 Flink 自身的资源模型打架；
4. 未做队列**优先级**：backlog 原文提到"优先级"，本轮只做超时与有序。
   优先级需要产品语义（谁能插队），不宜凭空设计。
