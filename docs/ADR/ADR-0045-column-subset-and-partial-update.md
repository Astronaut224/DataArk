# ADR-0045 列子集同步与 Doris 部分列更新

- 状态：已采纳
- 日期：2026-11-30
- 相关：[ADR-0013 Doris 写入顺序与 sequence](ADR-0013-doris-sequence-and-out-of-order.md)、
  [ADR-0042 只读查询](ADR-0042-readonly-sql-console.md)、[ADR-0044 Kettle 真实文件形状](ADR-0044-kettle-real-world-shapes.md)

## 背景

用户反馈：**「建同步任务好像是直接同步全表数据，只能改目标字段名，和我用 Kettle 时不一样，
Kettle 是可以选择同步哪些字段的」**。

排查结论分三层：

1. **界面层**：表单选中表后会按源表结构**预填全部列**，每行只有「源字段（只读）+ 目标字段（可编辑）」，
   **没有勾选框、没有删除行**，所以只能改名。这是用户感知到的直接原因。
2. **契约层**：底层其实**早就支持**列子集——`columns` 非空就生成
   `transform.projection`（实测 2 列：`projection: "id, user_name"` 且校验通过）。
   连 Kettle 迁移草稿都在产出子集（JOIN 场景 60/65 列）。
3. **语义层（当初不放开的真正原因）**：只写部分列时，Doris 的行为取决于表模型——
   未开启 `partial_columns` 时，一次 UPDATE 会把**未同步的列覆盖成默认值/NULL**。
   而平台的 `DorisSink` 之前没有 properties 字段，发不出这个开关。

也就是说：不是"做不到"，而是"开了会在某些表上静默丢数据"。所以这轮按
「能力放开 + 语义显式」来做，而不是简单加几个勾选框。

## 决策

### 1. 列子集是正常能力，界面用勾选框表达

字段映射表每行加复选框 + 「全选/全不选」+「已选 N / M 列」。
**只提交勾选的列**；一个都不勾 = 空数组 = 全列直通（与既有契约一致，界面上明确提示）。

### 2. 部分列更新是任务级开关，且必须**成对**下发两个属性

新增任务级字段 `partialColumnUpdate`（默认 false），开启后 YAML 输出：

```yaml
sink:
  sink.properties.partial_columns: "true"
  sink.properties.columns: "id,user_name"      # 必须同时下发，见下节实测
```

**这是本轮最关键的实测结论**（2026-11-30，Doris 3.1.4）：只给 `partial_columns` 而不给
`columns` 头，Doris 会按**整表列**解释 payload，缺失列被当成 NULL：

| 载入方式 | 未同步列的结果 |
|---|---|
| 只 `partial_columns: true`（JSON 缺 `amount`） | **成功但把 `amount` 写成 NULL**（静默丢数） |
| 只 `partial_columns: true` + 目标列 `NOT NULL` | 整批失败：`column(amount) values is null while columns is not nullable` |
| `partial_columns: true` **+ `columns: id,user_name`** | **未列出的列保留原值**（`amount` 仍是 999.00） |

第三种情况在 `NOT NULL` 表上同样成立——所以"未同步列必须可空或有默认值"这个说法
**只对"没声明 columns 头"的用法成立**，声明了就无此限制。

因为 Flink CDC 的 doris sink 不会替我们自动补 columns 头（首轮实测作业直接 FAILED），
平台必须自己下发；而 Stream Load 的 columns 头是**作业级单一值**，所以：

- 部分列更新**只支持单表任务**；多表任务保存时 400（界面也禁用开关）。

为什么是**任务级**而不是按表：`partial_columns` 是 Stream Load 的单次属性，
Flink CDC doris sink 在作业级设置它，按表配会给出"界面能配、实际不生效"的假象。

为什么必须显式：默认开启等于把"覆盖未同步列"变成隐式默认行为；
默认关闭、提交时校验，才能让用户做一次明确的选择。

### 3. 「全不选」禁止保存

协议上"空列数组"= 全列直通，但用户把勾全去掉时想的多半是"先清空再挑"，
若因此变成同步全表，会静默扩大同步范围。所以界面直接禁止校验/保存，
并提示"至少勾一列"（`guardEmptySelection`）。API 侧仍允许 `columns: []`，那是显式选择全列直通。

### 4. 按目标表 Key 模型分别处理

- **DUP / AGGREGATE 表**：不支持部分列更新（开了也会报错），界面**禁用**开关并说明原因；
- **UNIQUE KEY（merge-on-write）表**：允许开启，界面显示开关；
- **读不到目标表结构**：开关禁用并标「未识别 Key 模型」，提交时后端会再判一次。

### 5. 提交时二次校验（后端，拦 API 直调）

`TaskRunService` 在提交前按真实结构判定：

1. 读源表结构 → 若某路由的映射列数 **少于** 源表列数 → 判定为"只同步部分列"；
2. 未开 `partialColumnUpdate` → **409**，消息里给出具体表与列数，并说明会覆盖未同步列；
3. 开了 → 再读目标表 Key 模型，非 UNIQUE → **409**（Doris 不支持）。

**读不到结构时降级为放行 + 告警日志**，不阻断：元数据接口抖动不应该让所有正常任务提交不了。
真正的防线是"默认不全列直通 + 界面提示 + 能判断时严格拦截"。

为什么不在保存时就挡：保存是元数据操作，不该依赖两边数据库可达；提交本来就必须连得上库。

## 后果

- 用户可以在界面上选列（等价于 Kettle 的「指定数据库字段」），并且是**安全**的：
  只同步选定列 + 部分列更新开启后，其它列保持原值；
- 少数场景仍会失败且**失败得清楚**：目标是 DUP/AGGREGATE 表、或目标表不是 merge-on-write；
- 任务详情里能看到 `partialColumnUpdate`，编辑时回显；
- 全列同步的行为与之前完全一致（不输出任何额外属性）。

## 风险与未验证

- 部分列更新已在真实 Doris 3.1.4 + MySQL 8.0 上完成端到端验证：
  源库 `UPDATE user_name` → Doris `user_name` 变为 `partial-v2`，`amount` 保持 `999.00`，
  作业全程 RUNNING。前提是 `partial_columns` 与 `columns` 头成对下发（见 §2）。
- `sequenceColumn` 与 `partial_columns` 同时开启时的交互未验证（seq 列必须在映射列里，校验器已检查前者）。
- 取消勾选全部列等价于"全列直通"，这在语义上是反直觉的边界：界面已用「已选 0 / 4 列（全列直通）」明示，
  但用户可能真的想要"不同步任何列"——那种需求应直接删任务。
- 判定"子集"用的是列**数量**比较而非集合包含：源表有 4 列、映射 4 列但不是同一组时不会判为子集。
  这是有意的保守（列名不匹配会在 Doris 侧失败），但也意味着该场景不享受部分列更新保护。

## 端到端验证记录（2026-11-30，本机全栈）

前置：MySQL 表 + Doris `UNIQUE KEY(id)` merge-on-write 表，两侧各写一行 `(1,'old-name',999.00)`。

1. 建任务：`partialColumnUpdate=true`，映射列 `id,user_name`（源表 3 列 → 子集）；
2. 校验生成的 YAML：`sink.properties.partial_columns: "true"` + `sink.properties.columns: "id,user_name"`；
3. 提交 → RUNNING；源库 `UPDATE ... SET user_name='partial-v2'`；
4. 45 秒后 Doris：`1  partial-v2  999.00` —— **未同步列 `amount` 未被覆盖**；
5. 反向证据（手工 Stream Load，不经平台）：
   - 只给 `partial_columns` → `amount` 变 NULL；
   - `partial_columns` + `columns` 头 → `amount` 保持 999.00（`NOT NULL` 表同样成立）。

## 验收

- 引擎 `FlinkCdcYamlGeneratorTest` +3：输出 `partial_columns`、`columns` 头成对输出、默认不输出；
- 服务端 `PartialColumnSubmitGuardTest`（6 例，真实 MySQL+Doris 元数据桩）：
  子集未开开关 → 409；UNIQUE + 开关 → 提交成功；DUPLICATE + 开关 → 409；全列 → 放行；
  多表 + 开关 → 400；结构不可读 → 降级放行；
- 前端 `task-column-subset.spec.ts`（6 例，含"全不选禁止保存"）：勾选决定 payload、全列不显示开关、
  UNIQUE 可开、DUPLICATE 禁用并给原因、全不选 = 全列直通；
- 真实环境（本机全栈 MySQL 8.0 + Doris 3.1.4）：
  子集未开 → 409「只同步部分列（源 4 列，映射 2 列）」；
  开启 → 校验通过且 YAML 同时含 `projection: "id, user_name"` 与 `sink.properties.partial_columns: "true"`；
  浏览器勾选 3/4 列并保存 → 任务实际落库 3 列 + `partialColumnUpdate=true`。
