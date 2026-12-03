# ADR-0033 任务列表去 N+1：固定 3 条语句，并留下可复现的测量

- 状态：已采纳（**B08**；注意：B10 是「干净克隆构建门禁」，不是本条）
- 日期：2026-11-25
- 相关：[docs/DEVELOPMENT-PROGRESS.md](../DEVELOPMENT-PROGRESS.md)

## 背景

`TaskService.list()` 对每个任务各查一次当前版本、源数据源、目标数据源：

```
1 次（任务列表） + 3N 次（每个任务 3 次）
```

30 个任务 = 91 条语句，120 个任务 = 361 条。**慢在次数上**：单条查询都很快，
瓶颈是往返。B08 的验收口径就是「任务上百时列表接口查询数固定」。

## 决策

### 1. 三条批量查询，固定次数

| 数据 | 做法 |
|---|---|
| 任务 | `findAll()`（原有） |
| 当前版本 | **一次 join**：`sync_task_version v JOIN sync_task t ON t.id = v.task_id AND t.current_version = v.version` |
| 数据源 | 按 id 集合 `IN (...)` 批量取，**按 500 个 id 分批**（SQLite 单条语句变量上限 999） |

**为什么要 join 而不是"把全部版本捞回来再筛"**：版本是只增不改的，
一个任务可能有几十个历史版本；任务上百后全量捞回会把内存和 IO 都放大几十倍。
join 让数据库只返回"每个任务当前版本那一行"。

**为什么要分批 IN**：任务上百时一条 `IN` 会有 200+ 个变量，
再加其它参数就可能撞上 SQLite 的 999 变量上限，报 `too many SQL variables`。

### 2. 测量必须有"自检"，否则等于没测

B08 的验收是**次数**，所以测试必须真的能数出次数。这里踩了一个值得记的坑：

第一版在 Spring 容器里用 `@Primary` 替换 `JdbcTemplate` 来计数，结果**计数恒为 0**——
注入优先级没生效。此时"30 个任务与 120 个任务查询数相等"这条断言会**假通过**（0 == 0），
测试看起来是绿的，实际什么都没验证。

加了自检才发现：

```java
counting.reset();
jdbcTemplate.update("UPDATE ...");
assertThat(counting.value()).as("计数包装未生效，测试本身不可信").isEqualTo(1);
```

于是改成两层分工：

| 测试 | 作用 |
|---|---|
| `TaskListNPlusOneTest`（Mockito） | 断言**调用形状**：列表只调批量方法，绝不调 `findById` / `findVersion`。不依赖容器装配，稳定 |
| `TaskListQueryCountMeasurementTest`（独立 SQLite） | 自己装配 DataSource + 代理计数，**真的数出语句数**，给可引用的数字 |
| `TaskListBatchQueryTest`（Spring + 真库） | 断言**内容正确**：120 个任务都在、版本取的是 `current_version` 指向那版 |

### 3. 实测数字

```
[B08] 列表语句数：30 个任务=3，120 个任务=3；旧实现(1+3N)=364
```

任务数 4 倍增长，语句数恒定 3 条。

## 交付

| 位置 | 内容 |
|---|---|
| `TaskRepository#findCurrentVersions` | join 取所有任务当前版本 |
| `DataSourceRepository#findByIds` | 按 id 批取，500 一批 |
| `TaskService#list` | 内存拼装，固定 3 条语句 |
| 测试 3 个类（6 例） | 形状 / 实测数字 / 内容正确 |

响应结构未变，前端零改动。

## 验收

| 用例 | 证明 |
|---|---|
| `listUsesBatchQueriesOnly` | 50 个任务：批量方法各 1 次，`findById`/`findVersion` **从未调用** |
| `listAssemblesFromBatchResults` | 批量结果能正确拼出源/目标数据源与当前版本 |
| `measuresConstantQueryCount` | 真库实测：30 与 120 个任务都是 3 条；并打印旧实现对照值 |
| `picksVersionPointedByCurrentVersion` | 取到 `current_version=2` 的 checksum，不是 v1 |
| `listContentStillCorrect` | 120 个任务全部返回、`doesNotContain("checksum-1")` |
| `handlesManyTasks` | 分批 IN 不触发 SQLite 变量上限 |

## 已知限制

1. **未做分页**（B08 原文提到"列表分页"）：当前返回全部任务。任务上千后
   即便只有 3 条语句，**响应体**也会变大。分页涉及前端列表与筛选交互，属独立改动；
2. 测量用的独立测试自己装配仓库，若 `TaskService` 构造签名变化需要同步（编译期会报错，不会静默）；
3. 未测墙钟耗时：3 vs 361 条语句是结构性改进，但本机 SQLite 单条极快，
   耗时差异在小规模下不明显，故只断言次数（可复现）而不承诺具体加速比。
