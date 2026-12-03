# ADR-0023 核对分片：片作为结果单元 + 只重跑失败片

- 状态：已采纳（B21）
- 日期：2026-11-25
- 相关：[ADR-0015 数据核对](ADR-0015-reconciliation.md)、[ADR-0010 补数](ADR-0010-backfill.md)、[docs/SIZING.md](../SIZING.md)

## 背景

核对的实现是「两侧各扫一次，把全部行（键文本 + 行哈希 + 全部列值）装进内存做集合比对」，
单次硬上限 `MAX_MAX_KEYS = 500_000`。这带来两个真实问题：

1. **500 万行的表做不了全表核对**：只能人工切 10 次，每次改时间范围、点一次、看一次结果。
   切漏一段就是「以为核过、其实没核」，而这种错误没有任何提示；
2. **中途失败全白干**：跑到第 9 片失败，前 8 片的成果没有留存，重跑要从第 1 片开始。

B21 引入分片，把这两件事一起解决。

## 决策

### 1. 片是「执行单元」也是「结果单元」

新增 `sync_reconcile_shard`，一片 = 一个范围谓词 + 一次两侧扫描 + 一次比对。

**作业级的 missing/extra/field 不直接累加，而是结束时由片重新汇总。**

这不是实现细节，而是续跑正确性的基础：

- 若作业级数字是「边跑边加」，续跑时必须知道「上次加了多少」，否则会重复累加；
- 若作业级数字由片汇总，续跑只需保证「成功片的数字没被改动」，
  汇总自然正确 —— 少一处必须记住的状态，就少一处出错的可能。

差异样本按片归属（`sync_reconcile_diff.shard_id`），续跑只删「将被重跑」的片的样本，
成功片的样本保留（否则续跑退化成全量重跑）。

### 2. 区间怎么切：三种情况，明确区分

| 情况 | 行为 |
|---|---|
| `shards = 1`（默认） | 一个无范围谓词的片，**等价于旧行为**（保持向后兼容，旧调用方零改动） |
| 给了 `rangeStart`/`rangeEnd` | 按 `TIME`/`KEY` 切成 N 段，复用 `BackfillPlanner`（同一套标识符白名单与字面量生成，不另写拼接） |
| 只给 `rangeColumn` | 向**两侧**取 `MIN/MAX` 再取并集，自动切 N 段 |

**为什么自动推导必须取两侧并集**：分片谓词会同时用于源端和目标端扫描。
如果只按源端范围切，目标端超出源端范围的行永远不会被任何一片扫到 ——
「多余键」类问题会**静默漏报**。这是最容易写错、也最难发现的地方。

**为什么时间列不做自动推导**：不同数据库返回的时间文本格式不一致（`2026-01-01 00:00:00`、
带时区、带微秒…），猜格式会静默切错区间。时间范围要求显式给出起止值。

**右界 +1**：谓词是左闭右开（`col < end`），自动推导时 end 必须取 `max + 1`，
否则最大值那一行落在所有片之外。

### 3. 容量语义：`shards × maxKeys`

`maxKeys` 的含义从「整次核对的上限」变成「**每片**的上限」，因此：

```
单次核对可覆盖的键数 ≈ shards × maxKeys
```

默认 `shards=1` + `maxKeys=50000`，与旧行为完全一致；要一次核完 500 万行，
设 `shards=10`、`maxKeys=500000` 即可。

**任一片截断 ⇒ 整次核对 `truncated=true`**，结论文案仍然明确写「未完整核对」。
分片不是「绕过上限」的手段，而是「把上限按区间摊销」；一旦某片真的越界，依然如实报告。

### 4. 续跑只重跑失败片，且失败必须有原因

- 新增 `POST /reconciliations/{id}/retry`：保留成功片，重置其余片，重跑后重新汇总；
- `POST /{id}/start` 语义不变：**全部重来**（清空所有片与样本）；
- 只要有片失败/未执行，作业状态就是 `FAILED`，判决文案里必须带出**首个失败原因**。

最后这条是修掉的一个退化：分片后「为什么失败」原本只存在片的 `last_error` 里，
作业消息变成「失败 1 片」这种没有信息量的话。现在失败原因直接进作业消息，
片级详情仍可通过 `GET /reconciliations/{id}/shards` 逐片查看。

**失败片不计入统计**：失败意味着「结论未知」，不是「0 个差异」。
只汇总成功片的数字，并明确标注结论不完整。

### 5. 样本预算按片摊分

`sampleLimit` 是「每类差异保留多少条样本」。分片后如果每片都保留 full sampleLimit，
64 片 × 50 条 = 3200 条样本，对小库是不必要的负担。因此每片预算 = `sampleLimit / shards`（至少 1）。

计数不受影响：`compare()` 的计数始终是完整的，只有样本列表受预算限制。

## 交付

| 位置 | 内容 |
|---|---|
| `V013__reconcile_shard.sql` | `sync_reconcile_shard` 表、`job.shard_count`、`diff.shard_id` + 索引 |
| `ReconcileShardRecord` / `Status` / `Repository` | 片的持久化与状态机（PLANNED/RUNNING/SUCCEEDED/FAILED/SKIPPED） |
| `ReconcileRowSource#bounds` | 取范围列极值（`JdbcReconcileRowSource` 用 `MIN/MAX` 实现） |
| `ReconcileService` | `planShards` / `runShard` / `finish` / `retry`；作业数字由片汇总 |
| `CreateReconcileRequest#shards` | 分片数（1–64） |
| `POST /reconciliations/{id}/retry`、`GET /reconciliations/{id}/shards` | 续跑与片级进度 |

## 验收

| 项 | 证据 |
|---|---|
| 分片谓词不重叠、覆盖区间 | `ReconcileShardApiTest.splitsIntoShardsAndAggregates` |
| 自动推导取两侧并集、右界 +1 | `autoDerivesBoundsFromBothSides`（源 1–100、目标 1–999 ⇒ 末片 `< 1000`） |
| 容量 = 片数 × 单片上限 | `capacityMultipliesWithShards`（4 片 × 100 键 ⇒ 汇总 400 键） |
| 任一片截断 ⇒ 整体不完整 | `marksTruncatedWhenAnyShardTruncates` |
| 续跑只重跑失败片、不重复计数 | `retryOnlyRerunsFailedShards`（成功片扫描 1 次、失败片 2 次，计数 1 → 2 而非 4） |
| 无范围列拒绝分片 | `rejectsShardsWithoutRangeColumn` |
| 分片数越界拒绝 | `rejectsShardsOutOfRange` |
| 旧行为不变（单片） | 既有 `ReconcileApiTest` 9 例全过 |

## 已知限制

1. **分片按范围列切分，不是按行数均分**：数据倾斜时（某段时间数据量是别段的 10 倍），
   各片耗时差异很大，慢片决定总耗时。按行数均分需要先统计分布，代价更高；
2. **自动推导只支持整数范围列**：非整数（UUID/字符串）主键仍需显式范围，或因无法切分而拒绝
   （与补数的 B28 同源问题）；
3. **片串行执行**：没有并行化（并行会压源库，且与补数抢连接）。需要更快时先加片数而非并发；
4. `MIN/MAX` 查询在大表上是全表扫（一次），无索引时慢，但只做一次。

## 后续

- 并行执行分片（需先做源库压力评估，可参考 B01 的准入思路）；
- 按行数/数据分布均分，缓解倾斜（B21 关闭后的自然延伸）。
