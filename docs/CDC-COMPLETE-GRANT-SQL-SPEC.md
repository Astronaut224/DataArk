# CDC 权限预检：面向 DBA 的完整授权 SQL 正式规格

- 日期：2026-12-31
- 状态：已实现（2026-12-31；真实 MySQL 8.0.46 已验收，MySQL 8.4.x 未验证；证据见 `docs/evidence/T03-mysql-grant-2026-12-31.md`）
- 发布：[#26](https://github.com/Astronaut224/DataArk/issues/26)
- 范围：MySQL **源数据源**「测试连接 → CDC 权限预检」的授权输出与前端展示；不涉及 Doris 目标权限、源库 binlog 参数修改、自动执行授权
- 关联：[ADR-0055](ADR/ADR-0055-cdc-prerequisites-precheck.md)、[ADR-0007](ADR/ADR-0007-cdc-engine-boundary.md)、[RUNBOOK §6.5/§6.6.15](RUNBOOK.md)、`MysqlCdcReadiness`、`CdcReadiness`、`ConnectionTestResultPanel.vue`
- 背景证据：[DEVELOPMENT-PROGRESS 2026-12-04 权限误报修复](DEVELOPMENT-PROGRESS.md)（表级授权的历史现场）

## Problem Statement

MySQL 数据源「测试连接」的 CDC 权限预检会返回逐项判定与 `grantStatements`（按当前判定为缺失的权限生成，供 DBA 执行）。现场反馈：**按页面生成的 SQL 授权后，账号仍少数据库**。现有实现足以解释这一现象，而且不是单个提示文案的问题：

1. **生成的是“缺项增量”，不是完整授权**。`grantStatements` 只把 `state != GRANTED` 且必需的权限放进脚本；已判为具备的权限不会出现在脚本里。
2. **表级授权被判定为“已具备 SELECT”**。账号只要在默认库的任意表上有 `SELECT`（哪怕只有一张或几张表），当前判定就把 SELECT 记为 `GRANTED`，不会再生成任何 SELECT 授权。历史修复（2026-12-04）已把“表级授权可用”作为不误报的进步，但它同时意味着**新增表、其它库不会得到授权**，页面也不给出全量升级路径。
3. **SELECT 只生成到数据源的默认库**。当数据源配置了 `database`，代码生成的是 `GRANT SELECT ON \`<database>\`.*`；如果同一 MySQL 上还要使用其它库，这些库不会因为执行了该脚本而获得访问权限。
4. **`SHOW DATABASES` 被当作“任意授权即可见”，因此几乎不会出现在脚本里**。MySQL 的 `SHOW DATABASES` 只会列出当前账号有权限的库；账号只有某一个库/某几张表的权限时，看到的就是那一小部分库，哪怕它在另一个库上也配置了数据源。`GRANT SHOW DATABASES ON *.*` 才是“列出全部库”的显式授权。
5. **页面按条展示并逐条复制**。用户可能只执行了其中一部分（例如全局权限那条），而 SELECT / SHOW DATABASES 没带上，于是看起来“已经按生成 SQL 授权，却还是少库”。

按 [RUNBOOK §6.5.1](RUNBOOK.md) 的既有运维矩阵，推荐的源库授权本来就是：

```sql
GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'dataark'@'%';
```

而当前生成器在配置了默认库时收缩成库级 SELECT，且只补缺失项；代码行为与运维文档的“完整授权”要求不一致。

用户要的是：**当权限预检给出问题时，页面能直接给出一段可整体发给 DBA 的完整 SQL；DBA 执行一次后，账号应具备 CDC 所需的全局权限、能看到该 MySQL 上需要访问的数据库并读取它们，不再需要按库反复补授权。**

## Solution

保留现有“逐项判定 + 缺失明细 + 固定账号”的预检价值，同时把授权输出从“缺项增量”改为“**完整的全局基线脚本**”：

1. 新增一条完整授权输出：`CdcReadiness.grantScript`（单段字符串，含说明注释与可执行语句），并把接口已有的 `grantStatements` 改为同一套完整基线的**可执行语句列表**（不再混入注释文本）。状态码、预检分级、连接成功/失败判定不变。
2. 只要当前账号可读出且尚未满足**全局基线**，就生成完整脚本；脚本授予（按当前快照策略）：
   - `SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.*`；
   - 快照加锁时另给 `RELOAD ON *.*`（并提示可用动态权限 `FLUSH_TABLES` 替代）；快照不加锁时不给这两个权限；
   - 全部用 `CURRENT_USER()` 的真实账号与 host，绝不含密码。
3. 不再生成以默认库为范围的 SELECT；完整脚本使用 RUNBOOK 的全局基线，一次性覆盖当前与未来的来源库，解决“授权后仍少数据库”。这是明确的权限范围选择（见 Further Notes 的安全取舍）。
4. 前端改为**单块展示、一次复制**：用 `grantScript` 展示一整段 SQL 和一个“复制完整 SQL”按钮；不再以“复制第 N 条”作为主操作，避免 DBA 只执行部分语句。
5. 现有判定结果、表级/库级授权的“当前默认库可用”事实仍保留；当只是范围小于全局基线、没有任何阻断时，页面给出明确的完整脚本入口并说明“当前默认库可用，完整脚本用于覆盖全部库”，不把预检误改成阻断。
6. 本规格不自动执行任何 GRANT、不创建账号、不修改 binlog 参数、不触碰目标 Doris 权限。

## User Stories

1. 作为数据开发，我在数据源测试连接时看到 CDC 权限问题，想直接得到一段可整段发给 DBA 的 SQL，而不需要我从多条提示里自行拼出。
2. 作为数据开发，我希望这段 SQL 使用当前账号的真实用户名/host（来自 `CURRENT_USER()`），不用我手工替换账号。
3. 作为 DBA，我希望收到的是一段完整、可读、可重复执行的脚本，明确列出 CDC 需要的全局权限，不需要再向使用方追问缺了哪些库。
4. 作为 DBA，如果当前快照策略已经开启“快照不加锁”，我不想再被要求授予 `RELOAD` 或 `FLUSH_TABLES`。
5. 作为数据开发，我希望 DBA 只执行一次完整脚本后，账号能看到该 MySQL 上我需要使用的全部来源库并能读取其中的表，而不是执行后仍看不到部分库。
6. 作为数据开发，我当前默认库只被授予表级 SELECT 时，仍希望预检不误报“没有 SELECT”，但同时看到可升级到全库基线的完整脚本。
7. 作为数据开发，我希望页面保留对当前默认库是否可用的真实判定，不要把“表级授权够当前表”误报成完全不可用，也不要把“只覆盖当前库”冒充成“完整授权”。
8. 作为数据开发，我希望一键复制得到完整脚本，而不是只复制第一段全局 GRANT；如果剪贴板不可用，我能看到并手工复制整段文本。
9. 作为数据开发，如果账号无法读取（`CURRENT_USER()` 为空），我希望页面明确说明无法生成账号级的 GRANT 脚本，而不是给出错误账号或空白脚本。
10. 作为数据开发，如果 `SHOW GRANTS` 读不到或仅通过角色获得权限，我希望预检仍如实标注“无法判定/可能已通过角色具备”，不要据此声称权限已满足；完整脚本仍按全局基线给出。
11. 作为运维，我希望 binlog 配置问题（`log_bin`、`binlog_format` 等）与授权脚本分开显示；GRANT 脚本不能也不应该伪装成能修 binlog 配置。
12. 作为平台安全负责人，我希望平台绝不自动执行 GRANT、日志/审计/响应里不出现密码，生成的 SQL 可复制但不自动保存。
13. 作为维护者，我希望旧的 `grantStatements` 消费方仍能拿到可执行语句，新的前端使用单段 `grantScript`，API 增长是向后兼容的。
14. 作为维护者，我希望真实 MySQL 上证明“执行一次完整脚本前后，库可见性与 SELECT 范围发生变化”，而不是只在单测里拼字符串。

## Implementation Decisions

### D1. 输出模型与 API

- 在 `CdcReadiness` 增加 `String grantScript`（可为空字符串，**不为 null**），保留 `grantStatements: List<String>` 与其余字段。
- `grantScript` 是最终用于展示/复制/交付 DBA 的完整文本：包含账号说明注释、必要的权限范围说明、可执行 GRANT 语句；不含密码。
- `grantStatements` 保持字符串数组形态，但语义改为“完整基线中的可执行语句”（只包含可执行 SQL 行，不包含 `--` 注释或带说明的整段字符串）。这样旧客户端如逐条执行仍能得到完整基线，而不是旧的部分缺项。
- 完整脚本与语句列表必须由同一份生成结果构造，避免两处漂移；返回内容必须是确定性的、顺序稳定。
- 上述字段随既有连接测试响应返回（`/api/v1/datasources/test` 与已存储数据源的测试接口使用同一结果类型），不新增接口。OpenAPI、`docs/API.md` 与前端 `types/datasource.ts` 同步。
- 不新增数据库列或迁移；脚本每次从探测事实实时生成，不持久化。

### D2. 何时生成

- 前提：`currentUser` 非空。为空时不生成脚本（`grantScript=""`、`grantStatements=[]`），并保留“未读到当前账号与授权信息，无法生成账号级 GRANT”的说明。
- 满足以下任一条件时生成完整脚本：
  1. 任一**必需**权限当前判定为 `MISSING` 或 `UNKNOWN`；
  2. 当前账号不具备**全局 SELECT**（`ON *.*`），即便默认库的表级/库级 SELECT 已让其当前可用。
- 不满足上述条件（已有全局 SELECT 且必需权限全部判定为 `GRANTED`）时不生成脚本，即使 binlog 配置有阻断/建议项。binlog 问题由既有 binlog 表格与处理动作呈现。
- 这样做的原因：如果仅在“缺项”时生成，恰好会漏掉“表级 SELECT 看起来已足够”的多库用户；范围提示必须能出现，而不改变预检通过/不通过的分级。
- `SHOW GRANTS` 读不到、但 `CURRENT_USER()` 可读时仍生成全局基线脚本（前提是第 2 个条件或无任何判定为已具备）；告知“现有授权无法判定，下表为完整基线，仍由 DBA 核对”。
- “全局 SELECT”以 `SHOW GRANTS` 全局授权为准；角色授权不展开。若只能通过实测/角色判断而文本无法证实全局，按“无法确认”处理并生成完整基线（grant 可重复执行）。

### D3. 脚本内容与账号

- 脚本头部注释必须包含：
  - 用途：DataArk CDC 源库账号的**完整授权**；
  - 账号：`CURRENT_USER()` 原样（含 host）；
  - 说明该脚本覆盖该 MySQL 的所有库（全局 SELECT/SHOW DATABASES），并提醒执行后重新测试连接；
  - 说明本脚本不处理 binlog 参数。
- 可执行主体（快照加锁时）例如：

```sql
GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO `reader`@`%`;
GRANT RELOAD ON *.* TO `reader`@`%`;
```

  并在注释中给出 `FLUSH_TABLES` 替代语句；是否把替代语句做成可执行的第二个 GRANT 由实现保持“默认只授 RELOAD”的清晰路径。若实现决定两条都授予，必须明确其冗余性，不能把“二选一”写成必须同时具备。
- 开启“快照不加锁”时，可执行主体不得包含 `RELOAD` 或 `FLUSH_TABLES`，注释说明原因与代价。
- 全部 `ON *.*` 是**全局基线**的选择，不再生成 `ON \`<database>\`.*` 或表级 SELECT。不得根据数据源的默认库推导多库清单（平台目前一个数据源只有一个默认库字段，无法知道全部目标库）。
- 账号使用现有 `quoteAccount` 的规则（`CURRENT_USER()` → 反引号账号 + `@` + host），不得自行拼接未转义字符串；不得输出密码。
- 脚本必须幂等：重复执行只会得到同样的权限。不得使用 `WITH GRANT OPTION`，不得 `CREATE USER`，不得写入或删除数据。
- `grantStatements` 只包含上述可执行 GRANT 行（如需要动态权限替代，则把选定的替代语句作为单独语句还是只留注释，按 D2/实现测试明确并保持一致）。
- 删除/改写“若仍看不到库列表，再让 DBA 授予 SHOW DATABASES”这类兜底说明：完整脚本已经包含显式的 `SHOW DATABASES`；注释改为解释范围与重新测试。

### D4. 前端展示与复制

- `ConnectionTestResultPanel` 的授权区改为展示 `grantScript` 的单块 `<pre>`，块旁只保留一个主操作“复制完整 SQL”；复制内容必须与 `grantScript` 完全一致（含注释、全部语句），不得剪裁或只复制第一条。
- 不再把“复制第 N 条”作为主要交互；如果保留逐条展示，只能作为辅助，且不得让人误以为复制一条就完成了完整授权。
- 当 `grantScript` 为空时不渲染授权块；当存在阻断但无法生成（账号未知）时显示说明。
- 页面应显示适用账号，不展示任何密码/连接串；使用现有 token/样式，禁止硬编码颜色。
- 对“当前默认库可用但完整基线未满足”的情况，展示“完整授权 SQL（覆盖该 MySQL 的所有库）”并说明它覆盖其它/未来库；不得把现有权限表状态改成缺失，以免和当前默认库可用的事实冲突。
- 复制失败提示与现有组件保持一致（剪贴板不可用时手动选中复制）；无需新增浏览器 API/依赖。

### D5. 兼容性、说明与安全性

- `grantStatements` 的语义变化（缺项增量 → 完整基线）是对 API 消费方的行为变更，必须在 `docs/API.md`、OpenAPI 描述与变更说明中写明；响应字段类型不变。
- 新字段 `grantScript` 为 string；如 OpenAPI schema 有 `required` 字段列表，同步补充。前端类型必须增加该字段。
- 不修改连接测试的 `success`、`status`、`capabilities.cdc`、`WARN` 语义；不把纯范围提示（例如表级授权自足）升级成连接失败或新增阻断项。
- 授权脚本中的账号/host 与 `SHOW GRANTS` 判定依据同源；不得读取/输出数据源密码、JDBC URL 中的密码或任何密文。
- 脚本仅由登录用户读取其数据源测试结果时生成，不新增权限；不自动执行，不写入审计的敏感字段。不要把整段脚本写入服务端日志。
- 脚本中的 `RELOAD`/`FLUSH_TABLES` 仅在快照加锁模式下出现；`snapshotLockingNone` 的行为与 ADR-0055 保持一致。
- 继续以 MySQL 8.0.x/8.4.x 为现有支持矩阵；新增测试如只完成其中一个版本，文档必须如实写明，不能写成所有支持版本都已验证。

## Testing Decisions

**主测试缝隙**：

- **纯函数/服务端**：`MysqlCdcReadiness.evaluate` 的公开输出（`privileges`、`binlogChecks`、`grantStatements`、`grantScript`、`blockers`、`notes`）是权限判定的主缝隙；通过连接测试响应 API 再验证一次序列化后的 `cdcReadiness`。
- **前端**：`ConnectionTestResultPanel` 的公开组件接口，使用真实形状的 `ConnectionTestResult` 夹具，断言可见的完整 SQL、复制内容与按需出现的行为。
- **真实环境**：一个可重复的 MySQL 验证脚本/集成测试，使用真实账号、真实 `SHOW GRANTS` 与真实 GRANT 执行来证明“一次执行即可全库可见/可读”。单测与 mock 不能替代这条证明。

**单元/服务端测试要点（扩展 `MysqlCdcReadinessTest` 等）**：

- 完整全局基线（含全局 SELECT、SHOW DATABASES、REPLICATION 两项、按快照策略的 RELOAD）：`grantScript` 与 `grantStatements` 为空，既有“无阻断、无 GRANT”的语义保持。
- 只有表级 SELECT（例如只覆盖 `demo.t_order_process`，其它全局权限齐全）：SELECT 判定仍为 `GRANTED` 以保持不误报，但 `grantScript` 非空、包含全局 `SELECT ... ON *.*` 与 `SHOW DATABASES`，**不得**出现 `ON \`demo\`.*` 或表级语句。
- 只有库级 SELECT（`demo.*`）、缺少 RELOAD 或其它全局权限：完整脚本包含全局基线；不得只给缺项/只给 `demo.*`。
- 缺少 REPLICATION CLIENT/SLAVE：脚本含真实账号和 host，账号来自 `CURRENT_USER()`；不得输出非该账号的占位符，不得含密码。
- 快照不加锁：`grantScript` 与语句中均无 RELOAD/FLUSH_TABLES；注释给出不加锁的代价；加锁模式则给出 RELOAD 及可选 FLUSH_TABLES 的清晰二选一说明。
- `CURRENT_USER()` 缺失：不生成脚本并说明原因。
- `SHOW GRANTS` 为空/不可读但账号可读：按无法判定处理，给出完整基线脚本；不能把未知说成“已具备”。
- 只有 binlog 阻断而全局基线已满足：不生成 GRANT 脚本（避免把 binlog 问题当作授权问题），binlog 检查仍保留。
- 确定性/幂等：同一输入得到相同 `grantScript`；重复输出不含时间戳等不稳定内容；脚本语句顺序稳定。
- 响应 API（若现有测试便于构造探测事实）：`cdcReadiness.grantScript` 非空且与连接成功/WARN 判定相互独立，字段类型正确；OpenAPI 契约与 JSON 序列化通过。
- 正反例都要覆盖“当前默认库可用但完整基线不足”和“完整基线满足”的区别；不得用一个 PASS/FAIL 布尔折叠掉三种授权范围。

**前端测试要点**：

- 有 `grantScript` 时显示完整文本（含注释与所有语句）和一个“复制完整 SQL”；点击后剪贴板收到与 `grantScript` 完全相同的整段，而不是首条。
- 剪贴板不可用时显示手动复制提示；不抛未捕获异常。
- `grantScript` 为空时不显示授权块；账号未知说明可见。
- 保留现有权限/binlog 表格与说明；新展示不改变 `success`/`WARN` 呈现；使用现有设计 token、无硬编码颜色。
- `grantStatements` 与 `grantScript` 同时存在时，页面以 `grantScript` 为准且不会重复显示成两份让人误复制。

**真实 MySQL 验证（必须，结果写入证据）**：

- 使用一次性 MySQL 实例（不得对生产源库执行 GRANT；测试账号在测试后删除），至少覆盖 8.0.46；如环境允许，同法验证 8.4.x，未验证的版本必须标注“未验证”。
- 准备同一个 MySQL 上两个合成库（如 `grant_demo_a`、`grant_demo_b`）、一个受限测试账号：对默认库只给**表级 SELECT**（不授予 SHOW DATABASES 全局）且不授予 SELECT 到另一个库；复制权限可预先不授（本次实测即如此，可同时证明脚本补齐复制权限；另在一次性实例上实测：全局复制权限本身不会让 `SHOW DATABASES` 看到无权限库）；通过平台预检得到完整脚本。
- 用有 GRANT OPTION 的测试 DBA/root 执行**一次性**生成的 `grantScript`，不手工补任何第二段库级 GRANT。
- 执行后以受限账号验证：
  - `SHOW DATABASES` 能列出两个库（以及该实例的非系统库）；
  - `SELECT` 能读取第二个库中的表（之前无权限）；
  - `SHOW MASTER STATUS`（或 8.4 的等价命令）与 `SHOW BINLOG EVENTS` 可用；
  - 若脚本包含 RELOAD，授权存在（必要时仅在一次性实例上验证加锁能力，严禁在非一次性库执行 `FLUSH TABLES WITH READ LOCK`）；
  - 开启“快照不加锁”的脚本不包含 RELOAD/FLUSH_TABLES，且仍覆盖 SELECT/SHOW/复制权限。
- 保存脱敏证据（脚本可包含测试账号；不得使用真实生产地址、账号、密码）。测试完成后删除测试账号与测试库。
- 如果环境无法提供 8.4.x，只能声明 8.0.46 已实测；若未跑该真实验证，整个需求不得宣布完成。

## Out of Scope

- 自动执行 GRANT、取消 GRANT、创建/删除用户、设置或轮换密码、管理 GRANT OPTION。
- 自动发现“用户希望访问的库清单”，以及按该清单生成最小权限的逐库 SQL；本规格的完整脚本采用全局基线。
- 为 DBA 未批准全局 SELECT 的现场自动生成“只覆盖指定库”的替代脚本；该诉求如需要应另行设计（可能涉及操作员输入的库列表）。
- 修改 MySQL 的 binlog 参数、重启 MySQL、自动修复 `log_bin`/`binlog_format`/`binlog_row_image`/保留期等；这些仍由现有 binlog 检查单独呈现。
- Doris/HTTP 目标和 Connector 的权限、FE 账号、Stream Load 权限。
- 角色授权展开、代理账号读取授权文本的替代查询、MySQL 之外的源（MariaDB、Aurora 等）。
- 将权限问题改判为连接失败、改变 `DataSourceCapabilities.cdc` 口径或连接测试的 WARN/PASS 语义。
- 新页面、新权限、审计中的敏感脚本存储、把脚本放入日志或长期缓存。
- 版本之外的兼容性承诺（例如 MySQL 5.7/9.x）；未真实验证的版本不得在文档里写成已验证。

## Further Notes

- **实现前基线**（2026-12-31 核对；以下为开工前代码事实，实现与验证见 DEVELOPMENT-PROGRESS 同日条目）：
  - `MysqlCdcReadiness.grantStatements()` 只遍历 `state != GRANTED && required` 的权限；SELECT 存在默认库时生成 `GRANT SELECT ON \`<database>\`.*`，而 `resolveShowDatabases()` 只要存在任意全局或覆盖该库的授权即判为 `GRANTED`，因此不会生成 `SHOW DATABASES` 的授权；
  - `resolveDatabaseScoped()` 对默认库的表级/库级 SELECT 判定为已具备，因此“表级授权新增表会缺权”目前只出现在 notes，没有对应的 SQL 补齐；这正是本次要把范围提升做成完整脚本的原因；
  - `ConnectionTestResultPanel.vue` 当前按 `grantStatements` 渲染多个 `<pre>` 与“复制第 N 条”，没有“复制完整脚本”；
  - `DefaultConnectionTestService` 只把 `target.database()` 传给 `MysqlCdcReadiness.evaluate`；一个数据源没有“多个目标库”字段，不能靠它推导多库清单。
- **与 RUNBOOK 对齐**：RUNBOOK §6.5.1 的推荐授权矩阵原本就是 `GRANT SELECT, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT ON *.*`；本规格让生成器与该矩阵一致，并用 ADR-0055 的快照不加锁分支排除 RELOAD。RUNBOOK §6.6.15 中关于“有任意权限即可见 DB”的说明仍是 MySQL 语义事实，但需要区分“当前默认库可用”与“覆盖全部库的完整基线”，并说明完整脚本的选择。
- **安全取舍**：全局 SELECT 会让该账号能读取该 MySQL 上的所有业务库，范围比按库授权大；这是“一次脚本后可覆盖全部来源库、避免反复补 DBA 工单”的必要选择。DBA 如只批准指定业务库，应保留人工审批并另立最小权限需求；本规格不得把全局权限称为“最小权限”。
- **验证状态**：实现阶段已按 Testing Decisions 在一次性 MySQL 8.0.46 上执行；8.4.x 未验证；证据见 `docs/evidence/T03-mysql-grant-2026-12-31.md`。本规格不因该次执行把结论扩张到 8.4 或任何生产库。
- **相关文档/实现**：`MysqlCdcReadinessTest`、`DefaultConnectionTestServiceTest`、`ConnectionTestResultPanel`、`frontend/src/types/datasource.ts`；`docs/API.md` 的连接测试字段；`docs/openapi/dataark-api-v1.yaml`；`RUNBOOK.md` 的权限矩阵与故障排查；[ADR-0055](ADR/ADR-0055-cdc-prerequisites-precheck.md)。
