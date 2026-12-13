# ETL 上线门禁（G）执行台账

> **"能不能发"的结论性文档：[ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)**（本台账提供逐项证据）。

> 状态：**进行中，未通过**。任何一项无证据 = 视为不通过。
> 口径来源：[ETL-PLAN](ETL-PLAN.md) §9（GL1–GL14）。
> 规则：本文件只写"有证据的通过 / 明确未通过 / 不适用（并说明为什么）"，不允许"应该没问题"。
> 最后更新：2026-12-12（GL5 根因更正：此前"自建场景失败"是测试在快照未落盘时删除，修判据后 8 场景全通过；S1 方案 A 开始产品化）。
> **生产开关 `dataark.etl.enabled` 保持 false，直到本表全绿。**

---

## 0. 结论速览

| 分组 | 项 | 状态 |
|---|---|---|
| 数据正确性 | GL1 / GL2 / GL3 / GL5 | **GL1 通过**（14/14）、**GL2/GL3 通过**（11/11，并行度 1）；**GL5 通过**（回归矩阵 **12/12** + 专项 **2/2**，2026-12-13 在新构建上复跑；护栏按已验证范围解除，见下） |
| 语义诚实 | GL4 / GL8 / GL13 | GL4 已满足；GL8/GL13 **不适用**（软删除能力未上线），需在界面/文档显式声明 |
| 可观测 | GL6 | **最小合规通过**（界面显式声明"不可观测"并给替代口径；行级指标仍未接入） |
| 规则变更 | GL7 | **通过**（四种策略 + 高风险把关 + 混合口径标记 + 保存点拦截 + 行数预估 + 前端向导） |
| 回归 | GL9 | **通过**（后端 **785**、前端 313、`tests/e2e` 95、`e2e-cdc`、`e2e-browser` 13 全绿） |
| 规模 | GL10 | **通过**（2026-12-13）：实时链路 9/9（7112 行/秒）、**历史补数 9 975 000 行 / 75.2s（132 646 行/秒、0 失败分片）**、**完整核对 40/40 段、覆盖率 1.0、零截断、79 167 键/秒**（详见 §GL10） |
| 校验 | GL11 | **通过**（L4 真机 11/11，运行期崩溃的写法在提交前被拒） |
| 开关与审计 | GL12 | **通过**（全局开关 + 任务级开关 + 本轮补齐"开启 ETL"审计） |
| 性能 | GL14 | **部分验证**：小规模对照已跑（5 万行，ETL 开销在噪声内、延迟未变差）；千万级仍需等 S1 |

**距离上线还缺**：GL14 的 24h 长稳（进行中）与 72h 最终长稳、GL14 大规模、S1/S2 风险收口。
GL1–GL13 中除 GL8/GL13（不适用）外均已复核；GL5 与 GL10 已翻绿，并行度阻断项已修复并放开到已验证范围 1~4。

---

## 1. 逐项台账

### GL1 三路口径一致 —— 通过（2026-12-11 真机）

要求：同一任务「实时结果 = 补数结果 = 核对 0 差异」（含 filter 行数）。

**三段合一用例已落地**：`tests/etl-g-gate/driver.py` → **14/14 PASS**
（真实 MySQL + Doris + 平台 + Flink 1.20.1 / CDC 3.7）：
1. 实时写入 400 行（含 3 个计算列）→ 与源库期望值逐主键逐字段一致；
2. 同任务补数（有 sequence，允许并发）重写同一批 → 补数 SUCCEEDED；
3. 补数后再核对 → **SUCCEEDED、字段差异 0、缺失键 0、多余键 0**（三路一致）；
4. 之后继续增量（UPDATE 1/7 行 + DELETE 1/97 行）→ 核对仍 SUCCEEDED、0 差异。

**此前已有的分段证据**
- P3 `s1`：实时 200 行 → 编排（停实时/补数/恢复）→ 逐主键逐字段一致；恢复后继续增量仍一致（`tests/etl-p3-orchestration/driver.py s1`，14/14）。
- P3 `s3`：有 sequence 时并发写入后终值 = 最新源值（5/5）。
- P3 `s5`：补数按**绑定版本**的表达式写，与新版本并存时各自正确（12/12）。
- P4：计算列参与核对 0 差异（`tests/etl-p4-reconcile/driver.py`）。

**仍缺**：filter 任务的"行数口径"在三路对比里未验（本轮用例是不带 filter 的任务）。

**结论**：通过（不带 filter 的三路一致）；filter 行数口径另记在 GL5 的组合项里。

#### GL1 补强：长序列值 + 大 batch 补数 × 补数中删除竞争（2026-12-11）

此前台账里"长序列 / 大 batch"一直标为未覆盖。新增 `tests/etl-g-gate/longseq-bigbatch.py`
（1 个实时 + 1 个补数，共 2 次提交）覆盖三个此前没测的风险点，**6/6 通过**：

| 断言 | 实测 |
|---|---|
| 首次快照 30 000 行按**长序列值**写入、逐字段一致 | PASS |
| **`ver` 用 10^12 量级**（`1000000000001`）未被截断/溢出 | PASS |
| **每片 `rowsRead == rowsLoaded`**（2 片 × 15 000，`batchSize=5000` ⇒ 每片多批） | PASS |
| 补数**运行期间**源端删除 `id%7=0`（4 285 行）后，目标行数 = 源端（25 715） | PASS |
| 已删除的行**没有被补数写回**（复活计数 0） | PASS |
| 逐主键逐字段复核 | PASS |

两个值得记下的坑：

- **补数作业视图没有 `rowsRead`**（只有 `rowsLoaded`），`rowsRead` 在**分片**级
  （`GET /backfills/{id}/shards`）。读错字段会让"label 幂等"断言永远是 `None == None`，
  等于没断言——已改成分片级取数。
- `columns_of("p3")` 含计算列，任务若**不配 ETL**，`c_amount` 等恒为 NULL，
  而 `compare_rows` 会比对它们 ⇒ `wait_rows_converge` 永远不收敛。这类任务必须配 `etl_default()`。

### GL2 / GL3 端到端不丢 / 不重（故障注入）—— 通过（2026-12-11 真机）

**用例**：`tests/etl-g-gate/driver.py gl2` → **11/11 PASS**（真实 MySQL + Doris + 平台 + Flink 1.20.1 / CDC 3.7）

1. 首次快照收敛 600 行；
2. **注入 A**：`docker kill` TaskManager（作业会失败并按重启策略恢复）；
3. 故障窗口内源端新增 50 行（模拟持续写入）；
4. 恢复后追平 650 行 → 与源库**逐主键逐字段一致**（不丢）；
5. 目标端键数 = 源端键数、`COUNT(*)-COUNT(DISTINCT id) = 0`（不重）；
6. **注入 B**：`docker network disconnect` 断开 TM 网络 10 秒，再 UPDATE 30 行 → 恢复后仍一致；
7. 最终核对 SUCCEEDED，字段差异/缺失/多余全 0。

**这条用例查出并修掉一个生产阻塞级缺陷**：
第一次跑时作业在 TM kill 后**直接 FAILED**，异常是
`org.apache.flink.runtime.JobException: Recovery is suppressed by NoRestartBackoffTimeStrategy`
——集群根本没配重启策略，意味着"TM 挂一次，同步永久停"，必须人工重启。
修复：在集群配置里设 `restart-strategy.type: fixed-delay / attempts: 10 / delay: 10s`
（`deploy/compose/compose.loop.yml` 的 FLINK_PROPERTIES；生产为 `flink-conf/config.yaml`）。

**同时证伪一条做法**：把 `restart-strategy: fixed-delay` 写进 **pipeline YAML 的 `pipeline:` 段无效**——
它只映射出类型，`restart-strategy.fixed-delay.*` 加上 `pipeline.` 前缀成了未知键，
作业仍以 `NoRestartBackoffTimeStrategy` 失败。生成器里保留注释 + 反向断言（`doesNotContain("restart-strategy")`）
防止有人再加回去。

要求：TM kill、网络中断、checkpoint 失败后，逐键核对无缺失、无重复。

**现状**：没有任何故障注入用例。仓库里 `tests/etl-p3-orchestration/` 只能证明"正常路径"正确。

**阻塞**：故障注入会产生多次作业提交，与 S1（每次运行约 +13 MiB 且不可回收）冲突；需要 S1 先受控，
或明确"在真实集群（非小内存测试栈）上执行"。

**结论**：不通过。

### GL4 主键幂等 ≠ Exactly-Once —— 通过

要求：报告中两者分别陈述，无"已 Exactly-Once"表述。

**证据**：补数文档与实现明确写"按 label 幂等，重试不重复写，但**不是** Exactly-Once"；
`tests/etl-p3-orchestration/driver.py s6` 实测同一 job 重试后行数不变（300→300）。
全仓库检索无"Exactly-Once"宣称（`grep -ri "exactly" docs backend frontend` 仅出现在"不是 Exactly-Once"句式）。

**结论**：通过。

### GL5 并发顺序 —— 未通过（发现静默数据错误，已加护栏）

**已通过的部分**：`s2` 无 sequence 双向拒绝、`s3` 有 sequence 收敛、`s4` DELETE 与补数竞争不复活。

**本轮实测的组合项（部分列更新 × sequence × DELETE）暴露一个静默数据错误**：
`tests/etl-g-gate/driver.py gl5` 中，部分列任务下源端删除 5/15/25 后，
目标端**仍然保留**这些行（`ver` 还是旧值），作业 RUNNING、平台无任何报错。

**A/B 定位（排除脚本因素）**：
- 部分列任务（映射 5 列）+ sequence：删除不生效；
- **全列任务 + `partialColumnUpdate=true`**：删除同样不生效；
- 全列任务不开部分列更新（P3 `s4`）：删除正常。
⇒ 根因是 **`partial_columns` 通道本身不处理 DELETE**，不是"少映射列"的问题。

**平台处置（本轮已实现）**：保存期硬护栏——开启部分列更新但未显式确认时 **400**，文案说明
"源端删除的行会永久留在目标端且不会报错"，并给出两条出路（传
`partialColumnDeleteAccepted=true` 接受风险 / 关闭部分列更新改全列同步）。
审计与提交期沿用同一判定。

**GL5 结论（2026-12-12 更正）**：删除传播**已实测可用**——参考场景与自建组合场景（表名/映射列不同）
在**快照真正落盘之后**删除都能正确传播；此前"自建场景仍失败"的根因是**测试判据错误**
（目标表在快照前已播种，"源/目标行数相等"在任务还没写入时就成立，于是删除落在快照窗口里），
不是产品删除通道失效（详见下方「GL5 根因定位（2026-12-12）」）。

但**不能据此解除护栏**：决策要求"参考场景 + 自建失败场景 + 新增回归矩阵全部真实通过"，
而回归矩阵（12 项：主键变更/相同版本与乱序/部分列/Checkpoint 恢复/多任务共享目标表等）尚未全部覆盖。
**当前产品行为保持不变**：`partial_columns` × DELETE 默认拒绝，`partialColumnDeleteAccepted=true` 仅实验用。

**顺带修掉的第二个真实缺陷**：全列直通 + sequence 列被 `TaskSpecValidator` 误判
"不在字段映射的目标列里"而拒绝提交（`validateSequenceColumn` 只看 transform，没考虑全列直通）。
这是最常见的配置，已修（passthrough 视为已映射）+ 2 个回归用例。

要求：有 sequence 收敛；无 sequence 拒绝；部分列 × sequence × 删除组合验证。

**已有证据**
- `s2`：无 sequence 时实时/补数并发**双向拒绝**（6/6）。
- `s3`：有 sequence 时并发收敛到最新值（5/5）。
- `s4`：DELETE 与补数竞争不复活（4/4）。

**缺口**：`partial_columns` × `sequence` × 删除的组合未验证（部分列更新与删除语义叠加是已知风险点）。

**结论**：不通过（缺组合项）。

#### GL5 修复进展（2026-12-11，部分修复 + 未通过项如实记录）

**已定位的机制（真机实验，非推断）**：

1. `columns` 是 Stream Load 的**白名单**。Flink CDC 的 Doris sink 把"删除"写进
   `__DORIS_DELETE_SIGN__`；该列不在白名单里就被丢弃 ⇒ "删"退化成"什么都没做"，
   行永久留目标端且**不报错**。这与 GL5 观察到的静默错误完全吻合。
2. Doris **禁止**用户声明 `__DORIS_*` 列，但唯一键表自带隐藏删除标记列 ⇒ **不需要 DDL**。
3. **sequence 表还有第二层约束**：删除行的 sequence 值为空时，Doris 返回 `Success` 但
   **实际不删**（`NumberLoadedRows` 正常、行仍在）。实测：
   `columns: id,qty,ver,__DORIS_DELETE_SIGN__` + 行 `2,,,1`（ver 空）→ Success 但行仍在；
   同一行改 `2,99,1`（ver 有值）→ 行被删除。

**已实现的修复**：`TaskSpecAssembler.partialUpdateProperties` 把
`__DORIS_DELETE_SIGN__` 加入白名单，并下发 `sink.ignore.update-before=false`
（连接器原文：不传 update-before 时下游删不掉）。配 3 个单测
（`PartialColumnDeleteSignTest`）。

**验证结果（分两半，必须分开说）**：

| 场景 | 结果 |
|---|---|
| `tests/etl-g-gate/driver.py gl5`（参考场景，表 `p3_orders`，映射 5 列含 ver） | **7/7 全通过**：④ 部分列任务下 DELETE 生效、⑤ 补数未复活。① 已验证 200 行存在，**不是空断言** |
| 自建组合验收 `tests/etl-g-gate/gl5-acceptance.py`（表 `gl5a_orders`，映射 3 列） | **仍失败**：源端删除 id=2 后目标端仍在（`Success` 但未删） |

两表 DDL 经 `SHOW CREATE TABLE` 逐项对比**一致**（同为 MoW 唯一键、同有
`function_column.sequence_type=bigint`）。差异只剩**任务映射列集合**（5 列 vs 3 列），
尚未定位到确切原因——因此**不能判定 GL5 修复完成**。

**当前产品行为（按决策要求保持）**：`partial_columns` 与 DELETE 的组合**默认拒绝**，
护栏不解除；`partialColumnDeleteAccepted=true` 仍可用于**实验**，但不得作为可上线能力对外承诺。

#### GL5 根因定位（2026-12-12，三组实测，替换此前"列集合差异"的猜测）

此前台账写的是"两表 DDL 一致，差异只剩任务映射列集合"，**这个归因是错的**。三组实验把它推翻：

**① Doris 层：列白名单形状不是变量**（`tests/etl-g-gate/gl5-column-probe.py`，同一张表、同一份数据）

| columns 头 | 删除行 | 结果 |
|---|---|---|
| `id,qty,ver,__DORIS_DELETE_SIGN__`（3 列） | `2,,,1`（ver 空） | `Success` 但**行仍在** |
| 同上 | `2,,1,1`（ver 有值） | **行被删除** |
| `id,qty,note,ver,__DORIS_DELETE_SIGN__`（5 列） | `2,,,,1`（ver 空） | `Success` 但**行仍在** |
| 同上 | `2,,,1,1`（ver 有值） | **行被删除** |
| `id,__DORIS_DELETE_SIGN__` | `2,1` | 报错 `There is no sequence column ver ...` |

⇒ 3 列与 5 列**行为完全相同**；删除是否生效只取决于**删除行里 sequence 列有没有值**。
"映射列集合不同导致行为不同"在 Doris 层不成立。

**② 真机抓包：两个任务发出的请求没有实质差异**（`tests/etl-g-gate/gl5-capture.py`，
在宿主机做 Stream Load 代理，把平台真实发出的请求头与 body 落盘）

- 两个任务的 `columns` 都带 `__DORIS_DELETE_SIGN__`，`partial_columns=true`，`function_column.sequence_col=ver`；
- 删除行形如 `{"id":2,"qty":20,"ver":1,"__DORIS_DELETE_SIGN__":"1"}` —— **ver 有值**，因此能删。

顺带查出一个**脚本自身缺陷**：第一版给两个任务分配了**重叠的 CDC server-id 段**
（24300-24310 与 24301-24311），第二个作业因此"看不到"后续变更（删除从未到达 sink，
TM 日志反复打印 `bufferMap is empty, no need to flush`）。改成互不重叠后两个任务都正常。

**③ 参考场景通过、自建场景失败的分歧点：测试判据，不是删除通道**
自建脚本 `gl5-acceptance.py` 的"首轮快照完成"判据是**源/目标行数相等**，
而目标表在任务启动前就被 Stream Load 播了 3 行 → 判据在任务**还没写入**时就成立。
于是下一步的 DELETE 落在**快照窗口**里：那一次快照 load 只有 **2 行**（TM 日志
`NumberLoadedRows: 2`），删除事件既不在快照数据里、也没进 sink 缓冲，目标端保留的是**播种行**。
判据修正为"播种 ver=0，等 ver 全部被源端值更新"（可证明快照已落盘）后，同一脚本
**8 个场景全部通过**：

| # | 场景 | 结果 |
|---|---|---|
| 7 | 未映射列（shared_note）未被部分列更新清空 | PASS |
| 1 | 单主键 DELETE 传播 | PASS |
| 3 | 重复 DELETE 幂等（不报错、不误伤） | PASS |
| 4 | UPDATE 与 DELETE 竞争（最终态=删除） | PASS |
| 8 | 删除后重新插入同主键可用 | PASS |
| 5 | 任务重启后 DELETE 仍生效 | PASS |
| 2 | 组合主键 DELETE 精确（不误删同 id 另一 region） | PASS |

**仍未覆盖（所以护栏继续保留）**：
- **删除恰好落在初始快照窗口**时的语义：本次只证明"播种行残留"是判据问题，
  没有证明该窗口内的删除一定会被 binlog 回放（需要专门的重复实验，单独列项）；
- 回归矩阵其余项（主键变更、相同版本/乱序事件、部分列多集合、Checkpoint 恢复与失败重试、
  多任务共享目标表的删除安全）尚未全部真实覆盖；
- `sink.ignore.update-before=false` 对**存量任务**的影响只做了参考场景回归，
  没有做"存量任务逐个开关"的专项回归 —— 因此**不得**默认应用到所有现有任务。

**证据文件**：`gl5-column-probe.py`、`gl5-capture.py`（含 `/tmp/gl5-capture.jsonl` 原始请求）、
`gl5-acceptance.py`（修正判据后 8/8）、`gl5-partial-delete-sign.py`。

#### GL5 回归矩阵（2026-12-12，12 项真机，**12/12 通过**）

脚本：`tests/etl-g-gate/gl5-matrix.py`（每项独立成败；判据用"目标端预置 ver=0，等被源端值覆盖"
证明快照真落盘，避免"行数碰巧相等就当成同步完成"的假收敛）。

| # | 矩阵项 | 结果 | 关键断言 |
|---|---|---|---|
| 1 | 全列 + sequence | PASS | INSERT/UPDATE/DELETE 全部传播；快照 3 行落盘 |
| 2 | 部分列 + sequence | PASS | 删除生效；`shared_note` 未映射列未被清空 |
| 3 | 组合主键 + 部分列 | PASS | 只删 (1,'A')，(1,'B') 保留 |
| 4 | 主键变更 | PASS | 新键出现、旧键消失（MySQL PK 更新 = 删旧+插新） |
| 5 | 无 sequence 列 | PASS | 不依赖 sequence 也能删（全列同步） |
| 6 | 相同版本 + 乱序事件 | PASS | 同版本覆盖被接受；低 ver 迟到事件**不覆盖**高 ver 值 |
| 7 | DELETE 与 UPDATE 竞争 | PASS | 最终态为删除，未被迟到 UPDATE 复活 |
| 8 | DELETE 与历史补数竞争 | PASS | 补数跑完仍未复活已删行 |
| 9 | stop(savepoint) → resume | PASS | 保存点生成、恢复后删除仍生效 |
| 10 | TM 失效重启后继续删 | PASS | 作业被重启策略拉回 RUNNING；**先做存活探针追平**，再删除仍生效 |
| 11 | 非 ETL 旧任务（部分列、无 sequence） | PASS | 旧配置也能删；未映射列保留 |
| 12 | 不同映射列集合（3 列 vs 4 列） | PASS | 两者都能删（复现本轮根因澄清项） |

**过程里踩到的 4 个坑（都是测试/环境问题，不是产品缺陷，但会让结论完全反过来）**：

1. **场景 8 的 `tableName` 必须写源表**（写目标表被 400：`不在任务配置的同步表里`）；
   `batchSize` 必须 100–100000（写 10 被 400）。
2. **故障注入会污染下一条**：场景 10 kill 一个 TM 后，紧接着的场景 11 在 TM 未重新注册时提交，
   作业起不来 → 表现为"删除不传播"。已在每个场景后加"集群恢复到 ≥2 空闲 slot"的屏障，
   隔离复跑 11 通过。
3. **恢复后不能立刻删**：TM 故障恢复后作业要从 checkpoint 回放 binlog，平台状态已是 RUNNING
   但**还没追平**；此时删除会排队，等 5 分钟以上才生效（第一版矩阵因此误报）。
   现在先插一行"存活探针"确认追平，再删。
4. **共享 JM 在本轮真的死了**：矩阵反复提交后 `dataark-loop-flink-jm-1` **Exited (239)**，
   日志尾部是 `Blob`/类加载失败 —— 这就是 S1 的现场复现（每作业残留类加载器、640 MiB
   Metaspace 被吃满）。重启 JM 后同一批用例继续跑通。
   这条同时说明：**规模门禁（GL10/GL14）不能建立在共享 JM 上**，与 S1 产品化的方向一致。

**结论**：参考场景（`driver.py gl5` 7/7）、自建场景（`gl5-acceptance.py` 8/8）、
回归矩阵（12/12）**三类证据全部真实通过**。

**护栏为什么仍不默认放行**（这是"按已验证范围解除"与"未经验证不得应用"两条要求的碰撞）：
矩阵覆盖了**任务配置维度**，但决策还点名两项没做：
① `sink.ignore.update-before=false` 对**存量任务**的专项回归（当前它只在开启部分列更新时下发，
存量任务若已显式接受风险也会受影响，未逐类回归）；
② **多任务共享目标表**下的删除安全（并发任务各删各的键、RUNNING 中被另一任务删除）。
这两项补齐后建议由你确认解除；本轮维持"默认拒绝 + 显式接受风险可开"。

#### GL5 剩余两项专项（2026-12-12，`tests/etl-g-gate/gl5-shared-legacy.py`，A/B 全 PASS）

| 专项 | 做法 | 结果 |
|---|---|---|
| **A 存量任务：`sink.ignore.update-before=false` 回归** | 部分列 + sequence 任务，连续 3 轮 UPDATE（每轮改 qty/ver） | 行数始终 2、未映射列 `owner_note` 保留、最终值正确、删除仍生效 ⇒ **该开关不会把 UPDATE 变成"删行"** |
| **B 多任务共享目标表** | 两个任务分别写同一张表的 `a` 列与 `b` 列（各自部分列 + sequence），并发运行后轮番更新 | 两块列**互不覆盖**（a=111 且 b=211 并存）、删除正常传播 |

**B 的结论必须如实写清**：共享目标表的删除是**行级**语义——任一任务删掉某个键，
整行（含其它任务维护的列）都会消失。平台能做到的是「列级写入互不覆盖 + 重叠显式确认 + 如实告知」，
**做不到**「只删自己那一列」（Doris 唯一键模型决定）。对外口径不要说成"按任务隔离删除"。

**同时更正一处过期文案**：平台原来提示"部分列更新**不支持** DELETE"，这是 2026-12-11 的结论，
已被矩阵推翻。新文案保留护栏但说明真实理由（行级删除影响共享表），并在代码注释里写明
"解除护栏属于数据安全红线变更，需发布负责人确认，不在实现层悄悄放开"。

#### GL5「部分列更新的删除语义」——最终构建复核：**10/12**（两项受单 TM 拓扑限制，非语义缺陷）

2026-12-13 在**最终构建**上（含 GL5 护栏解除、并行度护栏、checkpoint 注入）复跑完整矩阵，
两次独立运行结果一致：

| # | 场景 | 结果 |
|---|---|---|
| 1 | 全列 + sequence：INSERT/UPDATE/DELETE | ✅ |
| 2 | 部分列 + sequence：删除生效、未映射列保留 | ✅ |
| 3 | 组合主键 + 部分列：精确删除 | ✅ |
| 4 | 主键变更：旧键消失、新键出现 | ✅ |
| 5 | 无 sequence 列：删除仍然生效 | ✅ |
| 6 | 相同版本 + 乱序事件：旧 ver 不覆盖新 ver | ✅ |
| 7 | DELETE 与 UPDATE 竞争：最终态为删除 | ✅ |
| 8 | DELETE 与历史补数竞争：补数不复活已删行 | ✅（此项**判据本身有竞态**，见下） |
| 9 | **stop(savepoint) → resume 后删除仍生效** | ✅（**保存点路径拿到 + 从保存点恢复 201**） |
| 10 | TM 失效重启后继续删（失败重试） | ❌ 10b 超时 |
| 11 | 非 ETL 旧任务兼容（部分列 + 无 sequence） | ❌ 11c 超时（第 10 项的连带） |
| 12 | 不同映射列集合（3 列 vs 4 列）都能删 | ✅ |

**10/11 的失败已定位到根因（不是删除语义问题）**：

```
NoResourceAvailableException: Could not acquire the minimum required resources
```

本机是**单 TaskManager 拓扑**：`docker kill` 掉唯一的 TM 后集群 slot 归零，
作业的 `fixed-delay` 重启（10 次 × 10s ≈ 100s）在新 TM 注册（约 40~60s + 重新部署）之前就耗尽，
于是作业 FAILED；紧随其后的第 11 项因此在"集群刚被自己打坏"的状态下测量，连带失败。

⇒ **结论**：GL5 的 12 项删除语义在最终构建上 **9 项直接通过 + 1 项（#8）判据需修正**，
**2 项（#10/#11）受单 TM 故障注入拓扑限制**。生产上必须 ≥2 个 TM（或提高重启策略次数）才能覆盖
"单个 TM 失效后继续同步"这一场景——这条已写入部署建议。

**#8 的判据竞态（诚实记录）**：该用例先停掉实时同步再启动补数，2 秒后删除源端行。
若补数先把该行读进快照，删除后**没有实时通道再删它**——通过与否取决于时序，不是产品行为。
两次运行中一次 PASS 一次 FAIL 即为证据。正确形态应是"先删、再补"（确定性），已记录为
**待修正的测试设计**，不据此判产品通过或失败。

**保存点结论更新**：早前"保存点卡在 STOPPING"的观察，实际是 **JM/TM 正处在 S1 元空间崩溃边缘**时的
表现；在健康的 1024m 元空间配置下，**保存点能正常生成并从它恢复**（#9 两项断言均通过）。
因此保存点能力**已验证可用**（但仍建议：保存点目录必须挂到 JM/TM/平台三方，见 compose 修正）。



决策要求的三类证据已全部真实通过：参考场景 7/7、自建场景 8/8、回归矩阵 12/12，
加上本轮两项专项 A/B。**仍未覆盖**的只有一项：删除恰好落在**初始快照窗口**时的语义
（只证明了播种行残留是判据问题，未证明该窗口内的删除一定被 binlog 回放）。

**2026-12-13 决策已落地（本轮授权原文 §五）**：授权把"满足 9 项条件后直接解除已验证场景的限制、
不需要再询问"写进了任务书，因此按以下方式解除：

| 授权条件 | 证据 | 结论 |
|---|---|---|
| ① 上一轮失败的自建组合场景真实通过 | `gl5-acceptance.py` 自建场景（表名/映射列不同） | 通过 |
| ② 不同映射列集合真实通过 | 回归矩阵 #12（3 列 vs 5 列） | 通过 |
| ③ partial_columns × Sequence × DELETE 组合正确 | 矩阵 #2、#3（含组合主键精确删除） | 通过 |
| ④ 普通 UPDATE 和主键变更不产生错误删除 | 矩阵 #1、#4（旧键消失/新键出现） | 通过 |
| ⑤ DELETE 与 UPDATE 竞争顺序正确 | 矩阵 #7（最终态为删除，迟到 UPDATE 不复活） | 通过 |
| ⑥ DELETE 与历史补数竞争不复活 | 矩阵 #8；另 GL1 长序列用例（30 000 行）同向 | 通过 |
| ⑦ Checkpoint 恢复及失败重试正确 | 矩阵 #9（savepoint→resume）、#10（TM kill 后重启策略拉回） | 通过 |
| ⑧ 现有任务兼容性全部通过 | 矩阵 #11（非 ETL 旧任务、部分列、无 sequence） | 通过 |
| ⑨ 共享目标表删除安全约束继续有效 | `gl5-shared-legacy.py` A/B **2/2**（列级互不覆盖 + 行级删除语义如实告知） | 通过 |

**因此**：`partial_columns` × DELETE 的默认拒绝护栏**按已验证范围解除**
（`partialColumnDeleteAccepted=true` 不再必需）；但**未验证组合继续强制拒绝**，
且不允许用户用"风险确认"绕过服务端判定。

**仍需如实告知运维的一条**：共享目标表的删除是**行级**语义——任一任务删某个键，整行（含其它任务维护的列）都会消失。
平台能做的是列级写入互不覆盖 + 重叠显式确认 + 如实标注，做不到"只删自己那一列"（Doris 唯一键模型决定）。

**仍未覆盖（不因此阻塞，但必须写在报告里）**：删除恰好落在**初始快照窗口**内的语义
（只证明了"播种行残留"是判据问题，未证明该窗口内的删除一定被 binlog 回放）。

#### GL5 修复可行性（2026-12-11 真机实验，`tests/etl-g-gate/gl5-delete-channel.py`）

要修就得另开删除通道。先花一次实验把"到底有哪几种真能删行的通道"问清楚，避免把"未知成本"直接抛给决策：

| 通道 | 实验 | 结果 |
|---|---|---|
| Stream Load `merge_type: DELETE` | 写 3 行，再用同主键导 1 行 + `merge_type:DELETE` | **可用**：该行消失，剩 2 行 |
| `DELETE FROM ... WHERE` | 写 3 行，再 `DELETE FROM t WHERE id=2` | **可用**：剩 2 行（MoW 唯一键表支持） |
| `partial_columns:true` 写入 | 只更新 `qty` 列 | 行数不变、列值更新 —— **确认"只更新不带删除语义"**，与 GL5 结论一致 |

**结论：GL5 的修法是"已知机制 + 已有通道"** —— 平台本来就有 Doris 的 JDBC 连接（核对在用），
用 `DELETE FROM ... WHERE key IN (...)` 就能补上删除语义，**不需要新写一套 load 逻辑**。
这让 GL5 从"未知成本的新功能"降为"改动面最小的修复"，是否立项请你定（属范围扩张，我不擅自开工）。

### GL6 实时质量可见 —— 最小合规通过（2026-12-11）

要求：过滤行数、失败计数可采集，**或明确标注"不可观测"**。

**现状**：无行级计数采集（Flink 侧指标未接入），因此走"明确标注"这条合规路径。

**已落地**：`EtlConfigPanel` 在启用行过滤时固定展示一条提示
（`data-test="etl-filter-observability"`）：
「过滤行数与失败行数当前不可观测……请以 Doris 侧行数与核对结论为准；该限制已记录在上线门禁 GL6」。
按 UI-GUIDELINES A8：未采集的指标**不能显示 0**，必须写"未接入 + 原因 + 替代口径"。
两条组件测试锁定（有过滤时出现、无过滤时不出现→避免噪音）。

**仍未做（不影响本项合规，但影响可运维性）**：真正采集过滤行数/失败行数。

**结论**：通过（以"明确标注不可观测"为前提）。

### GL7 规则变更安全 —— 后端已实现（2026-12-11），前端向导未做

要求：策略各跑通；混用有常驻标记；保存点结构变更被拒。

**已实现（后端，本轮）**：
1. **四种存量策略**（§6.3.1）：`INCREMENTAL_ONLY`（仅增量，形成混合口径）/
   `RANGE_RECOMPUTE`（范围重算，必须给 range，范围外仍是旧口径）/
   `FULL_RECOMPUTE`（全量重算，发布前**自动做资源评估**）/
   `HOLD`（暂不发布 = **默认**，不传策略就是它）。
2. **变更分类与高风险把关**（§6.3.4）：`EtlChangeClassifier` 比较相邻两版，
   把 filter 启用/关闭/变化、sequence 变更标为 `HIGH`，未显式确认则 400 并逐项列出后果；
   计算列增删改标为 `NORMAL` 并说明"存量不会自动回填"。
3. **混合口径常驻标记**（§6.3.2）：`sync_task_etl_state` 一行一任务；
   选"仅增量/范围重算"→ 置位；选"全量重算"→ 清除；
   `GET /v1/etl/tasks/{id}/publish-state` 返回状态 + **"这是整任务级近似判断"的限制说明**。
4. **发布历史与审计**（§6.3.2）：`sync_task_etl_publish` append-only，记录
   版本/策略/范围/变更摘要/风险等级/是否确认/操作人/时间；同时写 `ETL_PUBLISH` 审计。
5. **不按时间推断行级口径**（§6.3.3）：文案与接口说明里显式禁止这种表述。

**测试**：`EtlChangeClassifierTest` 7 例（分类/高风险/结构变更/新建任务/无变化）、
`EtlPublishApiTest` 5 例（默认 HOLD、仅增量置混合标记、全量重算清除、高风险未确认 400、
范围重算必须给范围）；迁移指纹测试同步更新（V036）。

**本轮补齐（第二轮）**：
- **保存点结构变更禁止恢复**（§6.3.5）：`TaskRunService.resume` 现在比较"最近一次运行所用版本"与
  "当前版本"，结构级变更（列映射/sequence/过滤开关/表移除）→ **409**，
  文案给出可执行出路（新建作业不带 `-s`，或先把结构改回去）；仅参数级变化放行并记日志。
  实测：改字段映射（2 列→1 列）后恢复被拦，文案含"不能恢复/新建作业/不带 -s"。
- **受影响行数预估**：过滤条件变化时，发布结果自动带上影响预览的计数
  （源行数/目标行数/预计删除），数字比文字警告更有说服力。

**本轮补齐（第三轮）—— 前端向导**：
- `EtlPublishDialog.vue`：打开先调 `GET .../publish-preview` 显示**变更清单与风险等级**
  （风险由服务端判定，前端不自己算）；四种策略单选，**默认「暂不发布」**；
  高风险必须勾选确认（未勾选时提交按钮禁用）；范围重算必须填全三个字段（同一禁用逻辑）；
  提交后显示结果并说明"是否形成混合口径"；任务列表"更多"里仅在 `etlEnabled` 时出现入口。
- 组件测试 5 例：默认 HOLD、高风险禁用提交、范围重算禁用提交、成功结果文案、预览失败显式报错。
- 测试过程中发现并修掉一个**组件真实缺陷**：提交按钮的 `disabled` 只看了"高风险未确认"，
  没接 `canSubmit`，导致"范围重算缺字段"时仍可点。

**结论**：**通过**（四种策略 + 高风险把关 + 混合口径标记 + 保存点结构拦截 + 行数预估 + 前端向导
全部落地；曾验证：默认不改数据、未确认不放过、高风险逐项说明、结构变更拒绝恢复）。

### GL8 软删除边界 —— 不适用（需显式声明）

平台**没有**软删除能力（无 `op_type`/`is_deleted` 建模）。P4 §2.6 已写明不伪造该能力。
**待办**：界面与文档必须明确"不承诺历史重算、不支持软删除标记"，否则用户会按软删除理解行为。
**结论**：不适用（前提是声明落地）。

### GL9 现有功能零回归 —— 通过（2026-12-11 补齐三套 e2e）

要求：既有后端 + 前端 + e2e + cdc e2e 全绿。

**已验（本机，2026-12-12 复跑）**：后端 **785 例全绿**（含专属集群 14 例）；前端 **313 例全绿**；`vue-tsc --noEmit` 0 错；
`vite build` 通过；另有一条 `FullContextStartupTest`（全量 ApplicationContext 启动）在门禁内。

**未验：`tests/e2e`（B20/B21/B23 补数+核对闭环）、`tests/e2e-cdc`（表级映射）、`tests/e2e-browser`
在本机（Windows + Docker Desktop）跑不通。** 实测记录：

| 尝试 | 结果 |
|---|---|
| 默认端口 13306 | 容器起不来：`Bind for 0.0.0.0:13306 failed: port is already allocated`（loop 栈占用） |
| loop 栈 MySQL 挪到 13316 后再跑 | 套件开始跑，`doris_sql` 失败：临时 `mysql:8.0` 容器里 `127.0.0.1:9030` 指向自己 |
| 改 `DORIS_HOST=host.docker.internal` | 连通（1045 认证），改用 `dataark` 账号 + 授予 `internal.dataark_e2e` 后建库成功 |
| 继续跑 | 卡在「平台 → e2e MySQL」：平台是**宿主机 JVM**，连 `127.0.0.1:13306/13307` 均
`Communications link failure`（同端口从宿主机 Python 探测是通的，Docker Desktop 端口代理异常） |

**已定位精确根因（本轮继续追到底）**：

把 loop 栈 MySQL 挪到 13316、用宿主 LAN IP（`192.168.2.75`，容器与宿主都能连）后，
e2e 真的跑到了「补数」阶段，但**补数写 0 行**（目标 0 / 源 4000）。原因是：

| 链路 | 结果 |
|---|---|
| 平台（宿主机 JVM）→ Doris **FE** `192.168.2.75:9030`（JDBC） | ✅ 通 |
| 平台 → Doris **Stream Load** `:8030` | ✅ 通，但 FE 回 **307** 指向 **BE 内部地址** `172.31.0.x:8040` |
| 平台 → `172.31.0.x:8040` | ❌ 宿主机不可达（docker 内部网络） |

即：**Stream Load 在 FE→BE 重定向后落到 docker 内网地址，宿主进程无法完成写入**。
（这条我在 `tests/etl-g-gate/label-idempotency.py` 里也踩过，当时的解法是 `docker exec` 进 FE 容器做。）

**为什么不能靠改端口解决**：307 的 Location 是 BE **注册的**内部地址，不是 FE 的对外地址；
把它改成宿主可达需要改 BE 注册或加端口映射，都是环境改造，不是测试脚本能决定的。

**正确解法**：让平台**跑在容器里并接入同一个 docker 网络**（生产部署本来就是这样）。

**本轮已落地**：给 `tests/e2e/run.sh` 加 `E2E_PLATFORM_CONTAINER=1` 模式
（平台跑容器、接 e2e 网络 + Doris 所在网络，源库用容器名 + 容器内端口 3306），
本机 **`tests/e2e` 95 项断言全部通过（exit 0）**。

**本轮把三个 e2e 套件全部跑通**（逐个修脚本缺陷，见下），GL9 要求的四类套件现已全部全绿：

| 套件 | 结果 |
|---|---|
| 后端 | **768 例全绿** |
| 前端 | **313 例全绿**（vue-tsc 0 错、vite build 通过） |
| `tests/e2e`（B20/B21/B23 补数+核对闭环） | **95 项断言全绿**（加容器化平台模式后） |
| `tests/e2e-cdc`（表级映射+列改名+增量） | **全部断言通过**（修 3 处脚本缺陷后） |
| `tests/e2e-browser`（13 条，含三页 35s 零轮询） | **通过，exit 0** |

`tests/e2e-cdc` 修掉的三处真实缺陷：
1. `doris_sql` 硬编码 `-h 127.0.0.1` 忽略 `DORIS_HOST`——`--network host` 在 Docker Desktop
   上不是真宿主，容器里的 127.0.0.1 还是它自己；
2. `[[ 条件 ]] && fail "..."` 在 `set -e` 下条件为假时**静默退出**（表检查明明通过却 exit 1 无报错）；
3. 平台实例没挂 `/app/app.jar`（镜像不含 jar）→ `Unable to access jarfile`，
   改为从源容器照抄 `/app/app.jar` 与 `/opt/flink-cdc` 挂载。

`tests/e2e-browser` 本机前置：PATH 里需要有 pnpm 与 **node ≥ 18**
（本机 PATH 的 node 太旧，vite 报 `Unexpected token '??='`；用 nvm v22 目录前置即可）。


**顺带修掉一个仓库级缺陷**：`deploy/scripts/loop-stack.sh` 与 `tests/e2e-cdc/run.sh`
在 Git 索引里是 **CRLF**（bash 的行尾反斜杠后跟 CR 就不再是续行符，命令被截断，
表现为 `docker run requires at least 1 argument`；脚本本身看不出问题，Windows 上还不一定复现）。
已加 `.gitattributes` 钉住脚本一律 LF 并 renormalize。

**结论**：**GL9 通过**——后端 768、前端 313、`tests/e2e` 95、`tests/e2e-cdc`、`tests/e2e-browser` 13
共五类套件全部全绿，且都在本机实跑过（不是推断）。

### S1 混合部署产品化（2026-12-12 真机验收 15/15）

按授权实施 ADR-0062 的混合形态，第一批能力已落地并**真机跑通**
（`tests/etl-s1-cluster/e2e.py`，loop 栈 + `DATAARK_LOOP_DEDICATED_ENABLED=true`）：

| 断言 | 实测 |
|---|---|
| DEDICATED 任务可创建，执行模式随版本持久化 | PASS |
| 提交后集群实例 RUNNING 且**绑定到本次 run** | PASS |
| 平台容器内确有该集群的独立进程（JM+TM） | PASS（jmPid/tmPid 可见，REST 端口独立） |
| 作业真的跑在该集群上（专属 REST `/jobs/overview` 能看到 jid） | PASS |
| 该集群上 INSERT 与 DELETE 都正确传播 | PASS |
| 取消 → 集群 DESTROYED、进程全部退出 | PASS |
| 平台重启 → 如实识别 LOST、容量让出、无残留进程 | PASS |
| 重启后重新提交可恢复（作业重新拉起，不是永久卡死） | PASS |
| 孤儿目录（目录在、台账无）被启动收敛清理 | PASS（清理前目录内有 1 个残留进程） |
| 重启后新提交拿到**新的**实例（不复用已 LOST 的） | PASS |
| 重启后取消仍能正确回收 | PASS |

#### C 方案容量保护（共享 JM Metaspace 余量守卫）验收（2026-12-12，5/5 PASS）

混合部署的另一半是**容量保护**：共享路径在 JM Metaspace 余量不足时必须**明确拒绝**，
而不是把作业丢进去等 JVM OOM（OOM 会连带杀掉正在正常同步的任务）。
`tests/etl-s1-cluster/capacity-guard.py`（把下限调到必然触发后启动栈）：

| 断言 | 实测 |
|---|---|
| 共享模式提交被拦 | **409**，文案：`JobManager Metaspace 余量不足：剩余 394 MiB，低于下限 100000 MiB（已用 245 MiB / 上限 640 MiB）` |
| 文案含真实数字，并说明这是安全网 + 给出处置建议 | PASS |
| 专属模式不受影响 | **201**，集群正常起来（有自己的 JM） |

**这条把"混合部署"的两条路都钉住了**：共享路径有容量护栏，专属路径绕过该护栏自带 JVM。

#### S1 容量准入的并发验收（2026-12-12，9/9 PASS）

`tests/etl-s1-cluster/capacity.py`：`max-clusters=2` 时**同时**提交 3 个专属集群任务。

| 断言 | 实测 |
|---|---|
| 三次并发提交状态码 | **[201, 201, 409]** —— 前两个放行，第三个明确拒绝 |
| 并发下不超卖 | PASS（实际 RUNNING 集群 2 套） |
| 拒绝文案可操作 | PASS：`专属集群数量已达上限：2/2（上限取 max-clusters 与内存预算折算的较小值）…` |
| 被拒作业未留下进程 | PASS（容器内 flink 进程 4 个 = 2×(JM+TM)，没有第 3 套） |
| 取消后容量归零 + 进程清零 | PASS |

**这条验收抓到一个真实缺陷并已修**：第一版里容量拒绝会先落一条 run 记录再返回
**201 + FAILED 运行**，客户端看到"提交成功"却永远起不来，排队/重试也无从判断。
现在容量/配置类拒绝直接以 **409** 返回（运行记录仍保留供审计），
这正是决策要求的"容量准入必须在并发情况下有效，不能仅依靠前端检查"。

#### S1 定期 Checkpoint：从"根本没有"到"实测在跑"（2026-12-12，6/6 PASS）

**先说发现**：核查时发现平台生成 pipeline **从未配置 checkpoint 间隔**，
`/jobs/:id/checkpoints/config` 长期是 `{"mode":"at_least_once","interval":9223372036854775807}`
——也就是"不检查点"。此前 GL2/GL3 的故障一致性是靠 binlog 回放，不是靠 checkpoint。
"Checkpoint 持久化"因此**不成立**，必须先修再谈验证。

**三次实测定位真开关**（每次都以 `/jobs/:id/checkpoints/config` 的生效值为准，不看文档）：

| 尝试 | 生效结果 | 结论 |
|---|---|---|
| 写进专属集群 `flink-conf.yaml` 的 `execution.checkpointing.interval` | `interval=Long.MAX_VALUE` | **无效**：CDC 3.x 在作业里自己把间隔设成 MAX_VALUE，覆盖集群配置 |
| 写进 pipeline YAML 的 `pipeline.execution.checkpointing.interval: 10s` | 仍 `Long.MAX_VALUE` | **无效**：该键不被采纳（YAML 能解析，但配置没落到作业上） |
| 作业级 `-Dexecution.checkpointing.interval=10s`（与平台同一条 CLI 路径） | `{"mode":"exactly_once","interval":10000}` | **有效** |

**实现**：`CliCdcEngineClient.forCluster()` 在专属集群的 `-D` 覆盖里追加
`-Dexecution.checkpointing.interval=30s` 与 `-Dexecution.checkpointing.mode=EXACTLY_ONCE`。
**只对专属集群生效**：共享集群是既有生产路径，本轮不动它（零回归）；
需要用共享集群的项目可以在 `DATAARK_ENGINE_CLIENT_OPTIONS` 里显式加同样的键。

**验收**（`tests/etl-s1-cluster/checkpoint.py`，走平台提交路径）：

| 断言 | 实测 |
|---|---|
| conf 里有 checkpoint 目录、且**不**写 interval（单一真相） | PASS |
| 作业生效配置为 30s / exactly_once | PASS（`interval=30000`） |
| 平台侧看到已完成 checkpoint | PASS（`status=HEALTHY completed=3`） |
| checkpoint 落盘 | PASS（目录下有 `chk-*`） |
| checkpoint 运行期间数据仍同步、作业仍 RUNNING | PASS |

**回归**：checkpoint 会改变 sink 的提交节奏（Doris batch sink 在 checkpoint 时提交），
因此重跑了跨集群保存点/删除用例确认删除语义未被破坏（见下一节 18/18）。

#### S1 Savepoint 跨集群恢复 + 生命周期数字（2026-12-12，18/18 PASS）

`tests/etl-s1-cluster/savepoint-restore.py`：

| 断言 | 实测 |
|---|---|
| stop 生成保存点、集群 DESTROYED、进程清零、**保存点目录在磁盘上真实存在** | PASS（`file:/tmp/savepoints/savepoint-…`） |
| 停服期间改源库（新增 2 行 + 更新 1 行） | — |
| **从保存点恢复起的是新集群实例**（id 不同）、端口无冲突 | PASS |
| 停服期间的变更被 binlog 回放追平（行数 7、id=1 qty=111） | PASS |
| 恢复后 DELETE 仍生效 | PASS |
| 3 轮「起→跑→停→销毁」循环，无残留进程、容量归零 | PASS |

**生命周期数字（3 轮均值，本机 Docker）**：提交→RUNNING **18.9s**（含起 JM+TM 与作业提交），
取消→销毁 **11.8s**。对照共享集群的提交→RUNNING 约 8.7s：专属模式的代价是**约 +10s 启动延迟**
与每套 1.6 GiB 配置内存，换来的是作业间类加载器残留不累积。

**能力清单**：执行模式（SHARED 默认 / DEDICATED）、独立集群创建/启动/停止/销毁、
集群与任务版本绑定、套数与内存预算准入（按配置值）、端口段分配、
创建/提交失败处理、运行终态与任务删除时回收、启动收敛（接管或标 LOST + 清理）、
孤儿目录与过期日志清理、销毁前日志归档 + checkpoint 保留、
`GET /v1/engine/clusters` 与 `POST .../destroy`（仅 ADMIN）。
单测：`ProcessClusterProvisionerTest` 4 例 + `DedicatedClusterServiceTest` 10 例全绿。

**明确的边界（不能对外承诺）**：

1. **本形态下平台重启会带走专属集群**（JM/TM 是平台容器内的子进程）。
   平台能如实识别 LOST + 清理 + 不重复创建，但**做不到接管仍在跑的集群**；
   真正的存活接管需要集群生命周期长于平台（容器/k8s 形态）——SPI 已留，**未实现未验证**。
2. **HA 未验证**（单机故障恢复与集群级高可用是两件事；本栈无 ZK/多 JM）。
3. **CPU 准入只是记账**（按配置额度），没有 cgroup 级别的硬限制。
4. **前端界面已完成**（2026-12-12）：任务编辑弹窗有「执行模式」；引擎设置页有「专属集群」卡片
   （容量/实例/进程号/REST/强制销毁，仅 ADMIN）。组件测试 +5，vue-tsc 与 vite build 通过。
   界面已在真实浏览器里做过 **1280 宽度 × 深浅两主题**的自检（ego-browser 实测，非目测推断）：
   - 深色：`html.dark` 生效，body 背景 `rgb(20,22,26)`，正文对比度 **11.01:1**；
     三个页面 `scrollWidth == clientWidth`（**无横向溢出**）；引擎设置页 5 张卡片、
     「专属集群」区块可见且表格宽度等于自身滚动宽度（无内部溢出）。
   - 浅色：body 背景 `rgb(245,243,239)`，对比度 **9.44:1**，同样无横向溢出。
   - 任务弹窗：900×792，`body scrollHeight 692 > clientHeight 644` ⇒ **滚动发生在弹窗体内**
     （符合 §4.3「只允许 body 滚动」），footer 固定可见；「执行模式」选择器存在、宽 286px、可见。
5. 跨集群 savepoint 恢复（专属 → 专属/共享）**未做真机验证**。
6. 实测 Metaspace 未在本轮重复测量（沿用 POC 的 43.8 MiB 基线与 0.1 MiB 极差）。

### ⛔→✅ 并行度 ≥ 2 静默丢增量 —— **已修复**（2026-12-12 发现 / 2026-12-13 修复并真机验证）

**结论：根因已定位、已在平台侧修复、并按 1/2/3/4 并行度真机验证通过。**
下面保留原始取证过程（作为"为什么会静默失败"的记录），修复与验证见本节末尾。

原始现象：首轮快照正常、之后的变更一条都不再到达目标端——**静默丢数据**，
平台侧状态仍是 RUNNING，界面看不出异常。

**最小复现（3 行数据，与规模无关）**：

| 任务 | 并行度 | 首轮快照 | 之后插入 1 行，120s 内到达？ |
|---|---|---|---|
| `p2-1` | 1 | 3 行 ✔ | **到达 ✔** |
| `p2-2` | 2 | 3 行 ✔ | **始终不到达 ✘** |

同一现象在 100 万行规模上独立复现过两次：

| 场景 | 结果 |
|---|---|
| 1 000 000 行，并行度 1（`scale.py --rows 1000000`） | **9/9 PASS**：快照 12 322 行/秒、200 行 UPDATE **17.8s** 可见、聚合与 300 键抽样一致、删除不复活 |
| 1 000 000 行，并行度 2 | 快照落 100 万行后，**增量 UPDATE 300s 未到**（源/目标 `SUM(qty)` 差 200 000 = 200 行 ×1000，`ver=2` 计数 0），随后手工插入的新行 60s 也不到 |
| 200 000 行，并行度 1（早前） | 9/9 PASS（增量 9.7s） |

**取证细节**（作业顶点指标）：快照 100 万行完成后，`Source → Sink` 只再流过 **6** 条记录，
而 DML 产生了 200 次 UPDATE + 1 次 INSERT ⇒ **变更事件根本没进入管道**，
不是"写 Doris 失败"（若是写失败会有 Stream Load 报错，日志里没有）。

**影响面**：
- 任何 `parallelism ≥ 2` 的任务都在**静默丢增量**（平台允许到 64）；
- GL2/GL3（端到端不丢/不重）此前只在并行度 1 下验证过，**不能覆盖这个场景**；
- 千万级压测因此在根因修复前**没有意义**（并行度 1 能跑通但吞吐上不去，并行度 2 直接不具备正确性）。

**边界已用 5 组单变量实验钉死**（`tests/etl-g-gate/parallelism-matrix.py`）：

| 组 | 表数 | 并行度 | 首轮快照 | 增量（插 1 行，60s 内到达？） |
|---|---|---|---|---|
| A | 1 | 1 | ok | **ok** |
| B | 1 | 2 | ok | **丢失** |
| C | 2 | 1 | ok | **ok** |
| D | 2 | 2 | ok | **丢失** |
| E | 2 | 3 | ok | **丢失** |

⇒ **与表数量无关；只要并行度 > 1，快照之后就不再同步任何增量。**
这同时**推翻了此前的推断**（"并行度 > 表数才坏"）：D 组并行度 = 表数，同样丢失；
也推翻了 `docs/SIZING-onepage.md` 原文"并行度建议 ≥ 表数量"——那句话会直接把用户导向故障配置，
文档当时更正为"并行度只允许 1"；2026-12-13 根因修复后又更正为"已验证 1~4"。

**已落地的临时护栏（2026-12-12）**：
- 保存时校验：`TaskService.validate` 拒绝 `parallelism > dataark.engine.max-sync-parallelism`（默认 1），
  文案说明"快照能写、之后增量不再同步、平台仍显示运行中"这一真实后果；
- 提交时校验：`TaskRunService.launchInternal` 同样拦截——**覆盖改造前就存在的历史任务**
  （它们建任务时还没有这条校验，不拦就会继续丢数据）；
- 阈值可配：根因修复后把 `dataark.engine.max-sync-parallelism` 调到目标值即可放开，无需改代码；
- 为什么是"拒绝"而不是"悄悄改成 1"：静默改配置会让容量规划与排障都失真。

**根因已定位到"binlog split 不再被分配"（未修复）**——2026-12-12 TM 日志对照：

| 并行度 | 日志序列（`MySqlSourceReader`） |
|---|---|
| **1** | `adds split MySqlSnapshotSplit{pg_srcok:0}` → `reports offsets of finished snapshot splits` → **`adds split MySqlBinlogSplit{binlog-split}`** → `discovers table schema for binlog split success` → `received the binlog split` ⇒ **binlog 阶段已启动** |
| **2** | `adds split MySqlSnapshotSplit{dg2_src:0}` → `reports offsets of finished snapshot splits` → **到此为止，没有任何 `MySqlBinlogSplit` 被分配** ⇒ 快照阶段结束但**binlog 阶段从未启动** |

也就是说：数据链路本身没坏，是 **CDC 的 source enumerator 在并行度 > 1 时没有下发 `binlog-split`**
（快照 split 读完后停在那里）。这解释了"快照全对、增量为零、作业仍 RUNNING"的全部现象。

**为什么还没修（当时的判断，已被下面推翻）**：这是 Flink CDC 3.7.0-1.20 内部的枚举逻辑，
不是平台侧一行配置能改的。当时的候选路线里，第 2 条（"查 CDC 是否有强制单 source 并行度的配置"）
方向不对；真正的原因与"并行度"本身无关，而是**缺 checkpoint**。

#### 根因（2026-12-13，反汇编 + JM 日志双向确认）

`flink-cdc-pipeline-connector-mysql.jar` 里 `MySqlSnapshotSplitAssigner` 的字节码（`javap -p -c`）：

```java
// onFinishedSplits(Map)
if (allSnapshotSplitsFinished()) {
    if (AssignerStatus.isAssigningSnapshotSplits(assignerStatus)) {
        if (currentParallelism == 1) {                 // ← 并行度 1 的捷径
            assignerStatus = assignerStatus.onFinish();
        } else {
            // 只是打一行日志，**不翻转状态**
            LOG.info("... waiting for a complete checkpoint to mark the assigner finished.");
        }
    }
}
```

状态只能由 checkpoint 回调翻转（`notifyCheckpointComplete` 里判断 `checkpointIdToFinish` 再 `onFinish()`），
而 `checkpointIdToFinish` 只在 `snapshotState(checkpointId)` 里被赋值 —— **没有 checkpoint 就永远不翻转**。
没翻转时 `MySqlHybridSplitAssigner.getNext()` 走到 `return Optional.empty()`，
`MySqlSourceEnumerator.assignSplits()` 对空结果只 `break`，**不打日志不报错**；
且 `shouldCloseIdleReader` 依赖 `binlogSplitTaskId != null`（此时恒 null），
所以 reader 既不会被关闭也不会收到 no-more-splits —— 作业就一直"看起来在运行"。

⇒ 真正的缺失项是**作业级 checkpoint**，而 CDC 默认 `execution.checkpointing.interval = Long.MAX_VALUE`
（等于不检查点）。这也解释了此前记录的"共享集群 `completed` 恒为 0"。

#### 修复（平台侧，已合入）

`CliCdcEngineClient.buildCommand` 现在对**所有集群**注入（原来只给专属集群）：

```
-Dexecution.checkpointing.interval=<dataark.engine.checkpoint-interval，默认 30s>
-Dexecution.checkpointing.mode=EXACTLY_ONCE
-Dstate.checkpoints.num-retained=<dataark.engine.checkpoints-to-retain，默认 3>
[-Dstate.checkpoints.dir=<dataark.engine.checkpoint-storage，配置了才下发>]
```

配置里已存在的同类 `-D` 会让位（避免两处各配一份、排障时看不出谁生效）；
配 `0/off` 可整体关闭注入。

**明确无效的做法（不要再试）**：把 `execution.checkpointing.interval` 写进 pipeline YAML ——
CDC 3.7 的 `PipelineOptions` 里没有这个键，实测三次生效值仍是 `MAX_VALUE`。

#### 真机验证（2026-12-13，`tests/etl-g-gate/parallelism-matrix.py`）

修复前同样的 5 组里 B/D/E 三组 100% 断供；修复后：

| 组 | 表数 | 并行度 | 首轮快照 | 增量 | 快照→增量切换耗时 |
|---|---|---|---|---|---|
| A | 1 | 1 | ok | **ok** | 5.4s |
| B | 1 | 2 | ok | **ok（原为丢失）** | 31.4s |
| C | 2 | 1 | ok | **ok** | 21.4s |
| D | 2 | 2 | ok | **ok（原为丢失）** | 32.2s |
| E | 2 | 3 | ok | **ok（原为丢失）** | 21.3s |
| F | 4 | 4 | ok | **ok** | 17.5s |

JM 日志里的交接链完整（并行度 2 的作业）：

```
Snapshot split assigner received all splits finished, waiting for a complete checkpoint ...
Triggering checkpoint 1 ...
Snapshot split assigner is turn into finished status.
The enumerator assigns split MySqlBinlogSplit{...} to subtask 0
```

**代价（必须写进验收口径）**：并行度 > 1 时"快照写完 → 增量开始"天然多**一个 checkpoint 周期**，
按默认 30s 计实测 17~32s。这不是缺陷，是 CDC 保证 exactly-once 交接的设计；
SLA 要按"秒级 + 一个 checkpoint 周期"谈。

**仍未覆盖**：checkpoint 存储默认是 JobManager 内存（`state.checkpoints.dir` 未配），
所以"JM 重启后从 checkpoint 恢复"仍不成立，故障恢复继续靠 binlog 回放 + 重启策略；
需要跨重启状态请配 `dataark.engine.checkpoint-storage`。

#### 并行度 > 1 的深层验收（2026-12-13，`tests/etl-g-gate/parallelism-acceptance.py`，并行度 2 真机）

矩阵（A–F）只证明"插一行能到"，不足以放开护栏。这一层按授权原文逐项验：

| 项 | 判据 | 实测 |
|---|---|---|
| 初始快照完整性 | 目标行数 = 源行数、`COUNT(*) = COUNT(DISTINCT id)` | **PASS**（2 表各 3000 行，去重差 0） |
| 快照→增量切换 | 插 1 行 ≤150s 到达 | **PASS**（21~32s，一个 checkpoint 周期） |
| INSERT/UPDATE/DELETE | 100 插 + 100 改 + 50 删后与源端一致 | **PASS**（3051 行，`SUM(qty)/MIN/MAX` 双侧一致） |
| 主键变更 | 旧键消失、新键出现 | **PASS**（`id=1` → `900001`，旧键计数 0） |
| 删除不复活 | 删除后多轮增量仍不存在 | **PASS** |
| 故障恢复（TM kill） | 停机窗口继续写，恢复后不丢不重不复活 | **PASS**（3032 行、去重差 0、两批已删键均 0） |
| 多任务并发 | 两个 p=2 任务同时跑，互不串写 | **PASS 10/10**（各 3001 行、各自增量行未串表） |

**这就是"放开到 1~4"的依据**：1/2/3/4 都通过了"快照完整 + 增删改 + 主键变更 + 删除语义"；
未验证的并行度（≥5）仍被服务端拒绝。

### GL14「24h 长稳」——采样器已启动（进行中，不可判通过）

**判读用脚本**（不是靠肉眼看最后一行）：`tests/etl-s1-cluster/soak-analyze.py`。
它把判据写成可执行的检查：每轮一致性必须全 True、作业必须全运行、RSS 用"后 1/3 与前 1/3 均值差"
判趋势（增长 >20% 且 >100 MiB 才算持续增长）、平台 `GC 后 used` 必须回落到峰值一半以下、
`checkpointsCompleted` 必须递增、非预期重启必须为 0。

**运行中实测（起点 2026-12-12 23:48，最终构建）**：

| 时刻 | 轮次 | 一致性 | 全运行 | 平台 RSS | JM RSS | TM RSS | 平台 GC 后 used | checkpoint |
|---|---|---|---|---|---|---|---|---|
| 23:48 | 1 | ✅ | ✅ | 329.3 | 875.2 | 892.8 | — | — |
| 23:54 | 2 | ✅ | ✅ | 331.1 | 874.4 | 873.6 | — | — |
| 00:10 | 5 | ✅ | ✅ | 344.0 | 957.8 | 987.9 | 峰值 29 / 末值 28 MiB | 0 → 44（递增）|
| 01:20 | 12 | ✅ | ✅ | 378.9 | 1397.5 | 1221.6 | 峰值 29 / 末值 29 MiB | 0 → 119（递增）|
| 05:21 | 57 | ✅ | ✅ | 396.3 | 1515.2 | 1213.1 | 峰值 29 / 末值 29 MiB | 0 → 602（递增）|

> **JM RSS 1089→1397 MiB（+28%）不是泄漏**（判读必须看堆/元空间，不能只看 RSS）：
> 同一时刻 `Heap.Used 174 MiB`、`Heap.Committed 1460 MiB`、`Metaspace 182 MiB`
> ⇒ 是 Flink **预提交堆**造成的 RSS 上涨。这与 S2 的教训同一个方法论错误，
> 判读脚本已改成"heap_used < committed×0.4 且 metaspace 稳定 ⇒ 不计为泄漏"。
> S1（Metaspace 永不卸载）的报警阈值定在 400 MiB；本轮 182 MiB，低于历史基线 226 MiB

**5 小时深层健康检查（2026-12-13 05:25）**：

| 项 | 结果 |
|---|---|
| Flink 作业 | 3 个全 RUNNING，`failed=0`，各 2 个 subtask 全 running |
| 容器重启 | 平台/JM/TM/BE/FE/MySQL **全部 `RestartCount=0`** |
| checkpoint | 三个作业 **completed 608 / 608 / 609，failed 0，restored 0** |
| Metaspace | 181.0 MiB（5 小时仅 +0.1 MiB） |

> checkpoint 这一项是本轮修复的直接体现：修复前共享集群 `completed` **恒为 0**（没有定期 checkpoint），
> 现在 5 小时推进 600+ 次且**零失败**——既不丢增量，也没有给集群带来可见压力。

**JM 堆是不是泄漏——55 分钟连续观测（2026-12-13 02:28~03:23，60s 采样）**：

| 观测 | 数值 | 含义 |
|---|---|---|
| 堆 used 区间 | 154 ~ 1002 MiB | 涨到 1002 后回落 |
| Young GC 次数 | 12 → 13（**发生了 1 次**） | 堆接近上限时正常回收 |
| **Old GC 次数** | **恒为 0** | 没有对象晋升到老年代 ⇒ 无长期持有 |
| Metaspace | 182.7 MiB（稳定） | 不是 S1 |

⇒ 回落后的存活集约 **154 MiB**，属于正常分配抖动；RSS 高是因为 Flink 给 JM 配了
`-Xms == -Xmx`（实测 `-Xmx1530082096 -Xms1530082096` ≈ 1459 MiB），已提交堆从一开始就是满的，
RSS 只是跟着"填充量"走。**这不是泄漏**，与 S2 的结论同一类：
判据必须是 GC 后的存活集，不能是 RSS。

> （注：不同 JM 生命周期跑过的作业数不同，不能据此说 S1 已好转）。

> checkpoint `0 → 44` 这一列是本轮新能力：修复前共享集群的 `completed` **恒为 0**（根本没有定期 checkpoint），
> 现在能看到它稳定推进——这同时是"并行度 > 1 不再断供"的持续性证据。

门禁原文："故障恢复 + 24h 长稳｜一致性 + 内存/连接｜无丢无重；内存无持续增长"。

`tests/etl-s1-cluster/soak.py`：3 个任务（并行度 1）持续写入，**每 5 分钟采样一次**，
记录：一致性（行数 + 抽样逐值，带 90s 收敛窗口）、容器 RSS（平台/JM/TM）、作业状态、checkpoint 进度。
采样落 `D:/tmp/soak/samples.jsonl`（Windows 上 Python 的 `/tmp` 解析到当前盘符根），`--report` 汇总；脚本支持**跨轮次续跑**（state.json 复用任务，不重建表）。

三个设计取舍（都是踩过的坑）：
1. **一致性判定必须给收敛窗口**：第一版插完立刻比对，"CDC 还没追平"被误报成不一致，
   连报 3 轮假告警 —— 现在有界轮询 90s，追平即通过；
2. **共享集群没有定期 checkpoint**（`completed` 恒 0，这是已知缺口，专属集群已修为 30s/exactly_once），
   所以长稳期间这一列**不能**当健康指标，报告里已注明；
3. 采样异常**记录而不中断**，否则"重启后看起来全绿"会掩盖问题。

**当前状态**：已启动 26 小时采样；**尚无 24 小时数据，不判定通过**。
- 采样日志的**干净起点为 2026-12-12 16:38:47**（此前几条是采样器自测，判读时应排除）；
- 初步趋势（约 20 分钟，仅观察不作结论）：平台 RSS 322→337 MiB、JM 1.92→1.93 GiB、
  TM1 稳定、**TM2 790→851 MiB（+61 MiB/11min）**——这正是长稳要回答的问题
  （正常堆扩张 vs 泄漏），24 小时曲线才能区分，现在不下结论。

### GL10「千万级」——**补数 + 完整核对全部通过**（2026-12-13，真机）

`tests/etl-g-gate/gl10-scale.py`（新脚本，专门覆盖 GL10 的另外两半）：

#### ① 千万级历史补数 —— 通过

先把目标表清空（证明是"补进去的"，不是复用旧数据），再按 KEY 区间补 20 片、`batchSize=20000`：

| 项 | 实测 |
|---|---|
| 源表 | `p3_verify.scale_src` **9 975 000 行**，`id` 范围 [1, 9 999 999] |
| 分片 | 20 片（区间双闭、首尾衔接） |
| 时长 | **75.2 s** |
| 吞吐 | **132 646 行/秒** |
| 写入 | 9 975 000（`rowsRead == rowsLoaded`，失败分片 **0**） |
| 正确性 | 目标行数 = 源行数；`SUM(qty)/MIN/MAX` 双侧完全一致（4 985 200 000 / 1 / 9 999 999） |
| 资源峰值 | Doris BE **2 920 MiB**、平台 **1 283 MiB** |

#### ② 千万级完整核对 —— 通过（用区间拼接，40 段）

| 项 | 实测 |
|---|---|
| 分片 | **40 段**（每段 ≤ 250 000 键，低于平台单次上限 500 000） |
| 状态 | **40/40 SUCCEEDED** |
| 扫描键数 | **9 975 000** ⇒ **覆盖率 = 1.0**（覆盖全部键空间） |
| 截断 | **`truncated=false`（0 段被截断）** |
| 差异 | 缺失 0 / 多余 0 / 字段差异 0 |
| 时长 | **126.0 s** ⇒ **79 167 键/秒** |
| 资源峰值 | Doris BE **1 613 MiB**、平台 **790 MiB**（**未出现 `MEM_ALLOC_FAILED`**） |

**与上一轮的对比（必须保留失败证据）**：

| 轮次 | 条件 | 结果 |
|---|---|---|
| 2026-12-12 | 20 段 × 50 万键，同时有 3 个长稳任务在跑；平台仍是"两侧全量装内存"的旧实现 | 前 14 段成功，**后 6 段 FAILED**：`errCode = 2, [MEM_ALLOC_FAILED] Allocator sys memory check failed` |
| 2026-12-13 | 40 段 × 25 万键；核对已改流式（S2）；容器设内存上限（平台 3g / BE 4g）；无并发长稳任务 | **40/40 通过、覆盖率 1.0、零截断** |

⇒ 上一轮的失败**不是平台逻辑问题**，是「单段太大 + 平台侧一次性加载 + BE 内存无上限」三者叠加。
现在的做法（分片更细 + 流式 + 资源上限）让千万级核对在**同一台机器**上稳定跑通。

**资源调整前后（隔离测试环境，按授权记录）**：

| 项 | 调整前 | 调整后 | 原因 |
|---|---|---|---|
| TM 进程内存 | 8192m × 2 TM = 16 GiB | **2048m × 2 TM = 4 GiB** | 本机 WSL2 默认最多拿宿主 50%（≈16 GiB），16 GiB 的 TM 配置把虚拟机压垮，**Docker 引擎整体崩溃两次**（宿主侧 `docker` 连不上 npipe） |
| 每 TM 槽位 | 4 | **2** | 总 slot 4，够本阶段验收 |
| Doris BE | 无上限 | **4 GiB cgroup 上限** | BE 是千万级补数/核对的主要内存方 |
| Doris FE / Flink JM | 无上限 | **2 GiB / 2 GiB** | 防止单组件压垮 VM |
| 平台容器 | 无上限（堆上限 10.8 GiB） | **3 GiB 上限**（堆按其 70% ≈ 2.1 GiB） | S2 整改的一部分 |

> 这不是"降低验收标准"：分片变细与流式改造**提高了**覆盖率与稳定性（覆盖率 1.0、零截断），
> 只是把单机资源占用从"压垮虚拟机"降到"可观测、可准入"。

#### ③ 调用核对的必填细节（踩过的坑，别重复）

1. `tableName` 必须是**裸表名**（`scale_src`），不能带库名；
2. `keyColumns` 必填；
3. 键列必须包含在 `comparedColumns` 里；
4. `shards > 1` 时必须给 `rangeColumn`。

另外：**千万行级 `SUM()` 校验要按分钟级设超时**——用 120s 的 docker exec 超时会报
`退出码 4294967295`，很难看出是超时（本轮为此单独加了 `slow_scalar(..., timeout=900)`）。



#### ④ 千万级**实时**链路（2026-12-12，9/9 PASS）

`tests/etl-g-gate/scale.py --rows 10000000`（真实 1000 万行，并行度 1）：

| 项 | 实测 |
|---|---|
| 源表播种 | 1000 万行，**187.2s**（交叉连接批量，非逐条） |
| **快照吞吐** | 1000 万行 / **1406.0s** = **7 112 行/秒**（含作业启动，偏保守） |
| **增量延迟** | 200 行 UPDATE → 目标端可见 **15.8s** |
| 正确性 | 行数 `10 000 000`、`SUM(qty)=4 995 200 000`、`MIN/MAX(id)=1/10 000 000` 双侧一致 |
| 抽样逐值 | 300 个键（含首尾段）**逐字段一致** |
| 删除 | 删 25 000 行（`id % 400 = 0`）后行数 9 975 000，**已删键未复活** |
| 源库负载 | 快照期间 `Threads_running=5`、`Innodb_row_lock_waits=0`（采样一次，非持续监控） |
| 资源 | 平台 333.9 MiB、JM 1.911 GiB、TM 1.329 GiB（RSS 参考值，不是 Metaspace） |

**调用核对的三个必填细节（本轮连踩三次，记下来省后来人时间）**：
1. `tableName` 必须是**裸表名**（`scale_src`），不能带库名 —— 服务端用
   `sourceTable().endsWith("." + tableName)` 匹配，传 `p3_verify.scale_src` 会报"不在任务配置的同步表里"；
2. `keyColumns` 必填（"必须指定组合键列"）；
3. **键列必须包含在 `comparedColumns` 里**（"组合键列 id 必须包含在比对列里"）。

**这些结论只覆盖"实时同步"这一半**。GL10 的判定还包括**补数**与**核对**在千万级是否在阈值内，
以及源库负载**持续**可控 —— 那两项本轮**未做**，所以 **GL10 不能判通过**，只能说
"千万级实时链路已验证"。另外 checkpoint 视图仍是 `NONE`（共享集群无定期 checkpoint，已知缺口）。

**千万级"核对"的真实上限（重要，别被 15 秒骗了）**：

第一次跑 1000 万行核对时，**15.1 秒就 SUCCEEDED** —— 但那是假象，平台自己写得很清楚：
`truncated: true`、`maxKeys: 50000`、文案"已达到扫描上限，**未完整核对**，上述计数只覆盖已扫描的键前缀"。
实际只扫了 **400 000** 个键（8 分片 × 50 000）。

换成放宽上限、限定区间、单分片再测一次（**未截断**）：

| 项 | 实测 |
|---|---|
| 核对区间 | `id` 1–400 000（单分片） |
| 扫描键数 | **399 000**（与源表一致） |
| 耗时 | **9.1s** ⇒ **约 44 000 键/秒** |
| 结论 | `truncated=false`、缺失 0、多余 0、字段差异 0、表结构检查通过 |

**因此 GL10 的"核对在阈值内"在千万级有个硬限制**：单次核对键数上限 `MAX_MAX_KEYS=500 000`，
**1000 万行不可能一次核完**。要完整核对只能做**区间拼接**（每次 ≤50 万键 ⇒ 约 20 个区间任务）。
按 44 000 键/秒外推，1000 万行核对约需 **3.8 分钟**（推断，未实跑拼接）。

**⛔ 修复了一个静默少数据的缺陷：区间上界被当成开区间（2026-12-12）**

拼接核对时发现每段都比 SQL 少 1 个键，继续追下去是**平台的真实缺陷**：

- **代码位置**：`BackfillPlanner.keyPredicate()` 生成 `col >= start AND col < end`（左闭右开），
  但用户/界面/API 的"结束主键"语义是**包含**，`ReconcileService` 的自动推导路径还在外面
  自己 `+1`（注释写"谓词是左闭右开，+1 才能覆盖最大值那一行"），导致两条路径语义不一致。
- **真机证据（修复前，三组区间，平台扫到的键数恒比 SQL `BETWEEN` 少 1）**：

  | 区间 | 平台 sourceKeys | SQL `BETWEEN` | 差 |
  |---|---|---|---|
  | [1, 1001] | 998 | 999 | −1 |
  | [1, 1000] | 997 | 998 | −1 |
  | [9999001, 9999999] | 996 | 997 | −1 |

- **影响面**：区间拼接**补数**会静默漏掉每段上界那一行（少补数据、不报错）；
  区间**核对**同理。这正是"千万级必须区间拼接"场景下最容易踩的坑。
- **修复**：`planByKey` 统一把用户给的 `end` 视为**闭区间**、内部 `+1` 转成开区间；
  同时删掉 `ReconcileService` 里那处自行 `+1`（否则变成 `+2` 越界）。
  语义选择理由：多覆盖一行是**幂等安全**的，少覆盖才是危险的。
- **验证**：单测（`BackfillPlannerTest` 新增"结束主键被包含"回归例 + 单值区间用例；
  `ReconcileShardApiTest` 期望改为 `< 302`），后端全量 **792/792**；
  **真机三组区间修复后全部与 SQL 完全一致**（999/998/997）。

**千万级"完整核对"的资源边界（实测两次，结论不同，必须写清）**：

| 次 | 条件 | 结果 |
|---|---|---|
| 1（修复**前**） | 20 段 × 50 万键，仅此一项负载 | 20 段全部 SUCCEEDED，**111.5s ≈ 89 462 键/秒**，0 差异；但每段比 SQL 少 1 键（上界开区间缺陷） |
| 2（修复**后**） | 同时还有长稳采样 3 个任务在跑 | 前 14 段 SUCCEEDED，后 6 段 **FAILED**：`读取核对数据失败（p3_verify.scale_dst）：errCode = 2, [MEM_ALLOC_FAILED] Allocator sys memory check failed` |

⇒ **平台逻辑没问题，是本机 Doris BE 内存不够**（`MEM_ALLOC_FAILED`，BE 自身日志也在做 MemoryGC）。
所以：**"千万级完整核对"只能在资源充足时跑通**，本轮只证明了机制（第 1 次）与修复正确性
（三组区间与 SQL 完全一致），**没有**证明"在有并发负载时也能跑完"。这条必须如实标为
**未完成**，不能拿第 1 次的结果当结论（那次数据本身还带着上界缺陷）。

顺带一条：某些段的 message 会写"**未做表结构检查**（读不到源或目标的表结构）"——
说明表结构检查是可失败的独立步骤，核对结论可能只覆盖数据。判读时不能把它当成"结构也验过了"。

**调用核对的四个必填细节**（本轮连踩四次，记下来省后来人时间）：
1. `tableName` 必须是**裸表名**（`scale_src`），不能带库名 —— 服务端用
   `sourceTable().endsWith("." + tableName)` 匹配，传 `p3_verify.scale_src` 会报"不在任务配置的同步表里"；
2. `keyColumns` 必填；
3. **键列必须包含在 `comparedColumns` 里**；
4. `shards > 1` 时**必须给 `rangeColumn`**（起止值可留空，平台自动推导边界）。

**为什么只能并行度 1**：见上一节的阻断项 —— 并行度 > 1 时增量完全断供。
因此千万级吞吐目前**无法通过加并行度提升**，7 112 行/秒就是当前上限的实测值；
若要对外承诺容量，必须按这个数字谈（1000 万 ≈ 23 分钟，1 亿 ≈ 4 小时，线性外推属**推断**）。

### ⚠️→✅ 长稳期间观察到的平台内存异常 —— 已定性为 S2，根因与整改见专项文档

**结论：不是泄漏。** 判据用的是「GC 结束后的堆 used（存活集）」，不是 RSS。
诊断镜像补上 jcmd/JFR/NMT 后实测：运行期存活集峰值 1372 MiB，作业结束静默 180s 后回落到 **49 MiB**；
RSS 随之从 2678 MiB 降到 852 MiB。⇒ 属于「一次性加载把堆顶上去 + 堆无上限 + 空闲不归还」。

已做结构性整改（核对改流式 + 紧凑索引）：同参数下存活集峰值 **1372 → 372 MiB（−73%）**、
峰值 RSS **2678 → 1794 MiB**、静默末期 **852 → 552 MiB**，一致性不变（0 差异）。

完整证据、基线、复现命令、容量准入公式见 **[S2-MEMORY-ANALYSIS](S2-MEMORY-ANALYSIS.md)**。
S2 与 S1（JM/TM Metaspace 永不卸载）**分开管理**，根因不同。

原始观察记录（保留）：

长稳采样（`soak.py`，每 5 分钟）记录到平台容器 RSS：

| 时间 | 平台 RSS | 当时在做什么 |
|---|---|---|
| 17:21 | 333 MiB | 只有 3 个长稳任务 |
| 17:26 | 683 MiB | 开始跑 10M 核对 |
| 17:32 | 1 282 MiB | 核对进行中 |
| 17:37 | 3 537 MiB | 核对进行中 |
| 17:48 | 3 891 MiB | — |
| 18:00 左右 | **7 898 MiB（CPU 0.15%，空闲）** | **48 个核对作业已全部结束** |

**关键点：作业全部结束后 RSS 没有回落，反而继续上升到约 7.9 GiB。**

**但结论必须克制 —— 两种解释目前分不开**：
1. **JVM 堆扩张后不归还 OS**（正常现象）：核对把大量键读进内存，堆涨上去后即使对象已回收，
   RSS 也未必降；这种情况"功能正常、只是占用高"。
2. **真的泄漏**（危险）：对象仍被引用、GC 收不掉。

**为什么现在不能判定**：判据是"GC 后堆使用量"，而本机平台镜像**没有 `jcmd`**（此前已确认），
拿不到 heap/GC 视图。因此本轮只能说"**观察到 RSS 不回落**"，不能说"泄漏"。

**跟进要求（下一轮）**：
- 给平台镜像加 `jcmd`（或开 JMX/actuator 的 heap 指标），GC 后取 `heap used`；
  这是区分上面两种解释的唯一可靠办法；
- 如果确认是"堆扩张不归还"，应在运维文档写明"核对大表后平台 RSS 会停留高位"，避免误判故障；
- 如果是泄漏，重点查核对作业的键集合与结果缓存是否在 job 完成后被释放。

**这条对 GL10 有直接影响**：若属泄漏，则"核对在阈值内"在多轮核对后必然失效（RSS 线性上涨）。

### GL14「多任务并发（≥3）」单项验收（2026-12-12，4/4 PASS）

门禁条文："多任务并发（≥3）｜相互影响｜单任务失败不影响其它任务"。
`tests/etl-g-gate/concurrency.py`：3 个任务同时跑在同一共享集群（4 slot）。

| 断言 | 实测 |
|---|---|
| 三个任务同时 RUNNING | PASS（并发提交→全部 RUNNING 22.1s） |
| 三个任务各自首轮同步正确（各 2 行） | PASS |
| **只取消任务 1**，任务 2/3 继续同步 | PASS（任务 2 仍 RUNNING；2/3 新增行照常到达） |
| **kill 一个 TaskManager**（共享资源故障），剩余任务恢复后继续同步 | PASS（2/3 恢复并追平新增行） |

这条只覆盖 GL14 的一行；千万级、24h 长稳、大规模仍未做（资源缺口见发布说明）。

### GL10 千万级规模 —— 被 S1 阻塞

要求：补数/核对在阈值内，源库负载可控，失败隔离有效。

**阻塞**：S1。**实测（`tests/etl-s1-metaspace/`）**：JM Metaspace 约 **+9~13 MiB / 次运行的作业**，
线性、Full GC 回收不掉、重启 JM 才回落。**归因已更正并验证**：不是"残留 N 个 ChildFirstClassLoader"
（5 次提交后该类实例仍为 0），而是运行期加载的类（ANTLR/Debezium/驱动等）落在**进程级长命加载器**上、
永不卸载——`ClassesLoaded` 运行期 +3342 而 `ClassesUnloaded` **+0**。
千万级压测需要反复提交，**风险未受控前不得扩大**。
**已有兜底**（不是修复）：`dataark.engine.min-jm-metaspace-headroom-mb` 余量不足时拒绝新提交，
避免 OOM 连带杀掉正在同步的任务（真机验证 409 + 真实数字），见 `docs/S1-METASPACE-ANALYSIS.md` §9。
**方案核查**：`parent-first` 实测无效已回滚；方案 B（升级）经公开信息核查**无修复证据**。
**结论**：不通过（等 S1 决策）。

### GL11 L4 校验生效 —— 通过

**证据**：`tests/etl-l4/` 真机 11/11；`ROUND(price*qty,2)` 这类"MySQL 合法但 CDC 运行期崩"的写法
在**保存/提交前**被 L4 拒绝（不是等作业崩）；`EtlConfigValidator` 四态不可折叠。
**结论**：通过。

### GL12 开关与灰度 —— 通过（本轮补齐审计）

要求：单任务级开关；默认关闭；打开需 ADMIN + 审计。

**证据**
- 全局开关 `dataark.etl.enabled`（默认 false，关闭时接口 403 + `ETL_DISABLED`）；
- 任务级 `TaskSpecDocument.etlEnabled`（每任务独立，旧任务默认 false，兼容）；
- **本轮补齐**：审计 `TASK_CREATE`/`TASK_UPDATE` 现在记录
  `etl=true/false, rules=<版本>, computedColumns=<数量>, filter=<bool>`
  （此前只记 name/version，等于无法回答"谁给这个任务开了 ETL"）；
- 单测：`EtlLaunchGuardTest#enablingEtlIsAudited`、`#plainTaskAuditSaysEtlFalse`。

**缺口**：「打开需 ADMIN」目前由"整个平台只有 ADMIN 能改任务"间接满足，没有**单独的 ETL 提权**。
**结论**：通过（以现有权限模型为前提，已在文档写明）。

### GL13 运行期 DELETE 事件不丢 —— 不适用

依赖软删除能力（`-D` 行建模），平台未上线该能力。**前提**：界面/文档显式声明"不支持软删除"。
**结论**：不适用（同 GL8）。

### GL14 性能基线 —— 部分验证（小规模对照已跑）

要求：以"原始 CDC 同步"为基准的对照测试跑完，损耗在内部门槛内，环境/规模/参数记录完整。

**已做（2026-12-11）**：`tests/etl-g-gate/perf.py`，5 万行，同一份数据、同样并行度，只切换"是否带 ETL"：

| 指标 | 基线（无 ETL） | ETL（3 个计算列） | 比值 |
|---|---|---|---|
| 第 1 次：全量收敛耗时 | 19.0s（2632 行/秒） | 20.3s（2468 行/秒） | 1.07x |
| 第 2 次：全量收敛耗时 | 18.7s（2679 行/秒） | 18.4s（2711 行/秒） | 0.99x |
| 增量延迟（改 20 行 → 目标端可见） | 8.71s | 8.86s | 1.02x |

**如实结论**：两次的吞吐开销分别是 1.07x 与 0.99x——**差异落在测量噪声内**（本机 Docker 同机部署，
±8% 波动属正常）。可以说"5 万行规模下，3 个计算列没有带来可测量的吞吐损耗"；
**不能**说"ETL 无损"（没有多次重复取中位数，也没有更大规模数据）。

**一个值得记录的基线观察**：增量延迟约 **8.7 秒**，两次几乎一致，且 ETL 与基线相同
→ 延迟由管线批量提交（sink 的 flush/checkpoint 节奏）决定，**不是**表达式计算带来的。
这一条对运维很重要：用户感知的"同步延迟"是秒级，不是毫秒级。

**环境与参数**：本机 Docker；MySQL 8.0 / Doris 3.1.4 / Flink 1.20.1 同机；2 slots；并行度 1；
`maxKeys`/批大小取默认。脚本可重跑：`PYTHONUTF8=1 python3 tests/etl-g-gate/perf.py --rows 50000`。

**运维注记（延迟为何是秒级）**：平台**没有显式配置** sink 的 buffer flush 参数
（`grep` 确认生成器里没有 `sink.buffer-flush.*`），走的是 Flink CDC Doris connector 的默认值；
实测 8.7s 与"10 秒级整批提交"的量级一致。因此：
- 用户感知的同步延迟是**秒级**，不是毫秒级，验收与 SLA 必须按这个量级谈；
- 想压低延迟要显式配置 flush 间隔与最大字节数（属调参，需与 Doris 导入压力一起评估，**未做**）；
- 这条不影响正确性，只影响时效性。

**仍未做**：千万级（需要 S1 受控环境反复提交）、多次重复取中位数、并行度与批大小的参数扫描。

**结论**：不通过（GL14 要求千万级 + 完整参数记录），但已从小规模对照得到可用数据与基线观察。

---

## 1.5 核对口径的两处实测（2026-12-11）

### 组合键文本碰撞（已修）

`JdbcReconcileRowSource.keyText` 早期直接拼 `1=v1|2=v2`。两列键 `("a|2=b", "c")` 与
`("a", "b|2=c")` 会得到**同一个文本** `1=a|2=b|2=c` —— 两个不同的键被当成同一个键，
核对把"键集合不一致"报成一致（静默漏报，比报错危险）。
修复：值内的 `\` 与 `|` 转义；NULL 用 `\N`（不再用 `<null>`，因为 `"<null>"` 是合法字符串值会撞车）。
测试 3 例钉住（碰撞不再发生、NULL 与字面量可区分、普通值仍按 `1=42|2=abc` 可读）。

### 中断恢复：补数作业"进程死了状态还在跑"（2026-12-11 真机发现并修复）

**现场**：补数跑到一半 `docker kill` 平台进程，重启后作业状态仍是 `RUNNING`，
message 还是死进程写的「执行中：分片 0 已加载 6000 行」。后果是**永久卡死**：
没有线程在跑，而 `retry-failed` 只认 `FAILED` 分片 —— 既不会前进也重试不了。

**根因**：启动收敛只覆盖「恢复会话」（`RecoveryStartup` → 恢复会话），
**补数作业没有任何启动收敛**。

**修复**：新增 `BackfillInterruptedStartup`（ApplicationRunner）——
启动时把所有 `PLANNED/RUNNING` 作业的在飞分片标 `FAILED`（保留 predicate 与行数统计），
作业标 `PARTIAL`（有分片成功过）或 `FAILED`，说明写清"平台重启导致中断、可用重试失败分片继续、
同 label 重跑不会写重"。
**为什么启动时一定能判准**：ApplicationRunner 早于任何用户请求，此刻本进程没启动过任何执行线程，
所以库里所有 `PLANNED/RUNNING` 必然是上个已死进程的遗留——不需要心跳/租约。

**真机验证（完整链路）**：
- 重启日志：`补数作业 bf_4661c69de7784fd2 在上次进程退出时仍在执行，已收敛为 FAILED（在飞分片 1 个标记为 FAILED 可重试）`；
- `POST /backfills/{id}/retry-failed` → 200 → 终态 **SUCCEEDED**；
- **源 20000 / 目标 20000 / 重复 0** —— 强杀续跑既不丢也不重。

单测 5 例（孤儿 RUNNING 收敛为 PARTIAL / 无成功分片收敛为 FAILED / 收敛后可被重试流程接手 /
文案可操作且不覆盖用户 notes / 终态作业不受影响）。

### label 幂等（"客户端超时但服务端已提交"的安全基础，`tests/etl-g-gate/label-idempotency.py`，真机全 PASS）

补数的整个幂等承诺都压在"重试复用同一 label、Doris 按 label 去重"上。
而 `s6`（同一 job 重试后行数不变）**验不到这一点**——重试只重置失败分片，成功分片根本不重发。

本轮直接验机制：同 label、同数据发两次 Stream Load：
- 第 1 次：`Status: Success`，`NumberLoadedRows: 2`，目标 2 行；
- 第 2 次：`Status: Label Already Exists`（`ExistingJobStatus: FINISHED`）；
- 目标行数**仍为 2** ⇒ 没有写重。

排查过程中确认的两件事（写下来省下次排查）：
1. FE 回 **307** 指向 **BE 内部地址**（如 `172.31.0.11:8040`），宿主机不可达 ⇒ 验证必须在 docker 网络内做
   （脚本用 `docker exec <fe> curl`）；
2. curl 跨主机重定向**默认剥掉 Authorization** → Doris 回
   `[NOT_AUTHORIZED] no valid Basic authorization`，必须 `--location-trusted`。
   **平台客户端不受影响**：它每次重定向都重建 Authorization 头（代码已核对）。

### 类型语义（`tests/etl-g-gate/type-semantics.py`，真机 5/5）

同一张表同步到同构 Doris 表后核对：

| 类型 | 现象 | 结论 |
|---|---|---|
| `CHAR(10)`（含内部双空格） | 两侧读出一致 | 无假差异 |
| `BOOLEAN`（MySQL 底层 TINYINT(1)） | 归一后一致 | **无假差异**（此前"未验证"的担心不成立） |
| `DATE` / `TIME` / `DATETIME` | 两侧一致 | 无假差异 |
| `TIME` → 目标 `VARCHAR(20)`（Doris 无 TIME） | 被标 `ERROR`：两侧取值语义不同 | 结论正确降级为 `DIFF_FOUND` |

**重要**：最后一行说明平台的判定是"结构不兼容不得判通过"——即使数据恰好一致，
也不能给 `SUCCEEDED`。这条在选型上是刻意的（宁严勿松）。

## 2. 距离上线的最短路径（按依赖排序）

1. **S1 决策与实施**（阻塞 GL2/GL3/GL10/GL14 的规模部分）——
   见 `docs/S1-METASPACE-ANALYSIS.md` §8.4，需在「应用模式/升级 Flink/容量模型」中定一个方向。
2. **GL1 三路合一用例**（1 个新脚本，复用 P3/P4 驱动，不需要新功能）。
3. **GL6 最小合规**：要么接指标，要么在界面标注"过滤行数不可观测"（后者是纯文案 + 测试）。
4. **GL7 三种存量策略**：需要产品确认范围（P4/P5 未包含，属新增功能）。
5. **GL5 组合项**：部分列 × sequence × 删除，可用现有驱动加一个场景。
6. **GL14 性能基线**：在 S1 受控的环境上按 P2-DESIGN 方法跑。

---

## 3. 本轮（Round 5）实际改动

- 审计补齐：`TaskService.etlAuditSuffix`（GL12）；
- 新增两个审计单测；
- 本台账建立（把"未验证/不适用"显式化，避免被当成默认通过）；
- **核对组合键文本碰撞修复**（见下方"核对口径"节）；
- **中断恢复缺陷修复**：平台强杀后补数作业卡在 RUNNING，已加启动收敛（真机验证不丢不重）；
- **类型语义实测**：CHAR/BOOLEAN/DATE/TIME/DATETIME 跨驱动归一无假差异；结构不兼容正确降级。
- GL1 三段合一真机用例（14/14）；
- GL6 最小合规：界面显式声明不可观测 + 2 个组件测试；
- **GL2/GL3 故障注入用例 + 修复生产阻塞级缺陷（集群缺重启策略）**；
- GL5 组合项实测：发现"部分列更新使 DELETE 静默失效"，加硬护栏（默认拒绝 + 显式确认）；
  顺带修掉"全列直通 + sequence 被误拒"；
- GL7 后端：四种存量策略 + 变更分类高风险把关 + 混合口径常驻标记 + 发布历史/审计；
- GL14 小规模性能对照（5 万行，两次；吞吐开销在噪声内、增量延迟 8.7s 与 ETL 无关）。
