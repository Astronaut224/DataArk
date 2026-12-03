# ADR-0028 保存点纳入平台管理：登记 / 列出 / 真删 / 不自动清理

- 状态：已采纳（B03）
- 日期：2026-11-25
- 相关：[ADR-0026 保存点跨文件系统](ADR-0026-savepoint-cross-filesystem.md)、[ADR-0027 状态自动收敛](ADR-0027-run-status-convergence.md)

## 背景

保存点此前只作为「某个 run 的一个字段」存在。具体后果：

- 任务第 3 次运行生成保存点 A，第 5 次运行把字段覆盖成 B —— **A 从平台视野里消失**，
  文件还在磁盘/HDFS 上，没人知道它存在；
- `file:///tmp/savepoints` 会被这样积累的保存点撑满；
- 要恢复时，只能从 Flink 侧日志里翻路径，"能不能用哪个"没有任何依据。

## 决策

### 1. 按 **path** 登记，独立成表

`sync_task_savepoint` 以 `path` 唯一。理由很实际：**删除是按路径删的**，
如果同一个路径能有两条记录，"删除"就会删一条留一条，而文件只有一份。

登记是幂等的（`ON CONFLICT(path) DO UPDATE`），因为停止与巡检可能同时登记同一个路径——
"先查后插"会撞唯一约束。已 `DELETED` 的记录不会被重新登记成 `ACTIVE`
（否则删掉的路径会因为一次巡检"复活"，让人以为文件还在）。

### 2. 删除必须由 Flink 执行，且**先删后标记**

顺序是：`markStatus(DELETING)` → `POST /savepoint-disposal` → 轮询结果 → 才写 `DELETED`。

反过来（先标 `DELETED` 再调接口）会出现"平台说删了、文件还在"的假象，
比没有这个功能更糟——运维会相信平台，然后磁盘满了。

为什么用 Flink 的接口而不是平台直接删目录：文件可能在 HDFS/S3 上，**平台没有对应 FS 客户端**。
由 Flink 处理才能覆盖它支持的所有存储。

引擎未配置时**直接失败**（不落 `DELETED`）：删除是破坏性操作，不能假装成功。

### 3. 本地路径删完要**复查目录**

`file://` 时平台能自己确认：删除结果返回后检查目录是否真的不存在。

- 目录没了 → 记 `DELETED`，`message` 写明已复查；
- **目录还在 → 报 409 冲突，状态保持 `DELETING`**，不标 `DELETED`。

这条是"诚实"的具体体现：Flink 报完成不等于文件没了（可能删了子目录、可能被重建）。
分布式路径平台读不了，就如实写「已由 Flink 删除（分布式路径，平台无法复查）」——
**能查的说查过，不能查的说查不了**。

### 4. 不删正在被活跃运行使用的保存点

若某个 `QUEUED/SUBMITTING/RUNNING/STOPPING` 的 run 以该路径恢复，删除就把它脚下的地板抽了
——下次升级失败时无法回滚。所以查询里带 `inUse` 标记，删除前强制校验，前端据此禁用按钮。

### 5. **不做自动清理**

B03 的原始描述提到"清理与保留期"，但这里明确**只提供清单，不自动删**：

保存点就是恢复点。自动清理会在"磁盘要满了"和"唯一的回滚点"之间做一个平台无权做的选择，
而且通常是在出事那天才发现删错了。所以：

- `GET /api/v1/savepoints` 列出所有 `ACTIVE` 保存点（含 `createdAt`、`inUse`），
  运维据此判断哪些可以清；
- 删除必须由人显式调用 `DELETE /api/v1/savepoints/{id}`。

保留期可以作为**标记**（将来在清单里标出超期项），但不作为删除触发器。

## 交付

| 位置 | 内容 |
|---|---|
| `V016__task_savepoint.sql` | 登记表（path 唯一）+ 任务维度索引 |
| `SavepointRepository` | 幂等登记、按任务列出、`usedByActiveRun` 查询、状态流转 |
| `SavepointService` | 列出 / 删除（disposal + 轮询 + 本地复查）、登记钩子 |
| `FlinkRestClient#disposeSavepoint/disposalOperation` | 按 1.20 官方契约调用 |
| `CdcEngineClient` | 暴露删除与结果查询；未配置时删除明确失败 |
| `TaskRunService` | 停止成功、巡检补回路径两处登记 |
| `GET /tasks/{id}/savepoints`、`GET /savepoints`、`DELETE /savepoints/{id}` | 接口 |

## 验收

`SavepointApiTest` 7 例：

| 用例 | 证明 |
|---|---|
| `registersOnStop` | 停止成功后自动登记，可在任务下列出，并标出 `inUse` |
| `registerIsIdempotent` | 同一路径两次停止只留 1 行（否则删除会删一条留一条） |
| `deletesViaDisposal` | 走 Flink disposal，标记 `DELETED`，如实说明无法复查 |
| `verifiesLocalRelease` | 本地目录仍在 → 409 冲突且状态不标 `DELETED` |
| `reportsDisposalFailure` | Flink 删除失败 → `FAILED` + 原因可见 |
| `refusesWhenInUse` | 被活跃运行引用 → 409 |
| `rejectsUnknownAndDeleted` | 404 / 已删除再删 409 |

## 已知限制

1. **没有自动清理**（决策 5，有意）：磁盘仍可能被历史保存点占满，需要运维按清单处理；
2. 删除是**异步**的：15 秒内没结果会保持 `DELETING`，需要下次再删或刷新查看；
3. 只登记**平台自己产出的**保存点：人工在集群上生成的保存点不会出现在清单里
   （没有可靠的发现机制，也不想伪装成能发现）；
4. 备份策略不在本轮（保存点是恢复点，备份是另一层，需要存储侧能力）。
