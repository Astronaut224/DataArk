# ADR-0008：任务版本模型（不可变快照 + 脱敏预览）

- 状态：已接受
- 日期：2026-11-24
- 关联：T005；`docs/API.md` §6；`docs/ADR/ADR-0007-cdc-engine-boundary.md`

## 背景

同步任务会被反复修改：加表、改字段映射、调并行度。约束与风险：

1. 审计要求能回答「上周提交到集群的到底是哪份配置」——所以**历史必须可追溯且不可篡改**；
2. 任务配置里会出现数据库账号密码，但**配置快照不能存密码**（泄露面、备份与导出风险）；
3. 用户需要在上线前知道「这份配置会生成什么 YAML」，而不是保存后才发现不合法；
4. 本阶段（T005）不做提交，但提交（T006）必须能引用一个确定的版本。

## 决策

### 1. 两表模型：任务头 + 版本快照

- `sync_task`：任务级元信息 + `current_version` 指针（可变）；
- `sync_task_version`：每次修改追加一行，保存完整 `spec_json` 快照（**只增不改**）；
- 唯一索引 `(task_id, version)` 保证版本号不重复；
- `PUT /tasks/{id}` 语义是「全量替换 + 产生新版本」，不是局部 patch。

### 2. 不可变性由数据库兜底

应用层没有任何更新版本行的代码路径，但「约定」不足以防止未来误写，因此在迁移脚本里加触发器：

```sql
CREATE TRIGGER trg_sync_task_version_immutable
BEFORE UPDATE ON sync_task_version
BEGIN
    SELECT RAISE(ABORT, 'sync_task_version 不可修改（版本必须不可变）');
END;
```

这带来一个**真实缺陷修复**：迁移器的语句拆分原本按 `;` 朴素切分，会把触发器体截断
（SQLite 报 `incomplete input`）。现已改为感知 `BEGIN ... END` 块（并补了两个回归测试）。

### 3. 快照不含凭据

- `spec_json` 只保存 `sourceDatasourceId` / `sinkDatasourceId` 与表/字段映射、并行度等；
- 密码只在**提交时**从 `sync_datasource_secret` 解密（T006），版本记录里永远没有密文或明文；
- 每个版本存 `checksum = SHA-256(spec_json)`，可用于比对「同配置重复提交」。

### 4. 预览必须脱敏，且校验一次报全

- 版本记录同时保存 `yaml_preview`（由 `FlinkCdcYamlGenerator.generateRedacted` 生成，密码恒为 `******`）；
- 校验复用引擎 `TaskSpecValidator`，与真正提交时**同一套规则**，避免「界面说可以、提交才失败」；
- `POST /tasks/validate` 用于草稿试校验，不产生任务与版本。

### 5. server-id 由任务名派生（临时策略）

多个 CDC 任务共用同一 Flink 集群时，MySQL `server-id` 必须唯一。T005 按任务名派生成
`5400 + (hash % 1000) * 10` 的 5 号区间，保证同任务稳定、不同任务大概率不冲突。

**这是临时策略**：哈希有碰撞可能。T006 必须提供显式 `serverId` 配置 + 冲突检测，
并在提交前校验集群内已占用区间。

## 后果

- 版本数量随修改线性增长；快照体积小（不含凭据、仅映射），暂不做归档；
- 删除任务会级联删除版本（审计需要长期留存时应改为软删除，属 T011 交付项）；
- 触发器使「修正历史版本」不再可行——若某版本有误，只能追加新版本，这正是期望行为；
- 版本表不能 `UPDATE` 也意味着**不能用 SQL 手工修数据**，排障时要靠新增版本或恢复备份。
