# ADR-0031 「暂停实时 → 补数 → 恢复」编排：失败必须补偿恢复

- 状态：已采纳（B18）
- 日期：2026-11-25
- 相关：[ADR-0014 补数与实时并发写策略](ADR-0014-concurrent-writes.md)、[ADR-0027 状态自动收敛](ADR-0027-run-status-convergence.md)、[ADR-0026 保存点跨文件系统](ADR-0026-savepoint-cross-filesystem.md)

## 背景

ADR-0014 实测出：**没有 sequence 列时，实时与补数并发写会让旧值覆盖新值**
（CDC 写 v10 → 补数迟到写 v5 → 最终是 v5）。平台的对策是"没有 sequence 就拒绝并发"，
并给用户两条出路：配 sequence 列，或者**先停实时再补数**。

第二条出路以前完全靠人手工做三步：停 run → 建补数并执行 → 恢复实时。手工串的问题不是麻烦，而是：

- **停了忘了起**：同步静默断流，几天后才发现；
- **补数没完就起实时**：又回到并发写，数据回退；
- 顺序错、中间失败，都不留痕。

B18 就是把这三步做成一个可恢复、可观测、失败有补偿的编排。

## 决策

### 1. 创建 ≠ 执行：PENDING 必须显式确认

`POST /tasks/{id}/orchestrations` 只落一条 `PENDING` 记录，**不发任何请求**。
确认（`/confirm`）之后才会去停生产同步。

理由：停掉生产实时同步是破坏性动作。让它在"用户填完参数点提交"时自动发生，
等于把一次误操作直接变成生产事故。

### 2. 状态机：每步只做一件事，且状态落库

```
PENDING → PAUSING → PAUSED → BACKFILLING → BACKFILL_DONE → RESUMING → SUCCEEDED
                 ↘ FAILED_BACKFILL（补数失败，但实时已恢复）
                              ↘ FAILED_RESUME（恢复失败：同步仍未运行）
```

推进由定时巡检（默认 10 秒）驱动，每轮「能立即推进就连续推进，需要等外部系统就停下」。

为什么不用一次请求同步执行：停实时要等 Flink 收敛（几十秒），补数可能几十分钟，
HTTP 会超时；而且进程重启会把编排丢在中间状态。状态落库 + 巡检推进 = 重启后能继续，
与 ADR-0027 同源思路。

### 3. **失败必须补偿恢复实时**（本 ADR 最重要的决定）

一旦停过实时，后续**任何**失败路径都要尽力把实时恢复：

| 失败点 | 处理 | 终态 |
|---|---|---|
| 停实时失败 | 直接尝试恢复，不留半停状态 | `FAILED_BACKFILL` |
| 补数失败/部分成功 | 恢复实时 | `FAILED_BACKFILL` |
| 恢复实时失败 | 明确标记、要求人工介入、提供重试 | `FAILED_RESUME` |
| 用户取消 | 取消补数 + 恢复实时 | `CANCELED` |

判断依据很直白：**「补数没跑成」可以重跑，「同步一直停着」是数据静默断流**。
所以补偿方向永远是"先保住同步"。

`FAILED_RESUME` 的消息里直接写出「实时同步当前未运行，请人工处理后重试」——
这是唯一需要人立刻介入的状态，不能让用户以为"失败了但不影响"。

### 4. 恢复优先用保存点

停实时时 Flink 会产出保存点（ADR-0026 已能取回路径）。恢复时用它续跑，
**不重做全量快照**——否则这个编排本身就会变成一次新的全量同步，代价远超收益。
没有保存点时才退化为首次提交（`submit`）。

### 5. 幂等：补数只创建一次

`BACKFILLING` 之后每轮只看状态，不再创建补数（`backfillJobId` 已存在即复用）。
重复巡检不会产生第二个补数作业——这一点有专门的测试。

### 6. 一个任务同时只有一条编排

部分唯一索引（`status IN (未结束状态)`）+ 创建时校验，避免两条编排同时停/起同一个任务。

## 交付

| 位置 | 内容 |
|---|---|
| `V017__task_orchestration.sql` | 编排表 + 活跃唯一索引 |
| `OrchestrationStatus` | 状态机（含 `terminal()` / `active()`） |
| `OrchestrationRecord#forRetry` | 重试要**清空** `resumeRunId`（见下方"踩到的坑"） |
| `OrchestrationService` | 创建/确认/取消/重试 + 推进 + 补偿 |
| `OrchestrationScheduler` | 10 秒巡检（可配 `dataark.orchestration.*`） |
| `OrchestrationController` | 6 个端点 |

## 验收

`OrchestrationApiTest` 8 例：

| 用例 | 证明 |
|---|---|
| `createIsSideEffectFree` | PENDING 不发任何请求（`stop`/`create` 都未被调用） |
| `pausesThenStartsBackfill` | 确认后停实时；实时未停干净时**不启动补数**；停干净后启动并记录保存点 |
| `resumesWithSavepoint` | 补数成功后用**保存点**恢复，最终 SUCCEEDED |
| `backfillFailureStillRestoresRealtime` | 补数失败 → 仍恢复实时 → `FAILED_BACKFILL` |
| `resumeFailureIsLoudAndRetryable` | 恢复失败 → `FAILED_RESUME` + 消息含"未运行"与重试入口 |
| `cancelRestoresRealtime` | 取消也恢复实时 |
| `tickIsIdempotent` | 反复推进只创建 1 个补数 |
| `rejectsConcurrentOrchestration` | 同任务第二条编排 409 |

## 实现中踩到的坑（值得记下来）

1. **`BACKFILL_DONE` 漏了出边**：状态机写完发现补数成功后没有"进入恢复"的转移，
   编排永远停在 `BACKFILL_DONE`。测试直接卡在这里暴露。
2. **重试复用了旧的 `resumeRunId`**：`copy()` 里 null 表示"保持不变"，
   于是重试时仍然去查上一次那条已 FAILED 的 run，立刻再判失败 —— 重试永远无效。
   修法是加显式的 `forRetry()`（清空该字段）。**"null = 不变"的便利在这里变成了陷阱。**
3. `TaskRunService.submit` 失败时**不抛异常**，而是返回一条 FAILED 的 run。
   所以"提交抛错"和"提交后 run 失败"是两条不同路径，两者都要能收敛（都有测试覆盖）。

## 已知限制

1. **不做多任务批量编排**：一次编排对应一个任务；
2. 编排不自动重试补数：失败就停在 `FAILED_BACKFILL`，由人决定是否新建编排重跑
   （自动重试补数涉及幂等与部分成功语义，属于独立功能）；
3. 恢复后只看一次「run 是否 RUNNING」：若 Flink 之后又失败，由 ADR-0027 的巡检收敛，
   编排本身不跟踪长期健康；
4. 取消时不等待补数真正停下（`cancelRequested` 语义由补数侧保证），
   所以"取消后立即恢复实时"存在极短的重叠窗口 —— 若任务无 sequence 列，
   这个窗口内补数的在飞分片可能覆盖新值。要彻底消除需要等补数终态再恢复，
   会显著拉长编排时间，当前选择"尽快恢复同步"并在 ADR 记录该权衡。
