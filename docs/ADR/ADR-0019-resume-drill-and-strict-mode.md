# ADR-0019：断点续跑真实演练，与 Stream Load 的 strict_mode 修复

- 状态：已接受
- 日期：2026-11-24
- 关联：`docs/PRD.md` §6.6；`docs/DEVELOPMENT-PROGRESS.md` B31；ADR-0016（真实 E2E 教训）

## 背景

T007 声称补数支持「只重试失败分片、断点续跑」，但这条能力**从未在真实环境演练过**：
自动化测试里的失败是假实现抛的异常，验证不了「Stream Load 真实拒绝时，分片状态与重试语义是否仍然正确」。

于是本轮把它做成 `tests/e2e` 里的固定场景。为了让失败可复现，需要一个**真实的、确定性的**分片失败方式。

## 决策一：用「目标表比源表窄」制造真实失败

试过的方案与结论：

| 方案 | 结果 |
|---|---|
| 往 DECIMAL(10,2) 塞 13 位整数 | **Doris 返回 Success**，值被悄悄改掉 → 不能用来制造失败（但暴露了下一条缺陷） |
| 塞无法转数值的字符串 | 非 strict 模式下 Success；`strict_mode=true` 时 `Fail / too many filtered rows` |
| 关掉 Doris / 停服务 | 影响整张表所有分片，做不出「单分片失败」 |
| **目标列比源列窄（VARCHAR(8) vs VARCHAR(64)）** | **只让含超长值的那个分片失败**，其余正常 → 采用 |

最终场景：源表 `resume_src(id, note VARCHAR(64))`，目标 `resume_sink(id, note VARCHAR(8))`，
在 `id=1300`（落在第 2 片区间）放一条 24 字符的 note → 第 2 片失败，其余 3 片成功 → `PARTIAL`。
修复数据后调 `POST /backfills/{id}/retry-failed` → 全部成功。

### 演练验证到的三件事

1. **失败是局部的**：`PARTIAL`，`failedShards=1`，且失败的正是含坏数据的那一片；
2. **重试只重跑失败分片**：成功分片的 `attempts` 与 `rowsLoaded` 在重试前后**完全不变**
   （这是「没有重复写」的直接证据，比看最终行数更强——Doris 是 UNIQUE KEY，重复写也会合并掉）；
3. **数据最终完整**：目标 4000 行 = 源端 4000 行。

## 决策二（真缺陷修复）：补数 Stream Load 必须开 strict_mode

做上面演练时意外发现：**不开 `strict_mode` 时，Doris 会静默改写坏数据并返回 Success**。

- 实测：把 `12345678901.23` 写进 `DECIMAL(10,2)` → `Status=Success`、`NumberFilteredRows=0`，
  值被截断/钳制。业务上这意味着**金额被悄悄改坏，而平台报告补数成功**；
- 这违反 AGENTS.md 的「禁止忽略 Stream Load 过滤行」；

修复（`HttpDorisStreamLoadClient`）：

1. 请求头加 `strict_mode: true`——坏值不再被静默接受，而是变成 filtered 行让本批导入失败；
2. 解析响应时**双保险**：即使某些版本/配置仍返回 `Status=Success`，只要 `NumberFilteredRows > 0`
   就判失败，并在错误信息里带上过滤行数与 label；
3. 单测覆盖两种情形（有过滤行 → 抛错；无过滤行 → 正常返回）。

### 为什么要在这里改，而不是「配个开关让用户选」

静默丢数据在数据同步产品里是不可接受的默认行为：用户不会去核对「补数到底写进去了几行」。
`strict_mode` 让问题在导入时就暴露。若现场确有需要放宽的场景，应显式设计配置项（登记 B32），
而不是默认不安全。

## 决策三：`attempts` 的语义写清楚

`resetFailedShards` 会把 `attempts` 归零——这是必需的：`executeShard` 的循环是
`for (attempt = shard.attempts()+1; attempt <= maxAttempts; attempt++)`，
若不清零，`maxAttempts=1` 的作业重试时会「一次都不执行」（T007 修过这个 bug）。

因此 `attempts` 表示**本轮尝试次数**，不是累计次数。演练最初把它当成累计来断言（期望 2），
实测为 1 —— 这不是 bug，而是语义没写清。处理方式：

- 断言改为验证**可观测效果**（失败分片 status 由 FAILED → SUCCEEDED、其 1000 行确实写入）；
- 语义写进 RUNBOOK；
- 「累计尝试次数不可见」登记为 B31（需要新增列与迁移，属于可观测性改进，不在本轮强塞）。

## 后果

- 补数遇到类型/长度/精度不匹配时**会失败并给出原因**，而不是写入被改坏的数据；
  这意味着过去「看起来成功」的作业，现在可能显式失败——这是有意的收紧；
- `tests/e2e/run.sh` 现在有 47 项断言，覆盖：补数、时区、核对四类差异、截断、差异→补数闭环、
  **断点续跑（真失败 → 真重试）**；
- 单个分片失败不再需要人工「整表重跑」，重试只打失败分片。

## 遗留

| 编号 | 内容 | 级别 |
|---|---|---|
| B31 | 分片 `attempts` 只反映本轮，历史累计尝试次数不可见 | P2 |
| B32 | `strict_mode` 目前固定开启，未提供「放宽并记录过滤行」的显式配置 | P2 |
| B33 | 分片失败原因只存在 `last_error` 文本里，缺少结构化分类（类型/长度/权限/网络） | P2 |
