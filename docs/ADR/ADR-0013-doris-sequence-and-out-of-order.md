# ADR-0013：Doris 乱序写入与 sequence 列（B05 实测结论）

- 状态：已接受
- 日期：2026-11-24
- 关联：`docs/DEVELOPMENT-PROGRESS.md` B05；`docs/ADR/ADR-0007-cdc-engine-boundary.md`；T007 补数

## 背景

CDC 与补数都可能**乱序**投递：一条事件的「新版本」先到，「旧版本」后到。
如果目标端按到达顺序覆盖，最终库里就会留下旧值——这类问题在核对时表现为「字段莫名回退」，
而且**不报错**，非常难查。

T004 观察到 Doris 侧建表为 `UNIQUE KEY` + `enable_unique_key_merge_on_write=true`，没有 sequence 列，
但当时没有做乱序实测。B05 就是把这个空白补上。

## 实测方法与结果

环境：Doris `3.1.4`（协议 5.57.99 / FE 8030 / BE 8040），隔离测试库 `dataark_poc_b05`（用后已 DROP，
复核 `information_schema` 中 `dataark%` 计数为 0）。

两张表，同一份数据，只差 sequence 配置：

```sql
-- A：普通 UNIQUE KEY（平台当前默认产物）
CREATE TABLE t_plain (id BIGINT, name VARCHAR(32)) UNIQUE KEY(id) ...
  PROPERTIES('enable_unique_key_merge_on_write'='true');

-- B：带 sequence 列
CREATE TABLE t_seq (id BIGINT, name VARCHAR(32), ver BIGINT) UNIQUE KEY(id) ...
  PROPERTIES('enable_unique_key_merge_on_write'='true','function_column.sequence_col'='ver');
```

按「新 → 旧」顺序写入同一主键（模拟乱序）：

| 步骤 | 写入 A（无 sequence） | 写入 B（sequence=ver） |
|---|---|---|
| 1 | `id=1, name=v1` | `id=1, name=v1, ver=1` |
| 2 | `id=1, name=v2` | `id=1, name=v2, ver=2` |
| 3（迟到的旧值） | `id=1, name=v1` | `id=1, name=v1, ver=1` |
| **最终值** | **`v1`（旧值覆盖了新值）** | **`v2`（旧版本被拒绝）** |

结论：
1. **没有 sequence 列时，Doris UNIQUE KEY 按到达顺序覆盖，迟到的旧值确实会回退数据**——B05 的风险成立，不是理论推测；
2. **`function_column.sequence_col` 能有效阻止旧版本覆盖**（Doris 比较该列，较小者被丢弃）；
3. 三次写入都返回 `Status=Success`，**没有任何报错或告警**——这解释了为什么这类问题必须靠核对发现。

## 决策

### 1. 默认仍不自动加 sequence 列

自动加的前提是「有一个可靠单调的版本列」，而 Source 不一定有：
- 有 `update_time`/单调整型版本列的库可以；
- 只有 `id` 自增但没有更新时间的表，无法表达「同键的新旧」；
- 用业务时间做 sequence 会因时钟回拨/批量补历史而出错。

因此平台**不猜**，而是把选择权交给配置，并在界面上写清不配置的后果。

### 2. 任务级可选配置 `sequenceColumn`

- `SaveTaskRequest.sequenceColumn`（目标列名）→ 存进版本快照；
- 组装 TaskSpec 时传给 `DorisSink.sequenceColumn`，pipeline YAML 输出：
  ```yaml
  sink:
    table.create.properties.function_column.sequence_col: "ver"
  ```
- 校验（两处，缺一不可）：
  - 引擎 `TaskSpecValidator`：必须是合法标识符；
  - 引擎跨字段校验 + 服务端：**必须出现在字段映射的目标列里**，否则 Doris 收不到该列，
    保护会「静默失效」——这比报错更危险，所以直接拒绝保存。

### 3. 文档与界面必须说明「不配 = 会回退」

因为默认行为是危险的，所以：
- 任务编辑弹窗在 sequence 列输入框旁直接写「不填 = 按到达顺序覆盖：实测迟到的旧值会覆盖新值」；
- RUNBOOK 给出何时该配、如何验证；
- T008 数据核对必须把「乱序回退」列为一类差异（不能只看数量）。

## 顺带修掉的真实缺陷（T007 补数客户端）

验证过程中发现 `HttpDorisStreamLoadClient`（T007 实现）**协议不对，生产会 100% 失败**：

| 项 | 原实现 | 实测要求 |
|---|---|---|
| HTTP 方法 | POST | **PUT**（POST 被 FE 拒绝：`Request method 'POST' is not supported`） |
| 握手 | 无 | **必须 `Expect: 100-continue` 并真的等 100**，否则 `There is no 100-continue header` |
| 重定向 | 不跟随 | FE 常回 **307** 转发到 BE，必须跟随并重新握手 |

原因：T007 的客户端测试用的是自建 HTTP 桩，桩对 POST 一律返回成功，把协议错误掩盖了。
现已改为 PUT + `expectContinue(true)` + 跟随 307，测试改为断言「必须 PUT」「必须带 Expect」
「307 要跟随到 BE」，并在真实 Doris 上验证通过。

**教训（已写进本项目协作规则的精神）**：对外部系统协议的验证，桩测试只能证明「逻辑自洽」，
不能证明「协议正确」；关键链路要对着真实系统跑一次。

## 后果

- 不配 sequence 列的任务，乱序数据仍可能回退；这是**已知且已文档化的限制**，T008 核对要能识别；
- 配了 sequence 列的任务，Doris 会拒绝旧版本——但**要求源端提供可信的单调列**，否则会用错误的值做比较；
- sequence 列只影响 UNIQUE KEY 表；DUPLICATE/AGGREGATE 表含义不同，不在本轮范围；
- `function_column.sequence_type`（用 Load 时间戳做 sequence）本轮未采用：它依赖导入顺序而非业务版本，
  不解决 CDC 乱序问题。
