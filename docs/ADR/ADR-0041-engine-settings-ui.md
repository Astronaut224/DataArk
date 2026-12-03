# ADR-0041 引擎准入策略界面化（运行时覆盖 application.yml）

- 状态：已采纳
- 日期：2026-11-29
- 相关：[ADR-0007 CDC 引擎边界](ADR-0007-cdc-engine-boundary.md)、
  [ADR-0011 准入与排队](ADR-0011-admission-and-queue.md)、
  [ADR-0032 容量内存与排队](ADR-0032-capacity-memory-and-queue.md)

## 背景

平台提交任务前的准入判定依赖 `dataark.engine.*` 这几项：

- `slot-budget`（平台可用 slot 上限，多团队共用集群时画边界）
- `min-free-memory-mb`（内存余量下限，低于它就排队）
- `queue-enabled` / `queue-interval-seconds` / `queue-timeout-seconds`（排队开关与节奏）
- `max-parallelism-per-task`（防单任务吃满集群）

这些都是配置文件项，**改动必须重启进程**。而本平台部署形态是单实例、会话保存在进程内存
（见 B37），重启的代价是「所有人都被踢下线」。

2026-11-29 的真实使用暴露了这个问题：本机 Flink 集群只有 1 个 slot，第二个任务提交后一直排队；
要放开就只能改 yml + 重启，而重启期间页面上所有人掉线。这类参数本来就是**随集群容量调整的运维参数**，
不应该和代码发布绑定。

## 决策

### 1. 新增 `engine_setting` 键值表，只存「与默认值不同」的项

```sql
CREATE TABLE engine_setting (
    setting_key   TEXT PRIMARY KEY,
    setting_value TEXT NOT NULL,
    updated_by    TEXT,
    updated_at    TEXT NOT NULL
);
```

- 没有覆盖行 = 跟随 `application.yml`。保存时**与默认值相同的项会删掉覆盖行**，
  这样以后运维改 yml 依然生效，不会被一条历史覆盖悄悄挡住；
- 用键值表而不是单行宽表：以后加可配项不必重建表（SQLite 的 `ALTER` 能力有限）；
- `slot-budget` 用空串表示「不限」，与「没有这一行（跟随配置）」区分开。

### 2. 生效值 = 默认值 + 覆盖，每次判定时读取

`EngineSettingsService.current()` 合并两者；`TaskRunService` 的提交准入、排队推进、
容量展示改读它。方法名刻意与 `EngineProperties` 一致（`slotBudget()` / `minFreeMemory()` /
`queueTimeout()` / `maxParallelism()` / `queueingEnabled()`），调用点只换来源、不改语义。

**脏数据降级**：库里被手工改坏（`slot-budget=abc`）时按"无覆盖"处理并告警，
而不是让所有提交失败——配置可修，平台不能挂。

### 3. 排队间隔：固定 tick + 节流，而不是动态改 `@Scheduled`

`@Scheduled(fixedDelayString = ...)` 在启动时定型，无法随设置变化。改为固定每 3 秒醒一次、
只有"距上次推进"达到生效间隔才真正推进。改大改小都在下一次 tick 生效，无需重启。

### 4. 界面只改平台准入，不碰集群

集群真实 slot 数由 Flink 部署决定（`taskmanager.numberOfTaskSlots` 或 TM 数量），
Flink REST 没有「热改 slot 数」的接口。所以设置页把两件事分开摆：
**准入策略（可改）** 与 **集群容量（只读）**，并明确写出"调大上限只会放开闸门，不会多出 slot"。

### 5. 权限：读所有登录用户，写仅 ADMIN

读开放：容量与策略透明更利于排障（比如"为什么我的任务在排队"）。

写收紧：改大 slot/并行度上限等于放开集群资源闸门，一个人的调整影响所有人的提交。
与用户管理同级（`Role.canManageEngine()`），并写审计 `ENGINE_SETTINGS_UPDATE`（含改了哪几项）。

## 后果

- 调整准入策略不再需要重启，也不会踢掉登录会话；
- 设置页同时展示"生效值 / 默认值 / 哪些项被改过"，半年后还能说清某个数字的来历；
- 新增一次 SQLite 查询（每次提交与每次排队推进各一次，本机实测可忽略）；
- **不解决容量问题**：slot 不够时该排队还是排队。要真并发更多任务，必须在 Flink 侧扩容；
- 配置与库不一致时的优先级是「库覆盖 > yml」，这一点必须写进文档，否则排障时会怀疑配置文件不生效。

## 被否的备选方案

| 方案 | 否掉的原因 |
|---|---|
| 允许直接修改 `EngineProperties`（Spring bean） | 它是启动期定型的 record，改它等于自造可变全局状态，还绕过了审计 |
| 引入配置中心 / Redis | 单实例 + SQLite 的部署形态里，多一个外部依赖只为存 6 个值，运维成本不成比例 |
| 让平台调 Docker/K8s API 扩 TaskManager | 需要平台持有宿主机编排权限，越过「轻量管理 + 只读元数据」边界（见 AGENTS.md 最小权限） |
| 只做文档、不改界面 | 重启踢人的成本仍在，等于把运维负担留给使用者 |

## 验收

- 后端 `EngineSettingsApiTest` 6 个用例：默认值可见、改完立即生效 + 留审计、
  改回默认值删除覆盖、非法值 400、OPERATOR 只读 403、**设置真的进准入判定**
  （并行度上限调到 1 后，并行度 2 的任务提交被拒）；
- 前端 `engine-settings.spec.ts` 4 个用例：生效值/默认值/「已修改」标记、
  保存提交当前值并刷新容量、非 ADMIN 只读、无空闲 slot 且有排队时明确提示"容量不足"；
- 契约：`docs/openapi/dataark-api-v1.yaml` 已加 `GET/PUT /v1/engine/settings`，
  由 `OpenApiContractTest` 双向校验。
