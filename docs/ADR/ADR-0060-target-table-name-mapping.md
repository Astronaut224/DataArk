# ADR-0060 表级映射：目标表名可与源表不同（界面开放）

- 状态：已采纳
- 日期：2026-12-10
- 相关：[ADR-0017 Kettle 迁移](ADR-0017-kettle-migration.md)、
  [ADR-0045 列子集与部分列更新](ADR-0045-column-subset-and-partial-update.md)、
  [ADR-0047 同表重叠写入确认](ADR-0047-shared-write-acknowledgment.md)、
  [ADR-0007 CDC 引擎边界](ADR-0007-cdc-engine-boundary.md)

## 背景

用户提出：同步场景里源表与目标表**不是同名**的，例如把 `t_busiform` 同步到
`t_order_master`，问是否支持。

排查结论分三层：

1. **契约层早就支持**：`tables[].sinkTable` 是自由的 `db.table`（`TableRoute` 两个字段都是
   `db.table`），引擎生成的 pipeline YAML 里就是
   `route: - source-table / sink-table`，引擎测试里已有 `ods.dwd_orders` 这种改名用例；
   `TaskService` 只强制「库必须等于目标数据源的库」，不管表名是否相同。
2. **运行时也一致**：历史补数、核对、多余键修复都从 `route.sinkTable()` 取目标表，
   改名的任务在"实时 + 补数"两条链路上写的是同一张表，不存在只在 CDC 生效的半截支持。
3. **界面把口子锁死了**：选表后目标表名由前端写死推导
   `sinkTable: ${sinkDatabase}.${tableNameOf(sourceTable)}`，表单里没有任何可编辑目标表名的
   控件，只有「目标列名」可以改。于是用户看到的能力就是"只能同名 + 只能改列名"。

也就是说：**不是做不到，而是界面没把已经支持的能力暴露出来**。本轮只动界面，后端与契约零改动。

## 决策

### 1. 目标表从 Doris 真实清单里选，库名保持只读

每张表的映射区（折叠面板内）新增一行「目标表」：

```
目标表   ods.  [ 从目标库选择表 ▾ ]  [改名]
         ↑只读库前缀     ↑选项来自 GET /datasources/{sinkId}/tables
```

**为什么是下拉而不是输入框**：目标表是人工预建的，输入框最容易输错一个不存在的名字——
而这种错在保存时不会被拦（平台不建表、保存时也不连库），要等提交或补数才炸。
从真实清单里选，等于把"目标表是否存在"提前变成"选项有没有"。

- 选项来源就是界面已有的元数据接口，**过滤掉 VIEW**（Doris 不允许往视图写）；
- 库名取自目标数据源配置（任务里不允许跨库，后端 400），所以只让改表名、库名是灰字前缀；
- 两条边界必须处理，否则下拉会比输入框更糟：
  1. **历史任务的目标表已不在清单里**（被删/改名）→ 把当前值补进选项并标「不在目标库」。
     直接不渲染会让下拉显示空值，用户随手一保存就把配置换成了别的表。
  2. **清单读不到**（Doris 不可达）→ 提示原因 + 退回允许手输 + 可重试，**不阻断配置**。
     这与提交时"读不到表结构降级放行"是同一取舍：元数据抖动不该让人连任务都存不了。

### 2. 默认值不变：不填就是同名

选表时 `sinkTableName` 默认填源表名，未改名的任务 payload 与改动前**逐字节一致**
（`ods.orders`），避免"打开旧任务保存一次就产生无关版本差异"。

### 3. 只存裸表名，`库.表` 统一由一个函数拼

编辑态不再存 `db.table` 字符串，而是存 `sinkTableName`（裸名）+ 由 `sinkData.database`
推导的库前缀，用一个 `qualifiedSink()` 出口同时供三处使用：payload、结构体检、目标表
Key 模型读取。这样"界面上显示的名字"和"提交的名字"在构造上不可能不一致；
切换目标数据源时库前缀也会自动跟着变，不会留下过期的库名。

### 4. 保存前拦住两类必拒输入

| 输入 | 界面行为 | 后端本来会怎样 |
|---|---|---|
| 非法表名（空、含 `-`/空格、>64） | 保存/试校验前 `notifyError` 并中止，不发请求 | 400 `目标表不合法` |
| 同一任务内两张源表指向同一目标表 | 同上，提示"会互相覆盖，请改成不同目标表或拆任务" | 400 `route.sink-table 重复`（引擎校验） |

第二类不是界面"管得宽"：多源写同一张表属于 ETL 合并语义，平台明确不支持
（[PRD §3.1](../PRD.md)），提前说清比让人填完再被拒好。

### 5. 改名会让旧结论失效，必须重算

- 目标表 Key 模型（决定「部分列更新」开关是否可用）按 `库.表` 缓存，改名即缓存未命中 →
  自动重读；
- 已跑过的**结构体检 / 试校验结果是对旧表算的**，改名时直接清空，不留下"看着通过、
  其实验的是另一张表"的假证据；
- 读不到新目标表结构时显示一行提示：`未读取到 ods.t_order_master 的结构：请确认目标表已
  建好、账号可读（平台不会自动建表）`——改名场景最容易踩的就是"表还没建"。

### 6. 仍然不做的两件事

1. **不自动建表**：目标表要提前在 Doris 建好（平台侧无任何目标库 DDL，
   见 [ADR-0007](ADR-0007-cdc-engine-boundary.md) 与部署手册的坑 2）。
2. **不支持多源合并到一张表**：`tables[]` 仍然是一源表一条 route；跨任务"各写不同列"
   属另一条能力（[ADR-0045](ADR-0045-column-subset-and-partial-update.md) /
   [ADR-0047](ADR-0047-shared-write-acknowledgment.md)），语义与 JOIN 拼宽表不同。

## 后果

- 用户可以在界面上完成 `t_busiform → t_order_master` 的配置，不必再手写 API 请求；
- 旧任务零影响：默认同名、payload 不变，历史版本 checksum 不会因为"打开保存一次"而变；
- 目标表名与源表名脱钩后，**结构体检/部分列更新/核对仍然按真实目标表工作**（它们本来就读
  `route.sinkTable()`）；
- 已知边界：目标表改成一个不存在的名字时，建任务不会被拦（平台不建表、也不在保存时连库），
  要等「检查表结构」或提交时的守卫才暴露——这与改动前对"目标表缺失"的处理口径一致。

## 风险与未验证

- **已验证：真实浏览器几何与深色自检**（2026-12-10，Chrome headless + Vite dev + 假接口，
  视口 `1280×800`，编辑器以编辑态打开、刻意放宽为两个长表名 + 改名目标表）：

  | 测量 | 浅色 | 深色 |
  |---|---|---|
  | 页面横向溢出 `scrollWidth - clientWidth` | 0 | 0 |
  | 弹窗 `top / height / width`（innerHeight 704） | 42 / 620 / 900，未超视口 | 同左 |
  | 「目标表」行内溢出 `[行1, 行2]` | `[0, 0]` | `[0, 0]` |
  | 折叠标题行溢出（长表名） | `[0, 0]` | `[0, 0]` |
  | `--el-color-primary` | `#ad5508` | `#f0a04b` |
  | `--da-surface` | `#ffffff` | `#1a1d22` |
  | 「目标表」下拉宽度 / 选项面板在视口内 | 658px / `true` | 同左 |
  | VIEW 是否出现在选项里 | 否（`v_orders_view` 被过滤） | 同左 |

  **量出来的一个真缺陷**：修复前第二条（长源表名 + 长目标表名）的折叠标题行溢出 **35px**——
  改名让目标表名可能比源表名更长，把标题行撑破了。已给两个表名加
  `min-width:0 + overflow:hidden + text-overflow:ellipsis`（`flex: 0 1 auto`）并补 `title`，
  复测归零。
- **已验证：真实 MySQL → Doris 的补数 + 核对**（2026-12-10，`tests/e2e` 新增场景，
  12 项断言，一次跑通）：`t_busiform` → `t_order_master`（表名与列名都不同），
  200 行补数落库、列改名 `busi_name → order_name` 正确、核对 0 差异；两条反证是
  「Doris 里没有同名 `t_busiform` 表」与「核对按 `route.sinkTable` 找到改名表」。
  E2E 断言总数 83 → 95，跑完 `dataark%` 库计数 0。
- **已验证：改名表上的实时 CDC**（2026-12-10，真实 Flink 1.20.1 + Flink CDC 3.7 + MySQL 8.0.46
  → Doris，19 项断言一次跑通，harness 已入库为 [`tests/e2e-cdc`](../../tests/e2e-cdc/README.md)）：

  | 观测 | 结果 |
  |---|---|
  | 引擎 YAML | `route: sink-table: "cdc_verify.t_order_master"`、`projection: "id, busi_name AS order_name, amount, created_at"` |
  | 作业 | `jobId=c0d515fd…`，提交后进入 RUNNING |
  | 快照 | 200 行全部落到 `t_order_master` |
  | 反证 | Doris 里**没有**同名 `t_busiform` 表（`SHOW TABLES` 只有 `t_order_master`） |
  | 增量 INSERT | 新键 `id=1001` 秒级出现，`order_name=INC-INSERT` |
  | 增量 UPDATE | `amount=8888.00` 生效；改名列 `order_name=BUSI-UPDATED` 也生效 |
  | 增量 DELETE | `id=6` 在目标端消失 |
  | 停止 | `POST /runs/{id}/stop` → `STOPPED`，生成保存点 `savepoint-c0d515-…` |

  环境是"隔离 MySQL 容器 + 独立平台实例 + 独立 Doris 库"，复用既有 Flink 集群，
  跑完容器/库全部删除；既有部署未受影响。
- 表名大小写：界面按用户输入原样提交，与后端一致（后端不做大小写归一）；
  Doris 侧大小写敏感性依赖其 `lower_case_table_names` 等配置，本次未验证。

## 验收

- 前端组件用例 `task-table-mapping.spec.ts`（12 例）：默认同名、选项来自 Doris 清单且过滤视图、
  改名进 payload、改名后重读 Key 模型、改到不存在的表的提示、清单缺当前值时补进选项并标「不在目标库」、
  清单读取失败退化为手输、非法表名拦截、空表名拦截、同任务重复目标表拦截、
  编辑已有任务回显、切换目标数据源库前缀跟随；
- 既有 `task-column-subset.spec.ts`（11 例）与 `task-list.spec.ts`（50 例）零改动通过，
  证明"没改名的路径行为不变"；
- `pnpm typecheck` / `pnpm test` / `pnpm build` 全绿（本轮以 `node 22 + vitest/vue-tsc/vite`
  直接执行同一套脚本，见 DEVELOPMENT-PROGRESS 本轮记录）；
- 真实浏览器（Chrome headless + Vite dev + 假接口，1280×800）几何/深色自检通过，
  数字与"修复前溢出 35px"的缺陷见下节；
- 真实 E2E `tests/e2e`（MySQL 容器 → 真实 Doris）：12 项表级映射断言全绿，含"目标端没有同名表"
  与"核对按改名后的表比对"两条反证；
- 真实 CDC E2E `tests/e2e-cdc`（MySQL 容器 + Flink CDC → 真实 Doris）：19 项断言全绿，
  覆盖快照、增量 INSERT/UPDATE/DELETE、改名表的反证与优雅停止。
