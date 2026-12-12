# ETL 开发交接（截至 2026-12-12）

> **新会话从这里开始。** 本文只写"现状、下一步、怎么验证"，不重复方案设计。
>
> 结论性的"能不能发、还差什么"：[ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)
> 逐项证据台账：[ETL-G-GATE](ETL-G-GATE.md)
> 范围与门禁口径：[ETL-PLAN](ETL-PLAN.md)（§9 GL1–GL14）

---

## 1. 一句话状态

**P0–P5 功能已开发并用真机验收；G 门禁 10 通过 + 1 部分 + 2 未通过 + 2 不适用 ⇒ 不具备生产发布条件。**
卡在两处：**GL5**（部分列更新下 DELETE 语义，机制已定位、做了部分修复、验收未全通过）与
**GL10/GL14 规模项**（按决策**暂缓**，需按六级顺序解禁）。
S1（JM 类加载器泄漏）**根因已确定**、方案 A 的隔离 POC 已完成，C 作为长期护栏保留。

**生产开关 `dataark.etl.enabled` 必须保持 false**（代码默认 false，`compose.loop.yml` 默认 `${DATAARK_ETL_ENABLED:-false}`）。

---

## 2. Git 状态（执行前先 `git log` 核对）

| 项 | 值 |
|---|---|
| 分支 | `main` |
| HEAD | `bd08dda`（docs: GL10/GL14 暂缓与六级解禁条件） |
| 领先 origin | 52 个提交（**未推送**） |
| 工作树 | 干净 |

关键提交（近 8 条）：

```
bd08dda docs(plan): GL10/GL14 暂缓与六级解禁条件
39f2543 docs(s1): ADR-0062（A/C 对比）+ 发版就绪报告更新
441597d fix(gl5): 追加 sink.ignore.update-before=false；验收分两半如实记录（护栏保留）
1cf104c fix(gl5): 部分列更新的删除标记进白名单——参考场景 7/7 通过（护栏保留）
a9db800 poc(s1): 方案 A 隔离环境 POC 跑通——基线不累积
f598a62 test(p3): 长序列 + 大 batch 补数 × 删除竞争（6/6）
1e4d130 docs: 《ETL 发版就绪报告》
9cdb146 test(s1): 排除第五条方案——是"引用未断"，不是"清理太慢"
```

---

## 3. 已完成（都有真机证据）

### 3.1 功能验收（P3/P4/P5）

- **P3 四项强制验收全部通过**：编排端到端（停实时→savepoint→补数→恢复→追平→逐主键逐字段核对）、
  可靠版本列并发一致性、DELETE 与补数竞争不复活、断点续跑用原任务版本 + 原规则版本；
- **扩展验收**：无版本列拒绝并发、跨 Filter 边界、中断恢复、重启恢复、Label 幂等、
  重补数、逐主键逐字段核对、DECIMAL 数值语义（`5.25 == 5.250000` 不算差异）；
- **P3 最后一项未覆盖面已补齐**：长序列值（10¹²）+ 大 batch（5000/批）× 补数中删除竞争，**6/6**；
- **P4**：六维核对（结构/数量/键集/值/目标端残留/规则版本）+ settle + 归属范围，17 PASS；
- **P5**：影响面预览 9/9；
- **GL7**：四种存量策略 + 高风险把关 + 混合口径标记 + 保存点拦截 + 行数预估 + 前端向导，通过。

### 3.2 工程门禁

- `tests/ci/check-spring-constructors.sh`：103 个 Spring 组件 / 314 源文件，0 违规；
- `FullContextStartupTest`：全量 ApplicationContext 启动测试通过。

### 3.3 回归（GL9，五类套件全绿）

| 套件 | 结果 |
|---|---|
| 后端 | **771 例全绿** |
| 前端 | **313 例全绿**（vue-tsc 0 错、vite build 通过） |
| `tests/e2e`（补数+核对闭环） | **95 项断言全绿** |
| `tests/e2e-cdc`（表级映射/列改名/增量） | 全部通过 |
| `tests/e2e-browser`（含三页 35s 零轮询） | 13 条通过 |

### 3.4 S1 诊断（根因确定，非推断）

| 事实 | 数据 |
|---|---|
| 每作业残留 **6 个** `ChildFirstClassLoader` | JFR `jdk.ClassLoaderStatistics`：0→6→12→18 |
| 每加载器约 3 442 个类 | 20 652 / 6 |
| 增长在**作业运行期**（提交阶段 +0.0） | `when-loaded.py`：运行 20s +21.5 MiB |
| Full GC 不回收；重启 JM 回落 | 77.7 → 132.0，重启后 40.9 |
| **不是"清理太慢"** | 把 `blob.service.cleanup.interval` 设 30s 后空闲 150s 仍不释放 ⇒ 引用未断 |

**已排除的五条便宜方案**：`parent-first`、升级 Flink（无修复证据）、驱动 jar 进集群 lib、
等库缓存 TTL、缩短 `blob.service.cleanup.interval`。

### 3.5 S1 方案 A 的 POC（`ADR-0062`）

| 作业 | 集群就绪 | 提交→RUNNING | 销毁 | 基线 Metaspace | JM RSS |
|---|---|---|---|---|---|
| 1 | 9.5s | 9.5s | 0.6s | 43.8 | 526M |
| 2 | 9.2s | 8.4s | 0.6s | 43.8 | 527M |
| 3 | 9.4s | 8.5s | 0.5s | 43.7 | 530M |

**基线极差 0.1 MiB ⇒ 残留不跨作业累积。** 场景：TM kill 后恢复、取消重建基线回落、
stop+savepoint 正常、并发 2 套互不影响。**HA 未验证**（需 ZK/k8s，本栈没有）。

---

## 4. 未完成 / 求决策（按优先级）

### 4.1 GL5（唯一的技术硬项）

**已定位的三层机制**（真机实测）：

1. `columns` 是 Stream Load **白名单**，`__DORIS_DELETE_SIGN__` 不在其中就被丢弃
   ⇒ "删"退化成"什么都没做"，行永久留目标端且**不报错**；
2. Doris **禁止**声明 `__DORIS_*` 列，但唯一键表自带隐藏删除标记列 ⇒ **不需要 DDL**；
3. **sequence 表第二层约束**：删除行 sequence 值为空时，Doris 返回 `Success` 却**实际不删**。

**已实现**：白名单追加删除标记 + `sink.ignore.update-before=false` + 3 个单测。

**验证必须分两半**：

| 场景 | 结果 |
|---|---|
| `tests/etl-g-gate/driver.py gl5`（`p3_orders`，映射 5 列含 ver） | **7/7 通过**（① 断言 200 行存在，非空断言） |
| `tests/etl-g-gate/gl5-acceptance.py`（`gl5a_orders`，映射 3 列） | **仍失败**：源删 id=2、目标仍在 |

两个目标表的 `SHOW CREATE TABLE` **逐项一致**（同为 MoW、同有
`function_column.sequence_type=bigint`）。差异只剩**任务映射列集合**，**尚未定位**。

**下一步（具体）**：查清"映射列集合"为何影响删除传播。建议起点：
① 直接抓 `p3_orders` 与 `gl5a_orders` 两个作业实际发出的 Stream Load 请求头（`columns`、
`function_column.sequence_col`）；② 对比 DELETE 行里 `ver` 是否有值。定位后再决定是否放开护栏。

**护栏要求**：默认拒绝 `partial_columns` × DELETE 的组合，**验收通过前不得解除**；
`partialColumnDeleteAccepted=true` 仅供实验。

### 4.2 GL10 / GL14（已决策暂缓，不需再问）

不开展千万级与大规模压测。解禁必须按序：

```
S1 方案 A 在目标环境验证（或 C 的受控方案落地）
  → 中等规模任务生命周期与资源稳定性
  → 容量告警/拒绝/恢复与故障恢复
  → 小规模压力测试
  → 千万级
  → 大规模
```

**不得因为 P3/P4/P5 自动化测试全绿就解除规模门禁。**

### 4.3 S1 后续（等授权）

A 的 POC 已完成，**推荐混合形态**（默认 C 护栏 + 长周期/关键任务走独立集群），
尚未获得"进入架构实施"的授权。落地前需补：独立集群的配额与回收看护、HA 形态验证（目标环境）。

---

## 5. 测试命令与最新结果（本机 Windows，2026-12-12）

```bash
# 后端（771 例）
cd backend && export JAVA_HOME=C:/Users/WYH/scoop/apps/temurin21-jdk/current
"D:/workspace/apache-maven-3.8.8/bin/mvn.cmd" -o -B -pl dataark-server -am test \
  -Dmaven.repo.local=D:/opt/maven-repository

# 前端（313 例）
cd frontend && "C:/Users/WYH/AppData/Roaming/nvm/v22.22.2/node.exe" node_modules/vitest/vitest.mjs run

# Spring 构造器门禁
bash tests/ci/check-spring-constructors.sh
```

单测只跑指定类时必加：`-DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false`。
**要跑可执行 jar 必须 `mvn clean package`**（不是 `compile`）。

---

## 6. 本机隔离栈（不是远端机器）

```bash
DATAARK_ETL_ENABLED=true DATAARK_LOOP_SLOTS=2 DATAARK_LOOP_SLOTS_PER_TM=2 \
DATAARK_LOOP_TM_MEM_MB=3072 DATAARK_LOOP_MIN_FREE_MEMORY_MB=256 \
DATAARK_LOOP_FLINK_IMAGE=dataark/flink-jcmd:1.20.1 \
DATAARK_LOOP_JM_METASPACE_MB=640 DATAARK_LOOP_TM_METASPACE_MB=640 \
bash deploy/scripts/loop-stack.sh up     # 停止用 down
```

| 组件 | 容器 | 端口 |
|---|---|---|
| 平台 | `dataark-loop-dataark-server-1` | 8081 |
| Flink JM | `dataark-loop-flink-jm-1` | 18081 |
| MySQL | `dataark-loop-mysql-1` | 13306 |
| Doris FE | `dataark-loop-doris-fe-1` | 9030 / 8030 |

- 状态目录 `.loop/`（gitignored）；管理员密码 `.loop/data/initial-admin-password.txt`；
  密钥 `.loop/secrets.env`（`DATAARK_LOOP_MYSQL_PASSWORD`、`..._MYSQL_APP_PASSWORD`、`..._DORIS_PASSWORD`）。
- **metaspace 调大只是为了跑得下去，不是 S1 的修复**。
- 真机脚本几乎都支持 `prefix` 清理；跨脚本共用 `p3_verify` 库，冲突时先清理旧任务。

---

## 7. 本机环境坑（省时间用）

| 现象 | 原因 / 处理 |
|---|---|
| 提交后队列/容量异常 | 可能是 S1 把 TM 打挂了：先看 `/overview` 的 `slotsTotal`，为 0 就重启栈 |
| `docker run requires at least 1 argument` | 脚本被写成 CRLF（`\` + CR 破坏续行）。仓库已加 `.gitattributes` 强制脚本 LF |
| Docker Desktop 上容器连宿主服务 | `127.0.0.1` 指容器自己；用 `host.docker.internal` 或宿主 LAN IP |
| Doris Stream Load 报 `no 100-continue header` | 必须带 `-H 'expect: 100-continue'` |
| Stream Load 307 到 BE 内网地址 | 客户端要 `--location-trusted`；或让调用方与 BE 同网络 |
| 往 sequence 表做普通 SQL INSERT | 被拒：`has sequence column, need to specify the sequence column`，改用 Stream Load |
| 陈述式 `wait_rows_converge` 一直不收敛 | 它比对 `p3_orders` 的固定列；用自己的表时不要用，或任务必须配 `etl_default()` |
| 前端 dev server 起不来 | PATH 需 **node ≥ 18** + pnpm（本机 PATH 的 node 太旧，vite 报 `Unexpected token '??='`） |
| 平台登录接口字段 | 返回 token 在 `data.token`（不是 `accessToken`） |

---

## 8. 与 S1 相关的两条"只看数字会误判"的教训

1. **`jcmd GC.class_histogram | grep` 数类加载器不可靠**：据此曾得出"加载器没累积"的**错误结论**，
   后来用 JFR `jdk.ClassLoaderStatistics` 才发现同一时刻有 16 个。**数字段结论先确认方法可信。**
2. **测 Metaspace 要驻留**：类是在 RUNNING 之后约 20 秒才成批加载的，刚 RUNNING 就测会得到
   "+0.0"，看着像没泄漏。

---

## 9. 新会话建议的第一步

1. 读本文件 + [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（3 分钟）；
2. `git log --oneline -5` 与 `git status` 核对 HEAD／工作树；
3. 跑一次后端 771 + 前端 313 确认基座是绿的；
4. 按 §4.1 的"下一步"继续 GL5 的差异定位（这是唯一能做、且不需要新授权的技术硬项）。

**不要**：重新讨论已冻结的方案（S1 走 A 还是 C 已定：A 做 POC、C 长期护栏）；
**不要**：自行扩大压测规模；**不要**：解除 GL5 护栏或改动生产开关。
