# ADR-0026 保存点跨文件系统：自带 triggerId 取回路径 + 预检只做提示

- 状态：已采纳（B14）
- 日期：2026-11-25
- 相关：[ADR-0007 引擎边界与提交方式](ADR-0007-cdc-engine-boundary.md)、[ADR-0016 补数幂等（实测缺陷）](ADR-0016-real-e2e-findings.md)

## 背景

B14 的原始问题是「保存点/恢复只在 `file://` 验证过，生产需要 HDFS/S3 并验证恢复」。
拆开看，它其实包含两个独立问题，而且都不是"支持一个 URI scheme"这么简单：

1. **从分布式存储恢复要拿到确切路径。** Flink 停止时会把保存点写到一堆
   `savepoint-<jobid前4>-<随机后缀>` 这样的目录里。平台此前调用 `stop` 后把响应丢掉，
   路径就只剩 Flink 侧日志里有——运维要去集群上翻，或者手动 `hdfs dfs -ls`。
   没有路径，"从 HDFS/S3 恢复"这件事在平台里就是不可用的。
2. **把路径写错时，报错来得太晚。** scheme 写错、缺 Flink 文件系统插件、路径不存在，
   这些错误目前全都在**作业启动阶段**才出现，错误信息离"该装什么插件"很远。

## 决策

### 1. 停止时自带 `triggerId`，确定性地取回保存点路径

Flink 1.20 官方 REST（`rest_v1_dispatcher.yml`）里 `StopWithSavepointRequestBody` 的字段是
`drain` / `formatType` / `targetDirectory` / **`triggerId`**（pattern `[0-9a-f]{32}`），
响应是 `TriggerResponse { request-id }`；异步结果查
`GET /jobs/:jobid/savepoints/:triggerid` → `AsynchronousOperationResult`，
其中 `operation.location` 就是保存点全路径（S3 上也是完整 `s3://...`）。

平台**自己生成** `triggerId` 并放进 stop 请求体，好处是：

- 不依赖响应里的 `request-id`。那个值一旦因超时/网络中断丢失，就再也查不到这次保存点了；
- 重试安全：同一个 triggerId 重发不会产生多个保存点（官方文档明确这一点，直到
  `rest.async-store-duration` 过期）。

取回后写进 `run.savepoint_path`，界面上直接可见、可直接用于恢复。

### 2. 等待有上限，超时既不判成功也不判失败

`savepointWaitSeconds`（默认 15 秒）内轮询，三种结果分别处理：

| 情况 | 处理 |
|---|---|
| COMPLETED 且有 location | 落库路径，消息写「已停止，保存点：<路径>」 |
| 有 failure-cause | 消息写失败原因（不掩盖） |
| 超时仍在进行 | `pending`，消息写「保存点仍在生成（triggerId=…），稍后刷新可见」 |

**超时不等于失败**：作业确实在停、保存点确实在写，此时报 FAILED 是错的；
但也不能报成功——因为没有路径。所以单独用一个状态表达"还没结果"。

### 3. 路径格式校验必拦，可达性预检只提示

这是本 ADR 最重要的取舍。

**必拦（400）**：没有 scheme 的裸路径、未知 scheme、结构错误（`hdfs://` 缺 authority）、
控制字符。理由：这些**永远是错的输入**，与运行环境无关。

**只提示**：本地路径不存在、缺少 `_metadata`、本机缺少 Flink 插件。

为什么可达性不拦——平台**无法确定 Flink 在哪**：

- CLI 可以用 `-t remote` 提交到远处集群，本机文件系统与 JobManager 无关；
- 也可能是容器里的另一个文件系统（RUNBOOK 里就有 Docker 部署方式）；
- 插件目录查的是**本机** `$FLINK_HOME/plugins`，远程集群的插件与本机无关。

硬拦「本机看不到这个路径」会把合法部署挡在门外，这比漏报更糟。
所以把预检结论写进 run 消息（`已提交：…（保存点预检：<结论>）`），
用户提交时当场就能看到「这次恢复没有经过内容检查」，而不是以为平台验证过了。

**唯一会真的读内容的是 `file://`**：平台就在本机，能查目录、能看 `_metadata` 标志文件。
只判"目录存在"不够——空目录同样是错的，恢复时才会失败。

### 4. 方言/路径解析走 URI，不要手工切字符串

`file:///C:/data/sp`（Windows 盘符）手工去掉 `file://` 会得到 `/C:/data/sp` —— 非法路径。
这个 bug 是单元测试在 Windows 上跑出来的，改为 `Path.of(URI.create(value))`。

## 交付

| 位置 | 内容 |
|---|---|
| `SavepointPaths` | scheme 白名单、`requireValid`、`preflight`（本地真查 / 分布式查插件）、URI 解析 |
| `FlinkRestClient#stopWithSavepoint` / `#savepointOperation` | 按 1.20 官方契约调用，自带 triggerId |
| `CdcEngineClient.StopResult` | triggerId / 路径 / 失败原因 / pending，`describe()` 生成可读消息 |
| `CliCdcEngineClient#stop` | 校验 → 触发 → 有界轮询 → 返回结果 |
| `TaskRunService#stop` | 落库保存点路径 + 审计带路径与 triggerId |
| `TaskRunService#resume` | 格式校验 + 预检提示进消息 |

## 验收

| 项 | 证据 |
|---|---|
| 裸路径 / 未知 scheme / 结构错误被拒绝 | `SavepointPathsTest` 8 例 + `SavepointResumeApiTest` 2 例 |
| 本地保存点真查 `_metadata` | `SavepointPathsTest.localPreflightIsHonest` |
| 分布式路径 `checked=false`（不假装检查过） | `SavepointPathsTest.remotePreflightDoesNotClaimCheck` |
| 缺插件报错可行动（指出装什么、装到哪） | `SavepointPathsTest.missingPluginIsActionable` |
| 停止把 Flink 返回路径落库并可查 | `SavepointResumeApiTest.stopRecordsSavepointPath`、`TaskRunApiTest.stopsGracefully` |
| 超时如实说「仍在生成」 | `SavepointResumeApiTest.pendingSavepointIsNotReportedAsSuccess` |
| HDFS/S3 路径被接受且路径原样传给引擎 | `SavepointResumeApiTest` 2 例 |

## **未验证**（必须说清）

本机没有 Flink 集群、也没有 HDFS/S3，**端到端「写 HDFS/S3 保存点并从中恢复」未验证**。
已验证的是：平台侧的契约、校验、路径捕获与持久化（用桩引擎 + 真实 HTTP 层）。
真实环境验证步骤见 `docs/RUNBOOK.md` §10.9。

## 已知限制

1. ~~超时后需要**手动刷新** run 才会再查一次~~ → **已由 B02 解决**（ADR-0027）：
   运行巡检每 30 秒凭 `savepoint_trigger_id` 把路径补回并留痕；手动 `refresh` 仍可用；
2. 只取 `operation.location`，不读取保存点内容（平台没有对应 FS 客户端）；
3. S3 需要 `flink-s3-fs-hadoop`（或 presto 版）与 `s3.endpoint`/AK 配置，这两项由部署方负责，
   平台只做"有没有装"的检查；
4. 保存点的**清理与保留期**不在本轮（B03）。
