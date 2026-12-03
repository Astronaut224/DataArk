# ADR-0021 操作者归属：ThreadLocal 上下文 + 保留字 + 后台不伪造发起人

- 状态：已采纳（B41）
- 日期：2026-11-24
- 相关：[ADR-0020 鉴权](ADR-0020-authentication.md)

## 背景

B12 引入登录后，审计表 `sync_audit_log.actor` 与任务版本 `sync_task_version.created_by`
仍然写死 `"system"`（T002 时代的占位注释写着「接入鉴权后改为取当前用户」）。

后果不是「少了点信息」，而是**审计失去证明力**：

- 能证明「某人登录过」，不能证明「谁删了任务 / 谁触发了补数」；
- 前端任务版本弹窗一直有一列「操作者」（`TaskVersionsDialog.vue`），永远显示 `system`——
  UI 在承诺一个后端没实现的能力；
- 排查事故时无法回答最基本的问题：「这个变更谁做的」。

另外发现两个**审计本身不可信**的缺陷（本轮一并修）：

1. `sync_audit_log.result` 恒为 `SUCCESS`，连 `LOGIN_FAILED` 也写 `SUCCESS`；
2. `TaskService` 的创建/修改/删除**完全没有审计**——产品最核心的对象不可追溯。

## 决策

### 1. ThreadLocal 上下文，而不是给每个 service 加参数

`ActorContext`（`common/audit`）持有当前线程的操作者；`AuthFilter` 解析会话后写入，
`AuditLogRepository` 与 `TaskService` 读取。

不选「显式传参」的理由：要改成 `createDataSource(actor, request)`、`submit(actor, ...)`
穿过十几个 service 签名，其中大部分方法对「谁在调用」毫无兴趣；改动面大、易漏、
且容易在某一层悄悄传成 `null`。

**接受隐式状态的代价，用两条约束把风险压住：**

| 约束 | 做法 |
|---|---|
| 失败方向必须是「未知」而不是「记错人」 | 上下文为空时取 `system`。后台调度线程天然没有值，不会把上一个请求的用户带进定时任务 |
| 必须清理，否则串到下一条请求 | 过滤器统一 `try/finally { ActorContext.clear() }`；`clearsActorAfterRequest` 测试直接断言请求结束后 `current() == system` |

ThreadLocal 不随线程池任务传播——这正是想要的：跨线程一律降级为 `system`，**永不冒充**。

### 2. 三个取值，两种保留字

| 取值 | 含义 |
|---|---|
| `<用户名>` | 通过会话认证的真实用户 |
| `system` | 平台后台动作（调度/异步线程），无登录主体 |
| `anonymous` | 有请求但无可信身份（仅 `auth-disabled=true` 的开发/测试环境） |

`system` / `anonymous` **不能被注册成用户名**（`AuthService.validateUsername`，管理员引导
`AdminBootstrap` 同样校验，大小写不敏感）。否则任何用户都能把自己的动作伪装成平台动作——
**可伪造的归属比没有归属更糟**。

`actor` 只来自服务端会话，不读任何请求头。`X-Actor: mallory` 之类的头不会影响归属（有测试）。

### 3. 异步完成不伪造发起人

`TASK_DEQUEUE`、`BACKFILL_FINISH`、`RECONCILE_DONE` 在工作线程上执行，那里没有可信身份，
一律记 `system`。刻意**不**把发起人透传到异步线程（那需要人为传递上下文，一旦传错就是伪造）。

归属不因此丢失：发起动作（`TASK_QUEUE` / `BACKFILL_CREATE` / `RECONCILE_CREATE`）记的是真实
用户，且与完成记录共享同一个 `object_id`，按对象 id 关联即可还原「谁发起 → 何时完成」。
E2E 用一条 SQL 断言这种关联真实存在（`后台完成记录可按 object_id 追到发起人`）。

### 4. 登录流程显式覆盖身份

登录接口是公开路径，过滤器只能给 `anonymous`；而 `LOGIN_SUCCESS` 必须记成登录的那个人。
所以 `AuthService` 用 `ActorContext.runAs(user.username(), ...)` 在记录瞬间切换身份、结束后恢复。
登出同理——必须先 `resolve(token)` 取到会话身份，**再**撤销，否则撤销后身份就没了。

## 具体交付

| 位置 | 内容 |
|---|---|
| `common/audit/ActorContext` | 新增：`current()/set()/clear()/runAs()/isReserved()` |
| `common/audit/AuditLogRepository` | 取 `ActorContext.current()`；新增 `recordFailure`，`result` 只允许 `SUCCESS`/`FAILED` |
| `auth/AuthFilter` | 会话解析后 `set(username)`，`try/finally` 清理；公开/关闭鉴权时记 `anonymous` |
| `auth/AuthService` | 登录成功/失败、登出显式归属；`validateUsername` 拒绝保留字 |
| `task/TaskService` | 版本 `created_by` 取真实用户；新增 `TASK_CREATE`/`TASK_UPDATE`/`TASK_DELETE` 审计 |

## 为什么不新增迁移

`sync_audit_log` 与 `sync_task_version` 已有 `actor` / `created_by` 列，本轮只是把值写对。
刻意**不**加 `trace_id`、`actor_role` 列：

- `trace_id`：审计目前没有查询接口（B11），加了也没人用；
- `actor_role`：角色会随时间变化，把当时的角色快照写进审计行，日后看来反而误导。
  归属只记**身份**，权限判断留给当时的鉴权日志。

## 验收

| 层 | 证据 |
|---|---|
| 接口测试 | `ActorAttributionTest` 12 例：真实归属、不同用户不同 actor、版本 `created_by`、登录/登出归属、失败记 `FAILED`、后台记 `system`、上下文清理、请求头不可伪造、保留字拒绝、任务增删改审计 |
| 真实进程 | `tests/auth-smoke/run.sh` 18 项断言（新增 5 项：数据源创建 201、业务动作归属、登录归属、`FAILED`、无请求动作被误记 `system`） |
| 真实链路 | `tests/e2e/run.sh` 新增 11 项归属断言，其中包含「后台完成可按 `object_id` 追到发起人」 |
| 回归 | 后端 289 例（server 233 + engine 33 + migrator 23）全绿 |

## 已知限制

1. **跨线程不传播**：若将来把某个请求内的动作改成 `@Async`，该动作会记为 `system` 而不是用户。
   这是有意的保守选择——需要精确归属时，应在提交任务时把发起人持久化到作业行，而不是传 ThreadLocal；
2. **`VIEWER` 越权被拒（403）不落审计**：避免攻击者用大量越权请求刷满审计表。
   若需要「越权尝试也要留痕」，应单独设计限流 + 采样，而不是直接写；
3. 审计仍**只写不读**（无查询接口，B11）。

## 后续

- B11：审计查询接口与保留期策略（本 ADR 让审计真正有内容可查）；
- B37：多实例共享会话——会话一旦跨实例，`actor` 仍取服务端会话，不受影响。
