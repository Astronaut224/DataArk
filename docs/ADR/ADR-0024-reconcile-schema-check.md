# ADR-0024 核对前置 schema 对比：只报有风险的差异

- 状态：已采纳（B22）
- 日期：2026-11-25
- 相关：[ADR-0015 数据核对](ADR-0015-reconciliation.md)、[ADR-0023 核对分片](ADR-0023-reconcile-shard.md)

## 背景

核对只比**数据**，不比**表结构**。这留了一个很隐蔽的洞：

源端 `decimal(20,4)` → 目标端 `decimal(10,2)`。数据落进目标表时被舍入到 2 位小数，
之后逐键核对拿两侧的**已截断值**做比较 —— 很可能报「一致」。
用户看到绿灯，实际已经丢了精度。同类问题还有：字符串目标更窄（超长值被截断或导入失败）、
整数位宽收窄（溢出）、映射列在某一侧根本不存在（数据落不了地）。

这些都不是数据比对能发现的，因为**被比较的两个值本身就已经是错的**。

## 决策

### 1. 放在核对**之前**，一次作业只做一次

schema 与分片无关：一个作业的所有分片共享同一份表结构。所以在 `execute()` 里、
分片循环之前读两侧元数据比一次，结果按 job 落库（`sync_reconcile_schema_diff`）。

执行顺序上也刻意如此：先知道结构对不对，再看数据差多少。
但**结构不兼容不阻断数据比对** —— 用户需要同时看到「结构哪里不对」和「数据差多少」，
只给一半信息会让排查多绕一圈。

### 2. 只报有风险的差异（本 ADR 的核心）

三档判定（实现见 `SchemaComparator`）：

| 判定 | 条件 | 后果 |
|---|---|---|
| **ERROR** | 映射列在某一侧不存在；或类型族不同且不属于明确加宽 | 结论判「发现差异」 |
| **WARNING** | 同族但容量收窄（字符串长度、DECIMAL 精度/小数位、整数位宽、时间小数位） | 仅提示，不改判状态 |
| 不报 | 同族且目标不更窄；或明确的加宽（`int → decimal`、`boolean ↔ tinyint(1)`） | — |

**为什么必须克制**：如果 `int → bigint`、`varchar(64) → varchar(255)` 也报警，
真实项目一次核对就会刷出几十条无害告警，用户两天内就会学会无视这个功能 ——
那还不如不做。所以「不该报的场景」在测试里和「该报的场景」一样多（20 个用例里 8 个是反向断言）。

`WARNING` 不阻断也是同一个道理：源 `varchar(255)` 实际只存 20 字符是极常见的设计，
判成失败等于逼用户关掉功能。结论消息里必须写明有几项收窄、明细可查，由人决定是否处理。

`ERROR` 必须阻断（判 `DIFF_FOUND`）则是因为另一种极端：类型族都不同了，
「数据一致」这个结论本身没有意义。

### 3. 少数跨族组合按「加宽」放行

只放行两条：

- **整数 → DECIMAL / FLOAT**：整数值一定能装进足够宽的小数类型，不丢值；
- **BOOLEAN ↔ TINYINT(1)**：MySQL 用 `tinyint(1)` 表示布尔，Doris 有原生 `boolean`。
  不归一化的话，每张含布尔列的表都会误报。

`tinyint(1)` 归一化为布尔这一点值得单独说明：MySQL 的 `tinyint(1)` 与 `tinyint`
在 `information_schema` 里都能出现，语义不同（前者是布尔约定），必须靠参数区分。

### 4. 读不到表结构 ≠ 结构一致

元数据读取可能因权限/网络/表不存在失败。此时：

- **不阻断核对**（数据比对仍有价值，且很多环境不给 `information_schema` 权限）；
- 但 `schema_checked=false`，结论消息明确写「**未做表结构检查**…列类型/精度差异未验证」。

为此作业表加了 `schema_checked` 列：`false`（没查）与 `true` 且计数为 0（查了且干净）
在数据库里是两种不同状态，绝对不能合并成一个「0 差异」。

前端同样区分：未检查时显示一条明确的信息提示，**不显示**「检查通过」。

### 5. `ERROR` 排在前，明细独立接口

`GET /reconciliations/{id}/schema-diffs` 单独返回，不塞进数据差异列表
（`MISSING`/`EXTRA`/`FIELD`）——两者是不同性质的问题，要改的地方完全不同
（一个改表结构、一个补数据），混在一起会让人分不清。

排序上 `ERROR` 在前：异常多的时候，用户只看得进前几条。

### 6. 类型解析必须吃透两侧方言（真实踩坑）

第一版实现上线后，E2E 立刻在**干净数据**的主任务上报了「1 项不兼容」——
假告警。原因是 Doris 的 `information_schema` 与 MySQL 的写法并不一致（实测）：

| 逻辑类型 | MySQL 报告 | Doris 3.1.4 报告 |
|---|---|---|
| DECIMAL | `decimal(10,2)` | **`decimalv3(10, 2)`** |
| BIGINT | `bigint` | `bigint(20)`（带显示宽度） |
| VARCHAR | `varchar(64)` | `varchar(64)` |
| DATETIME | `datetime` | `datetime` / `datetimev2(0)` |
| 128 位整数 | — | `largeint` |

解析器不认识 `decimalv3` 就把它归入 `OTHER` 族，于是**每张含 decimal 列的表**都会被判
「类型族不同」。这类假告警一旦发布，用户会立刻认定这个功能是噪音。

因此：解析器显式覆盖两侧方言（`decimalv2/v3`、`decimal32/64/128/256`、`datev2`、
`datetimev2`、`largeint`、`string`、`jsonb`），并且把这些**实测字符串**写进回归用例
（`SchemaComparatorTest` 的「方言回归」4 例）。

`largeint` 特别处理为「比 bigint 更宽」的整数（rank 6），这样 `bigint → largeint` 是加宽不报、
`largeint → bigint` 是收窄要报 —— 两个方向都正确。

**教训**：跨数据库比对类型时，"同名"和"同义"是两件事。任何新接入的数据库都必须先
用真实 `information_schema` 输出校正解析器，不能靠类型名猜。

## 交付

| 位置 | 内容 |
|---|---|
| `V014__reconcile_schema_diff.sql` | 差异表 + `job.schema_checked/schema_errors/schema_warnings` |
| `SchemaComparator` | 类型解析 + 判定矩阵（纯函数，无 IO，可完整单测） |
| `MetadataService#readTableFor` | 复用已有 guard 与表名校验，用已解密的连接信息读结构 |
| `ReconcileService#checkSchema` / `finish` | 分片前执行；结论合并；失败/未检查如实标注 |
| `GET /reconciliations/{id}/schema-diffs` | 明细 |
| 前端 | 核对弹窗内独立的「表结构差异」区块 + 「未做表结构检查」提示 |

## 验收

| 层 | 证据 |
|---|---|
| 判定矩阵 | `SchemaComparatorTest` 24 例（含 8 例「不该报」反向断言 + 4 例方言回归） |
| 接口行为 | `ReconcileSchemaApiTest` 7 例：结构一致/缺列/类型不兼容/收窄/读不到/重跑清理/404 |
| 前端 | `task-list.spec.ts` +2 例：差异展示、未检查提示（且不出现「检查通过」） |
| 真实环境 | E2E +7 项：真实 MySQL `VARCHAR(64)` vs Doris `VARCHAR(8)` 报 WARNING 且不阻断；Doris 缺 `note` 列报 ERROR 且判 DIFF_FOUND |

## 已知限制

1. **只比映射列**：不在映射里的列（源有目标无）不报——那是任务配置问题，
   由任务校验负责，不在核对范围；
2. **不比索引/键模型/分区/分桶**：`UNIQUE KEY` 与 `DUP` 模型的语义差异（ADR-0013）
   仍需人工确认，核对不覆盖；
3. **类型解析只覆盖 MySQL/Doris 方言**：其它数据库（如 PostgreSQL 的 `int8`、
   `numeric`、`timestamptz`）的类型名会落到 `OTHER` 族 —— 同族相同时不报（宁可漏报也不假报），
   但与 MySQL 侧比对时可能误报，**接入新数据库前必须先用真实 `information_schema`
   输出校正解析器**（见决策 6 的踩坑记录）；
4. **元数据被截断时**（列数超上限）只记日志，未在结论里标注——列数上限远大于实际表宽，
   触发概率极低；
5. 收窄判定基于**声明的类型容量**，不看实际数据分布——所以它只能是 `WARNING`。
